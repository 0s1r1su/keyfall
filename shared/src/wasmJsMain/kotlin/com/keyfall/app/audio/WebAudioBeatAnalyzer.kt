package com.keyfall.app.audio

import com.keyfall.app.mir.KeyfallNetPostProcessor
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.MlBeatPrediction
import com.keyfall.app.mir.PureKotlinMirDsp
import com.keyfall.app.mir.RhythmGridTracker
import com.keyfall.app.mir.StructureSsmAnalyzer
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.WebHost
import com.keyfall.app.util.nanoTime

/**
 * Browser Phase A MIR pipeline:
 * - Slices `PureKotlinMirDsp.Session.pushPcm(...)` into 65,536-sample chunks with `scheduler.yield()`
 *   so the UI progress bar stays responsive (INP < 50 ms).
 * - Optionally dispatches the 128-bin log-mel tensor to the dedicated `onnx-worker.js` Web Worker
 *   running self-hosted `onnxruntime-web@1.22.0` (`models/keyfall_net_v1.onnx`), sharing exact
 *   post-processing with Android via [KeyfallNetPostProcessor].
 */
object WebAudioBeatAnalyzer {
    private const val TAG = "WebAudioBeatAnalyzer"
    private const val DSP_CHUNK_SAMPLES = 65_536

    suspend fun analyzePhaseA(
        pcmMono: FloatArray,
        sampleRate: Int,
        durationSecHint: Float,
        useProMl: Boolean,
        onProgress: (Float) -> Unit = {},
    ): KfMirData {
        val tStartNs = nanoTime()
        val sr = sampleRate.coerceAtLeast(8000)

        val workerFeatures = try {
            WebHost.runMirDspWorker(
                pcmMono = pcmMono,
                sampleRate = sr,
                emitBeatThisMel = useProMl,
            ) { p -> onProgress(p * 0.68f) }
        } catch (e: Throwable) {
            AppLog.w(TAG, "MIR DSP web worker failed; falling back to PureKotlinMirDsp", e)
            null
        }

        val features = if (workerFeatures != null && workerFeatures.frameCount > 0) {
            workerFeatures
        } else {
            val session = PureKotlinMirDsp.Session(sr, emitBeatThisMel = useProMl)
            val total = pcmMono.size
            var offset = 0
            while (offset < total) {
                val n = minOf(DSP_CHUNK_SAMPLES, total - offset)
                session.pushPcm(pcmMono, offset, n)
                offset += n
                val p = if (total > 0) offset.toFloat() / total.toFloat() else 1f
                onProgress(p * 0.68f)
                if (offset < total) {
                    WebHost.yieldToMain()
                }
            }
            session.finish()
        }
        onProgress(0.72f)
        WebHost.yieldToMain()

        val mlPrediction: MlBeatPrediction? = if (useProMl && features.beatThisMelFrames > 0) {
            try {
                val res = WebHost.runOnnxBeatWorker(features.beatThisMel128, features.beatThisMelFrames)
                val beatLogits = res.beatLogits
                val downLogits = res.downbeatLogits
                if (res.ok && beatLogits != null && downLogits != null) {
                    KeyfallNetPostProcessor.buildPredictionFromLogits(
                        beatLogits = beatLogits,
                        downbeatLogits = downLogits,
                        noteLogits = res.noteLogits,
                        holdLogits = res.holdLogits,
                        chordLogits = res.chordLogits,
                        inferenceMs = res.inferenceMs,
                        withGameplayHeads = res.hasGameplayHeads,
                    )
                } else {
                    null
                }
            } catch (e: Throwable) {
                AppLog.w(TAG, "ONNX web worker failed; falling back to DSP grid", e)
                null
            }
        } else {
            null
        }
        onProgress(0.86f)
        WebHost.yieldToMain()

        val grid = RhythmGridTracker.analyze(features, mlOverride = mlPrediction)
        onProgress(0.93f)
        WebHost.yieldToMain()

        val structure = StructureSsmAnalyzer.analyze(features, grid.beats, grid.beatChroma)
        onProgress(1.0f)

        val elapsedMs = (nanoTime() - tStartNs) / 1_000_000L
        AppLog.d(
            "KeyfallDSP",
            "Web PhaseA done in ${elapsedMs}ms (frames=${features.frameCount}, bpm=${grid.primaryBpm}, " +
                "meter=${grid.timeSignature.numerator}/${grid.timeSignature.denominator}, " +
                "proMl=${grid.usedProMl}, sections=${structure.sections.size})",
        )

        val frameCount = features.frameCount
        val effectiveDur = if (durationSecHint > features.durationSec) durationSecHint else features.durationSec
        return KfMirData(
            schemaVersion = KfMirData.CURRENT_SCHEMA_VERSION,
            sampleRate = KfMirData.TARGET_SAMPLE_RATE,
            hopHz = KfMirData.TARGET_HOP_HZ,
            frameCount = frameCount,
            durationSec = effectiveDur,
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
