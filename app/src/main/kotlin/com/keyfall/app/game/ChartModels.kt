package com.keyfall.app.game

import androidx.compose.runtime.Immutable

/**
 * Waypoint along a hold tile trajectory.
 * progress = 0f is the bottom/start edge (enters hit zone first),
 * progress = 1f is the top/end edge (completes hold).
 */
@Immutable
data class HoldNode(
    val progress: Float,
    val lane: Int,
)

/**
 * Pure-Kotlin launch descriptor for single-track or sequential playlist gameplay.
 */
@Immutable
data class GameLaunchConfig(
    val tracks: List<Track>,
    val playlistId: String? = null,
    val playlistName: String? = null,
    val startSpeedMultiplier: Float = 1.0f,
    val launchSessionId: Long = 0L,
) {
    init {
        require(tracks.isNotEmpty()) { "GameLaunchConfig requires at least one track" }
    }

    val isPlaylist: Boolean get() = playlistId != null
    val primaryTrack: Track get() = tracks.first()
}

/**
 * Short independent tap note spawned alongside a sustained hold tile on the opposite half.
 */
@Immutable
data class AccompanimentTap(
    val lane: Int,
    val midiNote: Int,
    val offsetFractionFromBottom: Float, // 0f..1f inside parent hold height
    val height: Float,
)

/**
 * Pre-planned or generated event for synth charts (pure Kotlin, deterministic).
 */
@Immutable
data class SynthChartEvent(
    val index: Int,
    val midiNote: Int,
    val lane: Int,
    val height: Float,
    val isLong: Boolean,
    val isChord: Boolean = false,
    val chordLane: Int = -1,
    val chordMidiNote: Int = midiNote,
    val holdPath: List<HoldNode> = emptyList(),
    val preGapY: Float = 0f, // Extra vertical gap below this tile (e.g., post-chord breathing space)
    val accompanimentTaps: List<AccompanimentTap> = emptyList(),
    val countsTowardMelodyProgress: Boolean = true,
)

/**
 * Continuous monotonic speed progression across lap 1 (0 <= progress <= 1) and endless laps (lap >= 2).
 */
object SpeedProgression {
    const val MIN_START_MULTIPLIER = 1.0f
    const val MAX_START_MULTIPLIER = 1.5f
    val START_PRESETS = listOf(1.0f, 1.1f, 1.2f, 1.3f, 1.4f, 1.5f)

    /**
     * Monotonically increasing synth speed across lap 1 (0 <= progress <= 1) and endless laps (lap >= 2).
     * Never drops on lap boundary.
     */
    fun computeSynthSpeed(
        baseSpeed: Float,
        maxSpeed: Float,
        speedStepPerLap: Float,
        startMultiplier: Float,
        lap: Int,
        lapProgress: Float,
    ): Float {
        val clampedStart = startMultiplier.coerceIn(MIN_START_MULTIPLIER, MAX_START_MULTIPLIER)
        val effectiveBase = baseSpeed * clampedStart
        val effectiveMax = maxOf(maxSpeed, baseSpeed * (clampedStart + 0.45f))
        val p = lapProgress.coerceIn(0f, 1f)
        val raw = if (lap <= 1) {
            effectiveBase + speedStepPerLap * p
        } else {
            effectiveBase + speedStepPerLap + ((lap - 2) + p) * (speedStepPerLap * 0.75f)
        }
        return raw.coerceAtMost(effectiveMax)
    }

    /**
     * Monotonically increasing audio playback rate across lap 1 (0..1 -> +0.18f) and endless laps (+0.10f/lap).
     * Never drops on lap boundary.
     */
    fun computeAudioPlaybackRate(
        startMultiplier: Float,
        lap: Int,
        lapProgress: Float,
    ): Float {
        val clampedStart = startMultiplier.coerceIn(MIN_START_MULTIPLIER, MAX_START_MULTIPLIER)
        val maxRate = maxOf(1.50f, clampedStart + 0.35f).coerceAtMost(1.85f)
        val p = lapProgress.coerceIn(0f, 1f)
        val raw = if (lap <= 1) {
            clampedStart + 0.18f * p
        } else {
            clampedStart + 0.18f + ((lap - 2) + p) * 0.10f
        }
        return raw.coerceAtMost(maxRate)
    }
}
