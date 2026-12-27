package com.keyfall.app.mir

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import com.keyfall.app.util.AppLog
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Metadata summary returned after streaming an audio file to mono float PCM.
 */
data class DecodedStreamInfo(
    val sampleRate: Int,
    val totalSamples: Long,
    val durationSec: Float,
    val mimeType: String,
    val decoderName: String,
    val sourceChannels: Int = 1,
)

/**
 * Multi-format O(1)-memory streaming mono float PCM decoder for Keyfall v2.0.
 *
 * Routing strategy:
 * - **WAV (RIFF/WAVE PCM 8/16/24/32-bit LE & 32-bit IEEE float):** Pure-JVM streaming reader
 *   with zero Android API dependency ([decodeWavStream]). Non-PCM compressed RIFF WAV formats
 *   fall back to [MediaCodec].
 * - **MP3:** Native `lieff/minimp3` via [NativeDspBridge] (batched in [CHUNK_SAMPLES] chunks,
 *   unclipped float guarded to `[-4f, 4f]` for NaN/Inf safety only), falling back seamlessly to
 *   batched [MediaCodec] when the native library is unavailable or cannot open the stream.
 * - **FLAC / AAC / M4A / OGG / Opus:** [MediaCodec] with priority lookup for Android 17+
 *   in-process memory-safe decoders (`c2.android.inproc.*`), `KEY_PCM_ENCODING = ENCODING_PCM_FLOAT`
 *   for FLAC (preserving 24-bit dynamic range), `KEY_MAX_INPUT_SIZE = 512 KB`, and aggressive
 *   multi-packet input batching (up to 64 packets) on self-framing streams (`audio/mpeg`,
 *   `audio/flac`) running on software/in-process decoders. `audio/flac` is NEVER routed to the
 *   raw PCM extractor branch.
 */
object AudioStreamDecoder {

    private const val TAG = "AudioStreamDecoder"

    /** Output mono float chunk size (16,384 floats = 64 KB; >=14 MP3 frames per native call). */
    const val CHUNK_SAMPLES = 16_384

    private const val WAV_READ_BUFFER_BYTES = 64 * 1024
    private const val RAW_READ_BUFFER_BYTES = 256 * 1024
    private const val MAX_INPUT_BATCH_BYTES = 512 * 1024
    private const val MAX_INPUT_BATCH_PACKETS = 64
    private const val MAX_CONSECUTIVE_EMPTY_SAMPLES = 64
    private const val MAX_EOS_IDLE_POLLS = 500
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val DEQUEUE_OUTPUT_BUSY_WAIT_US = 5_000L
    private const val MAX_WAV_BLOCK_ALIGN = 65_536
    private const val MAX_VALID_FLOAT = 4f
    private const val MIN_VALID_FLOAT = -4f

    private const val WAVE_FORMAT_PCM = 1
    private const val WAVE_FORMAT_IEEE_FLOAT = 3
    private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

    private const val INPROC_FLAC_DECODER = "c2.android.inproc.flac.decoder"
    private const val INPROC_MP3_DECODER = "c2.android.inproc.mp3.decoder"
    private const val INPROC_AAC_DECODER = "c2.android.inproc.aac.decoder"
    private const val INPROC_OPUS_DECODER = "c2.android.inproc.opus.decoder"

    // Windows KSDATAFORMAT_SUBTYPE tail bytes 4..15: 0000-0010-8000-00aa00389b71 (Data2/Data3 LE)
    private val EXTENSIBLE_GUID_TAIL = byteArrayOf(
        0x00, 0x00,
        0x10, 0x00,
        0x80.toByte(), 0x00,
        0x00, 0xAA.toByte(), 0x00, 0x38, 0x9B.toByte(), 0x71,
    )

    private enum class ContainerKind {
        WAV,
        FLAC,
        OGG,
        MP4,
        MP3,
        AAC,
        UNKNOWN,
    }

    private enum class SampleFormat(val bytesPerSample: Int) {
        PCM_U8(1),
        PCM_S16LE(2),
        PCM_S24LE(3),
        PCM_S32LE(4),
        PCM_F32LE(4),
    }

    private data class WavHeaderInfo(
        val sampleRate: Int,
        val channels: Int,
        val sampleFormat: SampleFormat,
        val blockAlign: Int,
        val dataOffset: Long,
        val dataBytes: Long,
    ) {
        val totalFrames: Long
            get() = if (blockAlign > 0) dataBytes / blockAlign else 0L

        val durationSec: Float
            get() = if (sampleRate > 0) (totalFrames.toDouble() / sampleRate).toFloat() else 0f
    }

    private class UnsupportedWavFormatException(message: String) : IllegalArgumentException(message)

    /**
     * Fast metadata probe returning the full track `(durationSec, sampleRate)` without decoding
     * PCM samples. Uses pure-JVM RIFF parsing for WAV and `MediaExtractor` headers for other formats.
     */
    fun decodeDurationAndSampleRate(file: File): Pair<Float, Int> {
        require(file.exists() && file.isFile) { "Audio file does not exist: ${file.absolutePath}" }

        if (sniffContainer(file) == ContainerKind.WAV) {
            try {
                val wav = RandomAccessFile(file, "r").use { raf -> parseWavHeader(raf, file.length()) }
                return wav.durationSec.coerceAtLeast(0f) to wav.sampleRate
            } catch (e: UnsupportedWavFormatException) {
                AppLog.w(TAG, "Unsupported PCM WAV variant for probe on ${file.name}, falling back to MediaExtractor", e)
            }
        }

        var durationSec = 0f
        var sampleRate = 0
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val (_, format) = findFirstAudioTrack(extractor)
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(0)
            }
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                if (durationUs > 0L) {
                    durationSec = (durationUs / 1_000_000.0).toFloat()
                }
            }
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (sampleRate <= 0 && mime.equals(MediaFormat.MIMETYPE_AUDIO_MPEG, ignoreCase = true)) {
                sampleRate = probeMp3SampleRateNative(file)
            }
        } finally {
            extractor.release()
        }
        return durationSec.coerceAtLeast(0f) to sampleRate.coerceAtLeast(0)
    }

    /**
     * Streams decoded mono float PCM from [file] using fixed-size O(1) buffers.
     *
     * The `samples` array passed to [onChunk] is reused across callbacks; consumers must process
     * or copy `samples[0 until count]` before returning.
     *
     * Float output is sanitized against NaN/Inf and clamped to `[-4f, 4f]` without hard-clipping
     * valid >0 dBFS peaks prior to DSP processing.
     */
    fun decodeStream(
        file: File,
        maxSeconds: Float = KfMirData.MAX_ANALYZE_SEC,
        onProgress: (Float) -> Unit = {},
        onChunk: (FloatArray, Int, Int) -> Unit,
    ): DecodedStreamInfo {
        require(file.exists() && file.isFile) { "Audio file does not exist: ${file.absolutePath}" }

        val container = sniffContainer(file)
        if (container == ContainerKind.WAV) {
            try {
                return decodeWavStream(file, maxSeconds, onProgress, onChunk)
            } catch (e: UnsupportedWavFormatException) {
                AppLog.w(TAG, "Falling back to MediaCodec for non-PCM WAV ${file.name}: ${e.message}")
            }
        }

        if (container == ContainerKind.MP3) {
            val nativeInfo = tryDecodeMp3Native(file, maxSeconds, onProgress, onChunk)
            if (nativeInfo != null) {
                return nativeInfo
            }
        }

        return decodeWithMediaExtractor(file, maxSeconds, onProgress, onChunk)
    }

    /**
     * Pure-JVM streaming RIFF/WAVE mono float PCM decoder with zero Android API dependency.
     * Supports 8-bit unsigned, 16-bit signed LE, 24-bit packed signed LE, 32-bit signed LE,
     * and 32-bit IEEE float PCM (including `WAVE_FORMAT_EXTENSIBLE`).
     */
    fun decodeWavStream(
        file: File,
        maxSeconds: Float = KfMirData.MAX_ANALYZE_SEC,
        onProgress: (Float) -> Unit = {},
        onChunk: (FloatArray, Int, Int) -> Unit,
    ): DecodedStreamInfo {
        require(file.exists() && file.isFile) { "WAV file does not exist: ${file.absolutePath}" }

        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            val header = parseWavHeader(raf, fileLen)
            val maxSamples = computeMaxSamples(maxSeconds, header.sampleRate)
            if (maxSamples == 0L || header.totalFrames == 0L) {
                onProgress(1f)
                return DecodedStreamInfo(
                    sampleRate = header.sampleRate,
                    totalSamples = 0L,
                    durationSec = 0f,
                    mimeType = "audio/raw",
                    decoderName = "jvm-wav",
                    sourceChannels = header.channels,
                )
            }

            val expectedSamples = minOf(header.totalFrames, maxSamples)
            val blockAlign = header.blockAlign
            val channels = header.channels
            val invChannels = 1f / channels
            val bytesPerSample = header.sampleFormat.bytesPerSample
            val sampleFormat = header.sampleFormat

            val readBufSize = maxOf(WAV_READ_BUFFER_BYTES, blockAlign * 16)
            val readBuf = ByteArray(readBufSize)
            val chunkBuf = FloatArray(CHUNK_SAMPLES)
            var chunkPos = 0
            var totalSamples = 0L
            var remainingBytes = header.dataBytes
            var carryBytes = 0
            var lastReportedPct = -1

            raf.seek(header.dataOffset)

            while (totalSamples < maxSamples && (remainingBytes > 0L || carryBytes >= blockAlign)) {
                if (remainingBytes > 0L && carryBytes < readBuf.size) {
                    val toRead = minOf((readBuf.size - carryBytes).toLong(), remainingBytes).toInt()
                    val nRead = raf.read(readBuf, carryBytes, toRead)
                    if (nRead <= 0) {
                        remainingBytes = 0L
                    } else {
                        carryBytes += nRead
                        remainingBytes -= nRead
                    }
                }

                val consumableFrames = carryBytes / blockAlign
                if (consumableFrames <= 0) {
                    if (remainingBytes <= 0L) break
                    continue
                }

                var byteOffset = 0
                val framesToDecode = minOf(consumableFrames.toLong(), maxSamples - totalSamples).toInt()
                for (f in 0 until framesToDecode) {
                    var mono = 0f
                    if (channels == 1) {
                        mono = readSampleFromBytes(readBuf, byteOffset, sampleFormat)
                    } else {
                        var chOffset = byteOffset
                        for (c in 0 until channels) {
                            mono += readSampleFromBytes(readBuf, chOffset, sampleFormat)
                            chOffset += bytesPerSample
                        }
                        mono *= invChannels
                    }
                    byteOffset += blockAlign

                    chunkBuf[chunkPos++] = mono
                    totalSamples++

                    if (chunkPos == CHUNK_SAMPLES) {
                        onChunk(chunkBuf, chunkPos, header.sampleRate)
                        chunkPos = 0
                        if (expectedSamples > 0L) {
                            val pct = ((totalSamples * 100L) / expectedSamples).toInt().coerceIn(0, 99)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct / 100f)
                            }
                        }
                    }
                }

                val leftover = carryBytes - framesToDecode * blockAlign
                if (leftover > 0) {
                    System.arraycopy(readBuf, framesToDecode * blockAlign, readBuf, 0, leftover)
                }
                carryBytes = leftover
            }

            if (chunkPos > 0) {
                onChunk(chunkBuf, chunkPos, header.sampleRate)
            }
            onProgress(1f)

            val durationSec = (totalSamples.toDouble() / header.sampleRate).toFloat()
            return DecodedStreamInfo(
                sampleRate = header.sampleRate,
                totalSamples = totalSamples,
                durationSec = durationSec,
                mimeType = "audio/raw",
                decoderName = "jvm-wav",
                sourceChannels = channels,
            )
        }
    }

    private fun tryDecodeMp3Native(
        file: File,
        maxSeconds: Float,
        onProgress: (Float) -> Unit,
        onChunk: (FloatArray, Int, Int) -> Unit,
    ): DecodedStreamInfo? {
        val available = try {
            NativeDspBridge.isAvailable
        } catch (_: LinkageError) {
            false
        } catch (_: RuntimeException) {
            false
        }
        if (!available) return null

        val handle = try {
            NativeDspBridge.openMp3Decoder(file.absolutePath)
        } catch (e: LinkageError) {
            AppLog.w(TAG, "NativeDspBridge.openMp3Decoder linkage error; falling back to MediaCodec", e)
            return null
        } catch (e: RuntimeException) {
            AppLog.w(TAG, "NativeDspBridge.openMp3Decoder failed; falling back to MediaCodec", e)
            return null
        }
        if (handle == 0L) {
            AppLog.w(TAG, "minimp3 could not open ${file.name}; falling back to MediaCodec")
            return null
        }

        val expectedDurationUs = probeDurationUsSafe(file)
        val chunkBuf = FloatArray(CHUNK_SAMPLES)
        var sampleRate = 0
        var maxSamples = -1L
        var expectedSamples = 0L
        var totalSamples = 0L
        var lastReportedPct = -1

        try {
            sampleRate = try {
                NativeDspBridge.getMp3SampleRate(handle)
            } catch (e: LinkageError) {
                AppLog.w(TAG, "NativeDspBridge.getMp3SampleRate failed; falling back to MediaCodec", e)
                return null
            } catch (e: RuntimeException) {
                AppLog.w(TAG, "NativeDspBridge.getMp3SampleRate failed; falling back to MediaCodec", e)
                return null
            }

            if (sampleRate > 0) {
                maxSamples = computeMaxSamples(maxSeconds, sampleRate)
                if (maxSamples == 0L) {
                    onProgress(1f)
                    return DecodedStreamInfo(
                        sampleRate = sampleRate,
                        totalSamples = 0L,
                        durationSec = 0f,
                        mimeType = "audio/mpeg",
                        decoderName = "minimp3",
                        sourceChannels = 1,
                    )
                }
                expectedSamples = computeExpectedSamples(expectedDurationUs, sampleRate, maxSamples)
            }

            while (true) {
                val maxToRead = if (maxSamples >= 0L) {
                    val remaining = maxSamples - totalSamples
                    if (remaining <= 0L) break
                    minOf(chunkBuf.size.toLong(), remaining).toInt()
                } else {
                    chunkBuf.size
                }

                val readCount = try {
                    NativeDspBridge.readMp3Samples(handle, chunkBuf, maxToRead)
                } catch (e: LinkageError) {
                    if (totalSamples == 0L) {
                        AppLog.w(TAG, "minimp3 read linkage error on ${file.name}; falling back to MediaCodec", e)
                        return null
                    }
                    throw e
                } catch (e: RuntimeException) {
                    if (totalSamples == 0L) {
                        AppLog.w(TAG, "minimp3 read error on ${file.name}; falling back to MediaCodec", e)
                        return null
                    }
                    throw e
                }

                if (readCount < 0) {
                    if (totalSamples == 0L) {
                        AppLog.w(TAG, "minimp3 returned $readCount on ${file.name}; falling back to MediaCodec")
                        return null
                    }
                    AppLog.w(TAG, "minimp3 returned $readCount after $totalSamples samples on ${file.name}; ending stream")
                    break
                }
                if (readCount == 0) {
                    break
                }

                if (sampleRate <= 0) {
                    sampleRate = try {
                        NativeDspBridge.getMp3SampleRate(handle)
                    } catch (e: LinkageError) {
                        AppLog.w(TAG, "minimp3 sample rate query failed on ${file.name}; falling back to MediaCodec", e)
                        return null
                    }
                    if (sampleRate <= 0) {
                        AppLog.w(TAG, "minimp3 reported invalid sampleRate=$sampleRate on ${file.name}; falling back to MediaCodec")
                        return null
                    }
                    maxSamples = computeMaxSamples(maxSeconds, sampleRate)
                    if (maxSamples == 0L) {
                        onProgress(1f)
                        return DecodedStreamInfo(
                            sampleRate = sampleRate,
                            totalSamples = 0L,
                            durationSec = 0f,
                            mimeType = "audio/mpeg",
                            decoderName = "minimp3",
                            sourceChannels = 1,
                        )
                    }
                    expectedSamples = computeExpectedSamples(expectedDurationUs, sampleRate, maxSamples)
                }

                val clampedCount = minOf(readCount.toLong(), (maxSamples - totalSamples).coerceAtLeast(0L)).toInt()
                if (clampedCount <= 0) break

                sanitizeChunkInPlace(chunkBuf, clampedCount)
                onChunk(chunkBuf, clampedCount, sampleRate)
                totalSamples += clampedCount

                if (expectedSamples > 0L) {
                    val pct = ((totalSamples * 100L) / expectedSamples).toInt().coerceIn(0, 99)
                    if (pct != lastReportedPct) {
                        lastReportedPct = pct
                        onProgress(pct / 100f)
                    }
                }
            }
        } finally {
            try {
                NativeDspBridge.closeMp3Decoder(handle)
            } catch (e: LinkageError) {
                AppLog.w(TAG, "minimp3 close linkage error", e)
            } catch (e: RuntimeException) {
                AppLog.w(TAG, "minimp3 close error", e)
            }
        }

        if (totalSamples == 0L || sampleRate <= 0) {
            AppLog.w(TAG, "minimp3 decoded 0 samples for ${file.name}; falling back to MediaCodec")
            return null
        }

        onProgress(1f)
        return DecodedStreamInfo(
            sampleRate = sampleRate,
            totalSamples = totalSamples,
            durationSec = (totalSamples.toDouble() / sampleRate).toFloat(),
            mimeType = "audio/mpeg",
            decoderName = "minimp3",
            sourceChannels = 1,
        )
    }

    private fun decodeWithMediaExtractor(
        file: File,
        maxSeconds: Float,
        onProgress: (Float) -> Unit,
        onChunk: (FloatArray, Int, Int) -> Unit,
    ): DecodedStreamInfo {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val (trackIndex, format) = findFirstAudioTrack(extractor)
            extractor.selectTrack(trackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)
                ?: throw IllegalArgumentException("Audio track missing MIME type in ${file.name}")
            val sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            } else {
                44_100
            }
            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else {
                1
            }
            val pcmEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            } else {
                0L
            }

            val isFlac = mime.equals(MediaFormat.MIMETYPE_AUDIO_FLAC, ignoreCase = true) ||
                mime.equals("audio/x-flac", ignoreCase = true)
            // CRITICAL v2.0 fix: NEVER route audio/flac to the raw PCM extractor branch!
            val isRawPcm = mime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true) && !isFlac

            val accumulator = MonoChunkAccumulator(
                sampleRate = sampleRate,
                channels = channels,
                sampleFormat = androidEncodingToSampleFormat(pcmEncoding),
                maxSeconds = maxSeconds,
                onChunk = onChunk,
            )

            val decoderName = if (accumulator.reachedMaxSamples) {
                "skipped-max-seconds"
            } else if (isRawPcm) {
                decodeRawFromExtractor(extractor, durationUs, maxSeconds, accumulator, onProgress)
                "extractor-raw"
            } else {
                decodeViaMediaCodec(
                    extractor = extractor,
                    trackIndex = trackIndex,
                    mime = mime,
                    isFlac = isFlac,
                    durationUs = durationUs,
                    maxSeconds = maxSeconds,
                    accumulator = accumulator,
                    onProgress = onProgress,
                )
            }

            accumulator.flush()
            onProgress(1f)

            val finalRate = accumulator.sampleRate.coerceAtLeast(1)
            return DecodedStreamInfo(
                sampleRate = finalRate,
                totalSamples = accumulator.totalSamples,
                durationSec = (accumulator.totalSamples.toDouble() / finalRate).toFloat(),
                mimeType = mime,
                decoderName = decoderName,
                sourceChannels = accumulator.channels,
            )
        } finally {
            extractor.release()
        }
    }

    private fun decodeRawFromExtractor(
        extractor: MediaExtractor,
        durationUs: Long,
        maxSeconds: Float,
        accumulator: MonoChunkAccumulator,
        onProgress: (Float) -> Unit,
    ) {
        val rawBuf = ByteBuffer.allocateDirect(RAW_READ_BUFFER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val targetDurationUs = computeTargetDurationUs(durationUs, maxSeconds)
        var lastReportedPct = -1

        while (!accumulator.reachedMaxSamples) {
            rawBuf.clear()
            val sampleSize = extractor.readSampleData(rawBuf, 0)
            if (sampleSize < 0) break
            if (sampleSize > 0) {
                accumulator.feedPcmBytes(rawBuf, 0, sampleSize)
            }
            val pts = extractor.sampleTime
            if (targetDurationUs > 0L && pts >= 0L) {
                val pct = ((pts * 100L) / targetDurationUs).toInt().coerceIn(0, 99)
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
        trackIndex: Int,
        mime: String,
        isFlac: Boolean,
        durationUs: Long,
        maxSeconds: Float,
        accumulator: MonoChunkAccumulator,
        onProgress: (Float) -> Unit,
    ): String {
        val isMp3 = mime.equals(MediaFormat.MIMETYPE_AUDIO_MPEG, ignoreCase = true)
        val (codec, resolvedName) = createAndStartDecoder(extractor, trackIndex, mime, isFlac)
        try {
            // Apply initial output format immediately when available (some codecs report it before first buffer).
            try {
                accumulator.updateFromMediaFormat(codec.outputFormat)
            } catch (_: IllegalStateException) {
                // Output format will arrive via INFO_OUTPUT_FORMAT_CHANGED.
            }

            // Self-framing codecs (MP3, FLAC) on software/inproc decoders safely decode flat-batched packets.
            // Packet-delimited formats (Opus, Vorbis, raw MP4-AAC) require exact per-packet boundaries.
            val canPackFlatBatch = (isMp3 || isFlac) && isKnownSoftwareCodec(codec, resolvedName)
            val targetDurationUs = computeTargetDurationUs(durationUs, maxSeconds)
            val bufferInfo = MediaCodec.BufferInfo()
            var legacyStagingBuf: ByteBuffer? = null
            var legacyPendingSize = 0
            var legacyPendingPts = 0L

            var extractorEos = false
            var inputDone = false
            var outputDone = false
            var lastReportedPct = -1
            var eosIdlePolls = 0

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        if (inBuf == null) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                            extractorEos = true
                        } else if (canPackFlatBatch) {
                            inBuf.clear()
                            val capacity = inBuf.capacity()
                            var writeOffset = 0
                            var packetCount = 0
                            var batchPts = 0L
                            var zeroReads = 0

                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                while (packetCount < MAX_INPUT_BATCH_PACKETS && writeOffset < capacity && !extractorEos) {
                                    val nextSize = extractor.sampleSize
                                    if (nextSize < 0L) {
                                        extractorEos = true
                                        break
                                    }
                                    if (nextSize == 0L) {
                                        zeroReads++
                                        if (!extractor.advance() || zeroReads > MAX_CONSECUTIVE_EMPTY_SAMPLES) {
                                            extractorEos = true
                                            break
                                        }
                                        continue
                                    }
                                    zeroReads = 0
                                    val remainingCap = (capacity - writeOffset).toLong()
                                    if (packetCount > 0 && nextSize > remainingCap) {
                                        break
                                    }
                                    if (nextSize > remainingCap) {
                                        AppLog.w(TAG, "Skipping oversized $mime packet ($nextSize B > $capacity B buffer)")
                                        if (!extractor.advance()) {
                                            extractorEos = true
                                            break
                                        }
                                        continue
                                    }
                                    if (packetCount == 0) {
                                        batchPts = extractor.sampleTime.coerceAtLeast(0L)
                                    }
                                    inBuf.limit(capacity)
                                    inBuf.position(writeOffset)
                                    val read = extractor.readSampleData(inBuf, writeOffset)
                                    if (read < 0) {
                                        extractorEos = true
                                        break
                                    }
                                    if (read == 0) {
                                        zeroReads++
                                        if (!extractor.advance() || zeroReads > MAX_CONSECUTIVE_EMPTY_SAMPLES) {
                                            extractorEos = true
                                            break
                                        }
                                        continue
                                    }
                                    writeOffset += read
                                    packetCount++
                                    if (!extractor.advance()) {
                                        extractorEos = true
                                        break
                                    }
                                }
                            } else {
                                // API 26-27 compatibility: MediaExtractor.sampleSize requires API 28+.
                                val staging = legacyStagingBuf ?: ByteBuffer.allocateDirect(
                                    minOf(capacity, MAX_INPUT_BATCH_BYTES).coerceAtLeast(16 * 1024)
                                ).also { legacyStagingBuf = it }

                                if (legacyPendingSize > 0) {
                                    if (legacyPendingSize <= capacity) {
                                        staging.position(0)
                                        staging.limit(legacyPendingSize)
                                        inBuf.limit(capacity)
                                        inBuf.position(0)
                                        inBuf.put(staging)
                                        writeOffset = legacyPendingSize
                                        batchPts = legacyPendingPts
                                        packetCount = 1
                                    } else {
                                        AppLog.w(TAG, "Skipping oversized $mime packet ($legacyPendingSize B > $capacity B buffer)")
                                    }
                                    staging.clear()
                                    legacyPendingSize = 0
                                }

                                while (packetCount < MAX_INPUT_BATCH_PACKETS && writeOffset < capacity && !extractorEos) {
                                    staging.clear()
                                    val read = extractor.readSampleData(staging, 0)
                                    if (read < 0) {
                                        extractorEos = true
                                        break
                                    }
                                    if (read == 0) {
                                        zeroReads++
                                        if (!extractor.advance() || zeroReads > MAX_CONSECUTIVE_EMPTY_SAMPLES) {
                                            extractorEos = true
                                            break
                                        }
                                        continue
                                    }
                                    zeroReads = 0
                                    val pts = extractor.sampleTime.coerceAtLeast(0L)
                                    if (!extractor.advance()) {
                                        extractorEos = true
                                    }
                                    val remainingCap = capacity - writeOffset
                                    if (read <= remainingCap) {
                                        if (packetCount == 0) {
                                            batchPts = pts
                                        }
                                        staging.position(0)
                                        staging.limit(read)
                                        inBuf.limit(capacity)
                                        inBuf.position(writeOffset)
                                        inBuf.put(staging)
                                        writeOffset += read
                                        packetCount++
                                    } else if (packetCount == 0) {
                                        AppLog.w(TAG, "Skipping oversized $mime packet ($read B > $capacity B buffer)")
                                    } else {
                                        legacyPendingSize = read
                                        legacyPendingPts = pts
                                        break
                                    }
                                }
                                staging.clear()
                            }

                            if (writeOffset == 0) {
                                // EOS or exhausted empty input packets: terminate input cleanly to prevent spinning.
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                inBuf.position(0)
                                inBuf.limit(writeOffset)
                                codec.queueInputBuffer(inIndex, 0, writeOffset, batchPts, 0)
                                if (targetDurationUs > 0L) {
                                    val pct = ((batchPts * 100L) / targetDurationUs).toInt().coerceIn(0, 99)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct / 100f)
                                    }
                                }
                            }
                        } else {
                            // Single-packet submission preserves strict packet boundaries for Opus/Vorbis/raw AAC.
                            inBuf.clear()
                            var read = -1
                            var zeroReads = 0
                            while (true) {
                                inBuf.clear()
                                read = extractor.readSampleData(inBuf, 0)
                                if (read < 0) {
                                    extractorEos = true
                                    break
                                }
                                if (read > 0) break
                                zeroReads++
                                if (!extractor.advance() || zeroReads > MAX_CONSECUTIVE_EMPTY_SAMPLES) {
                                    extractorEos = true
                                    read = -1
                                    break
                                }
                            }
                            if (read < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val pts = extractor.sampleTime.coerceAtLeast(0L)
                                val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                                    MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                                } else {
                                    0
                                }
                                codec.queueInputBuffer(inIndex, 0, read, pts, flags)
                                if (!extractor.advance()) {
                                    extractorEos = true
                                }
                                if (targetDurationUs > 0L) {
                                    val pct = ((pts * 100L) / targetDurationUs).toInt().coerceIn(0, 99)
                                    if (pct != lastReportedPct) {
                                        lastReportedPct = pct
                                        onProgress(pct / 100f)
                                    }
                                }
                            }
                        }
                    }
                }

                // Drain all ready output buffers per cycle to avoid stalls and boost throughput.
                var drainedAny = false
                while (!outputDone) {
                    val waitUs = when {
                        drainedAny -> 0L
                        inputDone -> DEQUEUE_TIMEOUT_US
                        else -> DEQUEUE_OUTPUT_BUSY_WAIT_US
                    }
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, waitUs)
                    when {
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (inputDone && !drainedAny) {
                                eosIdlePolls++
                                if (eosIdlePolls >= MAX_EOS_IDLE_POLLS) {
                                    AppLog.w(TAG, "Timed out waiting for EOS from $resolvedName ($mime)")
                                    outputDone = true
                                }
                            }
                            break
                        }
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            eosIdlePolls = 0
                            drainedAny = true
                            accumulator.updateFromMediaFormat(codec.outputFormat)
                        }
                        outIndex >= 0 -> {
                            eosIdlePolls = 0
                            drainedAny = true
                            val outBuf = codec.getOutputBuffer(outIndex)
                            if (outBuf != null && bufferInfo.size > 0) {
                                accumulator.feedPcmBytes(outBuf, bufferInfo.offset, bufferInfo.size)
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ||
                                accumulator.reachedMaxSamples
                            ) {
                                outputDone = true
                            }
                        }
                        else -> break
                    }
                }
            }
            return resolvedName
        } finally {
            try {
                codec.stop()
            } catch (e: IllegalStateException) {
                AppLog.w(TAG, "MediaCodec stop failed for $resolvedName", e)
            }
            try {
                codec.release()
            } catch (e: RuntimeException) {
                AppLog.w(TAG, "MediaCodec release failed for $resolvedName", e)
            }
        }
    }

    private fun createAndStartDecoder(
        extractor: MediaExtractor,
        trackIndex: Int,
        mime: String,
        isFlac: Boolean,
    ): Pair<MediaCodec, String> {
        val candidates = ArrayList<String>(3)
        findPreferredInprocDecoder(mime)?.let { candidates.add(it) }

        val probeFormat = extractor.getTrackFormat(trackIndex)
        val systemMatch = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(probeFormat)
        } catch (e: Exception) {
            AppLog.w(TAG, "findDecoderForFormat failed for $mime", e)
            null
        }
        if (systemMatch != null && candidates.none { it.equals(systemMatch, ignoreCase = true) }) {
            candidates.add(systemMatch)
        }

        var lastError: Exception? = null

        for (candidateName in candidates) {
            val started = tryConfigureCandidate(
                extractor = extractor,
                trackIndex = trackIndex,
                mime = mime,
                codecName = candidateName,
                requestFloatForFlac = isFlac,
                applyLargeInputSize = true,
            )
            if (started != null) return started to candidateName

            if (isFlac) {
                val startedNoFloat = tryConfigureCandidate(
                    extractor = extractor,
                    trackIndex = trackIndex,
                    mime = mime,
                    codecName = candidateName,
                    requestFloatForFlac = false,
                    applyLargeInputSize = true,
                )
                if (startedNoFloat != null) return startedNoFloat to candidateName
            }

            val startedDefaultBuf = tryConfigureCandidate(
                extractor = extractor,
                trackIndex = trackIndex,
                mime = mime,
                codecName = candidateName,
                requestFloatForFlac = false,
                applyLargeInputSize = false,
            )
            if (startedDefaultBuf != null) return startedDefaultBuf to candidateName
        }

        // Final fallback via createDecoderByType(mime).
        val attempts = if (isFlac) {
            arrayOf(
                Pair(true, true),
                Pair(false, true),
                Pair(false, false),
            )
        } else {
            arrayOf(
                Pair(false, true),
                Pair(false, false),
            )
        }
        for ((wantFloat, wantLargeInput) in attempts) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createDecoderByType(mime)
                val config = buildConfigFormat(extractor, trackIndex, wantFloat, wantLargeInput)
                codec.configure(config, null, null, 0)
                codec.start()
                val actualName = try {
                    codec.name
                } catch (_: Exception) {
                    mime
                }
                return codec to actualName
            } catch (e: Exception) {
                lastError = e
                AppLog.w(TAG, "createDecoderByType($mime) failed (float=$wantFloat, largeInput=$wantLargeInput)", e)
                safeReleaseCodec(codec)
            }
        }

        throw IllegalStateException("No working MediaCodec decoder for $mime", lastError)
    }

    private fun tryConfigureCandidate(
        extractor: MediaExtractor,
        trackIndex: Int,
        mime: String,
        codecName: String,
        requestFloatForFlac: Boolean,
        applyLargeInputSize: Boolean,
    ): MediaCodec? {
        var codec: MediaCodec? = null
        return try {
            codec = MediaCodec.createByCodecName(codecName)
            val config = buildConfigFormat(extractor, trackIndex, requestFloatForFlac, applyLargeInputSize)
            codec.configure(config, null, null, 0)
            codec.start()
            codec
        } catch (e: Exception) {
            AppLog.w(
                TAG,
                "Decoder $codecName ($mime) failed configure/start (float=$requestFloatForFlac, largeInput=$applyLargeInputSize)",
                e,
            )
            safeReleaseCodec(codec)
            null
        }
    }

    private fun buildConfigFormat(
        extractor: MediaExtractor,
        trackIndex: Int,
        requestFloatPcm: Boolean,
        applyLargeInputSize: Boolean,
    ): MediaFormat {
        val format = extractor.getTrackFormat(trackIndex)
        if (applyLargeInputSize) {
            val existingMax = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            if (existingMax < MAX_INPUT_BATCH_BYTES) {
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BATCH_BYTES)
            }
        }
        if (requestFloatPcm) {
            // Preserve full 24-bit FLAC dynamic range on c2.android.inproc.flac.decoder and modern Codec2 decoders.
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
        }
        return format
    }

    private fun findPreferredInprocDecoder(mime: String): String? {
        val preferredName = when (mime.lowercase(Locale.US)) {
            "audio/flac", "audio/x-flac" -> INPROC_FLAC_DECODER
            "audio/mpeg" -> if (Build.VERSION.SDK_INT >= 37) INPROC_MP3_DECODER else return null
            "audio/mp4a-latm", "audio/aac" -> INPROC_AAC_DECODER
            "audio/opus" -> INPROC_OPUS_DECODER
            else -> return null
        }
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            infos.firstOrNull { info ->
                !info.isEncoder &&
                    info.name.equals(preferredName, ignoreCase = true) &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }?.name
        } catch (e: Exception) {
            AppLog.w(TAG, "MediaCodecList lookup failed for $preferredName ($mime)", e)
            null
        }
    }

    private fun isKnownSoftwareCodec(codec: MediaCodec, resolvedName: String): Boolean {
        val lower = resolvedName.lowercase(Locale.US)
        if (lower.startsWith("c2.android.") || lower.startsWith("omx.google.")) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                codec.codecInfo.isSoftwareOnly
            } catch (_: Exception) {
                false
            }
        } else {
            false
        }
    }

    private fun safeReleaseCodec(codec: MediaCodec?) {
        if (codec == null) return
        try {
            codec.release()
        } catch (_: Exception) {
            // Ignore cleanup failure on an unconfigured/failed codec.
        }
    }

    private fun findFirstAudioTrack(extractor: MediaExtractor): Pair<Int, MediaFormat> {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/", ignoreCase = true)) {
                return i to format
            }
        }
        throw IllegalArgumentException("No audio track found in media file")
    }

    private fun probeDurationUsSafe(file: File): Long {
        var extractor: MediaExtractor? = null
        return try {
            extractor = MediaExtractor()
            extractor.setDataSource(file.absolutePath)
            val (_, format) = findFirstAudioTrack(extractor)
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            } else {
                0L
            }
        } catch (_: LinkageError) {
            0L
        } catch (_: Exception) {
            0L
        } finally {
            try {
                extractor?.release()
            } catch (_: Exception) {
                // Ignore
            }
        }
    }

    private fun probeMp3SampleRateNative(file: File): Int {
        val available = try {
            NativeDspBridge.isAvailable
        } catch (_: LinkageError) {
            false
        } catch (_: RuntimeException) {
            false
        }
        if (!available) return 0

        val handle = try {
            NativeDspBridge.openMp3Decoder(file.absolutePath)
        } catch (_: LinkageError) {
            return 0
        } catch (_: RuntimeException) {
            return 0
        }
        if (handle == 0L) return 0

        return try {
            var sr = NativeDspBridge.getMp3SampleRate(handle)
            if (sr <= 0) {
                val scratch = FloatArray(1152)
                NativeDspBridge.readMp3Samples(handle, scratch, scratch.size)
                sr = NativeDspBridge.getMp3SampleRate(handle)
            }
            sr.coerceAtLeast(0)
        } catch (_: LinkageError) {
            0
        } catch (_: RuntimeException) {
            0
        } finally {
            try {
                NativeDspBridge.closeMp3Decoder(handle)
            } catch (_: LinkageError) {
                // Ignore
            } catch (_: RuntimeException) {
                // Ignore
            }
        }
    }

    private fun androidEncodingToSampleFormat(encoding: Int): SampleFormat {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) return SampleFormat.PCM_F32LE
        if (encoding == AudioFormat.ENCODING_PCM_8BIT) return SampleFormat.PCM_U8
        if (encoding == AudioFormat.ENCODING_PCM_16BIT) return SampleFormat.PCM_S16LE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) return SampleFormat.PCM_S24LE
            if (encoding == AudioFormat.ENCODING_PCM_32BIT) return SampleFormat.PCM_S32LE
        } else {
            // Compatibility numeric values for ENCODING_PCM_24BIT_PACKED (21) and ENCODING_PCM_32BIT (22).
            if (encoding == 21) return SampleFormat.PCM_S24LE
            if (encoding == 22) return SampleFormat.PCM_S32LE
        }
        AppLog.w(TAG, "Unknown PCM encoding $encoding; defaulting to 16-bit LE")
        return SampleFormat.PCM_S16LE
    }

    private class MonoChunkAccumulator(
        var sampleRate: Int,
        var channels: Int,
        var sampleFormat: SampleFormat,
        private val maxSeconds: Float,
        private val onChunk: (FloatArray, Int, Int) -> Unit,
    ) {
        private val chunkBuf = FloatArray(CHUNK_SAMPLES)
        private var chunkPos = 0
        private var invChannels = 1f / channels.coerceAtLeast(1)
        var maxSamples: Long = computeMaxSamples(maxSeconds, sampleRate)
            private set
        var totalSamples: Long = 0L
            private set

        val reachedMaxSamples: Boolean
            get() = totalSamples >= maxSamples

        fun updateFromMediaFormat(format: MediaFormat) {
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                if (newRate != sampleRate) {
                    sampleRate = newRate
                    maxSamples = computeMaxSamples(maxSeconds, sampleRate)
                }
            }
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                invChannels = 1f / channels
            }
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                sampleFormat = androidEncodingToSampleFormat(format.getInteger(MediaFormat.KEY_PCM_ENCODING))
            }
        }

        fun feedPcmBytes(buf: ByteBuffer, offset: Int, size: Int) {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            val fmt = sampleFormat
            val bytesPerSample = fmt.bytesPerSample
            val ch = channels
            val bytesPerFrame = bytesPerSample * ch
            if (bytesPerFrame <= 0) return

            var byteOffset = offset
            val endOffset = offset + size

            while (byteOffset + bytesPerFrame <= endOffset && totalSamples < maxSamples) {
                var mono = 0f
                if (ch == 1) {
                    mono = readSampleFromBuffer(buf, byteOffset, fmt)
                } else {
                    var chOffset = byteOffset
                    for (c in 0 until ch) {
                        mono += readSampleFromBuffer(buf, chOffset, fmt)
                        chOffset += bytesPerSample
                    }
                    mono *= invChannels
                }
                byteOffset += bytesPerFrame

                chunkBuf[chunkPos++] = mono
                totalSamples++

                if (chunkPos == CHUNK_SAMPLES) {
                    onChunk(chunkBuf, chunkPos, sampleRate)
                    chunkPos = 0
                }
            }
        }

        fun flush() {
            if (chunkPos > 0) {
                onChunk(chunkBuf, chunkPos, sampleRate)
                chunkPos = 0
            }
        }
    }

    private fun readSampleFromBuffer(buf: ByteBuffer, offset: Int, format: SampleFormat): Float =
        when (format) {
            SampleFormat.PCM_U8 -> ((buf.get(offset).toInt() and 0xFF) - 128) / 128f
            SampleFormat.PCM_S16LE -> buf.getShort(offset) / 32768f
            SampleFormat.PCM_S24LE -> {
                val b0 = buf.get(offset).toInt() and 0xFF
                val b1 = buf.get(offset + 1).toInt() and 0xFF
                val b2 = buf.get(offset + 2).toInt()
                ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
            SampleFormat.PCM_S32LE -> buf.getInt(offset) / 2147483648f
            SampleFormat.PCM_F32LE -> sanitizeFloat(buf.getFloat(offset))
        }

    private fun readSampleFromBytes(buf: ByteArray, offset: Int, format: SampleFormat): Float =
        when (format) {
            SampleFormat.PCM_U8 -> ((buf[offset].toInt() and 0xFF) - 128) / 128f
            SampleFormat.PCM_S16LE -> {
                val raw = (buf[offset].toInt() and 0xFF) or (buf[offset + 1].toInt() shl 8)
                raw / 32768f
            }
            SampleFormat.PCM_S24LE -> {
                val b0 = buf[offset].toInt() and 0xFF
                val b1 = buf[offset + 1].toInt() and 0xFF
                val b2 = buf[offset + 2].toInt()
                ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
            }
            SampleFormat.PCM_S32LE -> {
                val raw = (buf[offset].toInt() and 0xFF) or
                    ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                    ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                    (buf[offset + 3].toInt() shl 24)
                raw / 2147483648f
            }
            SampleFormat.PCM_F32LE -> {
                val bits = (buf[offset].toInt() and 0xFF) or
                    ((buf[offset + 1].toInt() and 0xFF) shl 8) or
                    ((buf[offset + 2].toInt() and 0xFF) shl 16) or
                    (buf[offset + 3].toInt() shl 24)
                sanitizeFloat(Float.fromBits(bits))
            }
        }

    private fun sanitizeFloat(v: Float): Float =
        if (v.isFinite()) v.coerceIn(MIN_VALID_FLOAT, MAX_VALID_FLOAT) else 0f

    private fun sanitizeChunkInPlace(chunk: FloatArray, count: Int) {
        for (i in 0 until count) {
            val v = chunk[i]
            chunk[i] = if (v.isFinite()) v.coerceIn(MIN_VALID_FLOAT, MAX_VALID_FLOAT) else 0f
        }
    }

    private fun computeMaxSamples(maxSeconds: Float, sampleRate: Int): Long {
        if (sampleRate <= 0) return 0L
        val safeSec = if (maxSeconds.isFinite()) maxSeconds else KfMirData.MAX_ANALYZE_SEC
        if (safeSec <= 0f) return 0L
        val raw = safeSec.toDouble() * sampleRate.toDouble()
        return if (raw >= Long.MAX_VALUE.toDouble()) Long.MAX_VALUE else raw.toLong()
    }

    private fun computeTargetDurationUs(durationUs: Long, maxSeconds: Float): Long {
        if (durationUs <= 0L) return 0L
        if (!maxSeconds.isFinite() || maxSeconds <= 0f) return durationUs
        val maxUs = (maxSeconds.toDouble() * 1_000_000.0).toLong().coerceAtLeast(1L)
        return minOf(durationUs, maxUs)
    }

    private fun computeExpectedSamples(durationUs: Long, sampleRate: Int, maxSamples: Long): Long {
        if (durationUs <= 0L || sampleRate <= 0 || maxSamples <= 0L) return 0L
        val estimated = (durationUs.toDouble() / 1_000_000.0 * sampleRate.toDouble()).toLong()
        return minOf(estimated.coerceAtLeast(1L), maxSamples)
    }

    private fun parseWavHeader(raf: RandomAccessFile, fileLen: Long): WavHeaderInfo {
        require(fileLen >= 12L) { "File too small to be a RIFF/WAVE file ($fileLen bytes)" }
        val riffHeader = ByteArray(12)
        raf.seek(0L)
        raf.readFully(riffHeader)
        require(
            matchesAscii(riffHeader, 0, 'R', 'I', 'F', 'F') &&
                matchesAscii(riffHeader, 8, 'W', 'A', 'V', 'E')
        ) { "Not a RIFF/WAVE file" }

        val chunkHeader = ByteArray(8)
        val fmtBuf = ByteArray(40)
        var pos = 12L

        var sampleRate = 0
        var channels = 0
        var sampleFormat: SampleFormat? = null
        var blockAlign = 0
        var dataOffset = -1L
        var dataBytes = 0L

        while (pos + 8L <= fileLen) {
            raf.seek(pos)
            raf.readFully(chunkHeader)
            val chunkSize = readU32LE(chunkHeader, 4)
            val payloadPos = pos + 8L

            if (matchesAscii(chunkHeader, 0, 'f', 'm', 't', ' ')) {
                require(chunkSize >= 16L && payloadPos + 16L <= fileLen) {
                    "Truncated WAV fmt chunk ($chunkSize bytes)"
                }
                val readLen = minOf(chunkSize, fmtBuf.size.toLong()).toInt()
                raf.readFully(fmtBuf, 0, readLen)

                val rawAudioFormat = readU16LE(fmtBuf, 0)
                val numChannels = readU16LE(fmtBuf, 2)
                val rateLong = readU32LE(fmtBuf, 4)
                val declaredBlockAlign = readU16LE(fmtBuf, 12)
                val bitsPerSample = readU16LE(fmtBuf, 14)

                require(numChannels >= 1) { "Invalid WAV channel count: $numChannels" }
                require(rateLong in 1L..Int.MAX_VALUE.toLong()) { "Invalid WAV sample rate: $rateLong" }

                val resolvedFormat = when (rawAudioFormat) {
                    WAVE_FORMAT_PCM, WAVE_FORMAT_IEEE_FLOAT -> rawAudioFormat
                    WAVE_FORMAT_EXTENSIBLE -> {
                        if (readLen < 40) {
                            throw UnsupportedWavFormatException("WAV extensible fmt chunk too short ($readLen bytes)")
                        }
                        var tailMatches = true
                        for (i in EXTENSIBLE_GUID_TAIL.indices) {
                            if (fmtBuf[28 + i] != EXTENSIBLE_GUID_TAIL[i]) {
                                tailMatches = false
                                break
                            }
                        }
                        if (!tailMatches) {
                            throw UnsupportedWavFormatException("Unsupported WAV extensible subformat GUID")
                        }
                        readU32LE(fmtBuf, 24).toInt()
                    }
                    else -> throw UnsupportedWavFormatException("Unsupported WAV audioFormat tag: $rawAudioFormat")
                }

                val parsedSampleFormat = when {
                    resolvedFormat == WAVE_FORMAT_PCM && bitsPerSample == 8 -> SampleFormat.PCM_U8
                    resolvedFormat == WAVE_FORMAT_PCM && bitsPerSample == 16 -> SampleFormat.PCM_S16LE
                    resolvedFormat == WAVE_FORMAT_PCM && bitsPerSample == 24 -> SampleFormat.PCM_S24LE
                    resolvedFormat == WAVE_FORMAT_PCM && bitsPerSample == 32 -> SampleFormat.PCM_S32LE
                    resolvedFormat == WAVE_FORMAT_IEEE_FLOAT && bitsPerSample == 32 -> SampleFormat.PCM_F32LE
                    else -> throw UnsupportedWavFormatException(
                        "Unsupported WAV format=$resolvedFormat bitsPerSample=$bitsPerSample"
                    )
                }

                val minBlockAlign = numChannels * parsedSampleFormat.bytesPerSample
                require(declaredBlockAlign == 0 || declaredBlockAlign >= minBlockAlign) {
                    "Invalid WAV blockAlign=$declaredBlockAlign (expected >= $minBlockAlign)"
                }
                val effectiveBlockAlign = if (declaredBlockAlign >= minBlockAlign) declaredBlockAlign else minBlockAlign
                require(effectiveBlockAlign <= MAX_WAV_BLOCK_ALIGN) {
                    "WAV blockAlign too large: $effectiveBlockAlign"
                }

                channels = numChannels
                sampleRate = rateLong.toInt()
                sampleFormat = parsedSampleFormat
                blockAlign = effectiveBlockAlign
            } else if (matchesAscii(chunkHeader, 0, 'd', 'a', 't', 'a')) {
                dataOffset = payloadPos
                val available = (fileLen - payloadPos).coerceAtLeast(0L)
                // Handle streaming writers leaving chunkSize == 0 or 0xFFFFFFFF.
                dataBytes = if (chunkSize == 0L || chunkSize == 0xFFFF_FFFFL || chunkSize > available) {
                    available
                } else {
                    chunkSize
                }
                if (sampleFormat != null) {
                    break
                }
            }

            val paddedSize = chunkSize + (chunkSize and 1L)
            val nextPos = payloadPos + paddedSize
            if (nextPos <= pos || nextPos > fileLen) {
                break
            }
            pos = nextPos
        }

        val finalFormat = sampleFormat ?: throw IllegalArgumentException("WAV file missing fmt chunk")
        require(dataOffset >= 0L) { "WAV file missing data chunk" }

        return WavHeaderInfo(
            sampleRate = sampleRate,
            channels = channels,
            sampleFormat = finalFormat,
            blockAlign = blockAlign,
            dataOffset = dataOffset,
            dataBytes = dataBytes,
        )
    }

    private fun sniffContainer(file: File): ContainerKind {
        val head = ByteArray(12)
        val headLen: Int
        try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                headLen = raf.read(head, 0, minOf(head.size.toLong(), fileLen).toInt())
                if (headLen >= 12 &&
                    matchesAscii(head, 0, 'R', 'I', 'F', 'F') &&
                    matchesAscii(head, 8, 'W', 'A', 'V', 'E')
                ) {
                    return ContainerKind.WAV
                }
                if (headLen >= 4 && matchesAscii(head, 0, 'f', 'L', 'a', 'C')) {
                    return ContainerKind.FLAC
                }
                if (headLen >= 4 && matchesAscii(head, 0, 'O', 'g', 'g', 'S')) {
                    return ContainerKind.OGG
                }
                if (headLen >= 8 && matchesAscii(head, 4, 'f', 't', 'y', 'p')) {
                    return ContainerKind.MP4
                }
                if (headLen >= 10 &&
                    head[0] == 'I'.code.toByte() &&
                    head[1] == 'D'.code.toByte() &&
                    head[2] == '3'.code.toByte()
                ) {
                    val tagSize = ((head[6].toInt() and 0x7F) shl 21) or
                        ((head[7].toInt() and 0x7F) shl 14) or
                        ((head[8].toInt() and 0x7F) shl 7) or
                        (head[9].toInt() and 0x7F)
                    val footerBytes = if ((head[5].toInt() and 0x10) != 0) 10L else 0L
                    val payloadOffset = 10L + tagSize.toLong() + footerBytes
                    if (payloadOffset < fileLen) {
                        raf.seek(payloadOffset)
                        val after = ByteArray(4)
                        val afterLen = raf.read(after, 0, minOf(4L, fileLen - payloadOffset).toInt())
                        if (afterLen >= 4 && matchesAscii(after, 0, 'f', 'L', 'a', 'C')) {
                            return ContainerKind.FLAC
                        }
                        if (afterLen >= 4 && matchesAscii(after, 0, 'O', 'g', 'g', 'S')) {
                            return ContainerKind.OGG
                        }
                        if (isMpegLayer3Sync(after, afterLen)) {
                            return ContainerKind.MP3
                        }
                        if (isAdtsAacSync(after, afterLen)) {
                            return ContainerKind.AAC
                        }
                    }
                    return if (file.extension.equals("mp3", ignoreCase = true)) {
                        ContainerKind.MP3
                    } else {
                        ContainerKind.UNKNOWN
                    }
                }
            }
        } catch (_: Exception) {
            return if (file.extension.equals("mp3", ignoreCase = true)) {
                ContainerKind.MP3
            } else {
                ContainerKind.UNKNOWN
            }
        }

        if (isMpegLayer3Sync(head, headLen)) return ContainerKind.MP3
        if (isAdtsAacSync(head, headLen)) return ContainerKind.AAC
        if (file.extension.equals("mp3", ignoreCase = true)) return ContainerKind.MP3
        return ContainerKind.UNKNOWN
    }

    private fun isMpegLayer3Sync(buf: ByteArray, len: Int): Boolean {
        if (len < 3) return false
        val b0 = buf[0].toInt() and 0xFF
        val b1 = buf[1].toInt() and 0xFF
        val b2 = buf[2].toInt() and 0xFF
        return b0 == 0xFF &&
            (b1 and 0xE0) == 0xE0 &&
            (b1 and 0x18) != 0x08 && // MPEG version != reserved
            (b1 and 0x06) == 0x02 && // Layer III
            (b2 and 0xF0) != 0xF0 && // Bitrate index != invalid
            (b2 and 0x0C) != 0x0C    // Sample rate index != reserved
    }

    private fun isAdtsAacSync(buf: ByteArray, len: Int): Boolean {
        if (len < 2) return false
        val b0 = buf[0].toInt() and 0xFF
        val b1 = buf[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xF6) == 0xF0
    }

    private fun matchesAscii(buf: ByteArray, offset: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        buf[offset] == c0.code.toByte() &&
            buf[offset + 1] == c1.code.toByte() &&
            buf[offset + 2] == c2.code.toByte() &&
            buf[offset + 3] == c3.code.toByte()

    private fun readU16LE(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32LE(buf: ByteArray, offset: Int): Long =
        (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
}
