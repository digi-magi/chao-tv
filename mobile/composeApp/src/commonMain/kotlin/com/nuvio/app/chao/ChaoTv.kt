package com.nuvio.app.chao

import com.nuvio.app.core.auth.AuthRepository
import com.nuvio.app.core.auth.isAnonymous
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.StreamAutoPlayMode

/**
 * House switches for Chao TV on iPhone (fork of NuvioMedia/NuvioMobile, GPL-3.0).
 * Mirrors ChaoTV.swift (Apple TV) and ChaoTv.kt (Google TV): no accounts, one
 * shared profile, no third-party integrations, streams only via the add-ons.
 */
object ChaoTv {
    const val DISPLAY_NAME = "Chao TV"
    /** No account server: a local user is created silently and nothing is sent upstream. */
    const val SKIPS_LOGIN = true
    /** Account, Trakt/Simkl/MDBList, TMDB, Debrid, media servers, Watch Party, Calendar. */
    const val SHOWS_THIRD_PARTY_INTEGRATIONS = false

    private const val KEY_DEFAULTS = "first_run_defaults_v1"
    private const val HOUSE_COLOR = "#43A047"
    private const val CINEMETA = "https://v3-cinemeta.strem.io/manifest.json"

    /** The one profile, made on first launch so the profile picker never shows. */
    suspend fun ensureHouseProfile() {
        if (!SKIPS_LOGIN || !AuthRepository.state.value.isAnonymous) return
        if (ProfileRepository.state.value.profiles.isNotEmpty()) return
        ProfileRepository.createProfile(name = DISPLAY_NAME, avatarColorHex = HOUSE_COLOR)
    }

    /** First launch only: Auto Play on (no source picker) and Cinemeta for titles and posters. */
    suspend fun applyFirstRunDefaults() {
        if (ChaoStore.load(KEY_DEFAULTS) != null) return
        PlayerSettingsRepository.ensureLoaded()
        PlayerSettingsRepository.setStreamAutoPlayMode(StreamAutoPlayMode.FIRST_STREAM)
        AddonRepository.initialize()
        val haveCinemeta = AddonRepository.uiState.value.addons.any { it.manifestUrl == CINEMETA }
        if (!haveCinemeta) AddonRepository.addAddon(CINEMETA)
        // Offline on first launch: leave the mark off so the next launch tries again.
        if (AddonRepository.uiState.value.addons.any { it.manifestUrl == CINEMETA }) {
            ChaoStore.save(KEY_DEFAULTS, "1")
        }
    }
}
