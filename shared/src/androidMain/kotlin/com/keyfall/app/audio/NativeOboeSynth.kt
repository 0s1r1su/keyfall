package com.keyfall.app.audio

import com.keyfall.app.util.AppLog

/**
 * JNI bridge to `libkeyfall_audio.so` (Google Oboe low-latency polyphonic piano synth).
 * Safe to reference in pure-JVM tests or on devices where the native library is unavailable.
 */
object NativeOboeSynth {
    private const val TAG = "KeyfallAudio"

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    val isLibraryLoaded: Boolean
        get() = ensureLoaded()

    fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = try {
                System.loadLibrary("keyfall_audio")
                true
            } catch (t: Throwable) {
                AppLog.w(TAG, "libkeyfall_audio.so unavailable; falling back to AudioTrack", t)
                false
            }
            loadAttempted = true
            return loaded
        }
    }

    @JvmStatic external fun nativeStart(): Boolean
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeGetSampleRate(): Int
    @JvmStatic external fun nativeGetFramesPerBurst(): Int
    @JvmStatic external fun nativeGetPerformanceMode(): Int
    @JvmStatic external fun nativeGetSharingMode(): Int
    @JvmStatic external fun nativeIsLowLatency(): Boolean
    @JvmStatic external fun nativeSetMuted(muted: Boolean)
    @JvmStatic external fun nativeSetTimbre(timbreId: Int)
    @JvmStatic external fun nativePlayNote(freqHz: Float, gain: Float, decayRate: Float)
    @JvmStatic external fun nativeStartSustained(voiceId: Int, freqHz: Float, gain: Float, decayRate: Float)
    @JvmStatic external fun nativeStopSustained(voiceId: Int)
    @JvmStatic external fun nativePlayError()
    @JvmStatic external fun nativeClear()
    @JvmStatic external fun nativePollSpectrum(outBands: FloatArray)
}
