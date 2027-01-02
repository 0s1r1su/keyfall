package com.keyfall.app.audio

enum class SynthTimbre(val label: String) {
    GRAND_PIANO("Рояль"),
    RHODES_EP("Rhodes EP"),
    MUSIC_BOX("Шкатулка"),
    NEON_SYNTH("Неон-синт"),
}

/**
 * Multiplatform low-latency real-time polyphonic piano synthesizer.
 * - Android: Google Oboe (`libkeyfall_audio.so`) with `AudioTrack` + `SynthRenderer` fallback.
 * - iOS: CoreAudio RemoteIO C++ wavetable synth (registered via Swift/Obj-C bridge) with
 *   pure-Kotlin [CommonWavetableSynthEngine] fallback.
 */
expect class PianoSynth() {
    val nativeSampleRate: Int
    var isMuted: Boolean
    var timbre: SynthTimbre

    fun start()
    fun stop()
    fun pollSpectrum(outBands: FloatArray)
    fun playNote(midiNote: Int, velocity: Double = 1.0)
    fun playHitTick(accent: Boolean = false)
    fun startSustainedNote(midiNote: Int): Int
    fun stopSustainedNote(voiceId: Int)
    fun playErrorSound()
    fun playMilestoneChime()
    fun playHolidayBells()

    companion object {
        fun midiToFreq(midi: Int): Double
    }
}
