package com.keyfall.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.keyfall.app.util.AppLog
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.exp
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
        private const val WAVETABLE_MASK = WAVETABLE_SIZE - 1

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

    private sealed interface SynthCommand {
        class NoteOn(val freqHz: Float, val gain: Float, val decayRate: Float) : SynthCommand
        class StartSustained(val voiceId: Int, val freqHz: Float, val gain: Float, val decayRate: Float) : SynthCommand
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
        var isSustained: Boolean = false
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

        fun resetForNote(
            id: Int,
            freqHz: Float,
            isSustained: Boolean,
            isError: Boolean,
            gain: Float,
            decayRate: Float,
            sampleRate: Int,
        ) {
            this.active = true
            this.dead = false
            this.id = id
            this.phase01 = 0f
            this.phaseInc01 = (freqHz / sampleRate).coerceIn(0f, 0.49f)
            this.isSustained = isSustained
            this.isError = isError
            this.elapsedSamples = 0
            this.attackSamples = (sampleRate * 0.005f).toInt().coerceAtLeast(1)
            this.gain = gain
            this.env = 1f
            this.decayPerSample = exp(-decayRate.toDouble() / sampleRate).toFloat()
            this.bright = 1f
            this.brightDecayPerSample = exp(-6.5 / sampleRate).toFloat()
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
            this.isSustained = src.isSustained
            this.isError = src.isError
            this.elapsedSamples = src.elapsedSamples
            this.attackSamples = src.attackSamples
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
    private val fft = FftProcessor(512)
    private val fftScratch = FloatArray(3)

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
        commandQueue.offer(SynthCommand.NoteOn(freqHz = freq, gain = gain, decayRate = 4.6f))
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

    fun renderBlock(outPcm: ShortArray, muted: Boolean) {
        drainCommands()

        if (muted) {
            clearSlots()
            outPcm.fill(0)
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
            liveBass *= 0.85f
            liveMid *= 0.85f
            liveHigh *= 0.85f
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
            val shaped = tanh((safeMix * 1.15f).toDouble()).toFloat()
            outPcm[i] = (shaped * Short.MAX_VALUE * 0.92f).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }

        fft.analyzePcm16(outPcm, sampleRate, fftScratch)
        liveBass = fftScratch[0]
        liveMid = fftScratch[1]
        liveHigh = fftScratch[2]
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
                            gain = 0.28f,
                            decayRate = 7.5f,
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

        actual fun midiToFreq(midi: Int): Double {
            return 440.0 * 2.0.pow((midi - 69) / 12.0)
        }
    }

    private val renderer = SynthRenderer(SAMPLE_RATE)
    private val nextNativeVoiceId = AtomicInteger(1)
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
        outBands[0] = renderer.liveBass
        outBands[1] = renderer.liveMid
        outBands[2] = renderer.liveHigh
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
