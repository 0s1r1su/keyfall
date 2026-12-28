package com.keyfall.app.audio

/**
 * Swift/C++ CoreAudio RemoteIO wavetable synthesizer bridge injected at app launch (`KeyfallApp.swift`).
 * Keeps real-time audio rendering strictly off the Kotlin/Native GC thread for zero-glitch <5 ms latency.
 */
interface IosNativeSynthProvider {
    fun start(): Boolean
    fun stop()
    fun getSampleRate(): Int
    fun setMuted(muted: Boolean)
    fun playNote(freqHz: Float, gain: Float, decayRate: Float)
    fun startSustained(voiceId: Int, freqHz: Float, gain: Float, decayRate: Float)
    fun stopSustained(voiceId: Int)
    fun playError()
    fun clear()
    fun pollSpectrum(outBands: FloatArray)
}

actual class PianoSynth actual constructor() {
    actual companion object {
        private var nativeProvider: IosNativeSynthProvider? = null

        fun registerNativeProvider(provider: IosNativeSynthProvider?) {
            nativeProvider = provider
        }

        actual fun midiToFreq(midi: Int): Double =
            CommonWavetableSynthEngine.midiToFreq(midi).toDouble()
    }

    private val fallbackEngine = CommonWavetableSynthEngine(CommonWavetableSynthEngine.DEFAULT_SAMPLE_RATE)
    private var usingNative = false
    private var nextVoiceId = 1

    actual val nativeSampleRate: Int
        get() = if (usingNative) {
            (nativeProvider?.getSampleRate() ?: 0).takeIf { it > 0 } ?: 48000
        } else {
            CommonWavetableSynthEngine.DEFAULT_SAMPLE_RATE
        }

    actual var isMuted: Boolean = false
        set(value) {
            field = value
            if (usingNative) {
                nativeProvider?.setMuted(value)
            } else if (value) {
                fallbackEngine.clear()
            }
        }

    actual fun start() {
        val provider = nativeProvider
        if (provider != null && provider.start()) {
            usingNative = true
            provider.setMuted(isMuted)
        } else {
            usingNative = false
        }
    }

    actual fun stop() {
        if (usingNative) {
            nativeProvider?.clear()
            nativeProvider?.stop()
            usingNative = false
        } else {
            fallbackEngine.clear()
        }
    }

    actual fun pollSpectrum(outBands: FloatArray) {
        if (outBands.size < 3) return
        if (isMuted) {
            outBands[0] = 0f
            outBands[1] = 0f
            outBands[2] = 0f
            return
        }
        if (usingNative) {
            nativeProvider?.pollSpectrum(outBands)
        } else {
            outBands[0] = fallbackEngine.liveBass
            outBands[1] = fallbackEngine.liveMid
            outBands[2] = fallbackEngine.liveHigh
        }
    }

    actual fun playNote(midiNote: Int, velocity: Double) {
        if (isMuted) return
        if (usingNative) {
            val freq = CommonWavetableSynthEngine.midiToFreq(midiNote)
            val gain = (0.34 * velocity.coerceIn(0.2, 1.1)).toFloat()
            nativeProvider?.playNote(freq, gain, 4.6f)
        } else {
            fallbackEngine.enqueueNote(midiNote, velocity)
        }
    }

    actual fun startSustainedNote(midiNote: Int): Int {
        if (isMuted) return -1
        if (usingNative) {
            val id = nextVoiceId++
            val freq = CommonWavetableSynthEngine.midiToFreq(midiNote)
            nativeProvider?.startSustained(id, freq, 0.32f, 1.4f)
            return id
        }
        return fallbackEngine.enqueueStartSustained(midiNote)
    }

    actual fun stopSustainedNote(voiceId: Int) {
        if (voiceId <= 0) return
        if (usingNative) {
            nativeProvider?.stopSustained(voiceId)
        } else {
            fallbackEngine.enqueueStopSustained(voiceId)
        }
    }

    actual fun playErrorSound() {
        if (isMuted) return
        if (usingNative) {
            nativeProvider?.playError()
        } else {
            fallbackEngine.enqueueErrorSound()
        }
    }

    actual fun playMilestoneChime() {
        if (isMuted) return
        playNote(84, velocity = 0.55)
        playNote(91, velocity = 0.45)
    }

    actual fun playHolidayBells() {
        if (isMuted) return
        playNote(84, velocity = 0.34)
        playNote(88, velocity = 0.30)
        playNote(91, velocity = 0.34)
        playNote(96, velocity = 0.28)
    }
}
