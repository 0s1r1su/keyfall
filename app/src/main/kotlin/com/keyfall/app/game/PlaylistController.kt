package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Manages sequential playlist state, track advancement, and per-track completion notification.
 */
class PlaylistController(
    val launchConfig: GameLaunchConfig,
) {
    val isPlaylistMode: Boolean
        get() = launchConfig.isPlaylist || launchConfig.tracks.size > 1

    val playlistName: String?
        get() = launchConfig.playlistName

    val playlistTotal: Int
        get() = launchConfig.tracks.size

    var playlistIndex by mutableIntStateOf(0)
        private set

    var isPlaylistCompleted by mutableStateOf(false)
        private set

    var pendingNextPlaylistIndex: Int = -1
        private set

    var trackCompletionNotified: Boolean = false
        private set

    fun reset() {
        playlistIndex = 0
        isPlaylistCompleted = false
        pendingNextPlaylistIndex = -1
        trackCompletionNotified = false
    }

    fun hasNextTrack(): Boolean = isPlaylistMode && (playlistIndex + 1) < launchConfig.tracks.size

    fun peekNextTrack(): Track? =
        if (hasNextTrack()) launchConfig.tracks[playlistIndex + 1] else null

    fun stageNextTrack(): Track? {
        if (!hasNextTrack()) return null
        val nextIdx = playlistIndex + 1
        pendingNextPlaylistIndex = nextIdx
        return launchConfig.tracks[nextIdx]
    }

    fun commitStagedTrack(): Track? {
        if (pendingNextPlaylistIndex < 0) return null
        playlistIndex = pendingNextPlaylistIndex
        pendingNextPlaylistIndex = -1
        trackCompletionNotified = false
        return launchConfig.tracks[playlistIndex]
    }

    fun markCompleted() {
        isPlaylistCompleted = true
    }

    fun notifyTrackCompletedOnce(trackId: String, callback: ((String) -> Unit)?) {
        if (!trackCompletionNotified) {
            trackCompletionNotified = true
            callback?.invoke(trackId)
        }
    }
}
