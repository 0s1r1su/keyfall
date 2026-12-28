package com.keyfall.app.audio

import com.keyfall.app.util.PlatformLock
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure-Kotlin multiplatform polyphonic wavetable piano DSP renderer (14 primary + 4 steal-tail slots).
 * Used as fallback when a native C++ audio callback is unavailable and for cross-platform unit tests.
 */
class CommonWavetableSynthEngine(
    private val sampleRate: Int = DEFAULT_SAMPLE_RATE,
) {
    companion object {
        const val DEFAULT_SAMPLE_RATE = 48000
        const val MAX_VOICES = 14
        const val STEAL_TAIL_SLOTS = 4
        const val TOTAL_SLOTS = MAX_VOICES + STEAL_TAIL_SLOTS
        const val WAVETABLE_SIZE = 2048
        private const val WAVETABLE_MASK = WAVETABLE_SIZE - 1
        private const val CMD_CAP = 256

        private val SINE_TABLE = FloatArray(WAVETABLE_SIZE) { i ->
            sin(2.0 * PI * i / WAVETABLE_SIZE).toFloat()
        }
        private val ERROR_FREQS = floatArrayOf(123.47f, 130.81f, 185.0f)

        fun midiToFreq(midi: Int): Float =
            (440.0 * 2.0.pow((midi - 69) / 12.0)).toFloat()

        fun sampleSine(phase01: Float): Float {
            val wrapped = phase01 - phase01.toInt()
            val norm = if (wrapped < 0f) wrapped + 1f else wrapped
            val scaled = norm * WAVETABLE_SIZE
            val idx0 = scaled.toInt() and WAVETABLE_MASK
            val frac = scaled - scaled.toInt()
            val a = SINE_TABLE[idx0]
            val b = SINE_TABLE[(idx0 + 1) and WAVETABLE_MASK]
            return a + (b - a) * frac
        }
    }

    private sealed interface Cmd {
        class NoteOn(val freqHz: Float, val gain: Float, val decayRate: Float) : Cmd
        class StartSustained(val voiceId: Int, val freqHz: Float, val gain: Float, val decayRate: Float) : Cmd
        class StopSustained(val voiceId: Int) : Cmd
        data object PlayError : Cmd
        data object Clear : Cmd
    }

    private class VoiceSlot {
        var active: Boolean = false
        var dead: Boolean = true
        var id: Int = 0
        var phase01: Float = 0f
        var phaseInc01: Float = 0f
        var isError: Boolean = false
        var elapsedSamples: Int = 0
        var attackSamples: Int = 1
        var gain: Float = 0f
        var env: Float = 0f
        var decayPerSample: Float = 1f
        var bright: Float = 1f
        var brightDecayPerSample: Float = 1f
        var released: Boolean = false
        var releaseGain: Float = 1f
        var releaseStep: Float = 0f
        var stealing: Boolean = false

        fun resetForNote(id: Int, freqHz: Float, isError: Boolean, gain: Float, decayRate: Float, sampleRate: Int) {
            active = true
            dead = false
            this.id = id
            phase01 = 0f
            phaseInc01 = (freqHz / sampleRate).coerceIn(0f, 0.49f)
            this.isError = isError
            elapsedSamples = 0
            attackSamples = (sampleRate * 0.005f).toInt().coerceAtLeast(1)
            this.gain = gain
            env = 1f
            decayPerSample = exp(-decayRate.toDouble() / sampleRate).toFloat()
            bright = 1f
            brightDecayPerSample = exp(-6.5 / sampleRate).toFloat()
            released = false
            releaseGain = 1f
            releaseStep = 0f
            stealing = false
        }

        fun copyFromForSteal(src: VoiceSlot, stealReleaseStep: Float) {
            active = true
            dead = false
            id = src.id
            phase01 = src.phase01
            phaseInc01 = src.phaseInc01
            isError = src.isError
            elapsedSamples = src.elapsedSamples
            attackSamples = src.attackSamples
            gain = src.gain
            env = src.env
            decayPerSample = src.decayPerSample
            bright = src.bright
            brightDecayPerSample = src.brightDecayPerSample
            released = true
            releaseGain = src.releaseGain
            releaseStep = stealReleaseStep
            stealing = true
        }
    }

    private val slots = Array(TOTAL_SLOTS) { VoiceSlot() }
    private val lock = PlatformLock()
    private val cmdQueue = ArrayDeque<Cmd>(CMD_CAP)
    private var nextVoiceId = 1
    private val fft = FftProcessor(512)
    private val fftScratch = FloatArray(3)
    private val stealReleaseStep = 1f / (sampleRate * 0.005f).coerceAtLeast(1f)
    private val damperReleaseStep = 1f / (sampleRate * 0.14f).coerceAtLeast(1f)

    @Volatile var liveBass: Float = 0f
        private set
    @Volatile var liveMid: Float = 0f
        private set
    @Volatile var liveHigh: Float = 0f
        private set

    fun enqueueNote(midiNote: Int, velocity: Double = 1.0) {
        val freq = midiToFreq(midiNote)
        val gain = (0.34 * velocity.coerceIn(0.2, 1.1)).toFloat()
        lock.withLock {
            if (cmdQueue.size < CMD_CAP) cmdQueue.addLast(Cmd.NoteOn(freq, gain, 4.6f))
        }
    }

    fun enqueueStartSustained(midiNote: Int): Int {
        val freq = midiToFreq(midiNote)
        return lock.withLock {
            val id = nextVoiceId++
            if (cmdQueue.size < CMD_CAP) cmdQueue.addLast(Cmd.StartSustained(id, freq, 0.32f, 1.4f))
            id
        }
    }

    fun enqueueStopSustained(voiceId: Int) {
        if (voiceId <= 0) return
        lock.withLock {
            if (cmdQueue.size < CMD_CAP) cmdQueue.addLast(Cmd.StopSustained(voiceId))
        }
    }

    fun enqueueErrorSound() {
        lock.withLock {
            if (cmdQueue.size < CMD_CAP) cmdQueue.addLast(Cmd.PlayError)
        }
    }

    fun clear() {
        lock.withLock {
            cmdQueue.clear()
            cmdQueue.addLast(Cmd.Clear)
        }
    }

    fun renderBlockFloats(outPcm: FloatArray, muted: Boolean) {
        drainCommands()
        if (muted) {
            clearSlots()
            outPcm.fill(0f)
            liveBass = 0f; liveMid = 0f; liveHigh = 0f
            return
        }
        var anyActive = false
        for (s in 0 until TOTAL_SLOTS) {
            if (slots[s].active && !slots[s].dead) { anyActive = true; break }
        }
        if (!anyActive) {
            outPcm.fill(0f)
            liveBass *= 0.85f; liveMid *= 0.85f; liveHigh *= 0.85f
            return
        }
        for (i in outPcm.indices) {
            var mix = 0f
            for (s in 0 until TOTAL_SLOTS) {
                val slot = slots[s]
                if (!slot.active || slot.dead) continue
                val attack = if (slot.elapsedSamples < slot.attackSamples) {
                    slot.elapsedSamples.toFloat() / slot.attackSamples
                } else 1f
                var totalEnv = attack * slot.env
                if (slot.released) {
                    slot.releaseGain = (slot.releaseGain - slot.releaseStep).coerceAtLeast(0f)
                    totalEnv *= slot.releaseGain
                }
                if ((slot.released && slot.releaseGain <= 0f) ||
                    (!slot.stealing && totalEnv < 0.0012f && slot.elapsedSamples > slot.attackSamples)
                ) {
                    slot.dead = true; slot.active = false; continue
                }
                val p = slot.phase01
                val p2 = (p * 2f).let { it - it.toInt() }
                val p3 = (p * 3f).let { it - it.toInt() }
                val sample = if (slot.isError) {
                    (sampleSine(p) + 0.5f * sampleSine(p2) + 0.35f * sampleSine(p3)) * 0.6f
                } else {
                    val p4 = (p * 4f).let { it - it.toInt() }
                    val b = slot.bright
                    sampleSine(p) * 0.62f +
                        sampleSine(p2) * 0.24f * (0.4f + 0.6f * b) +
                        sampleSine(p3) * 0.10f * b +
                        sampleSine(p4) * 0.04f * b
                }
                mix += sample * totalEnv * slot.gain
                slot.phase01 += slot.phaseInc01
                if (slot.phase01 >= 1f) slot.phase01 -= 1f
                slot.env *= slot.decayPerSample
                slot.bright *= slot.brightDecayPerSample
                slot.elapsedSamples++
            }
            val safeMix = if (mix.isFinite()) mix else 0f
            outPcm[i] = tanh((safeMix * 1.15f).toDouble()).toFloat() * 0.92f
        }
        fft.analyzeFloats(outPcm, sampleRate, fftScratch)
        liveBass = fftScratch[0]
        liveMid = fftScratch[1]
        liveHigh = fftScratch[2]
    }

    private fun drainCommands() {
        while (true) {
            val cmd = lock.withLock { cmdQueue.removeFirstOrNull() } ?: break
            when (cmd) {
                is Cmd.NoteOn -> acquirePrimarySlot().resetForNote(0, cmd.freqHz, false, cmd.gain, cmd.decayRate, sampleRate)
                is Cmd.StartSustained -> acquirePrimarySlot().resetForNote(cmd.voiceId, cmd.freqHz, false, cmd.gain, cmd.decayRate, sampleRate)
                is Cmd.StopSustained -> {
                    for (s in 0 until TOTAL_SLOTS) {
                        val slot = slots[s]
                        if (slot.active && !slot.dead && slot.id == cmd.voiceId && !slot.released) {
                            slot.released = true
                            slot.releaseStep = damperReleaseStep
                        }
                    }
                }
                Cmd.PlayError -> for (f in ERROR_FREQS) {
                    acquirePrimarySlot().resetForNote(0, f, true, 0.28f, 7.5f, sampleRate)
                }
                Cmd.Clear -> clearSlots()
            }
        }
    }

    private fun clearSlots() {
        for (s in 0 until TOTAL_SLOTS) {
            slots[s].active = false
            slots[s].dead = true
        }
    }

    private fun acquirePrimarySlot(): VoiceSlot {
        var quietest = slots[0]
        var quietestLevel = Float.MAX_VALUE
        for (i in 0 until MAX_VOICES) {
            val slot = slots[i]
            if (!slot.active || slot.dead) return slot
            val level = slot.env * slot.gain * slot.releaseGain
            if (level < quietestLevel) {
                quietestLevel = level
                quietest = slot
            }
        }
        val tail = acquireStealTailSlot()
        tail.copyFromForSteal(quietest, stealReleaseStep)
        return quietest
    }

    private fun acquireStealTailSlot(): VoiceSlot {
        var quietest = slots[MAX_VOICES]
        var quietestLevel = Float.MAX_VALUE
        for (i in MAX_VOICES until TOTAL_SLOTS) {
            val tail = slots[i]
            if (!tail.active || tail.dead) return tail
            val level = tail.env * tail.gain * tail.releaseGain
            if (level < quietestLevel) {
                quietestLevel = level
                quietest = tail
            }
        }
        return quietest
    }
}
