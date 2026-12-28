package com.keyfall.app.mir

/**
 * Swift/C++ bridge interface injected at app launch (`KeyfallApp.swift`) so iOS drives
 * the exact same C++17 `MirDspEngine` (PFFFT ARM64 NEON + HPSS + SuperFlux + minimp3).
 */
interface IosNativeDspProvider {
    fun createDspSession(inputSampleRate: Int, emitBeatThisMel: Boolean): Long
    fun pushPcm(handle: Long, pcm: FloatArray, offset: Int, count: Int): Int
    fun finishDspSession(handle: Long): MirDspFrameFeatures?
    fun destroyDspSession(handle: Long)
    fun openMp3Decoder(filePath: String): Long
    fun readMp3Samples(handle: Long, outMono: FloatArray, maxSamples: Int): Int
    fun getMp3SampleRate(handle: Long): Int
    fun closeMp3Decoder(handle: Long)
    fun testPffftRealSpectrum(input: FloatArray): FloatArray
    fun analyzeAudioFile(
        filePath: String,
        maxSeconds: Float,
        emitBeatThisMel: Boolean,
        onProgress: (Float) -> Unit,
    ): MirDspFrameFeatures? = null
}

actual object NativeDspBridge {
    private var provider: IosNativeDspProvider? = null

    fun registerProvider(dspProvider: IosNativeDspProvider?) {
        provider = dspProvider
    }

    actual val isAvailable: Boolean
        get() = provider != null

    actual fun createDspSession(inputSampleRate: Int, emitBeatThisMel: Boolean): Long =
        provider?.createDspSession(inputSampleRate, emitBeatThisMel) ?: 0L

    actual fun pushPcm(handle: Long, pcm: FloatArray, offset: Int, count: Int): Int =
        provider?.pushPcm(handle, pcm, offset, count) ?: 0

    actual fun finishDspSession(handle: Long): MirDspFrameFeatures? =
        provider?.finishDspSession(handle)

    actual fun destroyDspSession(handle: Long) {
        provider?.destroyDspSession(handle)
    }

    actual fun openMp3Decoder(filePath: String): Long =
        provider?.openMp3Decoder(filePath) ?: 0L

    actual fun readMp3Samples(handle: Long, outMono: FloatArray, maxSamples: Int): Int =
        provider?.readMp3Samples(handle, outMono, maxSamples) ?: 0

    actual fun getMp3SampleRate(handle: Long): Int =
        provider?.getMp3SampleRate(handle) ?: 0

    actual fun closeMp3Decoder(handle: Long) {
        provider?.closeMp3Decoder(handle)
    }

    actual fun testPffftRealSpectrum(input: FloatArray): FloatArray =
        provider?.testPffftRealSpectrum(input) ?: FloatArray(0)

    fun analyzeAudioFile(
        filePath: String,
        maxSeconds: Float,
        emitBeatThisMel: Boolean,
        onProgress: (Float) -> Unit,
    ): MirDspFrameFeatures? =
        provider?.analyzeAudioFile(filePath, maxSeconds, emitBeatThisMel, onProgress)
}
