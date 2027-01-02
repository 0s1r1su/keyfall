package com.keyfall.app.ui

import com.keyfall.app.audio.AudioOutputProfile
import com.keyfall.app.data.AppUpdateInfo
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.currentDefaultGameTheme

/**
 * Shared UI state for the Keyfall home lobby across Android & iOS.
 */
data class AppUiState(
    val tracks: List<Track> = TrackLibrary.tracks,
    val playlists: List<CustomPlaylist> = emptyList(),
    val bestScores: Map<String, Int> = emptyMap(),
    val bestRanks: Map<String, TrackRank> = emptyMap(),
    val playlistBestScores: Map<String, Int> = emptyMap(),
    val playlistBestRanks: Map<String, TrackRank> = emptyMap(),
    val completedTrackIds: Set<String> = emptySet(),
    val fullComboTrackIds: Set<String> = emptySet(),
    val allPerfectTrackIds: Set<String> = emptySet(),
    val laneKeys: List<String> = listOf("D", "F", "J", "K"),
    val preferredSpeeds: Map<String, Float> = emptyMap(),
    val bestCombo: Int = 0,
    val soundEnabled: Boolean = true,
    val hitSoundsEnabled: Boolean = true,
    val hapticsEnabled: Boolean = true,
    val reduceMotion: Boolean = false,
    val perspective25D: Boolean = false,
    val synthTimbreIndex: Int = 0,
    val darkTheme: Boolean = false,
    val gameTheme: GameTheme = currentDefaultGameTheme(),
    val playlistPlayOrder: PlaylistPlayOrder = PlaylistPlayOrder.IN_ORDER,
    val audioOffsetMs: Int = 0,
    val activeOutputProfile: AudioOutputProfile = AudioOutputProfile.SPEAKER,
    val proMlEnabled: Boolean = true,
    val previewingTrackId: String? = null,
    val activeLaunchConfig: GameLaunchConfig? = null,
    val importProgress: Float? = null,
    val importError: String? = null,
    val libraryError: String? = null,
    val availableUpdate: AppUpdateInfo? = null,
)

object AudioOffsetLimits {
    const val MIN_AUDIO_OFFSET_MS = -150
    const val MAX_AUDIO_OFFSET_MS = 450
}
