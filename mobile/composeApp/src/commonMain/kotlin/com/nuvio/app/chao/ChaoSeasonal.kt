package com.nuvio.app.chao

import com.nuvio.app.features.catalog.CatalogTarget
import com.nuvio.app.features.home.HomeCatalogSection
import com.nuvio.app.features.home.MetaPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Seasonal top row, above Continue Watching. The hub decides what is in season
 * (`GET /chaotv/seasonal`), so the dates and titles change without an app build.
 */
internal object ChaoSeasonal {
    private val _section = MutableStateFlow<HomeCatalogSection?>(null)
    val section: StateFlow<HomeCatalogSection?> = _section.asStateFlow()

    suspend fun refresh() {
        val hub = ChaoHub.resolve() ?: return
        val reply = ChaoHub.getObject("$hub/seasonal", 30_000) ?: return
        val items = if (!reply.flag("active")) {
            emptyList()
        } else {
            reply.objects("metas").mapNotNull { meta ->
                val id = meta.str("id")?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
                MetaPreview(
                    id = id,
                    type = ChaoHub.kind(meta.str("type") ?: "movie"),
                    name = meta.str("name") ?: return@mapNotNull null,
                    poster = meta.str("poster"),
                    releaseInfo = meta.str("releaseInfo"),
                )
            }.distinctBy { "${it.type}:${it.id}" }
        }
        _section.value = if (items.isEmpty()) {
            null
        } else {
            HomeCatalogSection(
                key = "chao_seasonal",
                title = reply.str("title") ?: "Seasonal",
                subtitle = "",
                addonName = ChaoTv.DISPLAY_NAME,
                // Never opened: the whole list is already in the row, so it has no "view all".
                target = CatalogTarget.Addon(
                    manifestUrl = "",
                    contentType = "movie",
                    catalogId = "chao_seasonal",
                    genre = null,
                    supportsPagination = false,
                ),
                items = items,
            )
        }
    }
}
