package com.keyfall.app.data

import androidx.compose.runtime.Immutable
import com.keyfall.app.game.SpeedProgression

@Immutable
data class LibraryStatsSnapshot(
    val bestScores: Map<String, Int>,
    val bestRanks: Map<String, TrackRank>,
    val playlistBestScores: Map<String, Int>,
    val playlistBestRanks: Map<String, TrackRank>,
    val completedTrackIds: Set<String>,
    val preferredSpeeds: Map<String, Float>,
    val bestCombo: Int,
)

object CompletionAndSpeedPolicy {
    fun clampStartSpeed(multiplier: Float): Float =
        multiplier.coerceIn(
            SpeedProgression.MIN_START_MULTIPLIER,
            SpeedProgression.MAX_START_MULTIPLIER,
        )

    fun isSpeedSelectionUnlocked(trackId: String, completedTrackIds: Set<String>): Boolean =
        trackId in completedTrackIds

    fun isPlaylistSpeedSelectionUnlocked(
        trackIds: Collection<String>,
        completedTrackIds: Set<String>,
    ): Boolean = trackIds.isNotEmpty() && trackIds.all { it in completedTrackIds }
}

enum class TrackRank(val label: String, val order: Int) {
    NONE("", 0),
    C("C", 1),
    B("B", 2),
    A("A", 3),
    S("S", 4);

    companion object {
        fun fromName(name: String?): TrackRank =
            entries.firstOrNull { it.name == name } ?: NONE

        fun compute(score: Int, accuracyPct: Int, finishedMelody: Boolean): TrackRank = when {
            (finishedMelody && accuracyPct >= 82) || (score >= 220 && accuracyPct >= 88) -> S
            (finishedMelody && accuracyPct >= 62) || (score >= 120 && accuracyPct >= 68) || finishedMelody -> A
            score >= 55 -> B
            score >= 15 -> C
            else -> NONE
        }
    }
}

@Immutable
data class AppUpdateInfo(
    val latestVersion: String,
    val downloadUrl: String,
)
