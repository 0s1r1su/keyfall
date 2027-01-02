package com.keyfall.app.audio

import com.keyfall.app.util.PlatformLock
import kotlin.concurrent.Volatile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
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
        const val FFT_SIZE = 512
        const val FFT_RING_SIZE = 4096
        private const val FFT_RING_MASK = FFT_RING_SIZE - 1
        private const val WAVETABLE_MASK = WAVETABLE_SIZE - 1
        private const val CMD_CAP = 256
        private const val ERROR_GAIN = 0.18f
        private const val HIT_TICK_DECAY_THRESHOLD = 30.0f
        private val LN_32 = ln(32.0)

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
        class NoteOn(val freqHz: Float, val gain: Float, val decayRate: Float, val timbre: SynthTimbre) : Cmd
        class StartSustained(
            val voiceId: Int,
            val freqHz: Float,
            val gain: Float,
            val decayRate: Float,
            val timbre: SynthTimbre,
        ) : Cmd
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
        var auxPhase01: Float = 0f
        var auxPhaseInc01: Float = 0f
        var auxEnabled: Boolean = false
        var isError: Boolean = false
        var timbre: SynthTimbre = SynthTimbre.GRAND_PIANO
        var pitchNorm: Float = 0.4f
        var maxHarmonic: Int = 7
        var elapsedSamples: Int = 0
        var attackSamples: Int = 1
        var hammerSamples: Int = 0
        var invHammerSamples: Float = 0f
        var hammerNoiseState: Int = 0x13579BDF
        var hammerFilter: Float = 0f
        var gain: Float = 0f
        var env: Float = 0f
        var decayPerSample: Float = 1f
        var bright: Float = 1f
        var brightDecayPerSample: Float = 1f
        var released: Boolean = false
        var releaseGain: Float = 1f
        var releaseStep: Float = 0f
        var stealing: Boolean = false

        fun resetForNote(
            id: Int,
            freqHz: Float,
            isError: Boolean,
            gain: Float,
            decayRate: Float,
            timbre: SynthTimbre,
            sampleRate: Int,
        ) {
            val safeSr = sampleRate.coerceAtLeast(8000)
            val safeFreq = if (freqHz.isFinite() && freqHz >= 0f) freqHz else 0f
            val safeGain = if (gain.isFinite() && gain >= 0f) gain else 0f
            val safeDecay = if (decayRate.isFinite() && decayRate >= 0f) decayRate else 4.6f
            val effectiveTimbre = if (!isError && safeDecay >= HIT_TICK_DECAY_THRESHOLD) {
                SynthTimbre.GRAND_PIANO
            } else {
                timbre
            }

            // Continuous pitch register 0..1 spanning ~C2 (65.4 Hz) to ~C7 (2093 Hz)
            val ratio = ((if (safeFreq > 0f) safeFreq else 261.63f) / 65.41).coerceIn(0.25, 64.0)
            val pitch = (ln(ratio) / LN_32).toFloat().coerceIn(0f, 1f)

            active = true
            dead = false
            this.id = id
            phase01 = 0f
            phaseInc01 = (safeFreq / safeSr).coerceIn(0f, 0.49f)
            auxPhase01 = 0f
            this.isError = isError
            this.timbre = effectiveTimbre
            pitchNorm = pitch
            maxHarmonic = when {
                phaseInc01 <= 0f -> 0
                else -> (0.48f / phaseInc01).toInt().coerceIn(1, 7)
            }
            elapsedSamples = 0
            hammerSamples = 0
            invHammerSamples = 0f
            hammerNoiseState = (id * 747796405) xor (safeFreq.toBits() * 2654435761L).toInt() xor 0x9E3779B9.toInt()
            if (hammerNoiseState == 0) hammerNoiseState = 0x13579BDF
            hammerFilter = 0f

            val attackSec: Float
            val timbreDecayMult: Float
            val brightDecayRate: Float
            if (isError) {
                attackSec = 0.005f
                timbreDecayMult = 1.0f
                brightDecayRate = 6.5f
                auxPhaseInc01 = 0f
                auxEnabled = false
            } else {
                when (effectiveTimbre) {
                    SynthTimbre.GRAND_PIANO -> {
                        attackSec = 0.005f
                        timbreDecayMult = 1.0f
                        brightDecayRate = 4.0f + 5.5f * pitch
                        auxPhaseInc01 = 0f
                        auxEnabled = false
                        if (safeDecay < HIT_TICK_DECAY_THRESHOLD) {
                            hammerSamples = (safeSr * 0.0035f).toInt().coerceAtLeast(1)
                            invHammerSamples = 1f / hammerSamples
                        }
                    }
                    SynthTimbre.RHODES_EP -> {
                        attackSec = 0.006f
                        timbreDecayMult = 0.78f
                        brightDecayRate = 5.2f + 4.5f * pitch
                        auxPhaseInc01 = 4.5f / safeSr
                        auxEnabled = true
                    }
                    SynthTimbre.MUSIC_BOX -> {
                        attackSec = 0.0025f
                        timbreDecayMult = 1.30f
                        brightDecayRate = 8.5f + 5.5f * pitch
                        auxPhaseInc01 = (safeFreq * 2.756f) / safeSr
                        auxEnabled = auxPhaseInc01 > 0f && auxPhaseInc01 < 0.48f
                    }
                    SynthTimbre.NEON_SYNTH -> {
                        attackSec = 0.004f
                        timbreDecayMult = 0.85f
                        brightDecayRate = 4.8f + 3.5f * pitch
                        auxPhaseInc01 = (safeFreq * 1.005f) / safeSr
                        auxEnabled = auxPhaseInc01 > 0f && auxPhaseInc01 < 0.48f
                    }
                }
            }

            // Frequency-dependent decay: bass sings longer & warmer, treble decays faster & crisper
            val freqDecayMult = if (isError || safeDecay >= HIT_TICK_DECAY_THRESHOLD) {
                1f
            } else {
                0.58f + 1.07f * pitch
            }
            val effectiveDecay = safeDecay * freqDecayMult * timbreDecayMult

            attackSamples = (safeSr * attackSec).toInt().coerceAtLeast(1)
            this.gain = safeGain
            env = 1f
            decayPerSample = exp(-effectiveDecay.toDouble() / safeSr).toFloat()
            bright = 1f
            brightDecayPerSample = exp(-brightDecayRate.toDouble() / safeSr).toFloat()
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
            auxPhase01 = src.auxPhase01
            auxPhaseInc01 = src.auxPhaseInc01
            auxEnabled = src.auxEnabled
            isError = src.isError
            timbre = src.timbre
            pitchNorm = src.pitchNorm
            maxHarmonic = src.maxHarmonic
            elapsedSamples = src.elapsedSamples
            attackSamples = src.attackSamples
            hammerSamples = src.hammerSamples
            invHammerSamples = src.invHammerSamples
            hammerNoiseState = src.hammerNoiseState
            hammerFilter = src.hammerFilter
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
    private val spectrumLock = PlatformLock()
    private val cmdQueue = ArrayDeque<Cmd>(CMD_CAP)
    private var nextVoiceId = 1
    private val fft = FftProcessor(FFT_SIZE)
    private val fftRing = FloatArray(FFT_RING_SIZE)
    private val fftWindow = FloatArray(FFT_SIZE)
    private val fftScratch = FloatArray(3)
    private val minSpectrumHop = (sampleRate / 120).coerceIn(128, FFT_SIZE / 2)
    private val stealReleaseStep = 1f / (sampleRate * 0.005f).coerceAtLeast(1f)
    private val damperReleaseStep = 1f / (sampleRate * 0.14f).coerceAtLeast(1f)

    @Volatile private var fftWritePos: Int = 0
    private var lastFftReadPos: Int = 0
    @Volatile private var mutedState: Boolean = false

    @Volatile var timbre: SynthTimbre = SynthTimbre.GRAND_PIANO

    @Volatile var liveBass: Float = 0f
        private set
    @Volatile var liveMid: Float = 0f
        private set
    @Volatile var liveHigh: Float = 0f
        private set

    fun enqueueNote(midiNote: Int, velocity: Double = 1.0) {
        val freq = midiToFreq(midiNote)
        val gain = (0.34 * velocity.coerceIn(0.2, 1.1)).toFloat()
        val currentTimbre = timbre
        lock.withLock {
            if (cmdQueue.size < CMD_CAP) cmdQueue.addLast(Cmd.NoteOn(freq, gain, 4.6f, currentTimbre))
        }
    }

    fun enqueueStartSustained(midiNote: Int): Int {
        val freq = midiToFreq(midiNote)
        val currentTimbre = timbre
        return lock.withLock {
            val id = nextVoiceId++
            if (cmdQueue.size < CMD_CAP) cmdQueue.addLast(Cmd.StartSustained(id, freq, 0.32f, 1.4f, currentTimbre))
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

    fun pollSpectrum(outBands: FloatArray) {
        if (outBands.size < 3) return
        if (mutedState) {
            outBands[0] = 0f
            outBands[1] = 0f
            outBands[2] = 0f
            return
        }
        spectrumLock.withLock {
            val wp = fftWritePos
            val delta = wp - lastFftReadPos
            if (delta < minSpectrumHop) {
                outBands[0] = liveBass
                outBands[1] = liveMid
                outBands[2] = liveHigh
                return
            }
            lastFftReadPos = wp
            val start = wp - FFT_SIZE
            var peak = 0f
            for (i in 0 until FFT_SIZE) {
                val s = fftRing[(start + i) and FFT_RING_MASK]
                fftWindow[i] = s
                val a = abs(s)
                if (a > peak) peak = a
            }
            if (peak < 1.0e-5f) {
                val decay = 0.85f.toDouble().pow(minOf(delta, FFT_RING_SIZE).toDouble() / 512.0).toFloat()
                liveBass = (liveBass * decay).let { if (it < 1.0e-4f) 0f else it }
                liveMid = (liveMid * decay).let { if (it < 1.0e-4f) 0f else it }
                liveHigh = (liveHigh * decay).let { if (it < 1.0e-4f) 0f else it }
            } else {
                fft.analyzeFloats(fftWindow, sampleRate, fftScratch)
                liveBass = fftScratch[0]
                liveMid = fftScratch[1]
                liveHigh = fftScratch[2]
            }
            outBands[0] = liveBass
            outBands[1] = liveMid
            outBands[2] = liveHigh
        }
    }

    fun renderBlockFloats(outPcm: FloatArray, muted: Boolean) {
        drainCommands()
        mutedState = muted
        var wp = fftWritePos
        if (muted) {
            clearSlots()
            outPcm.fill(0f)
            for (i in outPcm.indices) {
                fftRing[wp and FFT_RING_MASK] = 0f
                wp++
            }
            fftWritePos = wp
            liveBass = 0f; liveMid = 0f; liveHigh = 0f
            return
        }
        var anyActive = false
        for (s in 0 until TOTAL_SLOTS) {
            if (slots[s].active && !slots[s].dead) { anyActive = true; break }
        }
        if (!anyActive) {
            outPcm.fill(0f)
            for (i in outPcm.indices) {
                fftRing[wp and FFT_RING_MASK] = 0f
                wp++
            }
            fftWritePos = wp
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
                val mh = slot.maxHarmonic
                val sample = if (slot.isError) {
                    (sampleSine(p) +
                        (if (mh >= 2) 0.5f * sampleSine(p2) else 0f) +
                        (if (mh >= 3) 0.35f * sampleSine(p3) else 0f)) * 0.6f
                } else {
                    val b = slot.bright
                    when (slot.timbre) {
                        SynthTimbre.GRAND_PIANO -> {
                            val treble = slot.pitchNorm
                            val p4 = (p * 4f).let { it - it.toInt() }
                            var v = sampleSine(p) * (0.68f - 0.12f * treble)
                            if (mh >= 2) v += sampleSine(p2) * 0.22f * (0.42f + 0.58f * b) * (0.85f + 0.30f * treble)
                            if (mh >= 3) v += sampleSine(p3) * 0.09f * b * (0.75f + 0.55f * treble)
                            if (mh >= 4) v += sampleSine(p4) * 0.04f * b * (0.50f + 1.00f * treble)
                            if (slot.elapsedSamples < slot.hammerSamples) {
                                val t = slot.elapsedSamples * slot.invHammerSamples
                                val hEnv = 4f * t * (1f - t)
                                slot.hammerNoiseState = slot.hammerNoiseState * 1664525 + 1013904223
                                val white = ((slot.hammerNoiseState ushr 8) and 0xFFFF).toFloat() * (1f / 32768f) - 1f
                                slot.hammerFilter += 0.25f * (white - slot.hammerFilter)
                                val hammerGain = 0.14f + 0.04f * (1f - treble)
                                v += slot.hammerFilter * hEnv * hammerGain
                            }
                            v
                        }
                        SynthTimbre.RHODES_EP -> {
                            val trem = 0.88f + 0.12f * sampleSine(slot.auxPhase01)
                            var v = sampleSine(p) * 0.72f
                            if (mh >= 2) v += sampleSine(p2) * 0.20f * (0.35f + 0.65f * b)
                            if (mh >= 3) v += sampleSine(p3) * 0.09f * (b * b)
                            if (mh >= 7) {
                                val p7 = (p * 7f).let { it - it.toInt() }
                                v += sampleSine(p7) * 0.05f * (b * b)
                            }
                            v * trem
                        }
                        SynthTimbre.MUSIC_BOX -> {
                            var v = sampleSine(p) * 0.62f
                            if (slot.auxEnabled) v += sampleSine(slot.auxPhase01) * (0.28f * b * b)
                            if (mh >= 4) {
                                val p4 = (p * 4f).let { it - it.toInt() }
                                v += sampleSine(p4) * (0.14f * b)
                            }
                            if (mh >= 6) {
                                val p6 = (p * 6f).let { it - it.toInt() }
                                v += sampleSine(p6) * (0.06f * b * b)
                            }
                            v * 0.90f
                        }
                        SynthTimbre.NEON_SYNTH -> {
                            var oscA = sampleSine(p) * 0.48f
                            if (mh >= 2) oscA += sampleSine(p2) * 0.24f * (0.45f + 0.55f * b)
                            if (mh >= 3) oscA += sampleSine(p3) * 0.14f * b
                            if (mh >= 4) {
                                val p4 = (p * 4f).let { it - it.toInt() }
                                oscA += sampleSine(p4) * 0.08f * b
                            }
                            if (mh >= 5) {
                                val p5 = (p * 5f).let { it - it.toInt() }
                                oscA += sampleSine(p5) * 0.05f * b
                            }
                            var oscB = 0f
                            if (slot.auxEnabled) {
                                val ap = slot.auxPhase01
                                oscB = sampleSine(ap) * 0.45f
                                if (slot.auxPhaseInc01 * 2f < 0.48f) {
                                    val ap2 = (ap * 2f).let { it - it.toInt() }
                                    oscB += sampleSine(ap2) * 0.20f * (0.40f + 0.60f * b)
                                }
                            }
                            oscA * 0.66f + oscB * 0.34f
                        }
                    }
                }
                mix += sample * totalEnv * slot.gain
                slot.phase01 += slot.phaseInc01
                if (slot.phase01 >= 1f) slot.phase01 -= 1f
                if (slot.auxEnabled) {
                    slot.auxPhase01 += slot.auxPhaseInc01
                    if (slot.auxPhase01 >= 1f) slot.auxPhase01 -= 1f
                }
                slot.env *= slot.decayPerSample
                slot.bright *= slot.brightDecayPerSample
                if (slot.bright < 1.0e-5f) slot.bright = 0f
                slot.elapsedSamples++
            }
            val safeMix = if (mix.isFinite()) mix else 0f
            val shaped = tanh((safeMix * 1.15f).toDouble()).toFloat() * 0.92f
            outPcm[i] = shaped
            fftRing[wp and FFT_RING_MASK] = shaped
            wp++
        }
        fftWritePos = wp
    }

    private fun drainCommands() {
        while (true) {
            val cmd = lock.withLock { cmdQueue.removeFirstOrNull() } ?: break
            when (cmd) {
                is Cmd.NoteOn -> acquirePrimarySlot().resetForNote(0, cmd.freqHz, false, cmd.gain, cmd.decayRate, cmd.timbre, sampleRate)
                is Cmd.StartSustained -> acquirePrimarySlot().resetForNote(cmd.voiceId, cmd.freqHz, false, cmd.gain, cmd.decayRate, cmd.timbre, sampleRate)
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
                    acquirePrimarySlot().resetForNote(0, f, true, ERROR_GAIN, 7.5f, SynthTimbre.GRAND_PIANO, sampleRate)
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
