package com.keyfall.app.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.compose.runtime.Immutable
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class FocusBand {
    LOW,
    MID,
    HIGH,
}

internal data class MultibandOnsetAnalysis(
    val combinedFlux: FloatArray,
    val frameFocus: Array<FocusBand>,
)

@Immutable
data class TimedBeatNote(
    val timeSec: Float,
    val durationSec: Float = 0f, // >= 0.38f renders as a hold (long) tile
    val lane: Int = 0,
    val holdPath: List<HoldNode> = emptyList(),
    val isChord: Boolean = false,
    val chordLane: Int = -1,
    val isAccompaniment: Boolean = false,
    val isGold: Boolean = false,
) {
    val isLong: Boolean get() = durationSec >= 0.38f
    val hasSlant: Boolean get() = holdPath.size >= 2 && holdPath.any { it.lane != holdPath.first().lane }
}

data class AnalyzedBeatmap(
    val durationSec: Float,
    val notes: List<TimedBeatNote>,
    val spectrum: AudioSpectrumTimeline? = null,
)

data class TempoEstimate(
    val bpm: Float,
    val periodFrames: Float,
    val phaseFrames: Float,
    val confidence: Float,
)

/**
 * Pure-Kotlin on-device audio beat & onset analyzer using Android MediaExtractor + MediaCodec.
 * Supports:
 * - Direct PCM (`audio/raw`) output from MediaExtractor (used by Android for FLAC & WAV!)
 * - Encoded formats via MediaCodec (MP3, AAC/M4A, OGG/Vorbis, Opus, compressed FLAC)
 * - 8-bit, 16-bit, 24-bit packed, 32-bit int, and 32-bit float PCM.
 * - 3-band energy separation (bass < 220 Hz, mid 220..2200 Hz, high > 2200 Hz).
 * - Autocorrelation tempo (70-180 BPM) & phase estimation with difficulty-aware grid quantization.
 */
object AudioBeatAnalyzer {

    private const val TAG = "AudioBeatAnalyzer"
    private const val FRAME_MS = 20 // 50 frames per second
    internal const val MAX_ANALYZE_SEC = 1200f // 20 minutes
    private const val MIN_FIRST_NOTE_SEC = 0.22f
    private const val BASS_CUTOFF_HZ = 220.0
    private const val MID_CUTOFF_HZ = 2200.0
    private const val QUANTIZE_TOLERANCE_SEC = 0.040f
    private const val DOWNBEAT_QUANTIZE_TOLERANCE_SEC = 0.048f
    private const val MIN_TEMPO_CONFIDENCE = 1.35f
    private const val PHRASE_SWITCH_HYSTERESIS = 1.28f

    private data class CandidatePeak(
        val frame: Int,
        val threshold: Float,
    )

    private data class SelectedPeak(
        val frame: Int,
        val timeSec: Float,
        val fluxValue: Float,
    )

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
        val emitBeatThisMel = useProMl && backend != null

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

    internal fun analyzeLegacyV1(
        audioFile: File,
        difficulty: Difficulty,
        onProgress: (Float) -> Unit = {},
    ): AnalyzedBeatmap {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(audioFile.absolutePath)

            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = f
                    break
                }
            }
            require(audioTrackIndex >= 0 && format != null) { "Аудиодорожка не найдена в файле" }

            extractor.selectTrack(audioTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            val accumulator = EnergyAccumulator(sampleRate, channels, pcmEncoding)

            if (mime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)) {
                // Android's MediaExtractor decodes FLAC & WAV directly into raw PCM!
                decodeRawFromExtractor(extractor, durationUs, accumulator, onProgress)
            } else {
                decodeViaMediaCodec(extractor, format, mime, durationUs, accumulator, onProgress)
            }

            onProgress(0.90f)

            val beatmap = buildAnalyzedBeatmapFromEnergies(
                totalDecodedSamples = accumulator.totalDecodedSamples,
                sampleRate = accumulator.sampleRate.coerceAtLeast(1),
                durationUs = durationUs,
                bass = accumulator.bassEnergies,
                mid = accumulator.midEnergies,
                high = accumulator.highEnergies,
                difficulty = difficulty,
                frameMs = FRAME_MS,
                binFluxBass = accumulator.binFluxBass,
                binFluxMid = accumulator.binFluxMid,
                binFluxHigh = accumulator.binFluxHigh,
            )

            val spectrum = AudioSpectrumTimeline.fromRawBandEnergies(
                rawBass = accumulator.fftBassEnergies,
                rawMid = accumulator.fftMidEnergies,
                rawHigh = accumulator.fftHighEnergies,
                frameMs = FRAME_MS,
            )

            onProgress(1.0f)
            return beatmap.copy(spectrum = spectrum)
        } finally {
            extractor.release()
        }
    }

    private class EnergyAccumulator(
        var sampleRate: Int,
        var channels: Int,
        var pcmEncoding: Int,
    ) {
        val bassEnergies = ArrayList<Float>(10_000)
        val midEnergies = ArrayList<Float>(10_000)
        val highEnergies = ArrayList<Float>(10_000)
        val binFluxBass = ArrayList<Float>(10_000)
        val binFluxMid = ArrayList<Float>(10_000)
        val binFluxHigh = ArrayList<Float>(10_000)
        val fftBassEnergies = ArrayList<Float>(10_000)
        val fftMidEnergies = ArrayList<Float>(10_000)
        val fftHighEnergies = ArrayList<Float>(10_000)

        private val fft = FftProcessor(1024)
        private val ringSamples = FloatArray(1024)
        private val orderedWindow = FloatArray(1024)
        private var ringWritePos = 0
        private val linearBandsScratch = FloatArray(3)
        private val fluxBandsScratch = FloatArray(3)
        private val logAgcScratch = FloatArray(3)

        var samplesPerFrame: Int = (sampleRate * FRAME_MS / 1000).coerceAtLeast(128)
        var maxSamples: Long = (MAX_ANALYZE_SEC * sampleRate).toLong()
        var totalDecodedSamples: Long = 0L

        private var frameCount: Int = 0

        fun updateFormat(outFmt: MediaFormat) {
            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                samplesPerFrame = (sampleRate * FRAME_MS / 1000).coerceAtLeast(128)
                maxSamples = (MAX_ANALYZE_SEC * sampleRate).toLong()
            }
            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            }
            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }
        }

        fun feedPcmBytes(buf: ByteBuffer, offset: Int, size: Int) {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            val bytesPerSample = bytesPerPcmSample(pcmEncoding)
            val bytesPerFrame = bytesPerSample * channels
            var byteOffset = offset
            val endOffset = offset + size

            while (byteOffset + bytesPerFrame <= endOffset && totalDecodedSamples < maxSamples) {
                var mono = 0f
                for (c in 0 until channels) {
                    mono += readNormalizedSample(buf, byteOffset + c * bytesPerSample, pcmEncoding)
                }
                mono /= channels
                byteOffset += bytesPerFrame

                ringSamples[ringWritePos] = mono
                ringWritePos = (ringWritePos + 1) and 1023
                frameCount++
                totalDecodedSamples++

                if (frameCount >= samplesPerFrame) {
                    val tailCount = 1024 - ringWritePos
                    System.arraycopy(ringSamples, ringWritePos, orderedWindow, 0, tailCount)
                    if (ringWritePos > 0) {
                        System.arraycopy(ringSamples, 0, orderedWindow, tailCount, ringWritePos)
                    }
                    fft.analyzeMultibandFlux(
                        samples = orderedWindow,
                        sampleRate = sampleRate,
                        outLinearBands = linearBandsScratch,
                        outFluxBands = fluxBandsScratch,
                        outLogAgcBands = logAgcScratch,
                    )
                    bassEnergies.add(linearBandsScratch[0])
                    midEnergies.add(linearBandsScratch[1])
                    highEnergies.add(linearBandsScratch[2])
                    binFluxBass.add(fluxBandsScratch[0])
                    binFluxMid.add(fluxBandsScratch[1])
                    binFluxHigh.add(fluxBandsScratch[2])
                    fftBassEnergies.add(logAgcScratch[0])
                    fftMidEnergies.add(logAgcScratch[1])
                    fftHighEnergies.add(logAgcScratch[2])
                    frameCount = 0
                }
            }
        }

        val reachedMaxSamples: Boolean get() = totalDecodedSamples >= maxSamples
    }

    private fun decodeRawFromExtractor(
        extractor: MediaExtractor,
        durationUs: Long,
        accumulator: EnergyAccumulator,
        onProgress: (Float) -> Unit,
    ) {
        val rawBuf = ByteBuffer.allocate(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        var lastReportedPct = -1

        while (!accumulator.reachedMaxSamples) {
            rawBuf.clear()
            val sampleSize = extractor.readSampleData(rawBuf, 0)
            if (sampleSize < 0) break
            if (sampleSize > 0) {
                accumulator.feedPcmBytes(rawBuf, 0, sampleSize)
            }
            val pts = extractor.sampleTime
            if (durationUs > 0 && pts >= 0) {
                val pct = ((pts * 85L) / durationUs).toInt().coerceIn(0, 85)
                if (pct != lastReportedPct) {
                    lastReportedPct = pct
                    onProgress(pct / 100f)
                }
            }
            if (!extractor.advance()) break
        }
    }

    private fun decodeViaMediaCodec(
        extractor: MediaExtractor,
        format: MediaFormat,
        mime: String,
        durationUs: Long,
        accumulator: EnergyAccumulator,
        onProgress: (Float) -> Unit,
    ) {
        val codec = createAudioDecoder(format, mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastReportedPct = -1

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime
                            codec.queueInputBuffer(inIndex, 0, sampleSize, pts, 0)
                            extractor.advance()
                            if (durationUs > 0 && pts >= 0) {
                                val pct = ((pts * 85L) / durationUs).toInt().coerceIn(0, 85)
                                if (pct != lastReportedPct) {
                                    lastReportedPct = pct
                                    onProgress(pct / 100f)
                                }
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    accumulator.updateFormat(codec.outputFormat)
                } else if (outIndex >= 0) {
                    val outBuf = codec.getOutputBuffer(outIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        accumulator.feedPcmBytes(outBuf, bufferInfo.offset, bufferInfo.size)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || accumulator.reachedMaxSamples) {
                        outputDone = true
                    }
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (e: IllegalStateException) {
                AppLog.w(TAG, "MediaCodec stop failed", e)
            }
            codec.release()
        }
    }

    private fun createAudioDecoder(format: MediaFormat, mime: String): MediaCodec {
        val codecName = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        } catch (e: Exception) {
            AppLog.w(TAG, "findDecoderForFormat failed for $mime, using createDecoderByType", e)
            null
        }
        return if (codecName != null) {
            MediaCodec.createByCodecName(codecName)
        } else {
            MediaCodec.createDecoderByType(mime)
        }
    }

    private fun bytesPerPcmSample(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> 2
    }

    private fun readNormalizedSample(buf: ByteBuffer, offset: Int, encoding: Int): Float = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> {
            ((buf.get(offset).toInt() and 0xFF) - 128) / 128f
        }
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val b0 = buf.get(offset).toInt() and 0xFF
            val b1 = buf.get(offset + 1).toInt() and 0xFF
            val b2 = buf.get(offset + 2).toInt()
            val value = (b2 shl 16) or (b1 shl 8) or b0
            value / 8388608f
        }
        AudioFormat.ENCODING_PCM_32BIT -> {
            buf.getInt(offset) / 2147483648f
        }
        AudioFormat.ENCODING_PCM_FLOAT -> {
            buf.getFloat(offset).coerceIn(-1f, 1f)
        }
        else -> {
            buf.getShort(offset) / 32768f
        }
    }

    internal fun computeOnsetFlux(
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
    ): FloatArray {
        val n = minOf(bass.size, mid.size, high.size)
        if (n < 2) return FloatArray(0)

        var maxEnergy = 0.0001f
        for (i in 0 until n) {
            val e = bass[i] + mid[i] + high[i]
            if (e > maxEnergy) maxEnergy = e
        }

        val flux = FloatArray(n)
        for (i in 1 until n) {
            val dBass = max(0f, bass[i] - bass[i - 1])
            val dMid = max(0f, mid[i] - mid[i - 1])
            val dHigh = max(0f, high[i] - high[i - 1])
            flux[i] = (dBass * 1.30f + dMid * 1.05f + dHigh * 0.90f) / maxEnergy
        }
        return flux
    }

    /**
     * Computes phrase-level dominant instrument focus ([FocusBand.LOW], [FocusBand.MID], [FocusBand.HIGH])
     * across 4–8 bar musical phrases with [PHRASE_SWITCH_HYSTERESIS] so the chart never hops
     * chaotically between drums, lead/vocal, and hi-hats inside a single bar or phrase.
     */
    internal fun computePhraseFocusBands(
        fluxLow: FloatArray,
        fluxMid: FloatArray,
        fluxHigh: FloatArray,
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        phraseFrames: Int,
    ): Array<FocusBand> {
        val n = minOf(fluxLow.size, fluxMid.size, fluxHigh.size, bass.size, mid.size, high.size)
        if (n == 0) return emptyArray()
        val safePhraseLen = phraseFrames.coerceIn(40, max(40, n))
        val out = Array(n) { FocusBand.LOW }

        var activeFocus = FocusBand.LOW
        var initialized = false
        var start = 0
        while (start < n) {
            val end = minOf(n, start + safePhraseLen)
            var lowFluxSum = 0.0
            var midFluxSum = 0.0
            var highFluxSum = 0.0
            var lowEnergySum = 0.0
            var midEnergySum = 0.0
            var highEnergySum = 0.0

            for (i in start until end) {
                lowFluxSum += fluxLow[i]
                midFluxSum += fluxMid[i]
                highFluxSum += fluxHigh[i]
                lowEnergySum += bass[i]
                midEnergySum += mid[i]
                highEnergySum += high[i]
            }

            val len = (end - start).coerceAtLeast(1)
            val scoreLow = ((lowFluxSum * 1.20 + lowEnergySum * 0.08) / len).toFloat()
            val scoreMid = ((midFluxSum * 1.20 + midEnergySum * 0.08) / len).toFloat()
            val scoreHigh = ((highFluxSum * 0.92 + highEnergySum * 0.05) / len).toFloat()

            fun scoreOf(band: FocusBand): Float = when (band) {
                FocusBand.LOW -> scoreLow
                FocusBand.MID -> scoreMid
                FocusBand.HIGH -> scoreHigh
            }

            val bestBand = when {
                scoreMid >= scoreLow && scoreMid >= scoreHigh -> FocusBand.MID
                scoreLow >= scoreMid && scoreLow >= scoreHigh -> FocusBand.LOW
                else -> FocusBand.HIGH
            }
            val bestScore = scoreOf(bestBand)

            if (!initialized) {
                activeFocus = bestBand
                initialized = true
            } else {
                val curScore = scoreOf(activeFocus)
                if (bestBand != activeFocus && bestScore > 0.005f && bestScore >= curScore * PHRASE_SWITCH_HYSTERESIS) {
                    activeFocus = bestBand
                }
            }

            for (i in start until end) {
                out[i] = activeFocus
            }
            start = end
        }
        return out
    }

    /**
     * Multiband spectral-flux onset detector with section-level band hysteresis.
     */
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
    ): MultibandOnsetAnalysis {
        val n = minOf(bass.size, mid.size, high.size)
        if (n < 2) return MultibandOnsetAnalysis(FloatArray(0), emptyArray())

        val fluxLow = FloatArray(n)
        val fluxMid = FloatArray(n)
        val fluxHigh = FloatArray(n)

        val fl = precomputedFluxLow
        val fm = precomputedFluxMid
        val fh = precomputedFluxHigh
        val useBinFlux = fl != null &&
            fm != null &&
            fh != null &&
            fl.size >= n &&
            fm.size >= n &&
            fh.size >= n

        if (useBinFlux) {
            var maxBinTotal = 0.0001f
            for (i in 0 until n) {
                val total = fl[i] + fm[i] + fh[i]
                if (total > maxBinTotal) maxBinTotal = total
            }
            for (i in 0 until n) {
                fluxLow[i] = fl[i] / maxBinTotal
                fluxMid[i] = fm[i] / maxBinTotal
                fluxHigh[i] = fh[i] / maxBinTotal
            }
        } else {
            var maxEnergy = 0.0001f
            for (i in 0 until n) {
                val e = bass[i] + mid[i] + high[i]
                if (e > maxEnergy) maxEnergy = e
            }
            for (i in 1 until n) {
                fluxLow[i] = max(0f, bass[i] - bass[i - 1]) / maxEnergy
                fluxMid[i] = max(0f, mid[i] - mid[i - 1]) / maxEnergy
                fluxHigh[i] = max(0f, high[i] - high[i - 1]) / maxEnergy
            }
        }

        val safeFrameMs = frameMs.coerceAtLeast(1)
        val frameSec = safeFrameMs / 1000f
        // Phrase length: 4 bars (16 beats) at estimated BPM, or ~8s (4 bars @ 120 BPM) fallback,
        // scaled down for short tracks so multi-section tests still resolve phrase changes cleanly.
        val fourBarsFrames = if (tempoPeriodFrames != null && tempoPeriodFrames.isFinite() && tempoPeriodFrames > 2f) {
            (tempoPeriodFrames * 16f).roundToInt().coerceIn(200, 500)
        } else {
            (8.0f / frameSec).roundToInt().coerceIn(200, 500)
        }
        val phraseFrames = if (n < fourBarsFrames * 2) {
            (n / 3).coerceAtLeast(100)
        } else {
            fourBarsFrames
        }

        val frameFocus = computePhraseFocusBands(
            fluxLow = fluxLow,
            fluxMid = fluxMid,
            fluxHigh = fluxHigh,
            bass = bass,
            mid = mid,
            high = high,
            phraseFrames = phraseFrames,
        )

        val combined = FloatArray(n)
        val allowSecondaryFills = difficulty == Difficulty.HARD
        for (i in 1 until n) {
            val fL = fluxLow[i]
            val fM = fluxMid[i]
            val fH = fluxHigh[i]
            combined[i] = when (frameFocus[i]) {
                FocusBand.LOW -> {
                    val secMidW = if (allowSecondaryFills) 0.65f else 0.45f
                    val secHighW = if (allowSecondaryFills) 0.45f else 0.25f
                    // Anti-jump gate: suppress isolated weak mid/high wiggles when kick/bass is silent
                    val strayMidOnly = !allowSecondaryFills && fL < 0.015f && fM > fL * 2.5f && fM < 0.14f
                    val gate = if (strayMidOnly) 0.42f else 1.0f
                    (fL * 1.45f + fM * secMidW + fH * secHighW) * gate
                }
                FocusBand.MID -> {
                    val secLowW = if (allowSecondaryFills) 0.60f else 0.42f
                    val secHighW = if (allowSecondaryFills) 0.40f else 0.25f
                    val strayLowOnly = !allowSecondaryFills && fM < 0.015f && fL > fM * 2.5f && fL < 0.14f
                    val gate = if (strayLowOnly) 0.42f else 1.0f
                    (fM * 1.50f + fL * secLowW + fH * secHighW) * gate
                }
                FocusBand.HIGH -> {
                    val secMidW = if (allowSecondaryFills) 0.58f else 0.45f
                    val secLowW = if (allowSecondaryFills) 0.55f else 0.40f
                    fH * 1.40f + fM * secMidW + fL * secLowW
                }
            }
        }
        return MultibandOnsetAnalysis(combinedFlux = combined, frameFocus = frameFocus)
    }

    /**
     * Pure-JVM tempo (70-180 BPM) & beat-phase estimator from onset flux using
     * normalized autocorrelation, octave check, parabolic refinement, and circular weighted mean.
     */
    internal fun estimateTempoAndPhase(
        flux: FloatArray,
        frameMs: Int = FRAME_MS,
    ): TempoEstimate? {
        val n = flux.size
        val safeFrameMs = frameMs.coerceAtLeast(1)
        val frameSec = safeFrameMs / 1000f
        val minLag = floor(60f / 180f / frameSec).toInt().coerceAtLeast(2)
        val maxLag = ceil(60f / 70f / frameSec).toInt().coerceAtMost(n / 2 - 1)
        if (n < 60 || maxLag <= minLag + 2) return null

        var maxFlux = 0f
        for (i in 0 until n) {
            if (flux[i] > maxFlux) maxFlux = flux[i]
        }
        if (maxFlux <= 0.01f) return null

        val peakThresh = max(0.015f, maxFlux * 0.12f)
        var peakCount = 0
        var lastPeakFrame = -3
        for (i in 1 until n - 1) {
            val cur = flux[i]
            if (cur >= peakThresh && cur >= flux[i - 1] && cur >= flux[i + 1] && (i - lastPeakFrame) >= 2) {
                peakCount++
                lastPeakFrame = i
            }
        }
        if (peakCount < 6) return null

        // Light 3-tap smoothing before ACF prevents +-1 frame timing jitter from splitting sharp peaks
        val smoothed = FloatArray(n)
        for (i in 0 until n) {
            val prev = if (i > 0) flux[i - 1] else 0f
            val next = if (i + 1 < n) flux[i + 1] else 0f
            smoothed[i] = 0.25f * prev + 0.50f * flux[i] + 0.25f * next
        }

        var sumMean = 0.0
        for (v in smoothed) sumMean += v
        val mean = (sumMean / n).toFloat()
        val centered = FloatArray(n) { i -> smoothed[i] - mean }

        val rawAcf = FloatArray(maxLag + 2)
        val startCheckLag = (minLag - 1).coerceAtLeast(1)
        val endCheckLag = (maxLag + 1).coerceAtMost(n - 1)
        for (lag in startCheckLag..endCheckLag) {
            var sum = 0.0
            val limit = n - lag
            for (i in 0 until limit) {
                sum += (centered[i] * centered[i + lag]).toDouble()
            }
            rawAcf[lag] = (sum / limit).toFloat()
        }

        fun priorForLag(lag: Int): Float {
            val candBpm = 60f / (lag * frameSec)
            val octavesFrom120 = ln((candBpm / 120f).toDouble()) / ln(2.0)
            return exp(-0.5 * (octavesFrom120 / 0.85).pow(2)).toFloat()
        }

        var bestLag = minLag
        var bestScore = Float.NEGATIVE_INFINITY
        var posSum = 0.0
        for (lag in minLag..maxLag) {
            val pos = max(0f, rawAcf[lag])
            posSum += pos
            val score = pos * priorForLag(lag)
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }

        val meanScore = (posSum / (maxLag - minLag + 1)).toFloat()
        if (meanScore <= 1e-7f || rawAcf[bestLag] <= 0f) return null

        // Octave check: prefer double-tempo subdivision if nearly as strong so 120 BPM won't collapse to 60/75 BPM
        val halfBase = bestLag / 2
        if (halfBase in minLag..maxLag) {
            var bestHalfLag = halfBase
            var bestHalfAcf = rawAcf[halfBase]
            for (cand in (halfBase - 1).coerceAtLeast(minLag)..(halfBase + 1).coerceAtMost(maxLag)) {
                if (rawAcf[cand] > bestHalfAcf) {
                    bestHalfAcf = rawAcf[cand]
                    bestHalfLag = cand
                }
            }
            if (bestHalfAcf >= 0.78f * rawAcf[bestLag]) {
                bestLag = bestHalfLag
            }
        }

        val confidence = max(0f, rawAcf[bestLag]) / meanScore
        if (confidence < MIN_TEMPO_CONFIDENCE) return null

        val refinedLag = if (bestLag - 1 >= startCheckLag && bestLag + 1 <= endCheckLag) {
            val valL = rawAcf[bestLag - 1]
            val valC = rawAcf[bestLag]
            val valR = rawAcf[bestLag + 1]
            val denom = valL - 2f * valC + valR
            if (denom < -1e-9f) {
                val delta = (0.5f * (valL - valR) / denom).coerceIn(-0.5f, 0.5f)
                bestLag + delta
            } else {
                bestLag.toFloat()
            }
        } else {
            bestLag.toFloat()
        }

        val bpm = (60f / (refinedLag * frameSec)).coerceIn(70f, 180f)
        val periodFrames = 60f / (bpm * frameSec)

        // Circular weighted mean for phase estimation
        val twoPiOverPeriod = (2.0 * PI) / periodFrames
        var cosSum = 0.0
        var sinSum = 0.0
        for (i in 0 until n) {
            val w = flux[i].toDouble()
            if (w <= 0.0) continue
            val angle = twoPiOverPeriod * i
            cosSum += w * cos(angle)
            sinSum += w * sin(angle)
        }
        val rawPhase = atan2(sinSum, cosSum) * periodFrames / (2.0 * PI)
        val phaseFrames = (((rawPhase % periodFrames) + periodFrames) % periodFrames).toFloat()

        return TempoEstimate(
            bpm = bpm,
            periodFrames = periodFrames,
            phaseFrames = phaseFrames,
            confidence = confidence,
        )
    }

    internal fun estimateTempoFromBandEnergies(
        bass: List<Float>,
        mid: List<Float>,
        high: List<Float>,
        frameMs: Int = FRAME_MS,
    ): TempoEstimate? {
        val n = minOf(bass.size, mid.size, high.size)
        if (n < 60) return null
        val flux = computeOnsetFlux(bass, mid, high)
        return estimateTempoAndPhase(flux, frameMs)
    }

    internal fun clampAnalyzedDurationSec(
        totalDecodedSamples: Long,
        sampleRate: Int,
        durationUs: Long,
    ): Float {
        val safeSampleRate = sampleRate.coerceAtLeast(1)
        val actualDurationSec = (totalDecodedSamples.toFloat() / safeSampleRate)
            .coerceAtLeast(if (durationUs > 0) durationUs / 1_000_000f else 1f)
        return minOf(actualDurationSec, MAX_ANALYZE_SEC)
    }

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
    ): AnalyzedBeatmap {
        val chartDurationSec = clampAnalyzedDurationSec(
            totalDecodedSamples = totalDecodedSamples,
            sampleRate = sampleRate,
            durationUs = durationUs,
        )
        val notes = extractNotesFromBandEnergies(
            bass = bass,
            mid = mid,
            high = high,
            difficulty = difficulty,
            durationSec = chartDurationSec,
            frameMs = frameMs,
            baseSpeed = baseSpeed,
            binFluxBass = binFluxBass,
            binFluxMid = binFluxMid,
            binFluxHigh = binFluxHigh,
        )
        return AnalyzedBeatmap(durationSec = chartDurationSec, notes = notes)
    }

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
    ): List<TimedBeatNote> {
        val safeFrameMs = frameMs.coerceAtLeast(1)
        val frameSec = safeFrameMs / 1000f
        val clampedDurationSec = if (durationSec.isFinite()) {
            durationSec.coerceIn(0f, MAX_ANALYZE_SEC)
        } else {
            0f
        }
        val rawN = minOf(bass.size, mid.size, high.size)
        val n = if (durationSec.isFinite() && durationSec > MAX_ANALYZE_SEC) {
            minOf(rawN, (MAX_ANALYZE_SEC / frameSec).toInt())
        } else {
            rawN
        }
        if (n < 10) return emptyList()

        val boundedBass = if (n == bass.size) bass else bass.subList(0, n)
        val boundedMid = if (n == mid.size) mid else mid.subList(0, n)
        val boundedHigh = if (n == high.size) high else high.subList(0, n)

        var maxEnergy = 0.0001f
        for (i in 0 until n) {
            val e = boundedBass[i] + boundedMid[i] + boundedHigh[i]
            if (e > maxEnergy) maxEnergy = e
        }

        val tempoFlux = computeOnsetFlux(boundedBass, boundedMid, boundedHigh)
        val tempo = estimateTempoAndPhase(tempoFlux, safeFrameMs)

        val multiband = computeMultibandOnsetAnalysis(
            bass = boundedBass,
            mid = boundedMid,
            high = boundedHigh,
            difficulty = difficulty,
            frameMs = safeFrameMs,
            precomputedFluxLow = binFluxBass?.let { if (it.size >= n) it.subList(0, n) else null },
            precomputedFluxMid = binFluxMid?.let { if (it.size >= n) it.subList(0, n) else null },
            precomputedFluxHigh = binFluxHigh?.let { if (it.size >= n) it.subList(0, n) else null },
            tempoPeriodFrames = tempo?.periodFrames,
        )
        val flux = multiband.combinedFlux

        val halfWin = (500 / safeFrameMs).coerceAtLeast(10)
        val sensitivity = when (difficulty) {
            Difficulty.EASY -> 1.48f
            Difficulty.MEDIUM -> 1.22f
            Difficulty.HARD -> 1.05f
            Difficulty.ENDLESS -> 1.20f
        }
        val minGapFrames = when (difficulty) {
            Difficulty.EASY -> 16     // ~320 ms
            Difficulty.MEDIUM -> 10   // ~200 ms
            Difficulty.HARD -> 7      // ~140 ms
            Difficulty.ENDLESS -> 10  // ~200 ms
        }
        val noiseFloor = 0.030f
        val startFrame = (MIN_FIRST_NOTE_SEC * 1000f / safeFrameMs).toInt().coerceAtLeast(2)

        val prefixSum = FloatArray(n + 1)
        for (i in 0 until n) prefixSum[i + 1] = prefixSum[i] + flux[i]

        val candidates = ArrayList<CandidatePeak>(n / 8)
        for (i in startFrame until n - 2) {
            val cur = flux[i]
            if (cur <= noiseFloor) continue
            if (cur < flux[i - 1] || cur < flux[i + 1]) continue

            val winStart = (i - halfWin).coerceAtLeast(0)
            val winEnd = (i + halfWin + 1).coerceAtMost(n)
            val localMean = (prefixSum[winEnd] - prefixSum[winStart]) / (winEnd - winStart)
            val threshold = localMean * sensitivity + noiseFloor

            if (cur >= threshold) {
                if (candidates.isNotEmpty() && i - candidates.last().frame <= 2) {
                    if (cur > flux[candidates.last().frame]) {
                        candidates[candidates.lastIndex] = CandidatePeak(i, threshold)
                    }
                } else {
                    candidates.add(CandidatePeak(i, threshold))
                }
            }
        }

        var selectedPeaks = ArrayList<SelectedPeak>(candidates.size)

        if (tempo != null && candidates.size >= 8) {
            val beatSec = 60f / tempo.bpm
            val phaseSec = tempo.phaseFrames * frameSec
            val step1 = beatSec
            val step2 = beatSec * 0.5f
            val step4 = beatSec * 0.25f
            val minGapSec = (minGapFrames * frameSec - 0.002f).coerceAtLeast(0.01f)
            val maxValidTime = (clampedDurationSec - 0.04f).coerceAtLeast(0.05f)

            val quantized = ArrayList<SelectedPeak>(candidates.size)
            for (cand in candidates) {
                val rawTimeSec = cand.frame * frameSec
                val fluxVal = flux[cand.frame]

                val k1 = ((rawTimeSec - phaseSec) / step1).roundToInt()
                val grid1 = phaseSec + k1 * step1
                val dist1 = abs(rawTimeSec - grid1)

                val k2 = ((rawTimeSec - phaseSec) / step2).roundToInt()
                val grid2 = phaseSec + k2 * step2
                val dist2 = abs(rawTimeSec - grid2)

                val k4 = ((rawTimeSec - phaseSec) / step4).roundToInt()
                val grid4 = phaseSec + k4 * step4
                val dist4 = abs(rawTimeSec - grid4)

                when (difficulty) {
                    Difficulty.EASY -> {
                        if (dist1 <= DOWNBEAT_QUANTIZE_TOLERANCE_SEC && grid1 in 0.04f..maxValidTime) {
                            quantized.add(SelectedPeak(cand.frame, grid1, fluxVal))
                        } else if (dist2 <= QUANTIZE_TOLERANCE_SEC && grid2 in 0.04f..maxValidTime) {
                            quantized.add(SelectedPeak(cand.frame, grid2, fluxVal))
                        }
                    }
                    Difficulty.MEDIUM, Difficulty.ENDLESS -> {
                        if (dist1 <= DOWNBEAT_QUANTIZE_TOLERANCE_SEC && grid1 in 0.04f..maxValidTime) {
                            quantized.add(SelectedPeak(cand.frame, grid1, fluxVal))
                        } else if (dist2 <= QUANTIZE_TOLERANCE_SEC && grid2 in 0.04f..maxValidTime) {
                            quantized.add(SelectedPeak(cand.frame, grid2, fluxVal))
                        } else if (dist4 <= QUANTIZE_TOLERANCE_SEC &&
                            fluxVal >= cand.threshold * 1.15f &&
                            grid4 in 0.04f..maxValidTime
                        ) {
                            quantized.add(SelectedPeak(cand.frame, grid4, fluxVal))
                        }
                    }
                    Difficulty.HARD -> {
                        if (dist4 <= QUANTIZE_TOLERANCE_SEC && grid4 in 0.04f..maxValidTime) {
                            quantized.add(SelectedPeak(cand.frame, grid4, fluxVal))
                        } else {
                            quantized.add(SelectedPeak(cand.frame, rawTimeSec, fluxVal))
                        }
                    }
                }
            }

            if (quantized.size >= 8) {
                quantized.sortWith(compareBy<SelectedPeak> { it.timeSec }.thenByDescending { it.fluxValue })
                val deduped = ArrayList<SelectedPeak>(quantized.size)
                for (peak in quantized) {
                    if (deduped.isEmpty()) {
                        deduped.add(peak)
                        continue
                    }
                    val prev = deduped.last()
                    val gap = peak.timeSec - prev.timeSec
                    val frameGap = abs(peak.frame - prev.frame)
                    if (gap < 0.002f) {
                        continue
                    }
                    if (gap < minGapSec || frameGap < minGapFrames) {
                        if (peak.fluxValue > prev.fluxValue * 1.10f) {
                            deduped[deduped.lastIndex] = peak
                        }
                        continue
                    }
                    deduped.add(peak)
                }
                if (deduped.size >= 8) {
                    selectedPeaks = deduped
                }
            }
        }

        // Unquantized greedy fallback if tempo could not be locked or too few quantized notes remained
        if (selectedPeaks.isEmpty()) {
            var lastPeak = -minGapFrames
            for (cand in candidates) {
                if (cand.frame - lastPeak >= minGapFrames) {
                    selectedPeaks.add(SelectedPeak(cand.frame, cand.frame * frameSec, flux[cand.frame]))
                    lastPeak = cand.frame
                }
            }
        }

        // Quiet/ambient fallback grid so low-dynamic audio still yields playable notes
        if (selectedPeaks.size < 8 && clampedDurationSec > 3f) {
            val stepFrames = (minGapFrames * 2).coerceAtLeast(18)
            var f = startFrame
            while (f < n - 10) {
                val totalE = boundedBass[f] + boundedMid[f] + boundedHigh[f]
                if (totalE / maxEnergy > 0.08f && selectedPeaks.none { abs(it.frame - f) < minGapFrames }) {
                    selectedPeaks.add(SelectedPeak(f, f * frameSec, flux[f]))
                }
                f += stepFrames
            }
            selectedPeaks.sortBy { it.frame }
        }

        if (selectedPeaks.isEmpty()) return emptyList()

        // Adaptive quantile lane mapping based on spectral brightness
        val brightness = FloatArray(selectedPeaks.size)
        for (pIdx in selectedPeaks.indices) {
            val frame = selectedPeaks[pIdx].frame
            val totalE = bass[frame] + mid[frame] + high[frame] + 0.0001f
            brightness[pIdx] = (mid[frame] + high[frame]) / totalE
        }
        val sortedBright = brightness.sortedArray()
        val q25 = sortedBright[(sortedBright.size * 0.25f).toInt().coerceIn(0, sortedBright.lastIndex)]
        val q50 = sortedBright[(sortedBright.size * 0.50f).toInt().coerceIn(0, sortedBright.lastIndex)]
        val q75 = sortedBright[(sortedBright.size * 0.75f).toInt().coerceIn(0, sortedBright.lastIndex)]
        val hasBrightSpread = (q75 - q25) >= 0.008f

        val preferredLanes = IntArray(selectedPeaks.size) { pIdx ->
            if (!hasBrightSpread) {
                pIdx % 4
            } else {
                val b = brightness[pIdx]
                when {
                    b <= q25 -> 0
                    b <= q50 -> 1
                    b <= q75 -> 2
                    else -> 3
                }
            }
        }

        val rawNotes = ArrayList<TimedBeatNote>(selectedPeaks.size)
        val absorbed = BooleanArray(selectedPeaks.size)
        val maxHoldCheckFrames = (1.40f / frameSec).toInt().coerceAtLeast(20)
        val minInnerTapGapSec = maxOf(0.24f, minGapFrames * frameSec)

        // Identify top ~10% salient energy+flux peaks (min 2.2s apart) as Gold 2x accent notes.
        val isGoldPeak = BooleanArray(selectedPeaks.size)
        if (selectedPeaks.size >= 8) {
            var maxPeakFlux = 0.001f
            for (p in selectedPeaks) {
                if (p.fluxValue > maxPeakFlux) maxPeakFlux = p.fluxValue
            }
            val salience = FloatArray(selectedPeaks.size) { pIdx ->
                val f = selectedPeaks[pIdx].frame
                val eNorm = ((bass[f] + mid[f] + high[f]) / maxEnergy).coerceIn(0f, 1f)
                val flNorm = (selectedPeaks[pIdx].fluxValue / maxPeakFlux).coerceIn(0f, 1f)
                eNorm * 0.58f + flNorm * 0.42f
            }
            val sortedSal = salience.sortedArray()
            val goldThresh = maxOf(
                0.56f,
                sortedSal[(sortedSal.size * 0.88f).toInt().coerceIn(0, sortedSal.lastIndex)],
            )
            var lastGoldTime = -3.0f
            for (pIdx in 1 until selectedPeaks.size) {
                val t = selectedPeaks[pIdx].timeSec
                if (salience[pIdx] >= goldThresh && (t - lastGoldTime) >= 2.2f) {
                    isGoldPeak[pIdx] = true
                    lastGoldTime = t
                }
            }
        }

        for (pIdx in selectedPeaks.indices) {
            if (absorbed[pIdx]) continue

            val peak = selectedPeaks[pIdx]
            val frame = peak.frame
            val timeSec = peak.timeSec
            val peakGold = isGoldPeak[pIdx]
            val onsetEnergy = (bass[frame] + mid[frame] + high[frame]).coerceAtLeast(0.001f)

            var sustainedFrames = 0
            for (k in 1..maxHoldCheckFrames) {
                if (frame + k >= n) break
                val e = bass[frame + k] + mid[frame + k] + high[frame + k]
                if (e >= onsetEnergy * 0.36f) {
                    sustainedFrames++
                } else {
                    break
                }
            }

            var candidateHoldEnd = (timeSec + sustainedFrames * frameSec)
                .coerceAtMost(clampedDurationSec - 0.12f)
            var holdDuration = candidateHoldEnd - timeSec

            if (holdDuration >= 0.40f) {
                val innerAccIndices = ArrayList<Int>(3)
                var lastAccTime = timeSec

                for (qIdx in (pIdx + 1) until selectedPeaks.size) {
                    val qPeak = selectedPeaks[qIdx]
                    val qFrame = qPeak.frame
                    val qTime = qPeak.timeSec
                    if (qTime >= candidateHoldEnd) break

                    if (qTime - timeSec < 0.26f) {
                        candidateHoldEnd = minOf(candidateHoldEnd, qTime - 0.18f)
                        break
                    }

                    val qTotal = bass[qFrame] + mid[qFrame] + high[qFrame] + 0.0001f
                    val qBright = (mid[qFrame] + high[qFrame]) / qTotal
                    val isCrispAccompaniment = qBright >= 0.25f &&
                        innerAccIndices.size < 3 &&
                        (qTime - lastAccTime) >= minInnerTapGapSec &&
                        qTime <= candidateHoldEnd - 0.18f

                    if (isCrispAccompaniment) {
                        innerAccIndices.add(qIdx)
                        lastAccTime = qTime
                    } else {
                        candidateHoldEnd = minOf(candidateHoldEnd, qTime - 0.18f)
                        break
                    }
                }

                holdDuration = (candidateHoldEnd - timeSec).coerceAtMost(0.90f)
                val clampedHoldEnd = timeSec + holdDuration
                // Filter out any absorbed taps that ended up outside the clamped hold window
                val validAcc = innerAccIndices.filter { selectedPeaks[it].timeSec <= clampedHoldEnd - 0.16f }

                if (holdDuration >= 0.40f) {
                    rawNotes.add(
                        TimedBeatNote(
                            timeSec = timeSec,
                            durationSec = holdDuration,
                            lane = preferredLanes[pIdx],
                            isGold = peakGold,
                        )
                    )
                    for (qIdx in validAcc) {
                        absorbed[qIdx] = true
                        rawNotes.add(
                            TimedBeatNote(
                                timeSec = selectedPeaks[qIdx].timeSec,
                                durationSec = 0f,
                                lane = preferredLanes[qIdx],
                                isAccompaniment = true,
                            )
                        )
                    }
                } else {
                    rawNotes.add(
                        TimedBeatNote(
                            timeSec = timeSec,
                            durationSec = 0f,
                            lane = preferredLanes[pIdx],
                            isGold = peakGold,
                        )
                    )
                }
            } else {
                rawNotes.add(
                    TimedBeatNote(
                        timeSec = timeSec,
                        durationSec = 0f,
                        lane = preferredLanes[pIdx],
                        isGold = peakGold,
                    )
                )
            }
        }

        return ChartGenerator.rebalanceAndEnrichTimedNotes(
            notes = rawNotes,
            difficulty = difficulty,
            baseSpeed = baseSpeed,
        )
    }
}
