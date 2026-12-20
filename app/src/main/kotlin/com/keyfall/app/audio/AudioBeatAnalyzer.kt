package com.keyfall.app.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import com.keyfall.app.game.Difficulty
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sqrt

data class TimedBeatNote(
    val timeSec: Float,
    val durationSec: Float = 0f, // >= 0.38f renders as a hold (long) tile
    val lane: Int = 0,
) {
    val isLong: Boolean get() = durationSec >= 0.38f
}

data class AnalyzedBeatmap(
    val durationSec: Float,
    val notes: List<TimedBeatNote>,
)

/**
 * Pure-Kotlin on-device audio beat & onset analyzer using Android MediaExtractor + MediaCodec.
 * Supports:
 * - Direct PCM (`audio/raw`) output from MediaExtractor (used by Android for FLAC & WAV!)
 * - Encoded formats via MediaCodec (MP3, AAC/M4A, OGG/Vorbis, Opus, compressed FLAC)
 * - 8-bit, 16-bit, 24-bit packed, 32-bit int, and 32-bit float PCM.
 */
object AudioBeatAnalyzer {

    private const val FRAME_MS = 20 // 50 frames per second
    private const val MAX_ANALYZE_SEC = 420f
    private const val MIN_FIRST_NOTE_SEC = 0.22f

    fun analyze(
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
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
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

            val actualDurationSec = (accumulator.totalDecodedSamples.toFloat() / accumulator.sampleRate)
                .coerceAtLeast(if (durationUs > 0) durationUs / 1_000_000f else 1f)

            val notes = extractNotes(
                bass = accumulator.bassEnergies,
                mid = accumulator.midEnergies,
                difficulty = difficulty,
                durationSec = actualDurationSec,
            )

            onProgress(1.0f)
            return AnalyzedBeatmap(durationSec = actualDurationSec, notes = notes)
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

        var samplesPerFrame: Int = (sampleRate * FRAME_MS / 1000).coerceAtLeast(128)
        var maxSamples: Long = (MAX_ANALYZE_SEC * sampleRate).toLong()
        var totalDecodedSamples: Long = 0L

        private var lpAlpha: Float = computeLpAlpha(sampleRate)
        private var lpState: Float = 0f
        private var frameCount: Int = 0
        private var bassSqSum: Double = 0.0
        private var midSqSum: Double = 0.0

        private fun computeLpAlpha(sr: Int): Float {
            val dt = 1.0 / sr
            val rc = 1.0 / (2.0 * PI * 220.0)
            return (dt / (rc + dt)).toFloat()
        }

        fun updateFormat(outFmt: MediaFormat) {
            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                samplesPerFrame = (sampleRate * FRAME_MS / 1000).coerceAtLeast(128)
                lpAlpha = computeLpAlpha(sampleRate)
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

                lpState += lpAlpha * (mono - lpState)
                val bass = lpState
                val mid = mono - lpState

                bassSqSum += (bass * bass).toDouble()
                midSqSum += (mid * mid).toDouble()
                frameCount++
                totalDecodedSamples++

                if (frameCount >= samplesPerFrame) {
                    bassEnergies.add(sqrt(bassSqSum / frameCount).toFloat())
                    midEnergies.add(sqrt(midSqSum / frameCount).toFloat())
                    bassSqSum = 0.0
                    midSqSum = 0.0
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
            } catch (_: IllegalStateException) {
            }
            codec.release()
        }
    }

    private fun createAudioDecoder(format: MediaFormat, mime: String): MediaCodec {
        val codecName = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        } catch (_: Exception) {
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

    private fun extractNotes(
        bass: List<Float>,
        mid: List<Float>,
        difficulty: Difficulty,
        durationSec: Float,
    ): List<TimedBeatNote> {
        val n = bass.size
        if (n < 10) return emptyList()

        val flux = FloatArray(n)
        var maxEnergy = 0.0001f
        for (i in 0 until n) {
            val e = bass[i] + mid[i]
            if (e > maxEnergy) maxEnergy = e
        }

        for (i in 1 until n) {
            val dBass = max(0f, bass[i] - bass[i - 1])
            val dMid = max(0f, mid[i] - mid[i - 1])
            flux[i] = (dBass * 1.45f + dMid * 1.0f) / maxEnergy
        }

        val halfWin = 25
        val sensitivity = when (difficulty) {
            Difficulty.EASY -> 1.62f
            Difficulty.MEDIUM -> 1.34f
            Difficulty.HARD -> 1.14f
            Difficulty.ENDLESS -> 1.32f
        }
        val minGapFrames = when (difficulty) {
            Difficulty.EASY -> 18     // ~360 ms
            Difficulty.MEDIUM -> 12   // ~240 ms
            Difficulty.HARD -> 8      // ~160 ms
            Difficulty.ENDLESS -> 12
        }
        val noiseFloor = 0.036f
        val startFrame = (MIN_FIRST_NOTE_SEC * 1000f / FRAME_MS).toInt().coerceAtLeast(2)

        val prefixSum = FloatArray(n + 1)
        for (i in 0 until n) prefixSum[i + 1] = prefixSum[i] + flux[i]

        val rawPeaks = ArrayList<Int>(n / 12)
        var lastPeak = -minGapFrames

        for (i in startFrame until n - 2) {
            val cur = flux[i]
            if (cur <= noiseFloor) continue
            if (cur < flux[i - 1] || cur < flux[i + 1]) continue

            val winStart = (i - halfWin).coerceAtLeast(0)
            val winEnd = (i + halfWin + 1).coerceAtMost(n)
            val localMean = (prefixSum[winEnd] - prefixSum[winStart]) / (winEnd - winStart)
            val threshold = localMean * sensitivity + noiseFloor

            if (cur >= threshold && (i - lastPeak) >= minGapFrames) {
                rawPeaks.add(i)
                lastPeak = i
            }
        }

        if (rawPeaks.size < 8 && durationSec > 3f) {
            val stepFrames = (minGapFrames * 2).coerceAtLeast(18)
            var f = startFrame
            while (f < n - 10) {
                if ((bass[f] + mid[f]) / maxEnergy > 0.08f) {
                    rawPeaks.add(f)
                }
                f += stepFrames
            }
        }

        val result = ArrayList<TimedBeatNote>(rawPeaks.size)
        var lastLane = -1

        for (pIdx in rawPeaks.indices) {
            val frame = rawPeaks[pIdx]
            val timeSec = frame * (FRAME_MS / 1000f)
            val nextTimeSec = if (pIdx + 1 < rawPeaks.size) {
                rawPeaks[pIdx + 1] * (FRAME_MS / 1000f)
            } else {
                durationSec
            }
            val gapToNext = nextTimeSec - timeSec

            var holdDuration = 0f
            if (gapToNext >= 0.65f) {
                val onsetEnergy = (bass[frame] + mid[frame]).coerceAtLeast(0.001f)
                var sustainedFrames = 0
                val maxCheck = ((gapToNext - 0.18f) / (FRAME_MS / 1000f)).toInt().coerceAtMost(50)
                for (k in 1..maxCheck) {
                    if (frame + k >= n) break
                    val e = bass[frame + k] + mid[frame + k]
                    if (e >= onsetEnergy * 0.42f) {
                        sustainedFrames++
                    } else {
                        break
                    }
                }
                val dur = sustainedFrames * (FRAME_MS / 1000f)
                if (dur >= 0.40f) {
                    holdDuration = dur.coerceAtMost(1.0f)
                }
            }

            val bassRatio = bass[frame] / (bass[frame] + mid[frame] + 0.0001f)
            val preferredLane = when {
                bassRatio > 0.62f -> 0
                bassRatio > 0.48f -> 1
                bassRatio > 0.34f -> 2
                else -> 3
            }
            val lane = if (preferredLane != lastLane) {
                preferredLane
            } else {
                val shift = if ((frame + pIdx) % 2 == 0) 1 else 3
                (preferredLane + shift) % 4
            }
            lastLane = lane

            result.add(
                TimedBeatNote(
                    timeSec = timeSec,
                    durationSec = holdDuration,
                    lane = lane,
                )
            )
        }

        return result
    }
}
