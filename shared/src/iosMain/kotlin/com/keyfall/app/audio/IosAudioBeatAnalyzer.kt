package com.keyfall.app.audio

import com.keyfall.app.mir.BeatInferenceBackend
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.MirDspFrameFeatures
import com.keyfall.app.mir.NativeDspBridge
import com.keyfall.app.mir.PureKotlinMirDsp
import com.keyfall.app.mir.RhythmGridTracker
import com.keyfall.app.mir.StructureSsmAnalyzer
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.nanoTime
import kotlin.concurrent.Volatile

/**
 * iOS Phase A MIR extractor reusing the exact shared Kotlin rhythm grid & SSM analyzers
 * and driving native C++17 PFFFT/HPSS/SuperFlux + optional `onnxruntime-objc` Keyfall-Net.
 */
object IosAudioBeatAnalyzer {
    private const val TAG = "IosAudioBeatAnalyzer"

    @Volatile
    private var mlBackend: BeatInferenceBackend? = null

    fun setBeatInferenceBackend(backend: BeatInferenceBackend?) {
        mlBackend = backend
    }

    fun analyzePhaseA(
        audioFilePath: String,
        useProMl: Boolean = true,
        onProgress: (Float) -> Unit = {},
    ): KfMirData {
        val tStartNs = nanoTime()
        val backend = if (useProMl) mlBackend else null
        val emitBeatThisMel = useProMl && backend != null

        val useNative = NativeDspBridge.isAvailable
        var decoderName = "PureKotlin"
        var features: MirDspFrameFeatures? = null

        if (useNative) {
            features = NativeDspBridge.analyzeAudioFile(
                filePath = audioFilePath,
                maxSeconds = KEYFALL_MAX_ANALYZE_SEC,
                emitBeatThisMel = emitBeatThisMel,
                onProgress = { p -> onProgress(p * 0.72f) },
            )
            if (features != null) {
                decoderName = "NativeC++"
            }
        }

        if (features == null) {
            var nativeHandle = 0L
            var nativeSr = 0
            var kotlinSession: PureKotlinMirDsp.Session? = null

            val streamInfo = try {
                IosAudioStreamDecoder.decodeStream(
                    filePath = audioFilePath,
                    maxSeconds = KEYFALL_MAX_ANALYZE_SEC,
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
            decoderName = streamInfo.decoderName

            features = if (nativeHandle != 0L) {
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
        }

        val resolvedFeatures: MirDspFrameFeatures = features
        onProgress(0.78f)

        val mlPrediction = if (useProMl && backend != null && resolvedFeatures.beatThisMelFrames > 0) {
            try {
                backend.predictBeatsAndDownbeats(
                    logMel128Frames = resolvedFeatures.beatThisMel128,
                    numFrames = resolvedFeatures.beatThisMelFrames,
                )
            } catch (e: Throwable) {
                AppLog.w(TAG, "Pro ML beat inference failed; falling back to DSP grid", e)
                null
            }
        } else {
            null
        }
        onProgress(0.88f)

        val grid = RhythmGridTracker.analyze(resolvedFeatures, mlOverride = mlPrediction)
        onProgress(0.94f)

        val structure = StructureSsmAnalyzer.analyze(resolvedFeatures, grid.beats, grid.beatChroma)
        onProgress(1.0f)

        val elapsedMs = (nanoTime() - tStartNs) / 1_000_000L
        AppLog.d(
            "KeyfallDSP",
            "iOS PhaseA done in ${elapsedMs}ms (native=$useNative, decoder=$decoderName, " +
                "frames=${resolvedFeatures.frameCount}, bpm=${grid.primaryBpm}, proMl=${grid.usedProMl}, " +
                "sections=${structure.sections.size})",
        )

        val frameCount = resolvedFeatures.frameCount
        return KfMirData(
            schemaVersion = KfMirData.CURRENT_SCHEMA_VERSION,
            sampleRate = KfMirData.TARGET_SAMPLE_RATE,
            hopHz = KfMirData.TARGET_HOP_HZ,
            frameCount = frameCount,
            durationSec = resolvedFeatures.durationSec,
            primaryBpm = grid.primaryBpm,
            timeSignature = grid.timeSignature,
            swingAlpha = grid.swingAlpha,
            proMlUsed = grid.usedProMl,
            onsetKick = resolvedFeatures.onsetKick,
            onsetSnare = resolvedFeatures.onsetSnare,
            onsetHat = resolvedFeatures.onsetHat,
            onsetMelody = resolvedFeatures.onsetMelody,
            harmonicEnergy = resolvedFeatures.harmonicEnergy,
            percussiveEnergy = resolvedFeatures.percussiveEnergy,
            spectralFlatness = resolvedFeatures.spectralFlatness,
            pitchMidi = resolvedFeatures.pitchMidi,
            pitchConfidence = resolvedFeatures.pitchConfidence,
            visBass = resolvedFeatures.visBass,
            visMid = resolvedFeatures.visMid,
            visHigh = resolvedFeatures.visHigh,
            beats = grid.beats,
            sections = structure.sections,
            motifLinks = structure.motifLinks,
            goldCandidateTimesSec = structure.goldCandidateTimesSec,
            beatChroma = grid.beatChroma,
            mlNoteProb = upsample50To100(mlPrediction?.noteOnsetProb50fps, frameCount),
            mlHoldProb = upsample50To100(mlPrediction?.holdSustainProb50fps, frameCount),
            mlChordProb = upsample50To100(mlPrediction?.chordAccentProb50fps, frameCount),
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
}
