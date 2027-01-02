package com.keyfall.app.audio

import android.content.Context
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.mir.AudioStreamDecoder
import com.keyfall.app.mir.BeatInferenceBackend
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.MirDspFrameFeatures
import com.keyfall.app.mir.NativeDspBridge
import com.keyfall.app.mir.OnnxBeatThisBackend
import com.keyfall.app.mir.PhaseBChartSynthesizer
import com.keyfall.app.mir.PureKotlinMirDsp
import com.keyfall.app.mir.RhythmGridTracker
import com.keyfall.app.mir.StructureSsmAnalyzer
import com.keyfall.app.util.AppLog
import java.io.File

/**
 * On-device Keyfall v2.0 Phase A audio analyzer (streaming decode -> DSP/ML MIR -> `.kfmir` v2).
 *
 * Pure-JVM 3-band spectral-energy helpers used by unit tests live in [LegacyBandEnergyAnalyzer]
 * and are forwarded via thin delegates below.
 */
object AudioBeatAnalyzer {

    private const val TAG = "AudioBeatAnalyzer"
    private const val FRAME_MS = LegacyBandEnergyAnalyzer.FRAME_MS
    internal const val MAX_ANALYZE_SEC = LegacyBandEnergyAnalyzer.MAX_ANALYZE_SEC

    @Volatile
    private var mlBackend: BeatInferenceBackend? = null

    fun ensureMlBackendInitialized(context: Context) {
        if (mlBackend == null) {
            synchronized(this) {
                if (mlBackend == null) {
                    mlBackend = try {
                        OnnxBeatThisBackend(context.applicationContext)
                    } catch (e: Throwable) {
                        AppLog.w(TAG, "Failed to create OnnxBeatThisBackend; DSP fallback active", e)
                        null
                    }
                }
            }
        }
    }

    fun setBeatInferenceBackend(backend: BeatInferenceBackend?) {
        mlBackend = backend
    }

    /**
     * Keyfall v2.0 Phase A — One-shot streaming MIR extraction (`-> .kfmir v2`).
     * Decodes in O(1) memory, runs native PFFFT/NEON Dual-STFT + Mel + HPSS + SuperFlux
     * (falling back cleanly to PureKotlinMirDsp on JVM hosts), optionally runs bundled
     * Beat This! small0 INT8 inference, then builds adaptive beat grid + beat-sync SSM.
     */
    fun analyzePhaseA(
        audioFile: File,
        useProMl: Boolean = true,
        onProgress: (Float) -> Unit = {},
    ): KfMirData {
        val tStartNs = System.nanoTime()
        val backend = if (useProMl) mlBackend else null
        val emitBeatThisMel = useProMl && backend != null && backend.isAvailable

        val useNative = NativeDspBridge.isAvailable
        var nativeHandle = 0L
        var nativeSr = 0
        var kotlinSession: PureKotlinMirDsp.Session? = null

        val streamInfo = try {
            AudioStreamDecoder.decodeStream(
                file = audioFile,
                maxSeconds = MAX_ANALYZE_SEC,
                onProgress = { p -> onProgress(p * 0.72f) },
                onChunk = { chunk, count, sampleRate ->
                    if (useNative) {
                        if (nativeHandle == 0L || nativeSr != sampleRate) {
                            if (nativeHandle != 0L) {
                                NativeDspBridge.destroyDspSession(nativeHandle)
                            }
                            nativeSr = sampleRate
                            nativeHandle = NativeDspBridge.createDspSession(sampleRate, emitBeatThisMel)
                        }
                        if (nativeHandle != 0L) {
                            NativeDspBridge.pushPcm(nativeHandle, chunk, 0, count)
                        } else {
                            val sess = kotlinSession ?: PureKotlinMirDsp.Session(sampleRate, emitBeatThisMel).also {
                                kotlinSession = it
                            }
                            sess.pushPcm(chunk, 0, count)
                        }
                    } else {
                        val sess = kotlinSession ?: PureKotlinMirDsp.Session(sampleRate, emitBeatThisMel).also {
                            kotlinSession = it
                        }
                        sess.pushPcm(chunk, 0, count)
                    }
                },
            )
        } catch (t: Throwable) {
            if (nativeHandle != 0L) {
                NativeDspBridge.destroyDspSession(nativeHandle)
                nativeHandle = 0L
            }
            throw t
        }

        val features: MirDspFrameFeatures = if (nativeHandle != 0L) {
            try {
                NativeDspBridge.finishDspSession(nativeHandle)
                    ?: error("Native DSP finish returned invalid payload")
            } finally {
                NativeDspBridge.destroyDspSession(nativeHandle)
            }
        } else {
            val sess = kotlinSession ?: PureKotlinMirDsp.Session(streamInfo.sampleRate.coerceAtLeast(8000), emitBeatThisMel)
            sess.finish()
        }

        onProgress(0.78f)

        // Optional bundled Beat This! small0 INT8 neural beat/downbeat tracking
        val mlPrediction = if (useProMl && backend != null && features.beatThisMelFrames > 0) {
            try {
                backend.predictBeatsAndDownbeats(
                    logMel128Frames = features.beatThisMel128,
                    numFrames = features.beatThisMelFrames,
                )
            } catch (e: Throwable) {
                AppLog.w(TAG, "Pro ML beat inference failed; falling back to DSP grid", e)
                null
            }
        } else {
            null
        }
        onProgress(0.88f)

        // Rhythm grid (Ellis DP + PLP + piecewise-linear regularizer + meter + swing)
        val grid = RhythmGridTracker.analyze(features, mlOverride = mlPrediction)
        onProgress(0.94f)

        // Structural segmentation (beat-sync 16-D SSM + Foote checkerboard + motif links + gold)
        val structure = StructureSsmAnalyzer.analyze(features, grid.beats, grid.beatChroma)
        onProgress(1.0f)

        val elapsedMs = (System.nanoTime() - tStartNs) / 1_000_000L
        AppLog.d(
            "KeyfallDSP",
            "PhaseA done in ${elapsedMs}ms (native=$useNative, decoder=${streamInfo.decoderName}, " +
                "frames=${features.frameCount}, bpm=${grid.primaryBpm}, meter=${grid.timeSignature.numerator}/${grid.timeSignature.denominator}, " +
                "swing=${grid.swingAlpha}, proMl=${grid.usedProMl}, sections=${structure.sections.size}, motifs=${structure.motifLinks.size})",
        )

        val frameCount = features.frameCount
        val mlNoteProb = upsample50To100(mlPrediction?.noteOnsetProb50fps, frameCount)
        val mlHoldProb = upsample50To100(mlPrediction?.holdSustainProb50fps, frameCount)
        val mlChordProb = upsample50To100(mlPrediction?.chordAccentProb50fps, frameCount)

        return KfMirData(
            schemaVersion = KfMirData.CURRENT_SCHEMA_VERSION,
            sampleRate = KfMirData.TARGET_SAMPLE_RATE,
            hopHz = KfMirData.TARGET_HOP_HZ,
            frameCount = frameCount,
            durationSec = features.durationSec,
            primaryBpm = grid.primaryBpm,
            timeSignature = grid.timeSignature,
            swingAlpha = grid.swingAlpha,
            proMlUsed = grid.usedProMl,
            onsetKick = features.onsetKick,
            onsetSnare = features.onsetSnare,
            onsetHat = features.onsetHat,
            onsetMelody = features.onsetMelody,
            harmonicEnergy = features.harmonicEnergy,
            percussiveEnergy = features.percussiveEnergy,
            spectralFlatness = features.spectralFlatness,
            pitchMidi = features.pitchMidi,
            pitchConfidence = features.pitchConfidence,
            visBass = features.visBass,
            visMid = features.visMid,
            visHigh = features.visHigh,
            beats = grid.beats,
            sections = structure.sections,
            motifLinks = structure.motifLinks,
            goldCandidateTimesSec = structure.goldCandidateTimesSec,
            beatChroma = grid.beatChroma,
            mlNoteProb = mlNoteProb,
            mlHoldProb = mlHoldProb,
            mlChordProb = mlChordProb,
        )
    }

    private fun upsample50To100(src: FloatArray?, targetLen: Int): FloatArray {
        if (src == null || src.isEmpty() || targetLen <= 0) return FloatArray(0)
        val out = FloatArray(targetLen)
        val last = src.lastIndex
        for (i in 0 until targetLen) {
            val pos = (i * 0.5f).coerceIn(0f, last.toFloat())
            val i0 = pos.toInt()
            val i1 = if (i0 < last) i0 + 1 else last
            val frac = pos - i0
            val v0 = src[i0]
            val v1 = src[i1]
            out[i] = if (v0.isFinite() && v1.isFinite()) (v0 + (v1 - v0) * frac).coerceIn(0f, 1f) else 0f
        }
        return out
    }

    fun analyze(
        audioFile: File,
        difficulty: Difficulty,
        onProgress: (Float) -> Unit = {},
    ): AnalyzedBeatmap {
        val mir = analyzePhaseA(audioFile = audioFile, useProMl = true, onProgress = onProgress)
        val notes = PhaseBChartSynthesizer.synthesize(
            mir = mir,
            difficulty = difficulty,
            gripMode = GripMode.TWO_THUMB,
        )
        return AnalyzedBeatmap(
            durationSec = mir.durationSec,
            notes = notes,
            spectrum = mir.toAudioSpectrumTimeline(),
        )
    }

    internal fun computeOnsetFlux(
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
    ): FloatArray = LegacyBandEnergyAnalyzer.computeOnsetFlux(bass, mid, high)

    internal fun computePhraseFocusBands(
        fluxLow: FloatArray,
        fluxMid: FloatArray,
        fluxHigh: FloatArray,
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        phraseFrames: Int,
    ): Array<FocusBand> = LegacyBandEnergyAnalyzer.computePhraseFocusBands(
        fluxLow = fluxLow,
        fluxMid = fluxMid,
        fluxHigh = fluxHigh,
        bass = bass,
        mid = mid,
        high = high,
        phraseFrames = phraseFrames,
    )

    internal fun computeMultibandOnsetAnalysis(
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        difficulty: Difficulty = Difficulty.MEDIUM,
        frameMs: Int = FRAME_MS,
        precomputedFluxLow: List<Float>? = null,
        precomputedFluxMid: List<Float>? = null,
        precomputedFluxHigh: List<Float>? = null,
        tempoPeriodFrames: Float? = null,
    ): MultibandOnsetAnalysis = LegacyBandEnergyAnalyzer.computeMultibandOnsetAnalysis(
        bass = bass,
        mid = mid,
        high = high,
        difficulty = difficulty,
        frameMs = frameMs,
        precomputedFluxLow = precomputedFluxLow,
        precomputedFluxMid = precomputedFluxMid,
        precomputedFluxHigh = precomputedFluxHigh,
        tempoPeriodFrames = tempoPeriodFrames,
    )

    internal fun estimateTempoAndPhase(
        flux: FloatArray,
        frameMs: Int = FRAME_MS,
    ): TempoEstimate? = LegacyBandEnergyAnalyzer.estimateTempoAndPhase(flux, frameMs)

    internal fun estimateTempoFromBandEnergies(
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        frameMs: Int = FRAME_MS,
    ): TempoEstimate? = LegacyBandEnergyAnalyzer.estimateTempoFromBandEnergies(bass, mid, high, frameMs)

    internal fun clampAnalyzedDurationSec(
        totalDecodedSamples: Long,
        sampleRate: Int,
        durationUs: Long,
    ): Float = LegacyBandEnergyAnalyzer.clampAnalyzedDurationSec(
        totalDecodedSamples = totalDecodedSamples,
        sampleRate = sampleRate,
        durationUs = durationUs,
    )

    internal fun buildAnalyzedBeatmapFromEnergies(
        totalDecodedSamples: Long,
        sampleRate: Int,
        durationUs: Long,
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        difficulty: Difficulty,
        frameMs: Int = FRAME_MS,
        baseSpeed: Float = ChartGenerator.defaultAudioBaseSpeed(difficulty),
        binFluxBass: List<Float>? = null,
        binFluxMid: List<Float>? = null,
        binFluxHigh: List<Float>? = null,
    ): AnalyzedBeatmap = LegacyBandEnergyAnalyzer.buildAnalyzedBeatmapFromEnergies(
        totalDecodedSamples = totalDecodedSamples,
        sampleRate = sampleRate,
        durationUs = durationUs,
        bass = bass,
        mid = mid,
        high = high,
        difficulty = difficulty,
        frameMs = frameMs,
        baseSpeed = baseSpeed,
        binFluxBass = binFluxBass,
        binFluxMid = binFluxMid,
        binFluxHigh = binFluxHigh,
    )

    /**
     * Pure-Kotlin beatmap extraction seam from 3-band spectral energies & optional per-bin FFT flux.
     * Can be unit-tested on JVM without Android MediaExtractor/MediaCodec.
     */
    fun extractNotesFromBandEnergies(
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        difficulty: Difficulty,
        durationSec: Float,
        frameMs: Int = FRAME_MS,
        baseSpeed: Float = ChartGenerator.defaultAudioBaseSpeed(difficulty),
        binFluxBass: List<Float>? = null,
        binFluxMid: List<Float>? = null,
        binFluxHigh: List<Float>? = null,
    ): List<TimedBeatNote> = LegacyBandEnergyAnalyzer.extractNotesFromBandEnergies(
        bass = bass,
        mid = mid,
        high = high,
        difficulty = difficulty,
        durationSec = durationSec,
        frameMs = frameMs,
        baseSpeed = baseSpeed,
        binFluxBass = binFluxBass,
        binFluxMid = binFluxMid,
        binFluxHigh = binFluxHigh,
    )
}
