package com.keyfall.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class FftAndDropTest {

    private fun generateSineFloats(freqHz: Float, sampleRate: Int = 44100, count: Int = 512): FloatArray {
        return FloatArray(count) { i ->
            sin(2.0 * PI * freqHz * i / sampleRate).toFloat() * 0.8f
        }
    }

    @Test
    fun fftProcessor_distinguishesLowMidAndHighFrequencies() {
        val fft = FftProcessor(512)
        val out = FloatArray(3)

        // 120 Hz -> bass dominates
        fft.analyzeFloats(generateSineFloats(120f), 44100, out, applyAgc = false)
        assertTrue("120Hz should dominate bass: ${out.toList()}", out[0] > out[1] && out[0] > out[2])

        // 1000 Hz -> mid dominates
        fft.analyzeFloats(generateSineFloats(1000f), 44100, out, applyAgc = false)
        assertTrue("1000Hz should dominate mid: ${out.toList()}", out[1] > out[0] && out[1] > out[2])

        // 6000 Hz -> high dominates
        fft.analyzeFloats(generateSineFloats(6000f), 44100, out, applyAgc = false)
        assertTrue("6000Hz should dominate high: ${out.toList()}", out[2] > out[0] && out[2] > out[1])
    }

    @Test
    fun spectrumTimeline_detectsPeakDropAndInterpolatesZeroAlloc() {
        val frames = 1500 // 30 seconds at 20ms/frame
        val bass = MutableList(frames) { 0.15f }
        val mid = MutableList(frames) { 0.15f }
        val high = MutableList(frames) { 0.10f }

        // Inject a clear high-energy drop at 10s..16s (frames 500..800)
        for (i in 500 until 800) {
            bass[i] = 0.95f
            mid[i] = 0.78f
            high[i] = 0.65f
        }

        val timeline = AudioSpectrumTimeline.fromRawBandEnergies(bass, mid, high, frameMs = 20)
        assertTrue("Expected at least 1 drop detected", timeline.drops.isNotEmpty())
        val firstDrop = timeline.drops.first()
        assertTrue("Drop should trigger near 10s, got ${firstDrop.startSec}s", firstDrop.startSec in 9.0f..11.5f)
        assertTrue("Drop intensity should be > 0 inside drop window", timeline.dropIntensityAt(12.0f) > 0.5f)
        assertEquals(0f, timeline.dropIntensityAt(3.0f), 1e-5f)

        val sampled = FloatArray(3)
        timeline.sampleAt(12.0f, sampled)
        assertTrue("Sampled bass during drop should be high, got ${sampled[0]}", sampled[0] > 0.85f)
    }
}
