package com.keyfall.app.audio

import com.keyfall.app.util.WebHost

actual class PianoSynth actual constructor() {
    actual companion object {
        actual fun midiToFreq(midi: Int): Double =
            CommonWavetableSynthEngine.midiToFreq(midi).toDouble()
    }

    private var nextVoiceId: Int = 1

    actual val nativeSampleRate: Int
        get() = WebHost.getSynthSampleRate().takeIf { it > 0 } ?: CommonWavetableSynthEngine.DEFAULT_SAMPLE_RATE

    actual var isMuted: Boolean = false
        set(value) {
            field = value
            WebHost.setSynthMuted(value)
        }

    actual fun start() {
        WebHost.startSynth()
        WebHost.setSynthMuted(isMuted)
    }

    actual fun stop() {
        WebHost.stopSynth()
    }

    actual fun pollSpectrum(outBands: FloatArray) {
        if (isMuted) {
            if (outBands.size >= 3) {
                outBands[0] = 0f
                outBands[1] = 0f
                outBands[2] = 0f
            }
            return
        }
        WebHost.pollSpectrum(outBands)
    }

    actual fun playNote(midiNote: Int, velocity: Double) {
        if (isMuted) return
        val freq = CommonWavetableSynthEngine.midiToFreq(midiNote)
        val gain = (0.34 * velocity.coerceIn(0.2, 1.1)).toFloat()
        WebHost.playNote(freq, gain, 4.6f)
    }

    actual fun startSustainedNote(midiNote: Int): Int {
        if (isMuted) return -1
        val id = nextVoiceId++
        val freq = CommonWavetableSynthEngine.midiToFreq(midiNote)
        WebHost.startSustained(id, freq, 0.32f, 1.4f)
        return id
    }

    actual fun stopSustainedNote(voiceId: Int) {
        if (voiceId <= 0) return
        WebHost.stopSustained(voiceId)
    }

    actual fun playErrorSound() {
        if (isMuted) return
        WebHost.playError()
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
