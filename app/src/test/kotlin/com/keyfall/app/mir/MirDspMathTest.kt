package com.keyfall.app.mir

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.KfChartBinaryCodec
import com.keyfall.app.data.KfMirBinaryCodec
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class MirDspMathTest {

    // -----------------------------------------------------------------------------------------
    // 1. Exact zero-drift 100.000 Hz hop alternation (220 / 221 samples @ 22,050 Hz)
    // -----------------------------------------------------------------------------------------

    @Test
    fun alternatingHop_zeroDriftOver1200Seconds() {
        val totalFrames = 120_000
        val expectedSamples = 26_460_000L

        assertEquals(0L, PureKotlinMirDsp.totalSamplesForFrames(0))
        assertEquals(220L, PureKotlinMirDsp.totalSamplesForFrames(1))
        assertEquals(441L, PureKotlinMirDsp.totalSamplesForFrames(2))
        assertEquals(expectedSamples - 221L, PureKotlinMirDsp.totalSamplesForFrames(totalFrames - 1))

        var accumulated = 0L
        for (frame in 0 until totalFrames) {
            val expectedHop = if ((frame and 1) == 0) 220 else 221
            val actualHop = PureKotlinMirDsp.hopForFrame(frame)
            assertEquals("Unexpected hop size at frame $frame", expectedHop, actualHop)
            accumulated += actualHop.toLong()
        }

        val formulaTotal = PureKotlinMirDsp.totalSamplesForFrames(totalFrames)
        assertEquals(expectedSamples, accumulated)
        assertEquals(expectedSamples, formulaTotal)

        val driftMs = abs(formulaTotal - 1200L * PureKotlinMirDsp.TARGET_SAMPLE_RATE.toLong()) *
            1000.0 / PureKotlinMirDsp.TARGET_SAMPLE_RATE.toDouble()
        assertEquals(0.0, driftMs, 0.0)
    }

    // -----------------------------------------------------------------------------------------
    // 2. Real Radix-2 FFT vs analytical DFT on 2048-sample 440 Hz sine
    // -----------------------------------------------------------------------------------------

    @Test
    fun realFft_matchesAnalyticalDftOn440HzSine() {
        val n = 2048
        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val freqHz = 440.0
        val input = FloatArray(n) { i ->
            sin(2.0 * PI * freqHz * i / sampleRate).toFloat()
        }

        val fftMag = PureKotlinMirDsp.realFftMagnitude(input)
        val nBins = n / 2 + 1
        assertEquals(nBins, fftMag.size)

        var peakBin = 0
        var peakMag = -1f
        var maxAbsErr = 0.0
        var peakDftMag = 0.0

        val twoPiOverN = 2.0 * PI / n.toDouble()
        for (k in 0 until nBins) {
            if (fftMag[k] > peakMag) {
                peakMag = fftMag[k]
                peakBin = k
            }
            var re = 0.0
            var im = 0.0
            val omega = twoPiOverN * k
            for (i in 0 until n) {
                val x = input[i].toDouble()
                val angle = omega * i
                re += x * cos(angle)
                im -= x * sin(angle)
            }
            val dftMag = sqrt(re * re + im * im)
            if (dftMag > peakDftMag) peakDftMag = dftMag
            val err = abs(fftMag[k].toDouble() - dftMag)
            if (err > maxAbsErr) maxAbsErr = err
        }

        val binHz = sampleRate.toDouble() / n.toDouble()
        val peakFreqHz = peakBin * binHz
        assertEquals(41, peakBin)
        assertTrue(
            "Peak frequency should be near 440 Hz, got $peakFreqHz Hz (bin $peakBin)",
            abs(peakFreqHz - freqHz) < binHz,
        )
        assertTrue(
            "Max FFT vs DFT absolute error $maxAbsErr should be < 1e-3 (peakDft=$peakDftMag)",
            maxAbsErr < 1e-3,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 3. Log-Mel dynamic range retention at -20 dB
    // -----------------------------------------------------------------------------------------

    @Test
    fun logMelDynamicRange_retainsHighResponseAtMinus20dB() {
        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val sine0dB = generateSine(440.0, sampleRate, durationSec = 1.5, amplitude = 1.0f)
        val sineMinus20dB = generateSine(440.0, sampleRate, durationSec = 1.5, amplitude = 0.1f)

        val feat0dB = PureKotlinMirDsp.analyze(sine0dB, inputSampleRate = sampleRate)
        val featMinus20dB = PureKotlinMirDsp.analyze(sineMinus20dB, inputSampleRate = sampleRate)

        val meanEH0 = meanRange(feat0dB.harmonicEnergy, 30, feat0dB.frameCount - 30)
        val meanEH20 = meanRange(featMinus20dB.harmonicEnergy, 30, featMinus20dB.frameCount - 30)
        assertTrue("Expected positive harmonic energy at 0 dB, got $meanEH0", meanEH0 > 0.05f)

        val amplitudeResponseRatio = meanEH20 / meanEH0
        assertTrue(
            "E_H(-20 dB) / E_H(0 dB) should be >= 0.35, got $amplitudeResponseRatio " +
                "(E_H0=$meanEH0, E_H20=$meanEH20)",
            amplitudeResponseRatio >= 0.35f,
        )

        // Verify ln(1 + 100 * X) retains >= 90% of an ideal logarithmic 20 dB decade step ln(10).
        val gamma = PureKotlinMirDsp.LOG_GAMMA.toDouble()
        val compressedStep = ln(1.0 + gamma * 1.0) - ln(1.0 + gamma * 0.1)
        val idealLogStep = ln(10.0)
        val relativeStepResponse = compressedStep / idealLogStep
        assertTrue(
            "Log-compression step response should be >= 0.90 of ln(10), got $relativeStepResponse",
            relativeStepResponse >= 0.90,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 4. Streaming Driedger HPSS separation and ring-buffer footprint
    // -----------------------------------------------------------------------------------------

    @Test
    fun streamingHpss_separatesSineIntoHarmonicAndImpulseIntoPercussive() {
        val hpssBufferBytes =
            PureKotlinMirDsp.HPSS_TIME_LEN * PureKotlinMirDsp.MEL_BANDS * Float.SIZE_BYTES
        assertEquals(11_904, hpssBufferBytes)
        assertTrue(
            "HPSS ring buffer must be <= 12,288 B, got $hpssBufferBytes B",
            hpssBufferBytes <= 12_288,
        )

        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val sine = generateSine(440.0, sampleRate, durationSec = 2.0, amplitude = 0.9f)
        val sineFeat = PureKotlinMirDsp.analyze(sine, inputSampleRate = sampleRate)

        val sineH = meanRange(sineFeat.harmonicEnergy, 30, sineFeat.frameCount - 30)
        val sineP = meanRange(sineFeat.percussiveEnergy, 30, sineFeat.frameCount - 30)
        assertTrue(
            "Pure sine should map to harmonic energy (E_H=$sineH, E_P=$sineP)",
            sineH > 0.05f && sineH > sineP * 50f,
        )

        val impulses = FloatArray(sampleRate * 2)
        val impulseFrames = ArrayList<Int>()
        for (k in 1..7) {
            val timeSec = k * 0.25
            val idx = (timeSec * sampleRate).roundToInt()
            if (idx in impulses.indices) {
                impulses[idx] = 0.95f
                impulseFrames.add((timeSec * KfMirData.TARGET_HOP_HZ).roundToInt())
            }
        }
        val impFeat = PureKotlinMirDsp.analyze(impulses, inputSampleRate = sampleRate)

        var sumImpH = 0f
        var sumImpP = 0f
        for (frame in impulseFrames) {
            val f = frame.coerceIn(0, impFeat.frameCount - 1)
            sumImpH += impFeat.harmonicEnergy[f]
            sumImpP += impFeat.percussiveEnergy[f]
        }
        val meanImpH = sumImpH / impulseFrames.size
        val meanImpP = sumImpP / impulseFrames.size
        assertTrue(
            "Dirac impulses should map to percussive energy (E_P=$meanImpP, E_H=$meanImpH)",
            meanImpP > 0.20f && meanImpP > meanImpH * 50f,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 5. SuperFlux vibrato suppression on 440 Hz tone with 6 Hz +-45 cents modulation
    // -----------------------------------------------------------------------------------------

    @Test
    fun superFlux_suppressesVibratoOn440HzTone() {
        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val totalSamples = sampleRate * 3
        val signal = FloatArray(totalSamples)
        val onsetStart = (0.5 * sampleRate).roundToInt()
        var phase = 0.0

        for (i in onsetStart until totalSamples) {
            val tau = (i - onsetStart).toDouble() / sampleRate.toDouble()
            val vibDepthCents = if (tau > 0.3) 45.0 else 0.0
            val cents = vibDepthCents * sin(2.0 * PI * 6.0 * (tau - 0.3))
            val instFreq = 440.0 * 2.0.pow(cents / 1200.0)
            phase += 2.0 * PI * instFreq / sampleRate.toDouble()
            val env = (tau / 0.005).coerceIn(0.0, 1.0)
            signal[i] = (env * 0.85 * sin(phase)).toFloat()
        }

        val feat = PureKotlinMirDsp.analyze(signal, inputSampleRate = sampleRate)
        val attackPeak = maxRange(feat.onsetMelody, 45, minOf(65, feat.frameCount))
        val vibratoPeak = maxRange(feat.onsetMelody, 90, minOf(270, feat.frameCount))

        assertTrue("Expected clear attack onset peak, got $attackPeak", attackPeak > 0.03f)
        val ratio = attackPeak / maxOf(vibratoPeak, 1e-6f)
        assertTrue(
            "SuperFlux attack-to-vibrato peak ratio should be >= 10.0x, got ${ratio}x " +
                "(attack=$attackPeak, vibrato=$vibratoPeak)",
            ratio >= 10.0f,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 6. Parabolic sub-frame interpolation jitter across fractional sample offsets
    // -----------------------------------------------------------------------------------------

    @Test
    fun parabolicInterpolation_subMillisecondJitterOnSyntheticKick() {
        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val totalSamples = (5.2 * sampleRate).roundToInt()
        val signal = FloatArray(totalSamples)
        val trueTimesSec = DoubleArray(12) { k -> 0.35 + k * 0.3737 }

        for (tSec in trueTimesSec) {
            val idx = (tSec * sampleRate).roundToInt()
            if (idx in signal.indices) {
                signal[idx] = 0.95f
            }
        }

        val feat = PureKotlinMirDsp.analyze(signal, inputSampleRate = sampleRate)
        val peaks = PureKotlinMirDsp.extractSubFramePeaks(
            onsetCurve = feat.onsetKick,
            channel = 0,
            hopHz = KfMirData.TARGET_HOP_HZ,
        )

        assertEquals("Expected all ${trueTimesSec.size} kick/click peaks", trueTimesSec.size, peaks.size)

        val errorsMs = DoubleArray(trueTimesSec.size) { i ->
            (peaks[i].timeSec.toDouble() - trueTimesSec[i]) * 1000.0
        }
        val meanMs = errorsMs.average()
        var sumSq = 0.0
        for (e in errorsMs) {
            val d = e - meanMs
            sumSq += d * d
        }
        val sdMs = sqrt(sumSq / (errorsMs.size - 1))

        assertTrue(
            "Parabolic peak timing mean error should be near 0 ms, got $meanMs ms",
            abs(meanMs) < 2.0,
        )
        assertTrue(
            "Parabolic peak timing jitter SD should be <= 1.70 ms, got $sdMs ms (errors=${errorsMs.toList()})",
            sdMs <= 1.70,
        )
    }

    // -----------------------------------------------------------------------------------------
    // 7. Anti-aliased resampling parity: 44,100 Hz and 48,000 Hz vs 22,050 Hz
    // -----------------------------------------------------------------------------------------

    @Test
    fun resamplingParity_44100And48000Match22050() {
        val durationSec = 2.0
        val feat22 = PureKotlinMirDsp.analyze(
            pcmMono = generateSine(440.0, 22_050, durationSec, amplitude = 0.8f),
            inputSampleRate = 22_050,
        )
        val feat44 = PureKotlinMirDsp.analyze(
            pcmMono = generateSine(440.0, 44_100, durationSec, amplitude = 0.8f),
            inputSampleRate = 44_100,
        )
        val feat48 = PureKotlinMirDsp.analyze(
            pcmMono = generateSine(440.0, 48_000, durationSec, amplitude = 0.8f),
            inputSampleRate = 48_000,
        )

        assertTrue("Expected ~200 frames at 22,050 Hz, got ${feat22.frameCount}", feat22.frameCount in 195..205)
        assertTrue("Expected ~200 frames at 44,100 Hz, got ${feat44.frameCount}", feat44.frameCount in 195..205)
        assertTrue("Expected ~200 frames at 48,000 Hz, got ${feat48.frameCount}", feat48.frameCount in 195..205)
        assertTrue(
            "44.1 kHz frame count ${feat44.frameCount} diverged from 22.05 kHz ${feat22.frameCount}",
            abs(feat44.frameCount - feat22.frameCount) <= 2,
        )
        assertTrue(
            "48 kHz frame count ${feat48.frameCount} diverged from 22.05 kHz ${feat22.frameCount}",
            abs(feat48.frameCount - feat22.frameCount) <= 2,
        )

        val pitch22 = meanVoicedPitch(feat22)
        val pitch44 = meanVoicedPitch(feat44)
        val pitch48 = meanVoicedPitch(feat48)

        assertTrue("22.05 kHz pitch should be ~69.0 MIDI, got $pitch22", pitch22 in 68.5f..69.5f)
        assertTrue("44.1 kHz pitch should be ~69.0 MIDI, got $pitch44", pitch44 in 68.5f..69.5f)
        assertTrue("48 kHz pitch should be ~69.0 MIDI, got $pitch48", pitch48 in 68.5f..69.5f)
        assertTrue("44.1 kHz pitch $pitch44 differed from 22.05 kHz $pitch22", abs(pitch44 - pitch22) <= 0.25f)
        assertTrue("48 kHz pitch $pitch48 differed from 22.05 kHz $pitch22", abs(pitch48 - pitch22) <= 0.25f)
    }

    // -----------------------------------------------------------------------------------------
    // 8. Pure-JVM WAV decoder: 16-bit PCM, 24-bit packed PCM, 32-bit IEEE float
    // -----------------------------------------------------------------------------------------

    @Test
    fun wavDecoder_supports16Bit24BitAndFloat32() {
        val amplitude = 0.75f
        val cases = listOf(
            WavTestCase(sampleRate = 44_100, numFrames = 4410, bitsPerSample = 16, isFloat = false, maxSampleErr = 2e-4f),
            WavTestCase(sampleRate = 48_000, numFrames = 4800, bitsPerSample = 24, isFloat = false, maxSampleErr = 1e-5f),
            WavTestCase(sampleRate = 22_050, numFrames = 2205, bitsPerSample = 32, isFloat = true, maxSampleErr = 1e-5f),
        )

        for (spec in cases) {
            val expected = FloatArray(spec.numFrames) { i ->
                (amplitude * sin(2.0 * PI * 440.0 * i / spec.sampleRate)).toFloat()
            }
            val tmpFile = File.createTempFile("keyfall_wav_${spec.bitsPerSample}_", ".wav")
            try {
                writeMonoWav(tmpFile, expected, spec.sampleRate, spec.bitsPerSample, spec.isFloat)
                val decoded = ArrayList<Float>(spec.numFrames)
                val info = AudioStreamDecoder.decodeWavStream(
                    file = tmpFile,
                    onChunk = { chunk, count, sr ->
                        assertEquals(spec.sampleRate, sr)
                        for (i in 0 until count) {
                            decoded.add(chunk[i])
                        }
                    },
                )

                assertEquals(spec.sampleRate, info.sampleRate)
                assertEquals(spec.numFrames.toLong(), info.totalSamples)
                assertEquals("jvm-wav", info.decoderName)
                assertEquals(spec.numFrames, decoded.size)

                var peak = 0f
                var maxErr = 0f
                for (i in 0 until spec.numFrames) {
                    val sample = decoded[i]
                    assertTrue("Decoded sample must be finite", sample.isFinite())
                    val a = abs(sample)
                    if (a > peak) peak = a
                    val err = abs(sample - expected[i])
                    if (err > maxErr) maxErr = err
                }
                assertEquals(
                    "Peak amplitude mismatch for ${spec.bitsPerSample}-bit (float=${spec.isFloat})",
                    amplitude,
                    peak,
                    1e-3f,
                )
                assertTrue(
                    "Sample max error $maxErr exceeded ${spec.maxSampleErr} for " +
                        "${spec.bitsPerSample}-bit (float=${spec.isFloat})",
                    maxErr <= spec.maxSampleErr,
                )
            } finally {
                tmpFile.delete()
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // 9. Beat This! small0 50 fps 128-bin Slaney log-mel scale verification
    // -----------------------------------------------------------------------------------------

    @Test
    fun beatThisMel128_normalizationMatchesUpstreamScale() {
        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val sine = generateSine(440.0, sampleRate, durationSec = 2.0, amplitude = 1.0f)
        val feat = PureKotlinMirDsp.analyze(
            pcmMono = sine,
            inputSampleRate = sampleRate,
            emitBeatThisMel = true,
        )

        assertTrue("Expected ~100 frames at 50 fps, got ${feat.beatThisMelFrames}", feat.beatThisMelFrames in 98..102)
        assertEquals(feat.beatThisMelFrames * PureKotlinMirDsp.BT_MELS, feat.beatThisMel128.size)

        var maxVal = Float.NEGATIVE_INFINITY
        for (v in feat.beatThisMel128) {
            assertTrue("beatThisMel128 contains non-finite value: $v", v.isFinite())
            assertTrue("beatThisMel128 contains negative value: $v", v >= 0f)
            if (v > maxVal) maxVal = v
        }

        // torchaudio MelSpectrogram(mel_scale="slaney", norm=None, normalized="frame_length", power=1)
        // with periodic Hann 1024 -> ||w||_2 = sqrt(384) = 19.5959, peak mag ~13.06 -> ln(1 + 1000*13.06) ~= 9.48.
        assertTrue(
            "Expected full-scale 440 Hz beatThisMel128 max in 9.1..9.8 (torchaudio norm=None, /||hann||_2), got $maxVal",
            maxVal in 9.1f..9.8f,
        )
    }

    @Test
    fun narrowbandPowerSfm_separatesTonalFromWhiteNoise() {
        val sampleRate = PureKotlinMirDsp.TARGET_SAMPLE_RATE
        val durationSec = 1.5
        val n = (sampleRate * durationSec).roundToInt()
        val tonal = FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate.toDouble()
            (0.30 * sin(2.0 * PI * 261.63 * t) +
                0.25 * sin(2.0 * PI * 329.63 * t) +
                0.22 * sin(2.0 * PI * 392.00 * t) +
                0.15 * sin(2.0 * PI * 523.25 * t)).toFloat()
        }
        val rng = java.util.Random(77L)
        val noise = FloatArray(n) { (rng.nextGaussian() * 0.25).toFloat().coerceIn(-0.99f, 0.99f) }

        val tonalFeat = PureKotlinMirDsp.analyze(tonal, inputSampleRate = sampleRate)
        val noiseFeat = PureKotlinMirDsp.analyze(noise, inputSampleRate = sampleRate)

        val tonalSfm = meanRange(tonalFeat.spectralFlatness, 30, tonalFeat.frameCount - 30)
        val noiseSfm = meanRange(noiseFeat.spectralFlatness, 30, noiseFeat.frameCount - 30)

        assertTrue("Tonal chord power SFM should be < 0.20, got $tonalSfm", tonalSfm < 0.20f)
        assertTrue("White noise power SFM should be > 0.50, got $noiseSfm", noiseSfm > 0.50f)
    }

    // -----------------------------------------------------------------------------------------
    // 10. OnnxBeatThisBackend peak picking: plateaus and sub-frame asymmetric peaks
    // -----------------------------------------------------------------------------------------

    @Test
    fun onnxPeakPicker_findsExactSubFrameLogitPeaks() {
        assertEquals(0, OnnxBeatThisBackend.peakPickLogits(FloatArray(0), fps = 50f).size)
        assertEquals(0, OnnxBeatThisBackend.peakPickLogits(FloatArray(10) { 1f }, fps = 0f).size)

        val logits = FloatArray(160) { -2.0f }

        // Flat 2-frame plateau at [30, 31] -> leftmost frame 30 with parabolic delta +0.5 => 30.5 / 50 = 0.610 s
        logits[29] = 1.0f
        logits[30] = 3.0f
        logits[31] = 3.0f
        logits[32] = 1.0f

        // Exact parabolic peak centered at frame 60.25 => 1.205 s
        for (f in 58..62) {
            val dx = f - 60.25f
            logits[f] = 4.0f - 2.0f * dx * dx
        }

        // Exact parabolic peak centered at frame 89.65 => 1.793 s
        for (f in 88..92) {
            val dx = f - 89.65f
            logits[f] = 5.0f - 2.0f * dx * dx
        }

        // Sub-threshold bump (ignored)
        logits[105] = 0.0f
        logits[106] = -0.1f

        // Non-finite spike (ignored)
        logits[112] = Float.NaN
        logits[113] = Float.POSITIVE_INFINITY

        // Main peak at frame 120 with a smaller neighbor inside ±3 frames at 122 (suppressed)
        logits[119] = 1.0f
        logits[120] = 3.5f
        logits[121] = 1.2f
        logits[122] = 2.4f
        logits[123] = 0.8f

        val peaks = OnnxBeatThisBackend.peakPickLogits(logits, fps = 50f, threshold = 0.0f)
        assertEquals("Expected exactly 4 picked peaks, got ${peaks.toList()}", 4, peaks.size)
        assertEquals(0.610f, peaks[0], 1e-4f)
        assertEquals(1.205f, peaks[1], 1e-4f)
        assertEquals(1.793f, peaks[2], 1e-4f)
        assertEquals(2.4004166f, peaks[3], 1e-4f)
    }

    // -----------------------------------------------------------------------------------------
    // 11. .kfmir and .kfchart binary codecs round-trip and corruption/CRC rejection
    // -----------------------------------------------------------------------------------------

    @Test
    fun kfMirAndKfChartCodecs_roundTripAndRejectCorruptCrc() {
        // Float16 corner cases
        assertEquals(0f, KfMirBinaryCodec.halfToFloat(KfMirBinaryCodec.floatToHalf(0f)), 0f)
        assertEquals(0f, KfMirBinaryCodec.halfToFloat(KfMirBinaryCodec.floatToHalf(Float.NaN)), 0f)
        assertEquals(1f, KfMirBinaryCodec.halfToFloat(KfMirBinaryCodec.floatToHalf(1f)), 0f)
        assertEquals(Float.POSITIVE_INFINITY, KfMirBinaryCodec.halfToFloat(KfMirBinaryCodec.floatToHalf(Float.POSITIVE_INFINITY)), 0f)
        assertEquals(Float.NEGATIVE_INFINITY, KfMirBinaryCodec.halfToFloat(KfMirBinaryCodec.floatToHalf(Float.NEGATIVE_INFINITY)), 0f)
        assertEquals(1e-5f, KfMirBinaryCodec.halfToFloat(KfMirBinaryCodec.floatToHalf(1e-5f)), 2e-6f)

        val mirFile = File.createTempFile("keyfall_codec_", ".kfmir")
        val mirCorruptFile = File.createTempFile("keyfall_codec_bad_", ".kfmir")
        val chartFile = File.createTempFile("keyfall_codec_", ".kfchart")
        try {
            // --- KfMirBinaryCodec round-trip ---
            val frameCount = 64
            val originalMir = KfMirData(
                schemaVersion = KfMirData.CURRENT_SCHEMA_VERSION,
                sampleRate = KfMirData.TARGET_SAMPLE_RATE,
                hopHz = KfMirData.TARGET_HOP_HZ,
                frameCount = frameCount,
                durationSec = 0.64f,
                primaryBpm = 128.0f,
                timeSignature = TimeSignature.THREE_FOUR,
                swingAlpha = 0.58f,
                proMlUsed = true,
                onsetKick = FloatArray(frameCount) { i -> (i % 16) / 16f },
                onsetSnare = FloatArray(frameCount) { i -> ((i + 4) % 16) / 20f },
                onsetHat = FloatArray(frameCount) { i -> if ((i and 1) == 0) 0.45f else 0.05f },
                onsetMelody = FloatArray(frameCount) { i -> (sin(i * 0.2) * 0.4 + 0.5).toFloat() },
                harmonicEnergy = FloatArray(frameCount) { i -> 0.1f + (i / 100f) },
                percussiveEnergy = FloatArray(frameCount) { i -> 0.05f + ((frameCount - i) / 120f) },
                spectralFlatness = FloatArray(frameCount) { i -> (i % 10) / 10f },
                pitchMidi = FloatArray(frameCount) { i -> if (i % 5 == 0) 0f else 60f + (i % 12) * 0.5f },
                pitchConfidence = FloatArray(frameCount) { i -> if (i % 5 == 0) 0.1f else 0.88f },
                visBass = FloatArray(frameCount) { i -> (i * 0.015f).coerceIn(0f, 1f) },
                visMid = FloatArray(frameCount) { i -> (0.8f - i * 0.01f).coerceIn(0f, 1f) },
                visHigh = FloatArray(frameCount) { i -> if (i > 32) 0.72f else 0.18f },
                beats = listOf(
                    BeatGridPoint(timeSec = 0.05f, beatIndex = 0, isDownbeat = true, localBpm = 128.0f),
                    BeatGridPoint(timeSec = 0.20f, beatIndex = 1, isDownbeat = false, localBpm = 127.5f),
                    BeatGridPoint(timeSec = 0.35f, beatIndex = 2, isDownbeat = false, localBpm = 128.2f),
                    BeatGridPoint(timeSec = 0.50f, beatIndex = 3, isDownbeat = true, localBpm = 128.0f),
                ),
                sections = listOf(
                    StructuralSection(0.0f, 0.35f, 0, 2, SectionKind.INTRO, 0.32f),
                    StructuralSection(0.35f, 0.64f, 2, 4, SectionKind.CHORUS_DROP, 0.91f),
                ),
                motifLinks = listOf(
                    MotifLink(sourceSectionIdx = 0, targetSectionIdx = 1, similarity = 0.84f, mirrorLanes = true),
                ),
                goldCandidateTimesSec = floatArrayOf(0.20f, 0.50f),
            )

            KfMirBinaryCodec.write(mirFile, originalMir)
            val decodedMir = KfMirBinaryCodec.read(mirFile)
            assertNotNull("Expected valid KfMirData round-trip", decodedMir)
            decodedMir!!

            assertEquals(originalMir.schemaVersion, decodedMir.schemaVersion)
            assertEquals(originalMir.sampleRate, decodedMir.sampleRate)
            assertEquals(originalMir.hopHz, decodedMir.hopHz)
            assertEquals(originalMir.frameCount, decodedMir.frameCount)
            assertEquals(originalMir.durationSec, decodedMir.durationSec, 0f)
            assertEquals(originalMir.primaryBpm, decodedMir.primaryBpm, 0f)
            assertEquals(originalMir.timeSignature, decodedMir.timeSignature)
            assertEquals(originalMir.swingAlpha, decodedMir.swingAlpha, 0f)
            assertEquals(originalMir.proMlUsed, decodedMir.proMlUsed)
            assertEquals(originalMir.beats, decodedMir.beats)
            assertEquals(originalMir.sections, decodedMir.sections)
            assertEquals(originalMir.motifLinks, decodedMir.motifLinks)
            assertArrayEquals(originalMir.goldCandidateTimesSec, decodedMir.goldCandidateTimesSec, 0f)

            assertHalfArrayClose(originalMir.onsetKick, decodedMir.onsetKick, 2e-3f, "onsetKick")
            assertHalfArrayClose(originalMir.onsetSnare, decodedMir.onsetSnare, 2e-3f, "onsetSnare")
            assertHalfArrayClose(originalMir.onsetHat, decodedMir.onsetHat, 2e-3f, "onsetHat")
            assertHalfArrayClose(originalMir.onsetMelody, decodedMir.onsetMelody, 2e-3f, "onsetMelody")
            assertHalfArrayClose(originalMir.harmonicEnergy, decodedMir.harmonicEnergy, 2e-3f, "harmonicEnergy")
            assertHalfArrayClose(originalMir.percussiveEnergy, decodedMir.percussiveEnergy, 2e-3f, "percussiveEnergy")
            assertHalfArrayClose(originalMir.spectralFlatness, decodedMir.spectralFlatness, 2e-3f, "spectralFlatness")
            assertHalfArrayClose(originalMir.pitchMidi, decodedMir.pitchMidi, 0.0625f, "pitchMidi")
            assertHalfArrayClose(originalMir.pitchConfidence, decodedMir.pitchConfidence, 2e-3f, "pitchConfidence")
            assertHalfArrayClose(originalMir.visBass, decodedMir.visBass, 2e-3f, "visBass")
            assertHalfArrayClose(originalMir.visMid, decodedMir.visMid, 2e-3f, "visMid")
            assertHalfArrayClose(originalMir.visHigh, decodedMir.visHigh, 2e-3f, "visHigh")

            // Reject payload bit-flip inside valid GZIP (CRC32 mismatch)
            val uncompressed = gunzip(mirFile)
            val badPayload = uncompressed.copyOf()
            badPayload[KfMirBinaryCodec.HEADER_SIZE_BYTES + 10] =
                (badPayload[KfMirBinaryCodec.HEADER_SIZE_BYTES + 10].toInt() xor 0x40).toByte()
            writeGzip(mirCorruptFile, badPayload)
            assertNull("Corrupt .kfmir payload CRC must be rejected", KfMirBinaryCodec.read(mirCorruptFile))

            // Reject magic byte corruption
            val badMagic = uncompressed.copyOf()
            badMagic[0] = (badMagic[0].toInt() xor 0xFF).toByte()
            writeGzip(mirCorruptFile, badMagic)
            assertNull("Corrupt .kfmir magic must be rejected", KfMirBinaryCodec.read(mirCorruptFile))

            // Reject truncated payload & trailing garbage
            writeGzip(mirCorruptFile, uncompressed.copyOf(uncompressed.size - 1))
            assertNull("Truncated .kfmir payload must be rejected", KfMirBinaryCodec.read(mirCorruptFile))
            writeGzip(mirCorruptFile, uncompressed + byteArrayOf(0x7F))
            assertNull("Trailing bytes in .kfmir payload must be rejected", KfMirBinaryCodec.read(mirCorruptFile))

            // Reject raw corrupted GZIP bytes on disk
            val rawGzip = mirFile.readBytes()
            rawGzip[rawGzip.size / 2] = (rawGzip[rawGzip.size / 2].toInt() xor 0xAA).toByte()
            mirCorruptFile.writeBytes(rawGzip)
            assertNull("Corrupt .kfmir GZIP stream must be rejected", KfMirBinaryCodec.read(mirCorruptFile))

            // --- KfChartBinaryCodec round-trip ---
            val originalNotes = listOf(
                TimedBeatNote(timeSec = 0.25f, durationSec = 0f, lane = 0),
                TimedBeatNote(
                    timeSec = 0.75f,
                    durationSec = 0.75f,
                    lane = 1,
                    holdPath = listOf(
                        HoldNode(progress = 0.0f, lane = 1),
                        HoldNode(progress = 0.5f, lane = 2),
                        HoldNode(progress = 1.0f, lane = 3),
                    ),
                    isGold = true,
                ),
                TimedBeatNote(timeSec = 1.75f, durationSec = 0f, lane = 0, isChord = true, chordLane = 3),
                TimedBeatNote(timeSec = 2.10f, durationSec = 0f, lane = 2, isAccompaniment = true),
            )

            KfChartBinaryCodec.write(
                file = chartFile,
                notes = originalNotes,
                durationSec = 3.0f,
                difficulty = Difficulty.HARD,
                gripMode = GripMode.FOUR_FINGER,
            )

            val decodedNotes = KfChartBinaryCodec.read(chartFile, Difficulty.HARD, GripMode.FOUR_FINGER)
            assertEquals(originalNotes, decodedNotes)
            assertNull(KfChartBinaryCodec.read(chartFile, Difficulty.EASY, GripMode.FOUR_FINGER))
            assertNull(KfChartBinaryCodec.read(chartFile, Difficulty.HARD, GripMode.TWO_THUMB))

            val chartBytes = chartFile.readBytes()

            // Reject payload bit-flip (CRC32 mismatch)
            val corruptChartPayload = chartBytes.copyOf()
            corruptChartPayload[KfChartBinaryCodec.HEADER_SIZE_BYTES] =
                (corruptChartPayload[KfChartBinaryCodec.HEADER_SIZE_BYTES].toInt() xor 0x01).toByte()
            chartFile.writeBytes(corruptChartPayload)
            assertNull(
                "Corrupt .kfchart payload CRC must be rejected",
                KfChartBinaryCodec.read(chartFile, Difficulty.HARD, GripMode.FOUR_FINGER),
            )

            // Reject magic byte corruption
            val corruptChartMagic = chartBytes.copyOf()
            corruptChartMagic[0] = (corruptChartMagic[0].toInt() xor 0xFF).toByte()
            chartFile.writeBytes(corruptChartMagic)
            assertNull(
                "Corrupt .kfchart magic must be rejected",
                KfChartBinaryCodec.read(chartFile, Difficulty.HARD, GripMode.FOUR_FINGER),
            )

            // Reject truncation & trailing byte
            chartFile.writeBytes(chartBytes.copyOf(chartBytes.size - 1))
            assertNull(
                "Truncated .kfchart must be rejected",
                KfChartBinaryCodec.read(chartFile, Difficulty.HARD, GripMode.FOUR_FINGER),
            )
            chartFile.writeBytes(chartBytes + byteArrayOf(0x01))
            assertNull(
                "Trailing bytes in .kfchart must be rejected",
                KfChartBinaryCodec.read(chartFile, Difficulty.HARD, GripMode.FOUR_FINGER),
            )
        } finally {
            mirFile.delete()
            mirCorruptFile.delete()
            chartFile.delete()
        }
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

    private data class WavTestCase(
        val sampleRate: Int,
        val numFrames: Int,
        val bitsPerSample: Int,
        val isFloat: Boolean,
        val maxSampleErr: Float,
    )

    private fun generateSine(
        freqHz: Double,
        sampleRate: Int,
        durationSec: Double,
        amplitude: Float,
    ): FloatArray {
        val count = (sampleRate * durationSec).roundToInt()
        return FloatArray(count) { i ->
            (amplitude * sin(2.0 * PI * freqHz * i / sampleRate)).toFloat()
        }
    }

    private fun meanRange(values: FloatArray, start: Int, endExclusive: Int): Float {
        val lo = start.coerceIn(0, values.size)
        val hi = endExclusive.coerceIn(lo, values.size)
        if (hi <= lo) return 0f
        var sum = 0.0
        for (i in lo until hi) sum += values[i]
        return (sum / (hi - lo)).toFloat()
    }

    private fun maxRange(values: FloatArray, start: Int, endExclusive: Int): Float {
        val lo = start.coerceIn(0, values.size)
        val hi = endExclusive.coerceIn(lo, values.size)
        var best = 0f
        for (i in lo until hi) {
            if (values[i] > best) best = values[i]
        }
        return best
    }

    private fun meanVoicedPitch(features: MirDspFrameFeatures): Float {
        val lo = 30.coerceAtMost(features.frameCount)
        val hi = (features.frameCount - 30).coerceAtLeast(lo)
        var sum = 0.0
        var count = 0
        for (i in lo until hi) {
            if (features.pitchConfidence[i] >= 0.25f && features.pitchMidi[i] > 0f) {
                sum += features.pitchMidi[i]
                count++
            }
        }
        assertTrue("Expected >= 100 voiced frames for 2s pure sine, got $count", count >= 100)
        return (sum / count).toFloat()
    }

    private fun assertHalfArrayClose(
        expected: FloatArray,
        actual: FloatArray,
        tol: Float,
        label: String,
    ) {
        assertEquals("$label length mismatch", expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("$label[$i] mismatch", expected[i], actual[i], tol)
        }
    }

    private fun writeMonoWav(
        file: File,
        samples: FloatArray,
        sampleRate: Int,
        bitsPerSample: Int,
        isFloat: Boolean,
    ) {
        val bytesPerSample = bitsPerSample / 8
        val dataBytes = samples.size * bytesPerSample
        val byteRate = sampleRate * bytesPerSample
        val audioFormat = if (isFloat) 3 else 1
        val buffer = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)

        buffer.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        buffer.putInt(36 + dataBytes)
        buffer.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        buffer.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        buffer.putInt(16)
        buffer.putShort(audioFormat.toShort())
        buffer.putShort(1) // mono
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(bytesPerSample.toShort()) // blockAlign
        buffer.putShort(bitsPerSample.toShort())
        buffer.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        buffer.putInt(dataBytes)

        when {
            isFloat && bitsPerSample == 32 -> {
                for (s in samples) buffer.putFloat(s)
            }
            !isFloat && bitsPerSample == 16 -> {
                for (s in samples) {
                    val v = (s * 32767f).roundToInt().coerceIn(-32768, 32767)
                    buffer.putShort(v.toShort())
                }
            }
            !isFloat && bitsPerSample == 24 -> {
                for (s in samples) {
                    val v = (s * 8388607f).roundToInt().coerceIn(-8388608, 8388607)
                    buffer.put((v and 0xFF).toByte())
                    buffer.put(((v shr 8) and 0xFF).toByte())
                    buffer.put(((v shr 16) and 0xFF).toByte())
                }
            }
            else -> error("Unsupported test WAV format: bits=$bitsPerSample float=$isFloat")
        }

        file.writeBytes(buffer.array())
    }

    private fun gunzip(file: File): ByteArray =
        GZIPInputStream(file.inputStream()).use { inp ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }

    private fun writeGzip(file: File, uncompressed: ByteArray) {
        GZIPOutputStream(file.outputStream()).use { out ->
            out.write(uncompressed)
        }
    }
}
