package com.keyfall.app.mir

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device Keyfall-Net (`Beat This! small0` backbone + 3-channel gameplay head) runner
 * backed by static-shape ONNX Runtime (`[1, 1500, 128]`) with XNNPACK + EXTENDED_OPT.
 *
 * Improvements over stock dynamic INT8 Beat This! runner:
 * - Static `[1, 1500, 128]` folded graph (~960 nodes instead of 4,870; zero runtime RoPE sin/cos)
 * - Smooth linear cross-fade blending across overlapping 30 s chunk borders
 * - CPJKU downbeat-to-nearest-beat snapping (`<= 80 ms`)
 * - Full 50 fps sigmoid probability curves emitted for beat, downbeat, note_onset, hold_sustain, chord_accent
 * - Backward-compatible with 2-output legacy `beat`/`downbeat` ONNX assets if needed
 */
class OnnxBeatThisBackend(
    context: Context,
    private val assetPath: String = DEFAULT_ASSET_PATH,
) : BeatInferenceBackend {

    private val appContext: Context = context.applicationContext ?: context
    private val lock = Any()
    private val chunkShape = longArrayOf(1L, CHUNK_FRAMES.toLong(), MEL_BINS.toLong())

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var chunkBuffer: FloatBuffer? = null
    private var hasGameplayHeads: Boolean = false
    private var initAttempted: Boolean = false
    private var closed: Boolean = false

    override val backendName: String = BACKEND_NAME

    override val isAvailable: Boolean
        get() = synchronized(lock) {
            !closed && ensureInitializedLocked()
        }

    override fun predictBeatsAndDownbeats(
        logMel128Frames: FloatArray,
        numFrames: Int,
    ): MlBeatPrediction? {
        if (numFrames <= 0 || numFrames.toLong() * MEL_BINS > logMel128Frames.size.toLong()) {
            return null
        }

        val startNs = System.nanoTime()
        val beatSum = FloatArray(numFrames)
        val downSum = FloatArray(numFrames)
        val weightSum = FloatArray(numFrames)
        var noteSum: FloatArray? = null
        var holdSum: FloatArray? = null
        var chordSum: FloatArray? = null

        val withGameplay: Boolean
        synchronized(lock) {
            if (closed || !ensureInitializedLocked()) {
                return null
            }
            val ortEnv = env ?: return null
            val ortSession = session ?: return null
            val buffer = chunkBuffer ?: return null
            withGameplay = hasGameplayHeads
            if (withGameplay) {
                noteSum = FloatArray(numFrames)
                holdSum = FloatArray(numFrames)
                chordSum = FloatArray(numFrames)
            }

            try {
                if (numFrames <= CHUNK_FRAMES) {
                    fillChunkBuffer(buffer, logMel128Frames, startFrame = 0, validFrames = numFrames)
                    runChunkBlend(
                        ortEnv = ortEnv,
                        ortSession = ortSession,
                        buffer = buffer,
                        validFrames = numFrames,
                        isFirst = true,
                        isLast = true,
                        dstOffset = 0,
                        beatSum = beatSum,
                        downSum = downSum,
                        noteSum = noteSum,
                        holdSum = holdSum,
                        chordSum = chordSum,
                        weightSum = weightSum,
                    )
                } else {
                    val step = CHUNK_FRAMES - OVERLAP_FRAMES
                    var start = 0
                    while (start < numFrames) {
                        val validFrames = min(CHUNK_FRAMES, numFrames - start)
                        val isFirst = start == 0
                        val isLast = start + CHUNK_FRAMES >= numFrames

                        fillChunkBuffer(
                            buffer = buffer,
                            logMel128Frames = logMel128Frames,
                            startFrame = start,
                            validFrames = validFrames,
                        )
                        runChunkBlend(
                            ortEnv = ortEnv,
                            ortSession = ortSession,
                            buffer = buffer,
                            validFrames = validFrames,
                            isFirst = isFirst,
                            isLast = isLast,
                            dstOffset = start,
                            beatSum = beatSum,
                            downSum = downSum,
                            noteSum = noteSum,
                            holdSum = holdSum,
                            chordSum = chordSum,
                            weightSum = weightSum,
                        )

                        if (isLast) break
                        start += step
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Keyfall-Net inference failed; falling back to DSP", e)
                return null
            } catch (e: LinkageError) {
                Log.w(TAG, "ONNX Runtime native error during inference; disabling backend", e)
                disableLocked()
                return null
            }
        }

        val beatLogits = normalizeBlended(beatSum, weightSum)
        val downbeatLogits = normalizeBlended(downSum, weightSum)
        if (!allFinite(beatLogits) || !allFinite(downbeatLogits)) {
            Log.w(TAG, "Keyfall-Net returned non-finite beat logits; falling back to DSP")
            return null
        }

        val beatProb = toSigmoidArray(beatLogits)
        val downbeatProb = toSigmoidArray(downbeatLogits)
        val noteProb = noteSum?.let { normalizeBlendedAndSigmoid(it, weightSum) } ?: FloatArray(0)
        val holdProb = holdSum?.let { normalizeBlendedAndSigmoid(it, weightSum) } ?: FloatArray(0)
        val chordProb = chordSum?.let { normalizeBlendedAndSigmoid(it, weightSum) } ?: FloatArray(0)

        // Primary beat picks + soft rescue for isolated low-confidence vocal/breakdown frames (p > ~0.35)
        val rawBeatTimesSec = peakPickLogits(beatLogits, fps = TARGET_FPS, threshold = SOFT_LOGIT_THRESHOLD)
        val rawDownbeatTimesSec = peakPickLogits(downbeatLogits, fps = TARGET_FPS, threshold = DEFAULT_LOGIT_THRESHOLD)
        val beatTimesSec = dedupClosePeaks(rawBeatTimesSec, beatLogits, fps = TARGET_FPS, minGapSec = MIN_BEAT_GAP_SEC)
        val dedupDownbeats = dedupClosePeaks(
            rawDownbeatTimesSec,
            downbeatLogits,
            fps = TARGET_FPS,
            minGapSec = MIN_DOWNBEAT_GAP_SEC,
        )
        val downbeatTimesSec = snapDownbeatsToNearestBeat(dedupDownbeats, beatTimesSec, maxSnapSec = 0.08f)
        val inferenceMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

        return MlBeatPrediction(
            beatTimesSec = beatTimesSec,
            downbeatTimesSec = downbeatTimesSec,
            inferenceMs = inferenceMs,
            backendName = if (withGameplay) BACKEND_NAME else LEGACY_BACKEND_NAME,
            beatProb50fps = beatProb,
            downbeatProb50fps = downbeatProb,
            noteOnsetProb50fps = noteProb,
            holdSustainProb50fps = holdProb,
            chordAccentProb50fps = chordProb,
        )
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            disableLocked()
        }
    }

    private fun ensureInitializedLocked(): Boolean {
        if (session != null && env != null && chunkBuffer != null) {
            return true
        }
        if (initAttempted) {
            return false
        }
        initAttempted = true

        var createdSession: OrtSession? = null
        return try {
            val modelBytes = appContext.assets.open(assetPath).use { it.readBytes() }
            if (modelBytes.isEmpty()) {
                Log.w(TAG, "Model asset '$assetPath' is empty")
                return false
            }

            val ortEnv = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions()
            createdSession = try {
                options.setIntraOpNumThreads(INTRA_OP_THREADS)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT)
                runCatching {
                    options.addXnnpack(Collections.singletonMap("intra_op_num_threads", INTRA_OP_THREADS.toString()))
                }.onFailure { err ->
                    Log.i(TAG, "XNNPACK EP unavailable; using CPU EP (${err.message})")
                }
                ortEnv.createSession(modelBytes, options)
            } finally {
                runCatching { options.close() }
            }

            val inputNames = createdSession.inputNames
            val outputNames = createdSession.outputNames
            if (!inputNames.contains(INPUT_NAME) ||
                !outputNames.contains(OUTPUT_BEAT_NAME) ||
                !outputNames.contains(OUTPUT_DOWNBEAT_NAME)
            ) {
                Log.w(
                    TAG,
                    "Unexpected ONNX signature for '$assetPath': inputs=$inputNames outputs=$outputNames",
                )
                createdSession.close()
                return false
            }
            hasGameplayHeads = outputNames.contains(OUTPUT_NOTE_NAME) &&
                outputNames.contains(OUTPUT_HOLD_NAME) &&
                outputNames.contains(OUTPUT_CHORD_NAME)

            val directBuffer = ByteBuffer
                .allocateDirect(CHUNK_FRAMES * MEL_BINS * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()

            env = ortEnv
            session = createdSession
            chunkBuffer = directBuffer
            Log.i(TAG, "Initialized $assetPath (gameplayHeads=$hasGameplayHeads)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize ONNX backend from '$assetPath'", e)
            runCatching { createdSession?.close() }
            disableLocked()
            false
        } catch (e: LinkageError) {
            Log.w(TAG, "ONNX Runtime native library unavailable", e)
            runCatching { createdSession?.close() }
            disableLocked()
            false
        }
    }

    private fun disableLocked() {
        val existingSession = session
        session = null
        env = null
        chunkBuffer = null
        hasGameplayHeads = false
        initAttempted = true
        if (existingSession != null) {
            runCatching { existingSession.close() }
        }
    }

    private fun fillChunkBuffer(
        buffer: FloatBuffer,
        logMel128Frames: FloatArray,
        startFrame: Int,
        validFrames: Int,
    ) {
        buffer.clear()
        val copyFloats = validFrames * MEL_BINS
        buffer.put(logMel128Frames, startFrame * MEL_BINS, copyFloats)

        var remaining = (CHUNK_FRAMES * MEL_BINS) - copyFloats
        while (remaining > 0) {
            val n = min(remaining, ZERO_SLICE.size)
            buffer.put(ZERO_SLICE, 0, n)
            remaining -= n
        }
        buffer.flip()
    }

    private fun runChunkBlend(
        ortEnv: OrtEnvironment,
        ortSession: OrtSession,
        buffer: FloatBuffer,
        validFrames: Int,
        isFirst: Boolean,
        isLast: Boolean,
        dstOffset: Int,
        beatSum: FloatArray,
        downSum: FloatArray,
        noteSum: FloatArray?,
        holdSum: FloatArray?,
        chordSum: FloatArray?,
        weightSum: FloatArray,
    ) {
        val inputTensor = OnnxTensor.createTensor(ortEnv, buffer, chunkShape)
        try {
            val inputs = Collections.singletonMap(INPUT_NAME, inputTensor)
            val result = ortSession.run(inputs)
            try {
                blendOutputSlice(result, OUTPUT_BEAT_NAME, validFrames, isFirst, isLast, dstOffset, beatSum)
                blendOutputSlice(result, OUTPUT_DOWNBEAT_NAME, validFrames, isFirst, isLast, dstOffset, downSum)
                if (noteSum != null && holdSum != null && chordSum != null) {
                    blendOutputSlice(result, OUTPUT_NOTE_NAME, validFrames, isFirst, isLast, dstOffset, noteSum)
                    blendOutputSlice(result, OUTPUT_HOLD_NAME, validFrames, isFirst, isLast, dstOffset, holdSum)
                    blendOutputSlice(result, OUTPUT_CHORD_NAME, validFrames, isFirst, isLast, dstOffset, chordSum)
                }
                for (i in 0 until validFrames) {
                    weightSum[dstOffset + i] += chunkBlendWeight(i, validFrames, isFirst, isLast)
                }
            } finally {
                runCatching { result.close() }
            }
        } finally {
            runCatching { inputTensor.close() }
        }
    }

    private fun blendOutputSlice(
        result: OrtSession.Result,
        outputName: String,
        validFrames: Int,
        isFirst: Boolean,
        isLast: Boolean,
        dstOffset: Int,
        accumulator: FloatArray,
    ) {
        val optional = result.get(outputName)
        if (!optional.isPresent) {
            error("Missing output tensor '$outputName'")
        }
        val tensor = optional.get() as? OnnxTensor
            ?: error("Output '$outputName' is not an OnnxTensor")
        val floatBuf = tensor.floatBuffer
            ?: error("Output '$outputName' does not expose a FloatBuffer")
        if (floatBuf.capacity() < validFrames) {
            error("Output '$outputName' too small: capacity=${floatBuf.capacity()} need=$validFrames")
        }
        floatBuf.position(0)
        for (i in 0 until validFrames) {
            val w = chunkBlendWeight(i, validFrames, isFirst, isLast)
            accumulator[dstOffset + i] += floatBuf.get() * w
        }
    }

    private fun normalizeBlended(sum: FloatArray, weights: FloatArray): FloatArray {
        val out = FloatArray(sum.size)
        for (i in sum.indices) {
            val w = weights[i]
            out[i] = if (w > 1e-6f) sum[i] / w else 0f
        }
        return out
    }

    private fun normalizeBlendedAndSigmoid(sum: FloatArray, weights: FloatArray): FloatArray {
        val out = FloatArray(sum.size)
        for (i in sum.indices) {
            val w = weights[i]
            val logit = if (w > 1e-6f) sum[i] / w else -10f
            out[i] = sigmoid(logit)
        }
        return out
    }

    private fun toSigmoidArray(logits: FloatArray): FloatArray {
        val out = FloatArray(logits.size)
        for (i in logits.indices) {
            out[i] = sigmoid(logits[i])
        }
        return out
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
        val l0 = logits[idx0]
        val l1 = logits[idx1]
        val v0 = if (l0.isFinite()) l0 else Float.NEGATIVE_INFINITY
        val v1 = if (l1.isFinite()) l1 else Float.NEGATIVE_INFINITY
        return if (v0 >= v1) v0 else v1
    }

    private fun allFinite(values: FloatArray): Boolean {
        for (i in values.indices) {
            if (!values[i].isFinite()) return false
        }
        return true
    }

    companion object {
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
        const val SOFT_LOGIT_THRESHOLD = -0.80f // p > ~0.31 catches soft vocal/transition beats cleanly
        const val PEAK_HALF_WINDOW_SEC = 0.06f // ±3 frames @ 50 fps (±60 ms)

        private const val MIN_BEAT_GAP_SEC = 0.18f
        private const val MIN_DOWNBEAT_GAP_SEC = 0.30f
        private const val INTRA_OP_THREADS = 4
        private const val TAG = "OnnxBeatThisBackend"
        private val ZERO_SLICE = FloatArray(1024)

        /**
         * Smooth linear cross-fade weight across overlapping 30 s chunk edges.
         */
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

        /**
         * CPJKU minimal postprocessor rule: snap every downbeat timestamp to the nearest
         * predicted beat within [maxSnapSec] (deduplicating collisions).
         */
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

        private fun sigmoid(x: Float): Float {
            if (!x.isFinite()) return if (x > 0f) 1f else 0f
            return when {
                x >= 18f -> 1f
                x <= -18f -> 0f
                else -> (1.0 / (1.0 + exp(-x.toDouble()))).toFloat()
            }
        }

        /**
         * Pure-Kotlin Beat This! peak picking (no patented DBN):
         * applies logit threshold (equivalent to sigmoid probability > sigmoid([threshold]),
         * default `0.0f` <=> probability > `0.5`), local maximum filtering over `±60 ms`
         * (`±3` frames at `50 fps`), and 3-point parabolic sub-frame refinement.
         */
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
    }
}
