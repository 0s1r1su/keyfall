package com.keyfall.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.keyfall.app.util.AppLog
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Pure-JVM, zero-allocation real-time polyphonic wavetable piano DSP renderer.
 * Uses a pre-allocated voice pool ([MAX_VOICES] primary slots + [STEAL_TAIL_SLOTS] click-free
 * 5 ms fade-out tail slots), a 2048-point precomputed sine wavetable with linear interpolation,
 * multiplicative per-sample envelopes (zero `exp()`/`sin()` in the sample loop), and a
 * lock-free [ConcurrentLinkedQueue] command queue.
 */
class SynthRenderer(
    private val sampleRate: Int = DEFAULT_SAMPLE_RATE,
) {
    companion object {
        const val DEFAULT_SAMPLE_RATE = 44100
        const val MAX_VOICES = 14
        const val STEAL_TAIL_SLOTS = 4
        const val TOTAL_SLOTS = MAX_VOICES + STEAL_TAIL_SLOTS
        const val WAVETABLE_SIZE = 2048
        const val FFT_SIZE = 512
        const val FFT_RING_SIZE = 4096
        private const val FFT_RING_MASK = FFT_RING_SIZE - 1
        private const val WAVETABLE_MASK = WAVETABLE_SIZE - 1
        private const val ERROR_GAIN = 0.18f
        private const val HIT_TICK_DECAY_THRESHOLD = 30.0f
        private val LN_32 = ln(32.0)

        private val SINE_TABLE = FloatArray(WAVETABLE_SIZE) { i ->
            sin(2.0 * PI * i / WAVETABLE_SIZE).toFloat()
        }

        private val ERROR_FREQS = floatArrayOf(123.47f, 130.81f, 185.0f)
        internal const val HIT_TICK_FREQ_HZ = 880.0f
        internal const val HIT_TICK_ACCENT_FREQ_HZ = 1318.51f
        internal const val HIT_TICK_GAIN = 0.10f
        internal const val HIT_TICK_ACCENT_GAIN = 0.145f
        internal const val HIT_TICK_DECAY_RATE = 78.0f
        internal const val HIT_TICK_ACCENT_DECAY_RATE = 68.0f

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

    private sealed interface SynthCommand {
        class NoteOn(
            val freqHz: Float,
            val gain: Float,
            val decayRate: Float,
            val timbre: SynthTimbre,
        ) : SynthCommand
        class StartSustained(
            val voiceId: Int,
            val freqHz: Float,
            val gain: Float,
            val decayRate: Float,
            val timbre: SynthTimbre,
        ) : SynthCommand
        class StopSustained(val voiceId: Int) : SynthCommand
        object PlayError : SynthCommand
        object Clear : SynthCommand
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
        var isSustained: Boolean = false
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
            isSustained: Boolean,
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

            this.active = true
            this.dead = false
            this.id = id
            this.phase01 = 0f
            this.phaseInc01 = (safeFreq / safeSr).coerceIn(0f, 0.49f)
            this.auxPhase01 = 0f
            this.isSustained = isSustained
            this.isError = isError
            this.timbre = effectiveTimbre
            this.pitchNorm = pitch
            this.maxHarmonic = when {
                this.phaseInc01 <= 0f -> 0
                else -> (0.48f / this.phaseInc01).toInt().coerceIn(1, 7)
            }
            this.elapsedSamples = 0
            this.hammerSamples = 0
            this.invHammerSamples = 0f
            var seed = (id * 747796405) xor (safeFreq.toBits() * 2654435761L).toInt() xor 0x9E3779B9.toInt()
            if (seed == 0) seed = 0x13579BDF
            this.hammerNoiseState = seed
            this.hammerFilter = 0f

            val attackSec: Float
            val timbreDecayMult: Float
            val brightDecayRate: Float
            if (isError) {
                attackSec = 0.005f
                timbreDecayMult = 1.0f
                brightDecayRate = 6.5f
                this.auxPhaseInc01 = 0f
                this.auxEnabled = false
            } else {
                when (effectiveTimbre) {
                    SynthTimbre.GRAND_PIANO -> {
                        attackSec = 0.005f
                        timbreDecayMult = 1.0f
                        brightDecayRate = 4.0f + 5.5f * pitch
                        this.auxPhaseInc01 = 0f
                        this.auxEnabled = false
                        if (safeDecay < HIT_TICK_DECAY_THRESHOLD) {
                            this.hammerSamples = (safeSr * 0.0035f).toInt().coerceAtLeast(1)
                            this.invHammerSamples = 1f / this.hammerSamples
                        }
                    }
                    SynthTimbre.RHODES_EP -> {
                        attackSec = 0.006f
                        timbreDecayMult = 0.78f
                        brightDecayRate = 5.2f + 4.5f * pitch
                        this.auxPhaseInc01 = 4.5f / safeSr
                        this.auxEnabled = true
                    }
                    SynthTimbre.MUSIC_BOX -> {
                        attackSec = 0.0025f
                        timbreDecayMult = 1.30f
                        brightDecayRate = 8.5f + 5.5f * pitch
                        this.auxPhaseInc01 = (safeFreq * 2.756f) / safeSr
                        this.auxEnabled = this.auxPhaseInc01 > 0f && this.auxPhaseInc01 < 0.48f
                    }
                    SynthTimbre.NEON_SYNTH -> {
                        attackSec = 0.004f
                        timbreDecayMult = 0.85f
                        brightDecayRate = 4.8f + 3.5f * pitch
                        this.auxPhaseInc01 = (safeFreq * 1.005f) / safeSr
                        this.auxEnabled = this.auxPhaseInc01 > 0f && this.auxPhaseInc01 < 0.48f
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

            this.attackSamples = (safeSr * attackSec).toInt().coerceAtLeast(1)
            this.gain = safeGain
            this.env = 1f
            this.decayPerSample = exp(-effectiveDecay.toDouble() / safeSr).toFloat()
            this.bright = 1f
            this.brightDecayPerSample = exp(-brightDecayRate.toDouble() / safeSr).toFloat()
            this.released = false
            this.releaseGain = 1f
            this.releaseStep = 0f
            this.stealing = false
        }

        fun copyFromForSteal(src: VoiceSlot, stealReleaseStep: Float) {
            this.active = true
            this.dead = false
            this.id = src.id
            this.phase01 = src.phase01
            this.phaseInc01 = src.phaseInc01
            this.auxPhase01 = src.auxPhase01
            this.auxPhaseInc01 = src.auxPhaseInc01
            this.auxEnabled = src.auxEnabled
            this.isSustained = src.isSustained
            this.isError = src.isError
            this.timbre = src.timbre
            this.pitchNorm = src.pitchNorm
            this.maxHarmonic = src.maxHarmonic
            this.elapsedSamples = src.elapsedSamples
            this.attackSamples = src.attackSamples
            this.hammerSamples = src.hammerSamples
            this.invHammerSamples = src.invHammerSamples
            this.hammerNoiseState = src.hammerNoiseState
            this.hammerFilter = src.hammerFilter
            this.gain = src.gain
            this.env = src.env
            this.decayPerSample = src.decayPerSample
            this.bright = src.bright
            this.brightDecayPerSample = src.brightDecayPerSample
            this.released = true
            this.releaseGain = src.releaseGain
            this.releaseStep = stealReleaseStep
            this.stealing = true
        }
    }

    private val slots = Array(TOTAL_SLOTS) { VoiceSlot() }
    private val commandQueue = ConcurrentLinkedQueue<SynthCommand>()
    private val nextVoiceId = AtomicInteger(1)
    private val spectrumLock = Any()
    private val fft = FftProcessor(FFT_SIZE)
    private val fftRing = FloatArray(FFT_RING_SIZE)
    private val fftWindow = FloatArray(FFT_SIZE)
    private val fftScratch = FloatArray(3)
    private val fftWritePos = AtomicInteger(0)
    private var lastFftReadPos: Int = 0
    private val minSpectrumHop = (sampleRate / 120).coerceIn(128, FFT_SIZE / 2)

    @Volatile private var mutedState: Boolean = false
    @Volatile var timbre: SynthTimbre = SynthTimbre.GRAND_PIANO

    @Volatile var liveBass: Float = 0f
        private set
    @Volatile var liveMid: Float = 0f
        private set
    @Volatile var liveHigh: Float = 0f
        private set

    private val stealReleaseStep: Float = 1f / (sampleRate * 0.005f).coerceAtLeast(1f)
    private val damperReleaseStep: Float = 1f / (sampleRate * 0.14f).coerceAtLeast(1f)

    fun enqueueNote(midiNote: Int, velocity: Double = 1.0) {
        val freq = midiToFreq(midiNote)
        val gain = (0.34 * velocity.coerceIn(0.2, 1.1)).toFloat()
        commandQueue.offer(SynthCommand.NoteOn(freqHz = freq, gain = gain, decayRate = 4.6f, timbre = timbre))
    }

    fun enqueueHitTick(accent: Boolean = false) {
        val freq = if (accent) HIT_TICK_ACCENT_FREQ_HZ else HIT_TICK_FREQ_HZ
        val gain = if (accent) HIT_TICK_ACCENT_GAIN else HIT_TICK_GAIN
        val decay = if (accent) HIT_TICK_ACCENT_DECAY_RATE else HIT_TICK_DECAY_RATE
        commandQueue.offer(SynthCommand.NoteOn(freqHz = freq, gain = gain, decayRate = decay, timbre = SynthTimbre.GRAND_PIANO))
    }

    fun enqueueStartSustained(midiNote: Int): Int {
        val id = nextVoiceId.getAndIncrement()
        val freq = midiToFreq(midiNote)
        commandQueue.offer(
            SynthCommand.StartSustained(
                voiceId = id,
                freqHz = freq,
                gain = 0.32f,
                decayRate = 1.4f,
                timbre = timbre,
            )
        )
        return id
    }

    fun enqueueStopSustained(voiceId: Int) {
        if (voiceId <= 0) return
        commandQueue.offer(SynthCommand.StopSustained(voiceId))
    }

    fun enqueueErrorSound() {
        commandQueue.offer(SynthCommand.PlayError)
    }

    fun clear() {
        commandQueue.clear()
        commandQueue.offer(SynthCommand.Clear)
    }

    fun pollSpectrum(outBands: FloatArray) {
        if (outBands.size < 3) return
        if (mutedState) {
            outBands[0] = 0f
            outBands[1] = 0f
            outBands[2] = 0f
            return
        }
        synchronized(spectrumLock) {
            val wp = fftWritePos.get()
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

    fun renderBlock(outPcm: ShortArray, muted: Boolean) {
        drainCommands()
        mutedState = muted
        var wp = fftWritePos.get()

        if (muted) {
            clearSlots()
            outPcm.fill(0)
            for (i in outPcm.indices) {
                fftRing[wp and FFT_RING_MASK] = 0f
                wp++
            }
            fftWritePos.set(wp)
            liveBass = 0f
            liveMid = 0f
            liveHigh = 0f
            return
        }

        var anyActive = false
        for (s in 0 until TOTAL_SLOTS) {
            val slot = slots[s]
            if (slot.active && !slot.dead) {
                anyActive = true
                break
            }
        }
        if (!anyActive) {
            outPcm.fill(0)
            for (i in outPcm.indices) {
                fftRing[wp and FFT_RING_MASK] = 0f
                wp++
            }
            fftWritePos.set(wp)
            return
        }

        for (i in outPcm.indices) {
            var mix = 0f
            for (s in 0 until TOTAL_SLOTS) {
                val slot = slots[s]
                if (!slot.active || slot.dead) continue

                val attack = if (slot.elapsedSamples < slot.attackSamples) {
                    slot.elapsedSamples.toFloat() / slot.attackSamples
                } else {
                    1f
                }

                var totalEnv = attack * slot.env
                if (slot.released) {
                    slot.releaseGain = (slot.releaseGain - slot.releaseStep).coerceAtLeast(0f)
                    totalEnv *= slot.releaseGain
                }

                if ((slot.released && slot.releaseGain <= 0f) ||
                    (!slot.stealing && totalEnv < 0.0012f && slot.elapsedSamples > slot.attackSamples)
                ) {
                    slot.dead = true
                    slot.active = false
                    continue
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
            fftRing[wp and FFT_RING_MASK] = shaped
            wp++
            outPcm[i] = (shaped * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

        fftWritePos.set(wp)
    }

    private fun drainCommands() {
        while (true) {
            val cmd = commandQueue.poll() ?: break
            when (cmd) {
                is SynthCommand.NoteOn -> {
                    val slot = acquirePrimarySlot()
                    slot.resetForNote(
                        id = 0,
                        freqHz = cmd.freqHz,
                        isSustained = false,
                        isError = false,
                        gain = cmd.gain,
                        decayRate = cmd.decayRate,
                        timbre = cmd.timbre,
                        sampleRate = sampleRate,
                    )
                }
                is SynthCommand.StartSustained -> {
                    val slot = acquirePrimarySlot()
                    slot.resetForNote(
                        id = cmd.voiceId,
                        freqHz = cmd.freqHz,
                        isSustained = true,
                        isError = false,
                        gain = cmd.gain,
                        decayRate = cmd.decayRate,
                        timbre = cmd.timbre,
                        sampleRate = sampleRate,
                    )
                }
                is SynthCommand.StopSustained -> {
                    for (s in 0 until TOTAL_SLOTS) {
                        val slot = slots[s]
                        if (slot.active && !slot.dead && slot.id == cmd.voiceId && !slot.released) {
                            slot.released = true
                            slot.releaseStep = damperReleaseStep
                        }
                    }
                }
                SynthCommand.PlayError -> {
                    for (freq in ERROR_FREQS) {
                        val slot = acquirePrimarySlot()
                        slot.resetForNote(
                            id = 0,
                            freqHz = freq,
                            isSustained = false,
                            isError = true,
                            gain = ERROR_GAIN,
                            decayRate = 7.5f,
                            timbre = SynthTimbre.GRAND_PIANO,
                            sampleRate = sampleRate,
                        )
                    }
                }
                SynthCommand.Clear -> clearSlots()
            }
        }
    }

    private fun clearSlots() {
        for (s in 0 until TOTAL_SLOTS) {
            val slot = slots[s]
            slot.active = false
            slot.dead = true
        }
    }

    private fun acquirePrimarySlot(): VoiceSlot {
        var quietestSlot = slots[0]
        var quietestLevel = Float.MAX_VALUE

        for (i in 0 until MAX_VOICES) {
            val slot = slots[i]
            if (!slot.active || slot.dead) {
                return slot
            }
            val level = slot.env * slot.gain * slot.releaseGain
            if (level < quietestLevel) {
                quietestLevel = level
                quietestSlot = slot
            }
        }

        // All MAX_VOICES slots are busy: move the quietest slot to a steal-tail slot for 5ms fade-out
        val tailSlot = acquireStealTailSlot()
        tailSlot.copyFromForSteal(quietestSlot, stealReleaseStep)
        return quietestSlot
    }

    private fun acquireStealTailSlot(): VoiceSlot {
        var quietestTail = slots[MAX_VOICES]
        var quietestLevel = Float.MAX_VALUE

        for (i in MAX_VOICES until TOTAL_SLOTS) {
            val tail = slots[i]
            if (!tail.active || tail.dead) {
                return tail
            }
            val level = tail.env * tail.gain * tail.releaseGain
            if (level < quietestLevel) {
                quietestLevel = level
                quietestTail = tail
            }
        }
        return quietestTail
    }
}

/**
 * Low-latency real-time polyphonic piano synthesizer.
 * Uses native Google Oboe (`libkeyfall_audio.so`) at the device's hardware sample rate
 * when available, and gracefully falls back to Android [AudioTrack] + [SynthRenderer]
 * otherwise (e.g., unsupported emulators or pure-JVM unit tests).
 */
actual class PianoSynth actual constructor() {

    actual companion object {
        private const val TAG = "PianoSynth"
        private const val SAMPLE_RATE = SynthRenderer.DEFAULT_SAMPLE_RATE
        private const val BUFFER_FRAMES = 512
        private const val HIT_TICK_MIN_INTERVAL_NS = 12_000_000L

        actual fun midiToFreq(midi: Int): Double {
            return 440.0 * 2.0.pow((midi - 69) / 12.0)
        }
    }

    private val renderer = SynthRenderer(SAMPLE_RATE)
    private val nextNativeVoiceId = AtomicInteger(1)
    private val lastHitTickNs = AtomicLong(0L)
    private val lifecycleLock = Any()

    @Volatile
    private var isRunning = false

    @Volatile
    var usingNativeOboe: Boolean = false
        private set

    @Volatile
    private var cachedNativeSampleRate: Int = SAMPLE_RATE

    actual val nativeSampleRate: Int
        get() = if (usingNativeOboe) {
            try {
                val sr = NativeOboeSynth.nativeGetSampleRate()
                if (sr > 0) sr else cachedNativeSampleRate
            } catch (_: LinkageError) {
                cachedNativeSampleRate
            }
        } else {
            SAMPLE_RATE
        }

    @Volatile
    actual var isMuted: Boolean = false
        set(value) {
            field = value
            if (usingNativeOboe) {
                try {
                    NativeOboeSynth.nativeSetMuted(value)
                } catch (_: LinkageError) {
                    // Ignore if native library unavailable
                }
            }
        }

    @Volatile
    actual var timbre: SynthTimbre = SynthTimbre.GRAND_PIANO
        set(value) {
            field = value
            renderer.timbre = value
            if (usingNativeOboe) {
                try {
                    NativeOboeSynth.nativeSetTimbre(value.ordinal)
                } catch (_: LinkageError) {
                    // Ignore if native library unavailable
                }
            }
        }

    private var audioThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    actual fun start() {
        synchronized(lifecycleLock) {
            if (isRunning) return

            if (tryStartNativeOboe()) {
                isRunning = true
                return
            }

            usingNativeOboe = false
            cachedNativeSampleRate = SAMPLE_RATE
            isRunning = true

            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(BUFFER_FRAMES * 4)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            audioTrack = track
            track.play()

            audioThread = Thread(::renderLoop, "KeyfallAudioSynth").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        }
    }

    private fun tryStartNativeOboe(): Boolean {
        if (!NativeOboeSynth.ensureLoaded()) {
            return false
        }
        return try {
            val started = NativeOboeSynth.nativeStart()
            if (started) {
                val sr = NativeOboeSynth.nativeGetSampleRate()
                cachedNativeSampleRate = if (sr > 0) sr else 48000
                usingNativeOboe = true
                NativeOboeSynth.nativeSetMuted(isMuted)
                NativeOboeSynth.nativeSetTimbre(timbre.ordinal)
                true
            } else {
                AppLog.w(TAG, "Native Oboe failed to start; falling back to AudioTrack")
                false
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "Native Oboe startup error; falling back to AudioTrack", t)
            usingNativeOboe = false
            false
        }
    }

    actual fun stop() {
        synchronized(lifecycleLock) {
            if (!isRunning && !usingNativeOboe && audioTrack == null) return
            isRunning = false

            if (usingNativeOboe) {
                usingNativeOboe = false
                cachedNativeSampleRate = SAMPLE_RATE
                try {
                    NativeOboeSynth.nativeClear()
                    NativeOboeSynth.nativeStop()
                } catch (t: Throwable) {
                    AppLog.w(TAG, "Native Oboe teardown failed", t)
                }
                return
            }

            audioThread?.join(300)
            audioThread = null
            renderer.clear()
            audioTrack?.let { track ->
                try {
                    track.pause()
                    track.flush()
                    track.stop()
                    track.release()
                } catch (e: IllegalStateException) {
                    AppLog.w(TAG, "AudioTrack teardown failed", e)
                }
            }
            audioTrack = null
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
        if (usingNativeOboe) {
            try {
                NativeOboeSynth.nativePollSpectrum(outBands)
                return
            } catch (_: LinkageError) {
                // Fall back to renderer values
            }
        }
        renderer.pollSpectrum(outBands)
    }

    actual fun playNote(midiNote: Int, velocity: Double) {
        if (isMuted) return
        if (usingNativeOboe) {
            val freq = SynthRenderer.midiToFreq(midiNote)
            val gain = (0.34 * velocity.coerceIn(0.2, 1.1)).toFloat()
            NativeOboeSynth.nativePlayNote(freq, gain, 4.6f)
            return
        }
        renderer.enqueueNote(midiNote, velocity)
    }

    actual fun playHitTick(accent: Boolean) {
        if (isMuted) return
        val nowNs = System.nanoTime()
        val prevNs = lastHitTickNs.get()
        if (prevNs != 0L && (nowNs - prevNs) < HIT_TICK_MIN_INTERVAL_NS) return
        if (!lastHitTickNs.compareAndSet(prevNs, nowNs)) return
        if (usingNativeOboe) {
            val freq = if (accent) SynthRenderer.HIT_TICK_ACCENT_FREQ_HZ else SynthRenderer.HIT_TICK_FREQ_HZ
            val gain = if (accent) SynthRenderer.HIT_TICK_ACCENT_GAIN else SynthRenderer.HIT_TICK_GAIN
            val decay = if (accent) SynthRenderer.HIT_TICK_ACCENT_DECAY_RATE else SynthRenderer.HIT_TICK_DECAY_RATE
            NativeOboeSynth.nativePlayNote(freq, gain, decay)
            return
        }
        renderer.enqueueHitTick(accent)
    }

    actual fun startSustainedNote(midiNote: Int): Int {
        if (isMuted) return -1
        if (usingNativeOboe) {
            val id = nextNativeVoiceId.getAndIncrement()
            val freq = SynthRenderer.midiToFreq(midiNote)
            NativeOboeSynth.nativeStartSustained(id, freq, 0.32f, 1.4f)
            return id
        }
        return renderer.enqueueStartSustained(midiNote)
    }

    actual fun stopSustainedNote(voiceId: Int) {
        if (voiceId <= 0) return
        if (usingNativeOboe) {
            NativeOboeSynth.nativeStopSustained(voiceId)
            return
        }
        renderer.enqueueStopSustained(voiceId)
    }

    actual fun playErrorSound() {
        if (isMuted) return
        if (usingNativeOboe) {
            NativeOboeSynth.nativePlayError()
            return
        }
        renderer.enqueueErrorSound()
    }

    actual fun playMilestoneChime() {
        if (isMuted) return
        // Gentle sparkling fifth
        playNote(84, velocity = 0.55)
        playNote(91, velocity = 0.45)
    }

    actual fun playHolidayBells() {
        if (isMuted) return
        // Soft shimmering crystal sleigh-bell chord
        playNote(84, velocity = 0.34)
        playNote(88, velocity = 0.30)
        playNote(91, velocity = 0.34)
        playNote(96, velocity = 0.28)
    }

    private fun renderLoop() {
        val pcm = ShortArray(BUFFER_FRAMES)
        while (isRunning) {
            renderer.renderBlock(pcm, isMuted)
            try {
                audioTrack?.write(pcm, 0, pcm.size)
            } catch (e: IllegalStateException) {
                AppLog.w(TAG, "AudioTrack write aborted", e)
                break
            }
        }
    }
}
