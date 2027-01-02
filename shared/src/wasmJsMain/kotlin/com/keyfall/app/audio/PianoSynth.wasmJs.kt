@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.keyfall.app.audio

import com.keyfall.app.util.WebHost

private fun jsHasSynthTimbreSupport(): Boolean =
    js("Boolean(window.KeyfallHost && typeof window.KeyfallHost.setSynthTimbre === 'function')")

private fun jsSetSynthTimbre(timbreId: Int): Unit =
    js("{ if (window.KeyfallHost && typeof window.KeyfallHost.setSynthTimbre === 'function') { window.KeyfallHost.setSynthTimbre(timbreId); } }")

actual class PianoSynth actual constructor() {
    actual companion object {
        private const val HIT_TICK_FREQ_HZ = 880.0f
        private const val HIT_TICK_ACCENT_FREQ_HZ = 1318.51f
        private const val HIT_TICK_GAIN = 0.10f
        private const val HIT_TICK_ACCENT_GAIN = 0.145f
        private const val HIT_TICK_DECAY_RATE = 78.0f
        private const val HIT_TICK_ACCENT_DECAY_RATE = 68.0f

        actual fun midiToFreq(midi: Int): Double =
            CommonWavetableSynthEngine.midiToFreq(midi).toDouble()
    }

    private var nextVoiceId: Int = 1
    private var requestedTimbre: SynthTimbre = SynthTimbre.GRAND_PIANO

    actual val nativeSampleRate: Int
        get() = WebHost.getSynthSampleRate().takeIf { it > 0 } ?: CommonWavetableSynthEngine.DEFAULT_SAMPLE_RATE

    actual var isMuted: Boolean = false
        set(value) {
            field = value
            WebHost.setSynthMuted(value)
        }

    actual var timbre: SynthTimbre
        get() = if (jsHasSynthTimbreSupport()) requestedTimbre else SynthTimbre.GRAND_PIANO
        set(value) {
            val resolved = if (jsHasSynthTimbreSupport()) value else SynthTimbre.GRAND_PIANO
            requestedTimbre = resolved
            jsSetSynthTimbre(resolved.ordinal)
        }

    actual fun start() {
        WebHost.startSynth()
        WebHost.setSynthMuted(isMuted)
        if (jsHasSynthTimbreSupport()) {
            jsSetSynthTimbre(requestedTimbre.ordinal)
        }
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

    actual fun playHitTick(accent: Boolean) {
        if (isMuted) return
        val freq = if (accent) HIT_TICK_ACCENT_FREQ_HZ else HIT_TICK_FREQ_HZ
        val gain = if (accent) HIT_TICK_ACCENT_GAIN else HIT_TICK_GAIN
        val decay = if (accent) HIT_TICK_ACCENT_DECAY_RATE else HIT_TICK_DECAY_RATE
        WebHost.playNote(freq, gain, decay)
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
