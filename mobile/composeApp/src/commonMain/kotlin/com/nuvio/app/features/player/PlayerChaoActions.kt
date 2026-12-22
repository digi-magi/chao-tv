package com.nuvio.app.features.player

/** Agent link: jump to a position, the same way a relative skip does. */
internal fun PlayerScreenRuntime.chaoSeekTo(positionMs: Long) {
    seekBy(positionMs.coerceAtLeast(0L) - currentPlaybackPositionMs())
}

/** Agent link: pick an audio track, the same way the audio menu does. */
internal fun PlayerScreenRuntime.chaoSelectAudio(index: Int) {
    if (serverAudioTracks.isNotEmpty()) {
        selectServerAudioTrack(index)
        return
    }
    selectedAudioIndex = index
    persistAudioPreference(audioTracks.firstOrNull { it.index == index })
    playerController?.selectAudioTrack(index)
}
