package com.keyfall.app.audio

import com.keyfall.app.mir.NativeDspBridge
import com.keyfall.app.util.AppLog

/**
 * Swift/C++ streaming audio decoder bridge backed by Apple `ExtAudioFile`
 * (`iosApp/NativeBridge/kf_ios_audio_decode.cpp`) supporting MP3/M4A/AAC/WAV/FLAC/ALAC/AIFF/CAF.
 */
interface IosAudioDecoderProvider {
    fun openDecoder(filePath: String): Long
    fun getSampleRate(handle: Long): Int
    fun getDurationSec(handle: Long): Float
    fun readMonoFloat(handle: Long, outBuffer: FloatArray, maxSamples: Int): Int
    fun closeDecoder(handle: Long)
}

data class IosDecodedStreamInfo(
    val sampleRate: Int,
    val totalSamples: Long,
    val decoderName: String,
)

object IosAudioStreamDecoder {
    private const val TAG = "IosAudioStreamDecoder"
    private const val CHUNK_SAMPLES = 4096

    private var provider: IosAudioDecoderProvider? = null

    fun registerProvider(decoderProvider: IosAudioDecoderProvider?) {
        provider = decoderProvider
    }

    fun decodeStream(
        filePath: String,
        maxSeconds: Float = KEYFALL_MAX_ANALYZE_SEC,
        onProgress: (Float) -> Unit = {},
        onChunk: (chunk: FloatArray, count: Int, sampleRate: Int) -> Unit,
    ): IosDecodedStreamInfo {
        val extProvider = provider
        if (extProvider != null) {
            val handle = extProvider.openDecoder(filePath)
            if (handle != 0L) {
                try {
                    val sr = extProvider.getSampleRate(handle).coerceAtLeast(8000)
                    val durationSec = extProvider.getDurationSec(handle).coerceAtLeast(0f)
                    val maxSamples = (maxSeconds * sr).toLong().coerceAtLeast(1L)
                    val estTotalSamples = if (durationSec > 0f) {
                        minOf((durationSec * sr).toLong(), maxSamples).coerceAtLeast(1L)
                    } else {
                        0L
                    }
                    val buf = FloatArray(CHUNK_SAMPLES)
                    var total = 0L
                    var lastPct = -1
                    while (total < maxSamples) {
                        val toRead = minOf(CHUNK_SAMPLES.toLong(), maxSamples - total).toInt()
                        val read = extProvider.readMonoFloat(handle, buf, toRead)
                        if (read <= 0) break
                        onChunk(buf, read, sr)
                        total += read
                        if (estTotalSamples > 0L) {
                            val pct = ((total * 100L) / estTotalSamples).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct / 100f)
                            }
                        }
                    }
                    if (total > 0L) {
                        return IosDecodedStreamInfo(sr, total, "ExtAudioFile")
                    }
                } finally {
                    extProvider.closeDecoder(handle)
                }
            } else {
                AppLog.w(TAG, "ExtAudioFile failed to open $filePath; trying minimp3 fallback")
            }
        }

        // Fallback to native minimp3 decoder for MP3 files
        val mp3Handle = NativeDspBridge.openMp3Decoder(filePath)
        if (mp3Handle != 0L) {
            try {
                val sr = NativeDspBridge.getMp3SampleRate(mp3Handle).coerceAtLeast(8000)
                val maxSamples = (maxSeconds * sr).toLong().coerceAtLeast(1L)
                val buf = FloatArray(CHUNK_SAMPLES)
                var total = 0L
                while (total < maxSamples) {
                    val toRead = minOf(CHUNK_SAMPLES.toLong(), maxSamples - total).toInt()
                    val read = NativeDspBridge.readMp3Samples(mp3Handle, buf, toRead)
                    if (read <= 0) break
                    onChunk(buf, read, sr)
                    total += read
                }
                if (total > 0L) {
                    onProgress(1f)
                    return IosDecodedStreamInfo(sr, total, "minimp3")
                }
            } finally {
                NativeDspBridge.closeMp3Decoder(mp3Handle)
            }
        }

        error("Не удалось декодировать аудиофайл. Поддерживаются MP3, M4A, AAC, WAV, FLAC, AIFF и ALAC.")
    }
}
