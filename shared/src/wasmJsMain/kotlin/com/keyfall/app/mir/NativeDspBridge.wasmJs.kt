package com.keyfall.app.mir

actual object NativeDspBridge {
    actual val isAvailable: Boolean = false

    actual fun createDspSession(inputSampleRate: Int, emitBeatThisMel: Boolean): Long = 0L

    actual fun pushPcm(handle: Long, pcm: FloatArray, offset: Int, count: Int): Int = 0

    actual fun finishDspSession(handle: Long): MirDspFrameFeatures? = null

    actual fun destroyDspSession(handle: Long) {}

    actual fun openMp3Decoder(filePath: String): Long = 0L

    actual fun readMp3Samples(handle: Long, outMono: FloatArray, maxSamples: Int): Int = 0

    actual fun getMp3SampleRate(handle: Long): Int = 0

    actual fun closeMp3Decoder(handle: Long) {}

    actual fun testPffftRealSpectrum(input: FloatArray): FloatArray = FloatArray(0)
}
