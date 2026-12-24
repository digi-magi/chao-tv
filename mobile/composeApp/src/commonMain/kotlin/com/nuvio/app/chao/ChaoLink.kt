package com.nuvio.app.chao

import co.touchlab.kermit.Logger
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.addons.AddAddonResult
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.player.PlayerScreenRuntime
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.chaoSeekTo
import com.nuvio.app.features.player.chaoSelectAudio
import com.nuvio.app.features.player.playNextEpisode
import com.nuvio.app.features.player.seekBy
import com.nuvio.app.features.player.selectBuiltInSubtitleByUser
import com.nuvio.app.features.player.setPlaybackPlaying
import com.nuvio.app.features.streams.StreamAutoPlayMode
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the agent asks the main screen to do; handled in MainAppContent. */
internal sealed interface ChaoNavRequest {
    data class Tab(val name: String) : ChaoNavRequest
    data class Open(val type: String, val id: String, val title: String) : ChaoNavRequest
    data class Play(
        val type: String,
        val id: String,
        val title: String,
        val poster: String?,
        val background: String?,
        val logo: String?,
        val season: Int?,
        val episode: Int?,
        val episodeTitle: String?,
        val resumePositionMs: Long?,
        val fromStart: Boolean,
    ) : ChaoNavRequest
}

/**
 * Chao TV agent link, iPhone side. Same protocol as the TVs: long-poll
 * `/chaotv/link/poll`, run each command, report the result and what's on screen.
 * iOS suspends apps in the background, so commands work while the app is open.
 */
internal object ChaoLink {
    private val log = Logger.withTag("ChaoLink")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var jobs: List<Job> = emptyList()

    private val _nav = MutableSharedFlow<ChaoNavRequest>(extraBufferCapacity = 8)
    val nav: SharedFlow<ChaoNavRequest> = _nav.asSharedFlow()

    /** An open screen the agent can act on. [close] goes back from it. */
    class Screen(val id: String?, val type: String?, val title: String?, val close: () -> Unit)

    // Both are only touched on the main thread (composition effects and Dispatchers.Main).
    private val screens = mutableListOf<Screen>()
    private var player: PlayerScreenRuntime? = null
    var tab: String = "Home"

    fun screenOpened(screen: Screen) { screens += screen }
    fun screenClosed(screen: Screen) { screens -= screen }
    fun playerOpened(runtime: PlayerScreenRuntime) { player = runtime }
    fun playerClosed(runtime: PlayerScreenRuntime) { if (player === runtime) player = null }

    fun start() {
        if (jobs.any { it.isActive }) return
        jobs = listOf(
            scope.launch { pollLoop() },
            scope.launch {
                while (true) {
                    delay(15_000)
                    reportState()
                }
            },
        )
    }

    fun stop() {
        jobs.forEach(Job::cancel)
        jobs = emptyList()
    }

    private suspend fun pollLoop() {
        var backoff = 2_000L
        while (true) {
            val hub = ChaoHub.resolve()
            if (hub == null) {
                delay(15_000)
                continue
            }
            val reply = ChaoHub.getObject(
                "$hub/link/poll?device=${ChaoHub.deviceName().encodeURLParameter()}&wait=25",
                timeoutMs = 40_000,
            )
            if (reply == null) {
                // Another installed address may still work (house Wi-Fi vs away from home).
                ChaoHub.reset()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000)
                continue
            }
            backoff = 2_000L
            for (command in reply.objects("commands")) {
                val name = command.str("cmd") ?: continue
                val args = command["args"] as? JsonObject ?: JsonObject(emptyMap())
                val result = try {
                    handle(name, args)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log.w(e) { "command $name failed" }
                    fail(e.message ?: "failed")
                }
                post(
                    "link/result",
                    buildJsonObject {
                        put("device", ChaoHub.deviceName())
                        put("id", command["id"] ?: JsonPrimitive(""))
                        put("ok", result.flag("ok"))
                        put("info", result)
                    },
                )
                delay(400)
                reportState()
            }
        }
    }

    private suspend fun reportState() {
        val state = state()
        post("link/state", buildJsonObject { put("device", ChaoHub.deviceName()); put("state", state) })
    }

    private suspend fun post(path: String, body: JsonObject) {
        val hub = ChaoHub.base ?: return
        ChaoHub.http("POST", "$hub/$path", body.toString(), 8_000)
    }

    private suspend fun state(): JsonObject = withContext(Dispatchers.Main) {
        val playing = player
        val screen = screens.lastOrNull()
        buildJsonObject {
            put("app", "iphone")
            put("tab", tab)
            put("screen", if (playing != null) "player" else if (screen != null) "details" else "main")
            put("id", playing?.parentMetaId ?: screen?.id)
            put("type", playing?.parentMetaType ?: screen?.type)
            put("title", playing?.title ?: screen?.title)
            if (playing != null) {
                val snapshot = playing.playbackSnapshot
                put(
                    "player",
                    buildJsonObject {
                        put("title", playing.title)
                        put("season", playing.activeSeasonNumber)
                        put("episode", playing.activeEpisodeNumber)
                        put("playing", snapshot.isPlaying)
                        put(
                            "status",
                            when {
                                playing.errorMessage != null -> "error"
                                snapshot.isLoading -> "loading"
                                snapshot.isPlaying -> "playing"
                                else -> "paused"
                            },
                        )
                        put("position", snapshot.positionMs / 1000.0)
                        put("duration", snapshot.durationMs / 1000.0)
                    },
                )
            }
            put(
                "continueWatching",
                buildJsonArray {
                    WatchProgressRepository.continueWatching().take(8).forEach { entry ->
                        add(
                            buildJsonObject {
                                put("id", entry.parentMetaId)
                                put("title", entry.title)
                                if (entry.seasonNumber != null) put("season", entry.seasonNumber)
                                if (entry.episodeNumber != null) put("episode", entry.episodeNumber)
                            },
                        )
                    }
                },
            )
        }
    }

    private fun ok(fields: JsonObjectBuilder.() -> Unit = {}): JsonObject =
        buildJsonObject { fields(); put("ok", true) }

    private fun fail(message: String): JsonObject = buildJsonObject { put("ok", false); put("error", message) }

    private fun toast(text: String) = NuvioToastController.show(text)

    private suspend fun withPlayer(block: suspend (PlayerScreenRuntime) -> JsonObject): JsonObject =
        withContext(Dispatchers.Main) { player?.let { block(it) } ?: fail("nothing playing") }

    /** Leaves the player if it is open, and gives the screen time to go away. */
    private suspend fun closePlayer() {
        val open = withContext(Dispatchers.Main) { player?.also { it.args.onBack() } != null }
        if (open) delay(900)
    }

    private suspend fun handle(cmd: String, a: JsonObject): JsonObject = when (cmd) {
        "status" -> JsonObject(state() + ("ok" to JsonPrimitive(true)))
        "toast" -> { toast(a.str("text") ?: "Done"); ok() }
        "home" -> { closePlayer(); _nav.emit(ChaoNavRequest.Tab("home")); ok() }
        "tab" -> {
            val name = a.str("name")?.lowercase() ?: "home"
            if (name !in setOf("home", "search", "library", "settings")) {
                fail("unknown tab $name")
            } else {
                closePlayer()
                _nav.emit(ChaoNavRequest.Tab(name))
                ok()
            }
        }
        "back" -> withContext(Dispatchers.Main) {
            val playing = player
            val screen = screens.lastOrNull()
            when {
                playing != null -> { playing.args.onBack(); ok() }
                screen != null -> { screen.close(); ok() }
                else -> fail("already on the main screen")
            }
        }
        "stop" -> withPlayer { it.args.onBack(); ok() }
        "pause" -> withPlayer { it.setPlaybackPlaying(false); toast("Paused"); ok() }
        "resume" -> withPlayer { it.setPlaybackPlaying(true); ok() }
        "seek" -> withPlayer { runtime ->
            val seconds = a.num("seconds")
            val by = a.num("by")
            when {
                seconds != null -> { runtime.chaoSeekTo((seconds * 1000).toLong()); ok() }
                by != null -> { runtime.seekBy((by * 1000).toLong()); ok() }
                else -> fail("seconds or by required")
            }
        }
        "next" -> withPlayer { it.playNextEpisode(); toast("Next episode"); ok() }
        "tracks" -> withPlayer { runtime ->
            ok {
                put("audio", buildJsonArray {
                    runtime.audioTracks.forEach { add(track(it.index, it.label, it.language, it.isSelected)) }
                })
                put("subtitles", buildJsonArray {
                    runtime.subtitleTracks.forEach { add(track(it.index, it.label, it.language, it.isSelected)) }
                })
            }
        }
        "audio" -> withPlayer { runtime ->
            val wanted = a.str("id") ?: a.str("language") ?: return@withPlayer fail("id or language required")
            val found = runtime.audioTracks.firstOrNull { it.index.toString() == wanted }
                ?: runtime.audioTracks.firstOrNull { it.language.equals(wanted, ignoreCase = true) }
                ?: return@withPlayer fail("no audio track $wanted")
            runtime.chaoSelectAudio(found.index)
            toast("Audio: ${found.label}")
            ok()
        }
        "subtitle" -> withPlayer { runtime ->
            val wanted = a.str("id") ?: a.str("language") ?: return@withPlayer fail("id, language or off required")
            if (wanted == "off") {
                runtime.selectBuiltInSubtitleByUser(-1)
                toast("Subtitles off")
                return@withPlayer ok()
            }
            val found = runtime.subtitleTracks.firstOrNull { it.index.toString() == wanted }
                ?: runtime.subtitleTracks.firstOrNull { it.language.equals(wanted, ignoreCase = true) }
                ?: return@withPlayer fail("no subtitle track $wanted")
            runtime.selectBuiltInSubtitleByUser(found.index)
            toast("Subtitles: ${found.label}")
            ok()
        }
        "open" -> open(a)
        "play" -> play(a)
        "addon" -> {
            val url = a.str("url")
            if (url == null) fail("url required") else when (val result = AddonRepository.addAddon(url)) {
                is AddAddonResult.Success -> {
                    toast("Added ${result.manifest.name}")
                    ok { put("name", result.manifest.name) }
                }
                is AddAddonResult.TrackingConsentRequired -> fail("tracking add-ons are not used in Chao TV")
                is AddAddonResult.Error -> fail(result.message)
            }
        }
        // Names only: add-on addresses can carry keys.
        "addons" -> ok {
            put("addons", buildJsonArray {
                AddonRepository.uiState.value.addons.forEach { addon ->
                    add(buildJsonObject {
                        put("name", addon.displayTitle)
                        put("enabled", addon.enabled)
                        put("loaded", addon.manifest != null)
                    })
                }
            })
        }
        "sync" -> if (ChaoSync.syncNow()) { toast("Synced"); ok() } else fail("hub not reachable")
        "continue" -> JsonObject(state().filterKeys { it == "continueWatching" } + ("ok" to JsonPrimitive(true)))
        "setting" -> setting(a)
        "library", "watched", "unwatched", "forget" -> titleAction(cmd, a)
        else -> fail("$cmd is not available on iPhone")
    }

    private fun track(index: Int, label: String, language: String?, selected: Boolean) = buildJsonObject {
        put("id", index)
        put("name", label)
        put("language", language)
        put("selected", selected)
    }

    private suspend fun setting(a: JsonObject): JsonObject {
        val value = a.str("value")
        return when (val key = a.str("key")) {
            "deviceName" -> {
                if (value != null) ChaoStore.save("deviceName", value)
                ok { put("deviceName", ChaoHub.deviceName()) }
            }
            "autoPlay" -> {
                PlayerSettingsRepository.ensureLoaded()
                if (value != null) {
                    PlayerSettingsRepository.setStreamAutoPlayMode(
                        if (value == "true" || value == "on") StreamAutoPlayMode.FIRST_STREAM else StreamAutoPlayMode.MANUAL,
                    )
                }
                ok { put("autoPlay", PlayerSettingsRepository.uiState.value.streamAutoPlayMode != StreamAutoPlayMode.MANUAL) }
            }
            else -> fail("unknown setting $key (deviceName, autoPlay)")
        }
    }

    private suspend fun open(a: JsonObject): JsonObject {
        val id = a.str("id") ?: return fail("id required")
        val type = ChaoHub.kind(a.str("type") ?: "movie")
        val title = ChaoHub.cinemeta(type, id)?.str("name").orEmpty()
        closePlayer()
        _nav.emit(ChaoNavRequest.Open(type, id, title.ifBlank { ChaoTv.DISPLAY_NAME }))
        return ok { put("title", title) }
    }

    private suspend fun play(a: JsonObject): JsonObject {
        val id = a.str("id") ?: return fail("id required")
        var season = a.int("season")
        var episode = a.int("episode")
        if ((season == null) != (episode == null)) return fail("give both season and episode, or neither")
        val type = ChaoHub.kind(a.str("type") ?: if (season != null) "series" else "movie")
        val fromStart = a.flag("fromStart")
        val meta = MetaDetailsRepository.fetch(type, id)
        if (type == "series" && season == null) {
            val resume = WatchProgressRepository.resumeEntryForSeries(id)?.takeIf { !it.isEffectivelyCompleted }
            if (resume != null) {
                season = resume.seasonNumber
                episode = resume.episodeNumber
            } else {
                val next = nextUnwatched(id, meta?.videos.orEmpty().mapNotNull { video ->
                    val s = video.season ?: return@mapNotNull null
                    val e = video.episode ?: return@mapNotNull null
                    if (s > 0) s to e else null
                }) ?: return fail("couldn't work out the next episode - give season and episode")
                season = next.first
                episode = next.second
            }
        }
        val videoId = if (season != null && episode != null) "$id:$season:$episode" else id
        val saved = WatchProgressRepository.progressForVideo(videoId, id, season, episode)
            ?.takeIf { !it.isEffectivelyCompleted }
        val title = meta?.name ?: saved?.title ?: id
        closePlayer()
        _nav.emit(
            ChaoNavRequest.Play(
                type = type,
                id = id,
                title = title,
                poster = meta?.poster ?: saved?.poster,
                background = meta?.background ?: saved?.background,
                logo = meta?.logo ?: saved?.logo,
                season = season,
                episode = episode,
                episodeTitle = meta?.videos?.firstOrNull { it.season == season && it.episode == episode }?.title,
                resumePositionMs = saved?.lastPositionMs?.takeIf { !fromStart && it > 0 },
                fromStart = fromStart,
            ),
        )
        val label = if (season != null) "$title S${season}E$episode" else title
        toast("Playing $label")
        return ok { put("title", label) }
    }

    /** The episode after the furthest watched one, or the first. */
    private fun nextUnwatched(id: String, episodes: List<Pair<Int, Int>>): Pair<Int, Int>? {
        val order = compareBy<Pair<Int, Int>>({ it.first }, { it.second })
        val sorted = episodes.distinct().sortedWith(order)
        WatchedRepository.ensureLoaded()
        val furthest = WatchedRepository.uiState.value.items
            .filter { it.id == id }
            .mapNotNull { item -> item.season?.let { s -> item.episode?.let { e -> s to e } } }
            .maxWithOrNull(order)
            ?: return sorted.firstOrNull()
        return sorted.firstOrNull { order.compare(it, furthest) > 0 }
    }

    /** Acts on an explicit id, else on what's playing, else on the open details page. */
    private suspend fun titleAction(cmd: String, a: JsonObject): JsonObject {
        val current = withContext(Dispatchers.Main) {
            player?.let { it.parentMetaId to it.parentMetaType }
                ?: screens.lastOrNull()?.let { screen -> screen.id?.let { it to (screen.type ?: "movie") } }
        }
        val id = a.str("id") ?: current?.first ?: return fail("nothing on screen to act on - give id and type")
        val type = ChaoHub.kind(
            a.str("type") ?: current?.takeIf { it.first == id }?.second ?: if (a.int("season") != null) "series" else "movie",
        )
        val meta = ChaoHub.cinemeta(type, id)
        val title = meta?.str("name") ?: id
        return when (cmd) {
            "library" -> {
                val saved = LibraryRepository.isSaved(id, type)
                val add = when (a.str("action")) { "remove" -> false; "toggle" -> !saved; else -> true }
                if (add && !saved) {
                    LibraryRepository.save(
                        LibraryItem(
                            id = id,
                            type = type,
                            name = title,
                            poster = meta?.str("poster"),
                            banner = meta?.str("background"),
                            logo = meta?.str("logo"),
                            description = meta?.str("description"),
                            releaseInfo = meta?.str("releaseInfo"),
                            savedAtEpochMs = 0L,
                        ),
                    )
                } else if (!add && saved) {
                    LibraryRepository.remove(id)
                }
                toast(if (add) "Added $title to Library" else "Removed $title from Library")
                ok { put("title", title); put("inLibrary", add) }
            }
            "watched", "unwatched" -> {
                val season = a.int("season")
                val episode = a.int("episode")
                val isEpisode = season != null && episode != null
                val watched = cmd == "watched"
                if (type == "series" && !isEpisode) {
                    // Whole show: the app's own action also marks every released episode.
                    val already = WatchedRepository.isWatched(id, type) || WatchedRepository.isFullyWatchedSeries(id, type)
                    if (already != watched) {
                        WatchingActions.togglePosterWatched(MetaPreview(id = id, type = type, name = title, poster = meta?.str("poster")))
                    }
                } else {
                    val item = WatchedItem(
                        id = id,
                        type = type,
                        name = title,
                        poster = meta?.str("poster"),
                        season = season,
                        episode = episode,
                        videoId = if (isEpisode) "$id:$season:$episode" else id,
                        markedAtEpochMs = 0L,
                    )
                    if (watched) WatchedRepository.markWatched(item) else WatchedRepository.unmarkWatched(item)
                    // A finished title should not stay in Continue Watching at its old position.
                    WatchProgressRepository.clearProgress(item.videoId ?: id, id)
                }
                val what = if (isEpisode) "$title S${season}E$episode" else title
                toast(if (watched) "Marked $what watched" else "Marked $what unwatched")
                ok { put("title", what) }
            }
            else -> {
                WatchProgressRepository.removeProgress(id)
                toast("Removed $title from Continue Watching")
                ok { put("title", title) }
            }
        }
    }
}
