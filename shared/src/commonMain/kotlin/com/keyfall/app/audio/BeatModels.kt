package com.keyfall.app.audio

import androidx.compose.runtime.Immutable
import com.keyfall.app.game.HoldNode

internal const val KEYFALL_MAX_ANALYZE_SEC = 1200f // 20 minutes

enum class FocusBand {
    LOW,
    MID,
    HIGH,
}

data class MultibandOnsetAnalysis(
    val combinedFlux: FloatArray,
    val frameFocus: Array<FocusBand>,
)

@Immutable
data class TimedBeatNote(
    val timeSec: Float,
    val durationSec: Float = 0f, // >= 0.38f renders as a hold (long) tile
    val lane: Int = 0,
    val holdPath: List<HoldNode> = emptyList(),
    val isChord: Boolean = false,
    val chordLane: Int = -1,
    val isAccompaniment: Boolean = false,
    val isGold: Boolean = false,
) {
    val isLong: Boolean get() = durationSec >= 0.38f
    val hasSlant: Boolean get() = holdPath.size >= 2 && holdPath.any { it.lane != holdPath.first().lane }
}

data class AnalyzedBeatmap(
    val durationSec: Float,
    val notes: List<TimedBeatNote>,
    val spectrum: AudioSpectrumTimeline? = null,
)

data class TempoEstimate(
    val bpm: Float,
    val periodFrames: Float,
    val phaseFrames: Float,
    val confidence: Float,
)
