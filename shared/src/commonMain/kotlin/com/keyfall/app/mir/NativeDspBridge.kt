package com.keyfall.app.mir

/**
 * Multiplatform bridge for native C++ PFFFT/NEON streaming MIR DSP + minimp3 MP3 decoder.
 * - Android: JNI (`libkeyfall_dsp.so`)
 * - iOS: C++ `MirDspEngine` compiled directly into the iOS binary (via Swift/C bridge callback).
 * Gracefully degrades via [isAvailable] == false when unavailable; callers fall back to [PureKotlinMirDsp].
 */
expect object NativeDspBridge {
    val isAvailable: Boolean

    fun createDspSession(inputSampleRate: Int, emitBeatThisMel: Boolean = false): Long
    fun pushPcm(handle: Long, pcm: FloatArray, offset: Int = 0, count: Int = pcm.size - offset): Int
    fun finishDspSession(handle: Long): MirDspFrameFeatures?
    fun destroyDspSession(handle: Long)

    fun openMp3Decoder(filePath: String): Long
    fun readMp3Samples(handle: Long, outMono: FloatArray, maxSamples: Int = outMono.size): Int
    fun getMp3SampleRate(handle: Long): Int
    fun closeMp3Decoder(handle: Long)

    fun testPffftRealSpectrum(input: FloatArray): FloatArray
}
