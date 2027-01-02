package com.keyfall.app.mir

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin post-processing shared between Android (`OnnxBeatThisBackend`) and
 * iOS (`IosOnnxBeatBackend.swift` via `onnxruntime-objc`).
 */
object KeyfallNetPostProcessor {
    const val DEFAULT_ASSET_PATH = "models/keyfall_net_v1.onnx"
    const val BACKEND_NAME = "keyfall_net_v1_ort"
    const val LEGACY_BACKEND_NAME = "beat_this_small0_ort"
    const val INPUT_NAME = "input_spectrogram"
    const val OUTPUT_BEAT_NAME = "beat"
    const val OUTPUT_DOWNBEAT_NAME = "downbeat"
    const val OUTPUT_NOTE_NAME = "note_onset"
    const val OUTPUT_HOLD_NAME = "hold_sustain"
    const val OUTPUT_CHORD_NAME = "chord_accent"
    const val MEL_BINS = 128
    const val TARGET_FPS = 50f
    const val CHUNK_FRAMES = 1500
    const val OVERLAP_FRAMES = 300
    const val DEFAULT_LOGIT_THRESHOLD = 0.0f
    const val SOFT_LOGIT_THRESHOLD = -0.80f
    const val PEAK_HALF_WINDOW_SEC = 0.06f

    private const val MIN_BEAT_GAP_SEC = 0.18f
    private const val MIN_DOWNBEAT_GAP_SEC = 0.30f

    fun chunkBlendWeight(
        localIdx: Int,
        validFrames: Int,
        isFirst: Boolean,
        isLast: Boolean,
        overlapFrames: Int = OVERLAP_FRAMES,
    ): Float {
        if (overlapFrames <= 1) return 1f
        var w = 1f
        if (!isFirst && localIdx < overlapFrames) {
            w = min(w, 0.05f + 0.95f * (localIdx.toFloat() / (overlapFrames - 1).toFloat()))
        }
        if (!isLast && localIdx >= validFrames - overlapFrames) {
            val distEnd = (validFrames - 1 - localIdx).coerceAtLeast(0)
            w = min(w, 0.05f + 0.95f * (distEnd.toFloat() / (overlapFrames - 1).toFloat()))
        }
        return w
    }

    fun normalizeBlendedLogits(sum: FloatArray, weights: FloatArray, emptyFallback: Float = -10f): FloatArray {
        val out = FloatArray(sum.size)
        for (i in sum.indices) {
            val w = weights[i]
            out[i] = if (w > 1e-6f) sum[i] / w else emptyFallback
        }
        return out
    }

    fun snapDownbeatsToNearestBeat(
        downbeatsSec: FloatArray,
        beatsSec: FloatArray,
        maxSnapSec: Float = 0.08f,
    ): FloatArray {
        if (downbeatsSec.isEmpty() || beatsSec.isEmpty()) return downbeatsSec
        val out = FloatArray(downbeatsSec.size)
        var outCount = 0
        var beatIdx = 0
        for (d in downbeatsSec) {
            while (beatIdx + 1 < beatsSec.size && beatsSec[beatIdx + 1] < d) {
                beatIdx++
            }
            var best = d
            var bestDist = maxSnapSec + 1e-4f
            val lo = (beatIdx - 1).coerceAtLeast(0)
            val hi = (beatIdx + 2).coerceAtMost(beatsSec.lastIndex)
            for (k in lo..hi) {
                val dist = abs(beatsSec[k] - d)
                if (dist < bestDist) {
                    bestDist = dist
                    best = beatsSec[k]
                }
            }
            if (bestDist <= maxSnapSec) {
                if (outCount == 0 || abs(best - out[outCount - 1]) > 0.05f) {
                    out[outCount++] = best
                }
            } else if (outCount == 0 || abs(d - out[outCount - 1]) > 0.05f) {
                out[outCount++] = d
            }
        }
        return if (outCount == out.size) out else out.copyOf(outCount)
    }

    fun sigmoid(x: Float): Float {
        if (!x.isFinite()) return if (x > 0f) 1f else 0f
        return when {
            x >= 18f -> 1f
            x <= -18f -> 0f
            else -> (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()
        }
    }

    fun peakPickLogits(
        logits: FloatArray,
        fps: Float = TARGET_FPS,
        threshold: Float = DEFAULT_LOGIT_THRESHOLD,
    ): FloatArray {
        val n = logits.size
        if (n == 0 || !fps.isFinite() || fps <= 0f) return FloatArray(0)

        val radius = (PEAK_HALF_WINDOW_SEC * fps).roundToInt().coerceAtLeast(1)
        val maxPeaks = (n + radius) / (radius + 1)
        val peaks = FloatArray(maxPeaks)
        var peakCount = 0
        val maxFrame = (n - 1).toFloat()

        var i = 0
        while (i < n) {
            val value = logits[i]
            if (value.isFinite() && value > threshold) {
                val lo = if (i > radius) i - radius else 0
                val hi = if (i + radius < n) i + radius else n - 1
                var isLocalMax = true
                var j = lo
                while (j <= hi) {
                    val neighbor = logits[j]
                    if (neighbor.isFinite() && (neighbor > value || (j < i && neighbor == value))) {
                        isLocalMax = false
                        break
                    }
                    j++
                }
                if (isLocalMax) {
                    var refinedFrame = i.toFloat()
                    if (i > 0 && i < n - 1) {
                        val y0 = logits[i - 1]
                        val y1 = value
                        val y2 = logits[i + 1]
                        if (y0.isFinite() && y2.isFinite()) {
                            val denom = y0 - 2f * y1 + y2
                            if (denom < -1e-6f) {
                                val delta = (0.5f * (y0 - y2) / denom).coerceIn(-0.5f, 0.5f)
                                refinedFrame = (i + delta).coerceIn(0f, maxFrame)
                            }
                        }
                    }
                    if (peakCount < peaks.size) {
                        peaks[peakCount++] = refinedFrame / fps
                    }
                    i += radius + 1
                    continue
                }
            }
            i++
        }

        return if (peakCount == peaks.size) peaks else peaks.copyOf(peakCount)
    }

    fun buildPredictionFromLogits(
        beatLogits: FloatArray,
        downbeatLogits: FloatArray,
        noteLogits: FloatArray?,
        holdLogits: FloatArray?,
        chordLogits: FloatArray?,
        inferenceMs: Long,
        withGameplayHeads: Boolean,
    ): MlBeatPrediction? {
        for (i in beatLogits.indices) if (!beatLogits[i].isFinite()) return null
        for (i in downbeatLogits.indices) if (!downbeatLogits[i].isFinite()) return null

        val beatProb = FloatArray(beatLogits.size) { sigmoid(beatLogits[it]) }
        val downProb = FloatArray(downbeatLogits.size) { sigmoid(downbeatLogits[it]) }
        val noteProb = noteLogits?.let { arr -> FloatArray(arr.size) { sigmoid(arr[it]) } } ?: FloatArray(0)
        val holdProb = holdLogits?.let { arr -> FloatArray(arr.size) { sigmoid(arr[it]) } } ?: FloatArray(0)
        val chordProb = chordLogits?.let { arr -> FloatArray(arr.size) { sigmoid(arr[it]) } } ?: FloatArray(0)

        val rawBeatTimes = peakPickLogits(beatLogits, fps = TARGET_FPS, threshold = SOFT_LOGIT_THRESHOLD)
        val rawDownTimes = peakPickLogits(downbeatLogits, fps = TARGET_FPS, threshold = DEFAULT_LOGIT_THRESHOLD)
        val beatTimes = dedupClosePeaks(rawBeatTimes, beatLogits, TARGET_FPS, MIN_BEAT_GAP_SEC)
        val dedupDown = dedupClosePeaks(rawDownTimes, downbeatLogits, TARGET_FPS, MIN_DOWNBEAT_GAP_SEC)
        val downTimes = snapDownbeatsToNearestBeat(dedupDown, beatTimes, maxSnapSec = 0.08f)

        return MlBeatPrediction(
            beatTimesSec = beatTimes,
            downbeatTimesSec = downTimes,
            inferenceMs = inferenceMs.coerceAtLeast(0L),
            backendName = if (withGameplayHeads) BACKEND_NAME else LEGACY_BACKEND_NAME,
            beatProb50fps = beatProb,
            downbeatProb50fps = downProb,
            noteOnsetProb50fps = noteProb,
            holdSustainProb50fps = holdProb,
            chordAccentProb50fps = chordProb,
        )
    }

    private fun dedupClosePeaks(
        times: FloatArray,
        logits: FloatArray,
        fps: Float,
        minGapSec: Float,
    ): FloatArray {
        if (times.size <= 1 || !fps.isFinite() || fps <= 0f || !minGapSec.isFinite() || minGapSec <= 0f) {
            return times
        }
        val out = FloatArray(times.size)
        var outCount = 0
        var lastTime = 0f
        var lastLogit = Float.NEGATIVE_INFINITY
        for (i in times.indices) {
            val t = times[i]
            val score = peakLogit(t, logits, fps)
            if (outCount > 0 && t - lastTime < minGapSec) {
                if (score > lastLogit) {
                    out[outCount - 1] = t
                    lastTime = t
                    lastLogit = score
                }
            } else {
                out[outCount++] = t
                lastTime = t
                lastLogit = score
            }
        }
        return if (outCount == times.size) out else out.copyOf(outCount)
    }

    private fun peakLogit(timeSec: Float, logits: FloatArray, fps: Float): Float {
        if (logits.isEmpty()) return Float.NEGATIVE_INFINITY
        val frame = timeSec * fps
        val idx0 = frame.toInt().coerceIn(0, logits.lastIndex)
        val idx1 = (idx0 + 1).coerceAtMost(logits.lastIndex)
        val v0 = if (logits[idx0].isFinite()) logits[idx0] else Float.NEGATIVE_INFINITY
        val v1 = if (logits[idx1].isFinite()) logits[idx1] else Float.NEGATIVE_INFINITY
        return if (v0 >= v1) v0 else v1
    }
}
