package com.keyfall.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Low-latency real-time polyphonic piano synthesizer built on Android AudioTrack.
 * Generates warm acoustic-like electric/grand piano tones with harmonics and natural ADSR decay,
 * supporting both staccato tap notes and sustained hold notes.
 */
class PianoSynth {

    companion object {
        private const val SAMPLE_RATE = 44100
        private const val BUFFER_FRAMES = 512
        private const val MAX_VOICES = 14
        private const val TWO_PI = 2.0 * PI

        fun midiToFreq(midi: Int): Double {
            return 440.0 * 2.0.pow((midi - 69) / 12.0)
        }
    }

    private class Voice(
        val id: Int,
        val freq: Double,
        val isSustained: Boolean,
        val isError: Boolean = false,
        var phase: Double = 0.0,
        var elapsedSamples: Int = 0,
        var released: Boolean = false,
        var releaseSamples: Int = 0,
        var gain: Double = 0.34,
        val decayRate: Double = 4.2,
    ) {
        val phaseInc: Double = TWO_PI * freq / SAMPLE_RATE
    }

    private val lock = Any()
    private val voices = ArrayList<Voice>(MAX_VOICES)
    private var nextVoiceId = 1

    @Volatile
    private var isRunning = false

    @Volatile
    var isMuted = false

    private var audioThread: Thread? = null
    private var audioTrack: AudioTrack? = null

    fun start() {
        if (isRunning) return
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

    fun stop() {
        isRunning = false
        audioThread?.join(300)
        audioThread = null
        synchronized(lock) {
            voices.clear()
        }
        audioTrack?.let { track ->
            try {
                track.pause()
                track.flush()
                track.stop()
                track.release()
            } catch (_: IllegalStateException) {
            }
        }
        audioTrack = null
    }

    fun playNote(midiNote: Int, velocity: Double = 1.0) {
        if (isMuted) return
        val freq = midiToFreq(midiNote)
        synchronized(lock) {
            if (voices.size >= MAX_VOICES) {
                voices.removeAt(0)
            }
            voices.add(
                Voice(
                    id = nextVoiceId++,
                    freq = freq,
                    isSustained = false,
                    gain = 0.34 * velocity.coerceIn(0.2, 1.1),
                    decayRate = 4.6,
                )
            )
        }
    }

    fun startSustainedNote(midiNote: Int): Int {
        if (isMuted) return -1
        val freq = midiToFreq(midiNote)
        synchronized(lock) {
            if (voices.size >= MAX_VOICES) {
                voices.removeAt(0)
            }
            val id = nextVoiceId++
            voices.add(
                Voice(
                    id = id,
                    freq = freq,
                    isSustained = true,
                    gain = 0.32,
                    decayRate = 1.4,
                )
            )
            return id
        }
    }

    fun stopSustainedNote(voiceId: Int) {
        if (voiceId <= 0) return
        synchronized(lock) {
            voices.find { it.id == voiceId }?.let { it.released = true }
        }
    }

    fun playErrorSound() {
        if (isMuted) return
        synchronized(lock) {
            // Dissonant minor-second low thud
            listOf(123.47, 130.81, 185.0).forEach { freq ->
                if (voices.size >= MAX_VOICES) voices.removeAt(0)
                voices.add(
                    Voice(
                        id = nextVoiceId++,
                        freq = freq,
                        isSustained = false,
                        isError = true,
                        gain = 0.28,
                        decayRate = 7.5,
                    )
                )
            }
        }
    }

    fun playMilestoneChime() {
        if (isMuted) return
        // Gentle sparkling fifth
        playNote(84, velocity = 0.55)
        playNote(91, velocity = 0.45)
    }

    private fun renderLoop() {
        val pcm = ShortArray(BUFFER_FRAMES)
        val attackSamples = (SAMPLE_RATE * 0.005).toInt() // 5 ms crisp piano hammer attack
        val releaseDuration = SAMPLE_RATE * 0.14          // 140 ms soft damper release

        while (isRunning) {
            val activeSnapshot: List<Voice> = synchronized(lock) {
                if (voices.isEmpty()) emptyList() else ArrayList(voices)
            }

            if (activeSnapshot.isEmpty() || isMuted) {
                pcm.fill(0)
            } else {
                val toRemove = ArrayList<Voice>()
                for (i in 0 until BUFFER_FRAMES) {
                    var mix = 0.0
                    for (v in activeSnapshot) {
                        val t = v.elapsedSamples.toDouble() / SAMPLE_RATE
                        val attack = if (v.elapsedSamples < attackSamples) {
                            v.elapsedSamples.toDouble() / attackSamples
                        } else {
                            1.0
                        }

                        var env = attack * exp(-v.decayRate * t)
                        if (v.isSustained && v.released) {
                            val rel = (1.0 - v.releaseSamples / releaseDuration).coerceAtLeast(0.0)
                            env *= rel
                            v.releaseSamples++
                        }

                        if (env < 0.0012 && (v.elapsedSamples > attackSamples)) {
                            if (v !in toRemove) toRemove.add(v)
                            continue
                        }

                        val p = v.phase
                        val sample = if (v.isError) {
                            // Buzzy dull thud
                            (sin(p) + 0.5 * sin(2.0 * p) + 0.35 * sin(3.0 * p)) * 0.6
                        } else {
                            // Warm piano-like harmonic spectrum (higher harmonics fade faster)
                            val bright = exp(-6.5 * t)
                            sin(p) * 0.62 +
                                sin(2.0 * p) * 0.24 * (0.4 + 0.6 * bright) +
                                sin(3.0 * p) * 0.10 * bright +
                                sin(4.0 * p) * 0.04 * bright
                        }

                        mix += sample * env * v.gain
                        v.phase += v.phaseInc
                        if (v.phase >= TWO_PI) v.phase -= TWO_PI
                        v.elapsedSamples++
                    }

                    // Soft saturation prevents clipping when many voices ring together
                    val shaped = tanh(mix * 1.15)
                    pcm[i] = (shaped * Short.MAX_VALUE * 0.92).toInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                }

                if (toRemove.isNotEmpty()) {
                    synchronized(lock) {
                        voices.removeAll(toRemove.toSet())
                    }
                }
            }

            try {
                audioTrack?.write(pcm, 0, pcm.size)
            } catch (_: IllegalStateException) {
                break
            }
        }
    }
}
