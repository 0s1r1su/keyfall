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

        val beatLogits = KeyfallNetPostProcessor.normalizeBlendedLogits(beatSum, weightSum, emptyFallback = -10f)
        val downbeatLogits = KeyfallNetPostProcessor.normalizeBlendedLogits(downSum, weightSum, emptyFallback = -10f)
        val noteLogits = noteSum?.let { KeyfallNetPostProcessor.normalizeBlendedLogits(it, weightSum, emptyFallback = -10f) }
        val holdLogits = holdSum?.let { KeyfallNetPostProcessor.normalizeBlendedLogits(it, weightSum, emptyFallback = -10f) }
        val chordLogits = chordSum?.let { KeyfallNetPostProcessor.normalizeBlendedLogits(it, weightSum, emptyFallback = -10f) }
        val inferenceMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

        val prediction = KeyfallNetPostProcessor.buildPredictionFromLogits(
            beatLogits = beatLogits,
            downbeatLogits = downbeatLogits,
            noteLogits = noteLogits,
            holdLogits = holdLogits,
            chordLogits = chordLogits,
            inferenceMs = inferenceMs,
            withGameplayHeads = withGameplay,
        )
        if (prediction == null) {
            Log.w(TAG, "Keyfall-Net returned non-finite beat logits; falling back to DSP")
        }
        return prediction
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
            out[i] = KeyfallNetPostProcessor.sigmoid(logit)
        }
        return out
    }

    private fun toSigmoidArray(logits: FloatArray): FloatArray {
        val out = FloatArray(logits.size)
        for (i in logits.indices) {
            out[i] = KeyfallNetPostProcessor.sigmoid(logits[i])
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

        fun chunkBlendWeight(
            localIdx: Int,
            validFrames: Int,
            isFirst: Boolean,
            isLast: Boolean,
            overlapFrames: Int = OVERLAP_FRAMES,
        ): Float = KeyfallNetPostProcessor.chunkBlendWeight(
            localIdx = localIdx,
            validFrames = validFrames,
            isFirst = isFirst,
            isLast = isLast,
            overlapFrames = overlapFrames,
        )

        fun snapDownbeatsToNearestBeat(
            downbeatsSec: FloatArray,
            beatsSec: FloatArray,
            maxSnapSec: Float = 0.08f,
        ): FloatArray = KeyfallNetPostProcessor.snapDownbeatsToNearestBeat(
            downbeatsSec = downbeatsSec,
            beatsSec = beatsSec,
            maxSnapSec = maxSnapSec,
        )

        fun peakPickLogits(
            logits: FloatArray,
            fps: Float = TARGET_FPS,
            threshold: Float = DEFAULT_LOGIT_THRESHOLD,
        ): FloatArray = KeyfallNetPostProcessor.peakPickLogits(
            logits = logits,
            fps = fps,
            threshold = threshold,
        )
    }
}
