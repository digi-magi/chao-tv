package com.nuvio.app.chao

import co.touchlab.kermit.Logger
import com.nuvio.app.features.library.LibraryItem
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.WatchProgressClock
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.watchprogress.buildWatchProgressKey
import com.nuvio.app.features.watchprogress.isWatchProgressComplete
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Chao Sync: resume points, library and watched marks shared by every Chao TV
 * in the house through the hub (`/chaotv/progress|library|watched`).
 *
 * Wire format = the tvOS app's records: position and duration in SECONDS,
 * timestamps in epoch ms. Newest wins; removals travel as tombstones.
 */
internal object ChaoSync {
    private val log = Logger.withTag("ChaoSync")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private var jobs: List<Job> = emptyList()

    /** One local row: its timestamp and what goes on the wire. */
    private class Row(val stamp: Long, val body: JsonObject)

    @OptIn(FlowPreview::class)
    fun start() {
        if (jobs.any { it.isActive }) return
        jobs = listOf(
            scope.launch {
                var seasonalAt = 0L
                while (true) {
                    val reached = attempt("sync") { syncNow() } == true
                    val now = WatchProgressClock.nowEpochMs()
                    if (reached && now - seasonalAt > 3_600_000) {
                        attempt("seasonal") { ChaoSeasonal.refresh() }
                        seasonalAt = now
                    }
                    delay(if (reached) 60_000 else 15_000)
                }
            },
            scope.launch {
                WatchProgressRepository.uiState.drop(1).debounce(2_000).collect { attempt("push progress") { pushOnly("progress") } }
            },
            scope.launch {
                LibraryRepository.uiState.drop(1).debounce(2_000).collect { attempt("push library") { pushOnly("library") } }
            },
            scope.launch {
                WatchedRepository.uiState.drop(1).debounce(2_000).collect { attempt("push watched") { pushOnly("watched") } }
            },
        )
    }

    /** Going to the background: send what changed in the last seconds, then stop. */
    fun flushAndStop() {
        stop()
        scope.launch { attempt("final push") { TABLES.forEach { pushOnly(it) } } }
    }

    fun stop() {
        jobs.forEach(Job::cancel)
        jobs = emptyList()
    }

    private suspend fun <T> attempt(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        log.w(e) { "$what failed" }
        null
    }

    /** True when the hub answered. */
    suspend fun syncNow(): Boolean = mutex.withLock {
        val hub = ChaoHub.resolve() ?: return@withLock false
        TABLES.forEach { table ->
            // Never push from a table whose pull failed: we'd be guessing at the hub's state.
            if (pull(hub, table)) push(hub, table)
        }
        true
    }

    private suspend fun pushOnly(table: String) = mutex.withLock {
        // Before the first complete pull this phone knows nothing worth telling the hub.
        if (loadCursor(table) == 0L) return@withLock
        ChaoHub.base?.let { push(it, table) }
    }

    // ---- pull

    private suspend fun pull(hub: String, table: String): Boolean {
        val cursor = loadCursor(table)
        val reply = ChaoHub.getObject("$hub/$table?since=$cursor", 45_000) ?: return false
        val items = reply.objects("items")
        val sent = loadSent(table)
        if (items.isNotEmpty()) {
            when (table) {
                "progress" -> applyProgress(items, sent)
                "library" -> applyLibrary(items, sent)
                else -> applyWatched(items, sent)
            }
            // A row the app stored under another key, or not at all, must not look like a local removal.
            val present = localRows(table).keys
            items.forEach { item -> item.str("key")?.let { if (it !in present) sent.remove(it) } }
            saveSent(table, sent)
            log.i { "pulled ${items.size} $table rows" }
        }
        reply.long("now")?.let { ChaoStore.save("$table.cursor", it.toString()) }
        return true
    }

    private suspend fun applyProgress(items: List<JsonObject>, sent: MutableMap<String, Long>) {
        val local = progressEntries()
        val upserts = mutableListOf<Pair<String, WatchProgressEntry>>()
        for (item in items) {
            val key = item.str("key") ?: continue
            val updatedAt = item.long("updatedAt") ?: 0L
            val mine = local[key]
            if (item.flag("deleted")) {
                if (mine != null && mine.lastUpdatedEpochMs > updatedAt) continue
                // By video, not by title: a title-wide remove would take its episodes too.
                if (mine != null) WatchProgressRepository.clearProgress(mine.videoId, mine.parentMetaId)
                sent.remove(key)
                continue
            }
            val incoming = (item["record"] as? JsonObject)?.let { toEntry(it, mine) } ?: continue
            if (mine != null && mine.lastUpdatedEpochMs >= incoming.lastUpdatedEpochMs) continue
            upserts += key to incoming
        }
        if (upserts.isEmpty()) return
        val complete = fillMissing(upserts.map { it.second })
        WatchProgressRepository.applyExternalProgress(complete)
        upserts.forEach { (key, entry) -> sent[key] = entry.lastUpdatedEpochMs }
    }

    private fun toEntry(record: JsonObject, mine: WatchProgressEntry?): WatchProgressEntry? {
        val contentId = record.str("contentId") ?: return null
        val type = ChaoHub.kind(record.str("contentType") ?: "movie")
        val season = record.int("season")
        val episode = record.int("episode")
        val positionMs = ((record.num("position") ?: 0.0) * 1000).toLong()
        val durationMs = ((record.num("duration") ?: 0.0) * 1000).toLong()
        return WatchProgressEntry(
            contentType = type,
            parentMetaId = contentId,
            parentMetaType = type,
            videoId = record.str("videoId")
                ?: if (season != null && episode != null) "$contentId:$season:$episode" else contentId,
            title = record.str("name") ?: mine?.title.orEmpty(),
            logo = record.str("logo") ?: mine?.logo,
            poster = record.str("poster") ?: mine?.poster,
            background = record.str("backdrop") ?: mine?.background,
            seasonNumber = season,
            episodeNumber = episode,
            episodeTitle = record.str("episodeTitle") ?: mine?.episodeTitle,
            episodeThumbnail = mine?.episodeThumbnail,
            lastPositionMs = positionMs,
            durationMs = durationMs,
            lastUpdatedEpochMs = record.long("lastWatchedAt") ?: return null,
            isCompleted = isWatchProgressComplete(positionMs = positionMs, durationMs = durationMs, isEnded = false),
        )
    }

    /** The Apple TV sends no names or art, so those come from Cinemeta (newest first, a few at a time). */
    private suspend fun fillMissing(entries: List<WatchProgressEntry>): List<WatchProgressEntry> = coroutineScope {
        entries.sortedByDescending { it.lastUpdatedEpochMs }.chunked(8).flatMap { chunk ->
            chunk.map { entry ->
                async {
                    if (entry.title.isNotBlank() && entry.poster != null) return@async entry
                    val meta = ChaoHub.cinemeta(entry.parentMetaType, entry.parentMetaId)
                    entry.copy(
                        title = entry.title.ifBlank { meta?.str("name") ?: entry.parentMetaId },
                        poster = entry.poster ?: meta?.str("poster"),
                        background = entry.background ?: meta?.str("background"),
                        logo = entry.logo ?: meta?.str("logo"),
                    )
                }
            }.awaitAll()
        }
    }

    private suspend fun applyLibrary(items: List<JsonObject>, sent: MutableMap<String, Long>) {
        val local = localRows("library")
        val upserts = mutableListOf<LibraryItem>()
        val removals = mutableListOf<Pair<String, String>>()
        for (item in items) {
            val key = item.str("key") ?: continue
            val (type, id) = splitKey(key) ?: continue
            val updatedAt = item.long("updatedAt") ?: 0L
            val mine = local[key]
            if (item.flag("deleted")) {
                if (mine != null && mine.stamp > updatedAt) continue
                if (mine != null) removals += id to type
                sent.remove(key)
                continue
            }
            if (mine == null) {
                val meta = if (item.str("name") == null || item.str("poster") == null) ChaoHub.cinemeta(type, id) else null
                upserts += LibraryItem(
                    id = id,
                    type = type,
                    name = item.str("name") ?: meta?.str("name") ?: id,
                    poster = item.str("poster") ?: meta?.str("poster"),
                    banner = meta?.str("background"),
                    logo = meta?.str("logo"),
                    description = meta?.str("description"),
                    releaseInfo = meta?.str("releaseInfo"),
                    savedAtEpochMs = item.long("addedAt") ?: updatedAt,
                )
            }
            sent[key] = FROM_HUB
        }
        LibraryRepository.applyExternalLibrary(upserts, removals)
    }

    private fun applyWatched(items: List<JsonObject>, sent: MutableMap<String, Long>) {
        val local = localRows("watched")
        val upserts = mutableListOf<WatchedItem>()
        val removals = mutableListOf<WatchedItem>()
        for (item in items) {
            val key = item.str("key") ?: continue
            val (type, id, season, episode) = splitKey(key) ?: continue
            val updatedAt = item.long("updatedAt") ?: 0L
            val mine = local[key]
            val row = WatchedItem(
                id = id,
                type = type,
                name = item.str("name").orEmpty(),
                poster = item.str("poster"),
                season = season,
                episode = episode,
                videoId = if (season != null && episode != null) "$id:$season:$episode" else id,
                markedAtEpochMs = item.long("watchedAt") ?: updatedAt,
            )
            if (item.flag("deleted")) {
                if (mine != null && mine.stamp > updatedAt) continue
                if (mine != null) removals += row
                sent.remove(key)
                continue
            }
            if (mine == null) upserts += row
            sent[key] = FROM_HUB
        }
        WatchedRepository.applyExternalWatched(upserts, removals)
    }

    // ---- push

    private suspend fun push(hub: String, table: String) {
        val sent = loadSent(table)
        val local = localRows(table)
        val gone = sent.keys.filter { it !in local }
        // A store that failed to load looks like "everything was deleted". Real clean-ups are a few
        // titles at a time, so a mass removal is refused and the hub's copy is pulled again instead.
        if (gone.size > MASS_DELETE_MIN && gone.size * 2 > sent.size) {
            log.w { "refusing to remove ${gone.size} of ${sent.size} $table rows; pulling again" }
            saveSent(table, emptyMap())
            ChaoStore.save("$table.cursor", "0")
            return
        }
        val changed = local.filter { (key, row) -> (sent[key] ?: -1L) < row.stamp }
        if (changed.isEmpty() && gone.isEmpty()) return
        val now = WatchProgressClock.nowEpochMs()
        val body = buildJsonObject {
            put("device", ChaoHub.deviceName())
            put(
                "items",
                buildJsonArray {
                    changed.forEach { (key, row) ->
                        add(JsonObject(row.body + mapOf("key" to JsonPrimitive(key), "updatedAt" to JsonPrimitive(row.stamp))))
                    }
                    gone.forEach { key ->
                        add(buildJsonObject { put("key", key); put("updatedAt", now); put("deleted", true) })
                    }
                },
            )
        }
        if (ChaoHub.http("PUT", "$hub/$table", body.toString(), 30_000).first != 200) return
        changed.forEach { (key, row) -> sent[key] = row.stamp }
        gone.forEach(sent::remove)
        saveSent(table, sent)
        log.i { "pushed ${changed.size} $table rows, ${gone.size} removals" }
    }

    // ---- local tables, keyed the way the hub keys them

    private fun progressEntries(): Map<String, WatchProgressEntry> {
        WatchProgressRepository.ensureLoaded()
        return WatchProgressRepository.uiState.value.entries
            .filter { it.parentMetaId.isNotBlank() }
            .groupBy { buildWatchProgressKey(it.parentMetaId, it.seasonNumber, it.episodeNumber) }
            .mapValues { (_, same) -> same.maxBy(WatchProgressEntry::lastUpdatedEpochMs) }
    }

    private fun localRows(table: String): Map<String, Row> = when (table) {
        "progress" -> progressEntries().mapValues { (key, entry) ->
            Row(entry.lastUpdatedEpochMs, buildJsonObject { put("record", toRecord(key, entry)) })
        }
        "library" -> {
            LibraryRepository.ensureLoaded()
            LibraryRepository.uiState.value.items.associate { item ->
                val type = ChaoHub.kind(item.type)
                val stamp = item.savedAtEpochMs.coerceAtLeast(1L)
                "$type:${item.id}" to Row(
                    stamp,
                    buildJsonObject {
                        put("id", item.id)
                        put("type", type)
                        put("name", item.name)
                        put("poster", item.poster)
                        put("addedAt", stamp)
                    },
                )
            }
        }
        else -> {
            WatchedRepository.ensureLoaded()
            WatchedRepository.uiState.value.items.associate { item ->
                val type = ChaoHub.kind(item.type)
                val isEpisode = item.season != null && item.episode != null
                val key = if (isEpisode) "$type:${item.id}:${item.season}:${item.episode}" else "$type:${item.id}"
                key to Row(
                    item.markedAtEpochMs,
                    buildJsonObject {
                        put("id", item.id)
                        put("type", type)
                        put("name", item.name)
                        put("watchedAt", item.markedAtEpochMs)
                        if (isEpisode) {
                            put("season", item.season)
                            put("episode", item.episode)
                        }
                    },
                )
            }
        }
    }

    private fun toRecord(key: String, entry: WatchProgressEntry): JsonObject = buildJsonObject {
        put("progressKey", key)
        put("contentId", entry.parentMetaId)
        put("contentType", ChaoHub.kind(entry.parentMetaType))
        put("videoId", entry.videoId)
        put("season", entry.seasonNumber)
        put("episode", entry.episodeNumber)
        put("position", entry.lastPositionMs / 1000.0)
        put("duration", entry.durationMs / 1000.0)
        put("lastWatchedAt", entry.lastUpdatedEpochMs)
        put("isPendingPush", false)
        put("name", entry.title)
        put("poster", entry.poster)
        put("backdrop", entry.background)
        put("logo", entry.logo)
        put("episodeTitle", entry.episodeTitle)
    }

    private data class Key(val type: String, val id: String, val season: Int?, val episode: Int?)

    /** `type:id` or `type:id:season:episode`; the id itself may contain colons (kitsu:123). */
    private fun splitKey(key: String): Key? {
        val type = key.substringBefore(':', "")
        val rest = key.substringAfter(':', "")
        if (type.isBlank() || rest.isBlank()) return null
        val parts = rest.split(':')
        val season = parts.getOrNull(parts.size - 2)?.toIntOrNull()
        val episode = parts.last().toIntOrNull()
        return if (parts.size >= 3 && season != null && episode != null) {
            Key(type, parts.dropLast(2).joinToString(":"), season, episode)
        } else {
            Key(type, rest, null, null)
        }
    }

    // ---- bookkeeping: key -> timestamp this phone last sent or received

    private fun loadCursor(table: String): Long = ChaoStore.load("$table.cursor")?.toLongOrNull() ?: 0L

    private fun loadSent(table: String): MutableMap<String, Long> {
        val raw = ChaoStore.load("$table.sent") ?: return mutableMapOf()
        val stored = runCatching { ChaoHub.json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return mutableMapOf()
        return stored.keys.associateWithTo(mutableMapOf()) { key ->
            (stored[key] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
        }
    }

    private fun saveSent(table: String, sent: Map<String, Long>) {
        ChaoStore.save("$table.sent", JsonObject(sent.mapValues { JsonPrimitive(it.value) }).toString())
    }

    private val TABLES = listOf("progress", "library", "watched")

    /** Marks a row that came from the hub, so it is never echoed back as new. */
    private const val FROM_HUB = Long.MAX_VALUE / 2
    private const val MASS_DELETE_MIN = 20
}
