package com.nuvio.app.chao

import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.addons.httpRequestRaw
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/**
 * The house hub. No address is built into the app: the hub is the origin of
 * whichever installed add-on answers `/chaotv/devices`.
 */
internal object ChaoHub {
    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val resolveLock = Mutex()
    private var found: String? = null
    private val metaCache = mutableMapOf<String, JsonObject?>()
    private val metaLock = Mutex()

    val base: String? get() = found

    /** Forget the hub, so a changed or removed add-on is looked up again. */
    fun reset() { found = null }

    suspend fun resolve(): String? = resolveLock.withLock {
        val origins = AddonRepository.uiState.value.addons.enabledAddons()
            .mapNotNull { originOf(it.manifestUrl) }
            .distinct()
            .map { "$it/chaotv" }
        found?.let { if (it in origins) return@withLock it }
        found = null
        for (candidate in origins) {
            if (http("GET", "$candidate/devices", timeoutMs = 5_000).first == 200) {
                found = candidate
                break
            }
        }
        found
    }

    private fun originOf(url: String): String? {
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return null
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?')
        // Cinemeta is public and never the hub; don't ask it.
        if (authority.isBlank() || authority.endsWith("strem.io")) return null
        return "$scheme://$authority"
    }

    /** (status, body); status 0 = unreachable or timed out. */
    suspend fun http(
        method: String,
        url: String,
        body: String? = null,
        timeoutMs: Long = 10_000,
    ): Pair<Int, String?> = try {
        withTimeoutOrNull(timeoutMs) {
            val response = httpRequestRaw(
                method = method,
                url = url,
                headers = buildMap {
                    put("Cache-Control", "no-cache")
                    if (body != null) put("Content-Type", "application/json")
                },
                body = body.orEmpty(),
                maxResponseBodyBytes = MAX_BODY_BYTES,
            )
            response.status to response.body
        } ?: (0 to null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        0 to null
    }

    suspend fun getObject(url: String, timeoutMs: Long = 10_000): JsonObject? {
        val (code, text) = http("GET", url, timeoutMs = timeoutMs)
        if (code != 200 || text == null) return null
        return runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    /** Title details from the public Cinemeta catalog; failures are not cached. */
    suspend fun cinemeta(type: String, id: String): JsonObject? {
        val key = "$type/$id"
        metaLock.withLock { metaCache[key] }?.let { return it }
        val meta = getObject("https://v3-cinemeta.strem.io/meta/$type/${id.encodeURLParameter()}.json", 8_000)
            ?.get("meta") as? JsonObject
        if (meta != null) metaLock.withLock { metaCache[key] = meta }
        return meta
    }

    fun kind(type: String): String = if (type == "movie") "movie" else "series"

    fun deviceName(): String =
        ChaoStore.load("deviceName")?.takeIf { it.isNotBlank() }
            ?: chaoSystemDeviceName().ifBlank { "iPhone" }

    // The watched table alone is about half a megabyte and growing.
    private const val MAX_BODY_BYTES = 32 * 1024 * 1024
}

internal fun JsonObject.str(key: String): String? =
    (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }

internal fun JsonObject.num(key: String): Double? = (get(key) as? JsonPrimitive)?.doubleOrNull

/** Timestamps can arrive with a fraction, so they are read as doubles first. */
internal fun JsonObject.long(key: String): Long? = num(key)?.toLong()

internal fun JsonObject.int(key: String): Int? = num(key)?.toInt()

internal fun JsonObject.flag(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull == true

internal fun JsonObject.objects(key: String): List<JsonObject> =
    (get(key) as? JsonArray)?.mapNotNull { element: JsonElement -> element as? JsonObject }.orEmpty()
