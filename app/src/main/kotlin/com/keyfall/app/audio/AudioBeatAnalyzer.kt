package com.keyfall.app.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class TimedBeatNote(
    val timeSec: Float,
    val durationSec: Float = 0f, // >= 0.38f renders as a hold (long) tile
    val lane: Int = 0,
    val holdPath: List<HoldNode> = emptyList(),
    val isChord: Boolean = false,
    val chordLane: Int = -1,
    val isAccompaniment: Boolean = false,
) {
    val isLong: Boolean get() = durationSec >= 0.38f
    val hasSlant: Boolean get() = holdPath.size >= 2 && holdPath.any { it.lane != holdPath.first().lane }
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
 * - 3-band energy separation (bass < 220 Hz, mid 220..2200 Hz, high > 2200 Hz).
 */
object AudioBeatAnalyzer {

    private const val FRAME_MS = 20 // 50 frames per second
    private const val MAX_ANALYZE_SEC = 420f
    private const val MIN_FIRST_NOTE_SEC = 0.22f
    private const val BASS_CUTOFF_HZ = 220.0
    private const val MID_CUTOFF_HZ = 2200.0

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

            val notes = extractNotesFromBandEnergies(
                bass = accumulator.bassEnergies,
                mid = accumulator.midEnergies,
                high = accumulator.highEnergies,
                difficulty = difficulty,
                durationSec = actualDurationSec,
                frameMs = FRAME_MS,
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
        val highEnergies = ArrayList<Float>(10_000)

        var samplesPerFrame: Int = (sampleRate * FRAME_MS / 1000).coerceAtLeast(128)
        var maxSamples: Long = (MAX_ANALYZE_SEC * sampleRate).toLong()
        var totalDecodedSamples: Long = 0L

        private var lpBassAlpha: Float = computeLpAlpha(sampleRate, BASS_CUTOFF_HZ)
        private var lpMidAlpha: Float = computeLpAlpha(sampleRate, MID_CUTOFF_HZ)
        private var lpBassState: Float = 0f
        private var lpMidState: Float = 0f
        private var frameCount: Int = 0
        private var bassSqSum: Double = 0.0
        private var midSqSum: Double = 0.0
        private var highSqSum: Double = 0.0

        private fun computeLpAlpha(sr: Int, cutoffHz: Double): Float {
            val dt = 1.0 / sr.coerceAtLeast(1)
            val rc = 1.0 / (2.0 * PI * cutoffHz)
            return (dt / (rc + dt)).toFloat()
        }

        fun updateFormat(outFmt: MediaFormat) {
            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                samplesPerFrame = (sampleRate * FRAME_MS / 1000).coerceAtLeast(128)
                lpBassAlpha = computeLpAlpha(sampleRate, BASS_CUTOFF_HZ)
                lpMidAlpha = computeLpAlpha(sampleRate, MID_CUTOFF_HZ)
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

                lpBassState += lpBassAlpha * (mono - lpBassState)
                lpMidState += lpMidAlpha * (mono - lpMidState)
                val bass = lpBassState
                val mid = lpMidState - lpBassState
                val high = mono - lpMidState

                bassSqSum += (bass * bass).toDouble()
                midSqSum += (mid * mid).toDouble()
                highSqSum += (high * high).toDouble()
                frameCount++
                totalDecodedSamples++

                if (frameCount >= samplesPerFrame) {
                    bassEnergies.add(sqrt(bassSqSum / frameCount).toFloat())
                    midEnergies.add(sqrt(midSqSum / frameCount).toFloat())
                    highEnergies.add(sqrt(highSqSum / frameCount).toFloat())
                    bassSqSum = 0.0
                    midSqSum = 0.0
                    highSqSum = 0.0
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

    /**
     * Pure-Kotlin beatmap extraction seam from 3-band per-frame RMS energies.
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
    ): List<TimedBeatNote> {
        val n = minOf(bass.size, mid.size, high.size)
        if (n < 10) return emptyList()

        val safeFrameMs = frameMs.coerceAtLeast(1)
        val frameSec = safeFrameMs / 1000f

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

        val rawPeaks = ArrayList<Int>(n / 10)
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

        // Quiet/ambient fallback grid so low-dynamic audio still yields playable notes
        if (rawPeaks.size < 8 && durationSec > 3f) {
            val stepFrames = (minGapFrames * 2).coerceAtLeast(18)
            var f = startFrame
            while (f < n - 10) {
                val totalE = bass[f] + mid[f] + high[f]
                if (totalE / maxEnergy > 0.08f && rawPeaks.none { abs(it - f) < minGapFrames }) {
                    rawPeaks.add(f)
                }
                f += stepFrames
            }
            rawPeaks.sort()
        }

        if (rawPeaks.isEmpty()) return emptyList()

        // Adaptive quantile lane mapping based on spectral brightness
        val brightness = FloatArray(rawPeaks.size)
        for (pIdx in rawPeaks.indices) {
            val frame = rawPeaks[pIdx]
            val totalE = bass[frame] + mid[frame] + high[frame] + 0.0001f
            brightness[pIdx] = (mid[frame] + high[frame]) / totalE
        }
        val sortedBright = brightness.sortedArray()
        val q25 = sortedBright[(sortedBright.size * 0.25f).toInt().coerceIn(0, sortedBright.lastIndex)]
        val q50 = sortedBright[(sortedBright.size * 0.50f).toInt().coerceIn(0, sortedBright.lastIndex)]
        val q75 = sortedBright[(sortedBright.size * 0.75f).toInt().coerceIn(0, sortedBright.lastIndex)]
        val hasBrightSpread = (q75 - q25) >= 0.008f

        val preferredLanes = IntArray(rawPeaks.size) { pIdx ->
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

        val rawNotes = ArrayList<TimedBeatNote>(rawPeaks.size)
        val absorbed = BooleanArray(rawPeaks.size)
        val maxHoldCheckFrames = (1.40f / frameSec).toInt().coerceAtLeast(20)
        val minInnerTapGapSec = maxOf(0.24f, minGapFrames * frameSec)

        for (pIdx in rawPeaks.indices) {
            if (absorbed[pIdx]) continue

            val frame = rawPeaks[pIdx]
            val timeSec = frame * frameSec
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
                .coerceAtMost(durationSec - 0.12f)
            var holdDuration = candidateHoldEnd - timeSec

            if (holdDuration >= 0.40f) {
                val innerAccIndices = ArrayList<Int>(3)
                var lastAccTime = timeSec

                for (qIdx in (pIdx + 1) until rawPeaks.size) {
                    val qFrame = rawPeaks[qIdx]
                    val qTime = qFrame * frameSec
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
                val validAcc = innerAccIndices.filter { rawPeaks[it] * frameSec <= clampedHoldEnd - 0.16f }

                if (holdDuration >= 0.40f) {
                    rawNotes.add(
                        TimedBeatNote(
                            timeSec = timeSec,
                            durationSec = holdDuration,
                            lane = preferredLanes[pIdx],
                        )
                    )
                    for (qIdx in validAcc) {
                        absorbed[qIdx] = true
                        rawNotes.add(
                            TimedBeatNote(
                                timeSec = rawPeaks[qIdx] * frameSec,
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
                        )
                    )
                }
            } else {
                rawNotes.add(
                    TimedBeatNote(
                        timeSec = timeSec,
                        durationSec = 0f,
                        lane = preferredLanes[pIdx],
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
