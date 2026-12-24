package com.nuvio.tv.chao

import android.util.Log
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.AddonRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL

/**
 * Seasonal top row (2026-12-08). Jordan: "for the entire month of December,
 * replace the top row ... with Christmas movies" - Continue Watching and every
 * other row move down one place.
 *
 * The hub decides what is in season (`GET /chaotv/seasonal`): outside the
 * season it answers `active: false` and Home shows no extra row, so the window
 * and the list change without an app build. Same contract as tvOS
 * (tvosApp/.../ChaoTV/ChaoSeasonal.swift). Rendered first, above Continue
 * Watching, by the Modern home (ModernHomePresentation.kt).
 */
object ChaoSeasonal {
    const val ADDON_ID = "org.chao.seasonal"
    const val CATALOG_ID = "chao_seasonal"
    /** Details for these titles come from Cinemeta (public), like any catalog row. */
    private const val META_BASE_URL = "https://v3-cinemeta.strem.io"
    private const val TAG = "ChaoSeasonal"

    @Volatile private var hubBase: String? = null

    fun isSeasonal(catalogId: String?, addonId: String?): Boolean =
        catalogId == CATALOG_ID && addonId == ADDON_ID

    /** null = nothing in season (or the hub is unreachable). */
    suspend fun fetch(addonRepository: AddonRepository): CatalogRow? = withContext(Dispatchers.IO) {
        val hub = resolveHub(addonRepository) ?: return@withContext null
        val (code, body) = runCatching { ChaoSync.http("GET", "$hub/seasonal", null, 30_000) }
            .getOrElse { Log.w(TAG, "fetch failed: ${it.message}"); hubBase = null; return@withContext null }
        if (code != 200 || body.isNullOrBlank()) return@withContext null
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return@withContext null
        if (!json.optBoolean("active", false)) return@withContext null
        val metas = json.optJSONArray("metas") ?: return@withContext null
        val items = (0 until metas.length()).mapNotNull { i ->
            val m = metas.optJSONObject(i) ?: return@mapNotNull null
            val id = m.optString("id")
            val name = m.optString("name")
            if (!id.startsWith("tt") || name.isBlank()) return@mapNotNull null
            MetaPreview(
                id = id,
                type = ContentType.MOVIE,
                name = name,
                poster = m.optString("poster").ifBlank { null },
                posterShape = PosterShape.POSTER,
                background = null,
                logo = null,
                description = null,
                releaseInfo = m.optString("releaseInfo").ifBlank { null },
                imdbRating = null,
                genres = emptyList(),
                imdbId = id
            )
        }
        if (items.isEmpty()) return@withContext null
        CatalogRow(
            addonId = ADDON_ID,
            addonName = "Chao",
            addonBaseUrl = META_BASE_URL,
            catalogId = CATALOG_ID,
            catalogName = json.optString("title").ifBlank { "Seasonal" },
            type = ContentType.MOVIE,
            items = items,
            hasMore = false,
            supportsSkip = false
        )
    }

    /** Same discovery as ChaoSync: the origin of whichever installed add-on answers /chaotv/devices. */
    private suspend fun resolveHub(addonRepository: AddonRepository): String? {
        hubBase?.let { return it }
        val origins = runCatching { addonRepository.getInstalledAddons().first() }.getOrDefault(emptyList())
            .mapNotNull { addon ->
                runCatching { URL(addon.baseUrl) }.getOrNull()
                    ?.takeIf { it.protocol.startsWith("http") }
                    ?.let { "${it.protocol}://${it.authority}/chaotv" }
            }.distinct()
        for (base in origins) {
            val ok = runCatching { ChaoSync.http("GET", "$base/devices", null, 4_000).first == 200 }.getOrDefault(false)
            if (ok) { hubBase = base; return base }
        }
        return null
    }
}
