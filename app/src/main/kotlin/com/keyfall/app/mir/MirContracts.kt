package com.keyfall.app.mir

import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.DropWindow

/**
 * Play ergonomics profile used by the Phase B 24-state Viterbi chart synthesizer.
 */
enum class GripMode(val label: String, val shortLabel: String) {
    TWO_THUMB("2 больших пальца", "2 пальца"),
    FOUR_FINGER("4 пальца (стол)", "4 пальца"),
}

/**
 * Detected musical meter / time signature.
 */
enum class TimeSignature(
    val numerator: Int,
    val denominator: Int,
    val subdivisionsPerBeat: Int,
) {
    FOUR_FOUR(4, 4, 4),
    THREE_FOUR(3, 4, 4),
    SIX_EIGHT(6, 8, 3),
}

/**
 * Dominant intra-beat rhythmic quantization model per phrase.
 */
enum class GridSubdivisionModel {
    BINARY,
    TRIPLET,
    SWING,
}

/**
 * Musical section class detected from beat-synchronous SSM + Foote novelty.
 */
enum class SectionKind {
    INTRO,
    VERSE,
    BREAKDOWN,
    BUILDUP,
    CHORUS_DROP,
}

/**
 * A single beat along the adaptive tempo grid.
 */
data class BeatGridPoint(
    val timeSec: Float,
    val beatIndex: Int,
    val isDownbeat: Boolean,
    val localBpm: Float,
)

/**
 * A structural segment aligned to nearest downbeats.
 */
data class StructuralSection(
    val startSec: Float,
    val endSec: Float,
    val startBeatIdx: Int,
    val endBeatIdx: Int,
    val kind: SectionKind,
    val energy: Float,
)

/**
 * High-similarity off-diagonal diagonal link discovered in the beat-sync SSM
 * used by Phase B to reproduce recognizable motifs (or 4K mirror lane -> 3 - lane).
 */
data class MotifLink(
    val sourceSectionIdx: Int,
    val targetSectionIdx: Int,
    val similarity: Float,
    val mirrorLanes: Boolean,
)

/**
 * Immutable representation of the Phase A `.kfmir` v5 extracted MIR cache.
 * All frame-rate feature tracks are sampled at exactly [hopHz] = 100 Hz (10.000 ms/frame,
 * via strict 220/221 sample alternation at 22,050 Hz -> 0.000 ms drift over 1200 s).
 *
 * NOTE: Deliberately NOT annotated @Immutable because it holds large FloatArrays/Lists;
 * Strong Skipping Mode reference equality (===) is O(1) and preferred.
 */
data class KfMirData(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val sampleRate: Int = TARGET_SAMPLE_RATE,
    val hopHz: Int = TARGET_HOP_HZ,
    val frameCount: Int,
    val durationSec: Float,
    val primaryBpm: Float,
    val timeSignature: TimeSignature,
    val swingAlpha: Float = 0.5f,
    val proMlUsed: Boolean = false,
    // 12 frame-rate feature tracks @ 100 Hz (quantized as IEEE-754 float16 on disk)
    val onsetKick: FloatArray,
    val onsetSnare: FloatArray,
    val onsetHat: FloatArray,
    val onsetMelody: FloatArray,
    val harmonicEnergy: FloatArray,
    val percussiveEnergy: FloatArray,
    val spectralFlatness: FloatArray,
    val pitchMidi: FloatArray,
    val pitchConfidence: FloatArray,
    val visBass: FloatArray,
    val visMid: FloatArray,
    val visHigh: FloatArray,
    // Musical grid & structure tables
    val beats: List<BeatGridPoint>,
    val sections: List<StructuralSection>,
    val motifLinks: List<MotifLink>,
    val goldCandidateTimesSec: FloatArray,
    // Optional beat-synchronous 12-D chroma (flattened beatCount * 12) for in-memory consumers
    val beatChroma: FloatArray = FloatArray(0),
    // Optional Keyfall-Net 100 Hz gameplay probability tracks (persisted as float16 in .kfmir v5)
    val mlNoteProb: FloatArray = FloatArray(0),
    val mlHoldProb: FloatArray = FloatArray(0),
    val mlChordProb: FloatArray = FloatArray(0),
) {
    /**
     * Converts the embedded visualization envelopes and CHORUS_DROP sections into an
     * [AudioSpectrumTimeline], replacing the legacy `.kfspec` sidecar file.
     */
    fun toAudioSpectrumTimeline(): AudioSpectrumTimeline {
        val frameMs = (1000 / hopHz.coerceAtLeast(1)).coerceAtLeast(1)
        val drops = sections
            .filter { it.kind == SectionKind.CHORUS_DROP && it.endSec > it.startSec }
            .map { sec ->
                DropWindow(
                    startSec = sec.startSec,
                    endSec = sec.endSec,
                    intensity = sec.energy.coerceIn(0.65f, 1.0f),
                )
            }
            .ifEmpty { AudioSpectrumTimeline.detectDrops(visBass, visMid, visHigh, frameMs) }
        return AudioSpectrumTimeline(
            frameMs = frameMs,
            bass = visBass,
            mid = visMid,
            high = visHigh,
            drops = drops,
        )
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 5
        const val TARGET_SAMPLE_RATE = 22050
        const val TARGET_HOP_HZ = 100
        const val MIN_FIRST_NOTE_SEC = 0.22f
        const val MAX_ANALYZE_SEC = 1200f
        const val KFMIR_MAGIC = 0x324D464B // "KFM2" little-endian
        const val KFCHART_MAGIC = 0x3243464B // "KFC2" little-endian
        const val CHART_SCHEMA_VERSION = 5
        const val MEL_BANDS = 96
        const val HPSS_TIME_FRAMES = 31
        const val HPSS_FREQ_BINS = 17
        const val HPSS_MARGIN = 2.0f
        const val MEL_LOG_GAMMA = 100.0f
    }
}

/**
 * Output of the streaming DSP frontend (Phase A Stage 1) before rhythm/SSM tracking.
 * Also optionally holds Beat This! small0 50 fps 128-bin log-mel tensor (`[T50 * 128]`).
 */
class MirDspFrameFeatures(
    val frameCount: Int,
    val durationSec: Float,
    val onsetKick: FloatArray,
    val onsetSnare: FloatArray,
    val onsetHat: FloatArray,
    val onsetMelody: FloatArray,
    val harmonicEnergy: FloatArray,
    val percussiveEnergy: FloatArray,
    val spectralFlatness: FloatArray,
    val pitchMidi: FloatArray,
    val pitchConfidence: FloatArray,
    val visBass: FloatArray,
    val visMid: FloatArray,
    val visHigh: FloatArray,
    // 12-D chroma @ 100 Hz flattened [frameCount * 12] for HCDF & beat-sync SSM
    val chroma12: FloatArray,
    // Optional Beat This! small0 128-Mel log spectrogram @ 50 fps (hop=441, n_fft=1024, ln(1+1000*mel))
    val beatThisMelFrames: Int = 0,
    val beatThisMel128: FloatArray = FloatArray(0),
)

/**
 * Sub-frame onset peak extracted via moving-median adaptive threshold +
 * 3-point parabolic interpolation.
 */
data class SubFramePeak(
    val frameIndex: Int,
    val timeSec: Float,
    val strength: Float,
    val channel: Int, // 0=kick, 1=snare, 2=hat, 3=melody
)
