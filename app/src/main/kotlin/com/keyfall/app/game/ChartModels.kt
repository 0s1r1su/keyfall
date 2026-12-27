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

enum class PlaylistPlayOrder(val label: String) {
    IN_ORDER("По порядку"),
    SHUFFLE("Перемешать"),
}

enum class GameplayModifier(
    val shortLabel: String,
    val title: String,
    val subtitle: String,
    val scoreBonusPct: Int,
) {
    SHIELD("🛡 Щит", "Щит комбо", "Прощает 1 ошибку без потери комбо", 0),
    FADE_IN("🌫 Туман", "Туман", "Плитки проявляются ближе к центру", 15),
    MIRROR("🪞 Зеркало", "Зеркало", "Зеркальный разворот 4 дорожек", 0),
    SNIPER("🎯 Снайпер", "Снайпер", "Узкое окно тайминга для профи", 25),
}

@Immutable
data class NormalizedDropZone(
    val startFrac: Float,
    val endFrac: Float,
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
    val startInEndless: Boolean = false,
    val chillMode: Boolean = false,
    val playOrder: PlaylistPlayOrder = PlaylistPlayOrder.IN_ORDER,
    val shuffleSeed: Long = 0L,
    val modifiers: Set<GameplayModifier> = emptySet(),
) {
    init {
        require(tracks.isNotEmpty()) { "GameLaunchConfig requires at least one track" }
    }

    val isPlaylist: Boolean get() = playlistId != null
    val primaryTrack: Track get() = tracks.first()
    val modifierScoreBonusPct: Int get() = modifiers.sumOf { it.scoreBonusPct }
    val modifierScoreScale: Float get() = 1f + (modifierScoreBonusPct / 100f)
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
    val isGold: Boolean = false,
)

/**
 * Continuous monotonic speed progression across lap 1 (0 <= progress <= 1) and endless laps (lap >= 2).
 * Audio playback remains fixed at 1.0x; highway scroll speed scales independently.
 */
object SpeedProgression {
    const val MIN_START_MULTIPLIER = 1.0f
    const val MAX_START_MULTIPLIER = 1.5f
    const val MIN_HIGHWAY_MULTIPLIER = 0.8f
    const val MAX_HIGHWAY_MULTIPLIER = 2.5f
    val START_PRESETS = listOf(1.0f, 1.1f, 1.2f, 1.3f, 1.4f, 1.5f)
    val HIGHWAY_HUD_PRESETS = listOf(1.0f, 1.2f, 1.4f, 1.6f, 1.8f, 2.0f)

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
        val clampedStart = startMultiplier.coerceIn(MIN_HIGHWAY_MULTIPLIER, MAX_HIGHWAY_MULTIPLIER)
        val effectiveBase = baseSpeed * clampedStart
        val effectiveMax = maxOf(maxSpeed, baseSpeed * (clampedStart + 0.55f))
        val p = lapProgress.coerceIn(0f, 1f)
        val raw = if (lap <= 1) {
            effectiveBase + speedStepPerLap * p
        } else {
            effectiveBase + speedStepPerLap + ((lap - 2) + p) * (speedStepPerLap * 0.75f)
        }
        return raw.coerceAtMost(effectiveMax)
    }

    /**
     * Computes visual Highway Speed multiplier for audio-synced tracks (where audio itself stays at 1.0x).
     * Allows user-adjustable [baseHighwayMultiplier] in [MIN_HIGHWAY_MULTIPLIER..MAX_HIGHWAY_MULTIPLIER]
     * plus monotonic intra-track and endless-lap ramp.
     */
    fun computeHighwaySpeedMultiplier(
        baseHighwayMultiplier: Float,
        lap: Int,
        lapProgress: Float,
    ): Float {
        val clampedBase = baseHighwayMultiplier.coerceIn(MIN_HIGHWAY_MULTIPLIER, MAX_HIGHWAY_MULTIPLIER)
        val maxRate = maxOf(2.20f, clampedBase + 0.45f).coerceAtMost(MAX_HIGHWAY_MULTIPLIER)
        val p = lapProgress.coerceIn(0f, 1f)
        val raw = if (lap <= 1) {
            clampedBase + 0.18f * p
        } else {
            clampedBase + 0.18f + ((lap - 2) + p) * 0.10f
        }
        return raw.coerceAtMost(maxRate)
    }

    fun computeAudioPlaybackRate(
        startMultiplier: Float,
        lap: Int,
        lapProgress: Float,
    ): Float = computeHighwaySpeedMultiplier(
        baseHighwayMultiplier = startMultiplier.coerceIn(MIN_START_MULTIPLIER, MAX_START_MULTIPLIER),
        lap = lap,
        lapProgress = lapProgress,
    )
}
