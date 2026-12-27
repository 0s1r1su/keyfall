package com.keyfall.app.mir

/**
 * JNI bridge for `libkeyfall_dsp.so` (PFFFT/NEON streaming MIR DSP + minimp3 MP3 decoder).
 *
 * Gracefully degrades via [isAvailable] == false when running in JVM unit tests or on an ABI
 * where the native shared object is unavailable; callers should fall back to [PureKotlinMirDsp].
 */
object NativeDspBridge {
    val isAvailable: Boolean = try {
        System.loadLibrary("keyfall_dsp")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    @JvmStatic
    external fun nativeCreateDspSession(inputSampleRate: Int, emitBeatThisMel: Boolean): Long

    @JvmStatic
    external fun nativePushPcm(handle: Long, pcm: FloatArray, offset: Int, count: Int): Int

    @JvmStatic
    external fun nativeFinishDspSession(handle: Long): Array<FloatArray>?

    @JvmStatic
    external fun nativeDestroyDspSession(handle: Long)

    @JvmStatic
    external fun nativeOpenMp3Decoder(filePath: String): Long

    @JvmStatic
    external fun nativeReadMp3Samples(handle: Long, outMono: FloatArray, maxSamples: Int): Int

    @JvmStatic
    external fun nativeGetMp3SampleRate(handle: Long): Int

    @JvmStatic
    external fun nativeCloseMp3Decoder(handle: Long)

    @JvmStatic
    external fun nativeTestPffftRealSpectrum(input: FloatArray): FloatArray

    fun createDspSession(inputSampleRate: Int, emitBeatThisMel: Boolean = false): Long {
        if (!isAvailable || inputSampleRate <= 0) return 0L
        return nativeCreateDspSession(inputSampleRate, emitBeatThisMel)
    }

    fun pushPcm(handle: Long, pcm: FloatArray, offset: Int = 0, count: Int = pcm.size - offset): Int {
        if (!isAvailable || handle == 0L || count <= 0) return 0
        require(offset >= 0 && offset <= pcm.size - count) {
            "Invalid PCM slice offset=$offset count=$count size=${pcm.size}"
        }
        return nativePushPcm(handle, pcm, offset, count)
    }

    fun finishDspSession(handle: Long): MirDspFrameFeatures? {
        if (!isAvailable || handle == 0L) return null
        val arrays = nativeFinishDspSession(handle) ?: return null
        if (arrays.size < 14) return null
        val frameCount = arrays[0].size
        val btMel = arrays[13]
        val btFrames = if (btMel.isEmpty()) 0 else btMel.size / 128
        return MirDspFrameFeatures(
            frameCount = frameCount,
            durationSec = PureKotlinMirDsp.totalSamplesForFrames(frameCount) /
                KfMirData.TARGET_SAMPLE_RATE.toFloat(),
            onsetKick = arrays[0],
            onsetSnare = arrays[1],
            onsetHat = arrays[2],
            onsetMelody = arrays[3],
            harmonicEnergy = arrays[4],
            percussiveEnergy = arrays[5],
            spectralFlatness = arrays[6],
            pitchMidi = arrays[7],
            pitchConfidence = arrays[8],
            visBass = arrays[9],
            visMid = arrays[10],
            visHigh = arrays[11],
            chroma12 = arrays[12],
            beatThisMelFrames = btFrames,
            beatThisMel128 = btMel,
        )
    }

    fun destroyDspSession(handle: Long) {
        if (!isAvailable || handle == 0L) return
        nativeDestroyDspSession(handle)
    }

    fun openMp3Decoder(filePath: String): Long {
        if (!isAvailable || filePath.isBlank()) return 0L
        return nativeOpenMp3Decoder(filePath)
    }

    fun readMp3Samples(handle: Long, outMono: FloatArray, maxSamples: Int = outMono.size): Int {
        if (!isAvailable || handle == 0L || maxSamples <= 0) return 0
        val capped = maxSamples.coerceAtMost(outMono.size)
        return nativeReadMp3Samples(handle, outMono, capped)
    }

    fun getMp3SampleRate(handle: Long): Int {
        if (!isAvailable || handle == 0L) return 0
        return nativeGetMp3SampleRate(handle)
    }

    fun closeMp3Decoder(handle: Long) {
        if (!isAvailable || handle == 0L) return
        nativeCloseMp3Decoder(handle)
    }

    fun testPffftRealSpectrum(input: FloatArray): FloatArray {
        if (!isAvailable || input.isEmpty()) return FloatArray(0)
        return nativeTestPffftRealSpectrum(input)
    }
}
