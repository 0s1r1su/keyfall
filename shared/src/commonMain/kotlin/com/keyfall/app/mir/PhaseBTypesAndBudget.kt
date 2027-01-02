package com.keyfall.app.mir

import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal const val INF_COST = 1e9f
internal const val STATE_COUNT = 24
internal const val LAYER_KICK = 1
internal const val LAYER_SNARE = 2
internal const val LAYER_HAT = 4
internal const val LAYER_MELODY = 8

internal const val DEDUP_WINDOW_SEC = 0.025f
internal const val MIN_HOLD_SEC = 0.38f
internal const val JACK_GAP_2T_SEC = 0.165f
internal const val JACK_GAP_4F_SEC = 0.130f
internal const val DENSITY_WINDOW_SEC = 2.0f
internal const val GOLD_MATCH_TOL_SEC = 0.080f
internal const val GOLD_MIN_SPACING_SEC = 2.200f
internal const val MOTIF_MIN_SIMILARITY = 0.85f
internal const val MOTIF_BEAT_TOL = 0.08f
internal const val MAX_HOLD_RATIO_CAP = 0.25f
internal const val HARD_HOLD_RATIO_LIMIT = 0.30f
internal const val PITCH_CONF_MIN = 0.35f
internal const val HARMONIC_ABS_FLOOR = 0.055f
internal const val HARMONIC_REL_FLOOR = 0.20f
internal const val FLATNESS_MAX_ONSET = 0.30f
internal const val FLATNESS_MAX_SUSTAIN = 0.45f
internal const val PITCH_STEP_JUMP_ST = 2.2f
internal const val GLISS_MIN_SHIFT_ST = 2.0f
internal const val GLISS_MAX_FRAME_DELTA_ST = 0.85f
internal const val REP_TYPICALITY_MAX = 0.82f
internal const val REP_TYPICALITY_TARGET = 0.72f
internal const val FAST_16TH_MIN_SEC_STANDARD = 0.115f
internal const val FAST_16TH_MIN_SEC_HARD = 0.094f
internal const val FAST_16TH_MIN_SEC_EXPERT = 0.082f
internal const val FAST_16TH_MIN_SEC_ENDLESS = 0.105f
internal const val DEFAULT_PITCH_MIN_MIDI = 42f
internal const val DEFAULT_PITCH_MAX_MIDI = 78f
internal const val MIN_ADAPTIVE_PITCH_SPAN_ST = 4f
internal const val ML_HOLD_RESCUE_PROB = 0.78f
internal const val ML_HOLD_RESCUE_FLOOR = 0.012f
internal const val VISUAL_CLEAR_MULT = 1.12f
internal const val CHORD_MIN_PREV_GAP_SEC = 0.17f
internal const val CHORD_NEXT_GAP_TILE_MULT = 0.68f
internal const val CHORUS_MIN_DURATION_SEC = 3.5f
internal const val CHORUS_MIN_TARGET_NPS = 1.8f
internal const val CHORUS_VERSE_DENSITY_MULT = 1.05f
internal const val CHORUS_MAX_GAP_BEAT_MULT = 1.55f
internal const val CHORUS_HALF_BEAT_MIN_DUR_SEC = 0.48f
internal const val CHORUS_ACTIVE_ENERGY_MIN = 0.22f
internal const val CHORUS_BEAT_SALIENCE = 0.62f
internal const val CHORUS_HALF_BEAT_SALIENCE = 0.48f
internal const val CHORUS_BACKFILL_MIN_DUP_SEC = 0.06f
internal const val MELODY_HOLD_BREAK_REL = 0.55f
internal const val OFFGRID_HARD_MIN_STR = 0.58f
internal const val OFFGRID_MED_MIN_STR = 0.68f
internal const val OFFGRID_MED_SNAP_TOL_SEC = 0.085f
internal const val SNAP_TOL_MAX_SEC = 0.068f

// 2T action table (8 actions: 4 singles + 4 cross-hand chords; NO one-hand chords {0,1} / {2,3})
internal val T2_MASK = intArrayOf(
    0b0001, 0b0010, 0b0100, 0b1000,
    0b0101, 0b1001, 0b0110, 0b1010,
)
internal val T2_PRIMARY = intArrayOf(0, 1, 2, 3, 0, 0, 1, 1)
internal val T2_CHORD = intArrayOf(-1, -1, -1, -1, 2, 3, 2, 3)
internal val T2_IS_CHORD = booleanArrayOf(false, false, false, false, true, true, true, true)
// Hand code: 0=LEFT, 1=BOTH(chord), 2=RIGHT
internal val T2_HAND = intArrayOf(0, 0, 2, 2, 1, 1, 1, 1)
// Occupied half bitmask: bit0=LEFT({0,1}), bit1=RIGHT({2,3})
internal val T2_HALF_MASK = intArrayOf(0b01, 0b01, 0b10, 0b10, 0b11, 0b11, 0b11, 0b11)
internal val T2_CENTER = floatArrayOf(0f, 1f, 2f, 3f, 1.0f, 1.5f, 1.5f, 2.0f)

// 4F action table (10 standard: 4 singles + 6 pairs; 4 climax 3-note chords for HARD CHORUS_DROP)
internal val F4_MASK = intArrayOf(
    0b0001, 0b0010, 0b0100, 0b1000,
    0b0011, 0b0101, 0b1001, 0b0110, 0b1010, 0b1100,
    0b0111, 0b1011, 0b1101, 0b1110,
)
internal val F4_PRIMARY = intArrayOf(0, 1, 2, 3, 0, 0, 0, 1, 1, 2, 0, 0, 0, 1)
internal val F4_CHORD = intArrayOf(-1, -1, -1, -1, 1, 2, 3, 2, 3, 3, 1, 1, 2, 2)
internal val F4_THIRD = intArrayOf(-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2, 3, 3, 3)
internal val F4_NOTE_COUNT = intArrayOf(1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 3, 3, 3, 3)
internal val F4_ONE_HAND_PAIR = booleanArrayOf(
    false, false, false, false,
    true, false, false, false, false, true,
    false, false, false, false,
)
internal val F4_CENTER = floatArrayOf(
    0f, 1f, 2f, 3f,
    0.5f, 1.0f, 1.5f, 1.5f, 2.0f, 2.5f,
    1.0f, 1.333f, 1.667f, 2.0f,
)

internal val BINARY_SUBDIVS = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
internal val BINARY_EIGHTH_SUBDIVS = floatArrayOf(0f, 0.5f, 1f)
internal val MED_OFFGRID_SUBDIVS = floatArrayOf(0f, 1f / 3f, 0.5f, 2f / 3f, 1f)
internal val TRIPLET_SUBDIVS = floatArrayOf(0f, 1f / 3f, 2f / 3f, 1f)
internal val SWING_ALPHA_GRID = floatArrayOf(0.55f, 0.58f, 0.61f, 0.64f, 2f / 3f, 0.69f, 0.72f)

// -------------------------------------------------------------------------
// Difficulty & Threshold Helpers
// -------------------------------------------------------------------------

internal data class ThresholdParams(
    val kMed: Float,
    val kMedHat: Float,
    val kMean: Float,
    val relFloor: Float,
)

internal fun fast16thMinSecFor(difficulty: Difficulty): Float = when (difficulty) {
    Difficulty.EASY, Difficulty.MEDIUM -> FAST_16TH_MIN_SEC_STANDARD
    Difficulty.HARD -> FAST_16TH_MIN_SEC_HARD
    Difficulty.ENDLESS -> FAST_16TH_MIN_SEC_ENDLESS
    Difficulty.EXPERT -> FAST_16TH_MIN_SEC_EXPERT
}

internal fun difficultyThresholdParams(difficulty: Difficulty, endlessLap: Int): ThresholdParams {
    return when (difficulty) {
        Difficulty.EASY -> ThresholdParams(kMed = 1.48f, kMedHat = 1.85f, kMean = 0.45f, relFloor = 0.09f)
        Difficulty.MEDIUM -> ThresholdParams(kMed = 1.32f, kMedHat = 1.60f, kMean = 0.36f, relFloor = 0.07f)
        Difficulty.HARD -> ThresholdParams(kMed = 1.18f, kMedHat = 1.40f, kMean = 0.28f, relFloor = 0.055f)
        Difficulty.EXPERT -> ThresholdParams(kMed = 1.08f, kMedHat = 1.25f, kMean = 0.22f, relFloor = 0.045f)
        Difficulty.ENDLESS -> {
            val t = ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f)
            ThresholdParams(
                kMed = lerp(1.32f, 1.18f, t),
                kMedHat = lerp(1.60f, 1.40f, t),
                kMean = lerp(0.36f, 0.28f, t),
                relFloor = lerp(0.07f, 0.055f, t),
            )
        }
    }
}

internal fun maxTilesPer2sWindow(difficulty: Difficulty, endlessLap: Int): Int {
    val npsCap = when (difficulty) {
        Difficulty.EASY -> 3.5f
        Difficulty.MEDIUM -> 6.5f
        Difficulty.HARD -> 11.0f
        Difficulty.ENDLESS -> lerp(7.0f, 11.0f, ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f))
        Difficulty.EXPERT -> 15.0f
    }
    return floor(npsCap * DENSITY_WINDOW_SEC + 1e-4f).toInt().coerceAtLeast(2)
}

internal fun rawTileDurationSec(difficulty: Difficulty): Float =
    ChartGenerator.BASE_TILE_HEIGHT / ChartGenerator.defaultAudioBaseSpeed(difficulty)

internal fun sameLaneVisualClearSec(difficulty: Difficulty): Float =
    rawTileDurationSec(difficulty) * VISUAL_CLEAR_MULT

internal fun sectionMaxNps(
    difficulty: Difficulty,
    sectionKind: Int,
    endlessLap: Int,
): Float = when (difficulty) {
    Difficulty.EASY -> when (sectionKind) {
        SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 2.5f
        SectionKind.VERSE.ordinal -> 3.0f
        SectionKind.BUILDUP.ordinal -> 3.25f
        else -> 3.5f
    }
    Difficulty.MEDIUM -> when (sectionKind) {
        SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 4.0f
        SectionKind.VERSE.ordinal -> 5.0f
        SectionKind.BUILDUP.ordinal -> 5.75f
        else -> 6.5f
    }
    Difficulty.HARD -> when (sectionKind) {
        SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 6.5f
        SectionKind.VERSE.ordinal -> 8.0f
        SectionKind.BUILDUP.ordinal -> 9.5f
        else -> 11.0f
    }
    Difficulty.EXPERT -> when (sectionKind) {
        SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 8.5f
        SectionKind.VERSE.ordinal -> 11.0f
        SectionKind.BUILDUP.ordinal -> 13.0f
        else -> 15.0f
    }
    Difficulty.ENDLESS -> {
        val t = ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f)
        val med = when (sectionKind) {
            SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 4.0f
            SectionKind.VERSE.ordinal -> 5.25f
            SectionKind.BUILDUP.ordinal -> 6.25f
            else -> 7.0f
        }
        val hard = when (sectionKind) {
            SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 6.5f
            SectionKind.VERSE.ordinal -> 8.5f
            SectionKind.BUILDUP.ordinal -> 9.75f
            else -> 11.0f
        }
        lerp(med, hard, t)
    }
}

internal fun sectionMaxEventsIn2s(
    difficulty: Difficulty,
    sectionKind: Int,
    endlessLap: Int,
): Int {
    val baseCap = sectionMaxNps(difficulty, sectionKind, endlessLap)
    return floor(baseCap * DENSITY_WINDOW_SEC + 1e-4f).toInt().coerceAtLeast(2)
}

internal fun buildupAwareMaxEventsIn2s(
    difficulty: Difficulty,
    sectionKind: Int,
    buildupProgress: Float,
    endlessLap: Int,
): Int {
    if (sectionKind != SectionKind.BUILDUP.ordinal) {
        return sectionMaxEventsIn2s(difficulty, sectionKind, endlessLap)
    }
    val endNps = sectionMaxNps(difficulty, SectionKind.BUILDUP.ordinal, endlessLap)
    val verseNps = sectionMaxNps(difficulty, SectionKind.VERSE.ordinal, endlessLap)
    val minStartNps = if (difficulty == Difficulty.EASY) 1.75f else 2.25f
    val startNps = min(endNps, max(minStartNps, verseNps * 0.62f))
    val localNps = lerp(startNps, endNps, buildupProgress.coerceIn(0f, 1f))
    return floor(localNps * DENSITY_WINDOW_SEC + 1e-4f).toInt().coerceAtLeast(2)
}

// -------------------------------------------------------------------------
// Primitive Zero-Allocation Buffers
// -------------------------------------------------------------------------

internal class EventBuffer(initialCapacity: Int) {
    var size = 0
    var timeSec = FloatArray(initialCapacity)
    var frame = IntArray(initialCapacity)
    var beatPos = FloatArray(initialCapacity)
    var beatDur = FloatArray(initialCapacity)
    var layerMask = IntArray(initialCapacity)
    var salience = FloatArray(initialCapacity)
    var onsetRole = FloatArray(initialCapacity)
    var pitchMidi = FloatArray(initialCapacity)
    var pitchConf = FloatArray(initialCapacity)
    var isDownbeat = BooleanArray(initialCapacity)
    var isChordCandidate = BooleanArray(initialCapacity)
    var sectionKind = IntArray(initialCapacity)
    var sectionIdx = IntArray(initialCapacity)
    var isSixteenth = BooleanArray(initialCapacity)

    fun ensureCapacity(minCap: Int) {
        if (minCap <= timeSec.size) return
        val cap = max(minCap, timeSec.size * 2)
        timeSec = timeSec.copyOf(cap)
        frame = frame.copyOf(cap)
        beatPos = beatPos.copyOf(cap)
        beatDur = beatDur.copyOf(cap)
        layerMask = layerMask.copyOf(cap)
        salience = salience.copyOf(cap)
        onsetRole = onsetRole.copyOf(cap)
        pitchMidi = pitchMidi.copyOf(cap)
        pitchConf = pitchConf.copyOf(cap)
        isDownbeat = isDownbeat.copyOf(cap)
        isChordCandidate = isChordCandidate.copyOf(cap)
        sectionKind = sectionKind.copyOf(cap)
        sectionIdx = sectionIdx.copyOf(cap)
        isSixteenth = isSixteenth.copyOf(cap)
    }
}

internal class PeakBuffer(initialCapacity: Int) {
    var size = 0
    var frame = IntArray(initialCapacity)
    var timeSec = FloatArray(initialCapacity)
    var strength = FloatArray(initialCapacity)
    var channel = IntArray(initialCapacity)

    fun add(f: Int, t: Float, s: Float, ch: Int): Int {
        val idx = size
        if (idx >= frame.size) {
            val cap = frame.size * 2
            frame = frame.copyOf(cap)
            timeSec = timeSec.copyOf(cap)
            strength = strength.copyOf(cap)
            channel = channel.copyOf(cap)
        }
        frame[idx] = f
        timeSec[idx] = t
        strength[idx] = s
        channel[idx] = ch
        size = idx + 1
        return idx
    }
}

internal class QuantPeakBuffer(initialCapacity: Int) {
    var size = 0
    val timeSec = FloatArray(initialCapacity)
    val frame = IntArray(initialCapacity)
    val strength = FloatArray(initialCapacity)
    val channel = IntArray(initialCapacity)
    val beatIdx = IntArray(initialCapacity)
    val beatPos = FloatArray(initialCapacity)
    val beatDur = FloatArray(initialCapacity)
    val subdiv = FloatArray(initialCapacity)
    val isDownbeat = BooleanArray(initialCapacity)
    val isSnapped = BooleanArray(initialCapacity)

    fun add(
        timeSec: Float,
        frame: Int,
        strength: Float,
        channel: Int,
        beatIdx: Int,
        beatPos: Float,
        beatDur: Float,
        subdiv: Float,
        isDownbeat: Boolean,
        isSnapped: Boolean,
    ): Int {
        val idx = size
        this.timeSec[idx] = timeSec
        this.frame[idx] = frame
        this.strength[idx] = strength
        this.channel[idx] = channel
        this.beatIdx[idx] = beatIdx
        this.beatPos[idx] = beatPos
        this.beatDur[idx] = beatDur
        this.subdiv[idx] = subdiv
        this.isDownbeat[idx] = isDownbeat
        this.isSnapped[idx] = isSnapped
        size = idx + 1
        return idx
    }
}
