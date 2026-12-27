package com.keyfall.app

import android.media.MediaCodecList
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.keyfall.app.audio.AudioBeatAnalyzer
import com.keyfall.app.audio.AudioClockPlayer
import com.keyfall.app.audio.NativeOboeSynth
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.KfChartBinaryCodec
import com.keyfall.app.data.KfMirBinaryCodec
import com.keyfall.app.game.Difficulty
import com.keyfall.app.mir.AudioStreamDecoder
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.MirDspFrameFeatures
import com.keyfall.app.mir.NativeDspBridge
import com.keyfall.app.mir.OnnxBeatThisBackend
import com.keyfall.app.mir.PhaseBChartSynthesizer
import com.keyfall.app.mir.SectionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 100% headless on-device verification suite for Keyfall v2.0 (Wave 4).
 *
 * Strictly zero UI / zero Activity launch / zero Compose rule / zero WakeLock / zero audible sound
 * so it can execute safely on a sleeping screen without OLED burn-in or waking the user.
 */
@RunWith(AndroidJUnit4::class)
class HeadlessV2DeviceVerificationTest {

    companion object {
        private const val TAG = "KeyfallBench"
        private const val TWO_PI = 2.0 * PI
        private const val JACK_GAP_2T_SEC = 0.165f
        private const val JACK_GAP_4F_SEC = 0.130f
        private const val MIN_HOLD_SEC = 0.38f
        private const val TIME_EPS = 1e-4f
        private const val WAV_BUFFER_BYTES = 64 * 1024
    }

    @Test
    fun nativeLibraries_loadAndPffftMatchesExpectedPeak() {
        assertTrue("Expected libkeyfall_dsp.so to load cleanly", NativeDspBridge.isAvailable)

        val fftSize = 2048
        val sampleRate = 22_050f
        val targetHz = 440f
        val input = FloatArray(fftSize) { i ->
            sin(TWO_PI * targetHz * i / sampleRate).toFloat()
        }

        val spectrum = NativeDspBridge.testPffftRealSpectrum(input)
        assertEquals("Unexpected real FFT magnitude bin count", fftSize / 2 + 1, spectrum.size)

        var peakBin = 0
        var peakMag = -1f
        for (i in spectrum.indices) {
            val mag = spectrum[i]
            assertTrue("Non-finite FFT magnitude at bin $i: $mag", mag.isFinite())
            if (mag > peakMag) {
                peakMag = mag
                peakBin = i
            }
        }

        val peakFreqHz = peakBin * sampleRate / fftSize
        Log.i(
            TAG,
            "PFFFT 2048-pt 440Hz@22050Hz -> peakBin=$peakBin peakFreqHz=${"%.2f".format(Locale.US, peakFreqHz)} peakMag=${"%.2f".format(Locale.US, peakMag)}",
        )

        assertTrue("Expected peak bin ~41 for 440 Hz @ 22050 Hz, got $peakBin", peakBin in 40..42)
        assertTrue("Expected peak frequency ~441 Hz, got $peakFreqHz", abs(peakFreqHz - 440f) < 15f)
        assertTrue("Expected strong spectral peak magnitude, got $peakMag", peakMag > 500f)
    }

    @Test
    fun nativePhaseA_3MinWavBenchmark_extractsMirAndCachesRoundTrip() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wavFile = File(ctx.cacheDir, "kf_v2_bench_180s_128bpm.wav")
        val mirFile = File(ctx.cacheDir, "kf_v2_bench_180s_128bpm.kfmir")
        val chart2tFile = File(ctx.cacheDir, "kf_v2_bench_180s_HARD_TWO_THUMB_v2.kfchart")
        val chart4fFile = File(ctx.cacheDir, "kf_v2_bench_180s_HARD_FOUR_FINGER_v2.kfchart")

        try {
            val genStartNs = System.nanoTime()
            writeSynthetic128BpmEdmWav(wavFile, durationSec = 180, sampleRate = 44_100)
            val genMs = (System.nanoTime() - genStartNs) / 1_000_000L

            val phaseAStartNs = System.nanoTime()
            val mir = AudioBeatAnalyzer.analyzePhaseA(wavFile, useProMl = false)
            val phaseAMs = (System.nanoTime() - phaseAStartNs) / 1_000_000L

            Log.i(
                TAG,
                "PhaseA 180s 44.1kHz WAV (gen=${genMs}ms) -> elapsed=${phaseAMs}ms " +
                    "frames=${mir.frameCount} dur=${"%.2f".format(Locale.US, mir.durationSec)}s " +
                    "bpm=${"%.3f".format(Locale.US, mir.primaryBpm)} " +
                    "meter=${mir.timeSignature.numerator}/${mir.timeSignature.denominator} " +
                    "swing=${"%.3f".format(Locale.US, mir.swingAlpha)} " +
                    "beats=${mir.beats.size} sections=${mir.sections.size} " +
                    "motifs=${mir.motifLinks.size} gold=${mir.goldCandidateTimesSec.size}",
            )

            assertTrue(
                "Expected frameCount ~18000 for 180s @ 100 Hz, got ${mir.frameCount}",
                mir.frameCount in 17_980..18_020,
            )
            assertTrue(
                "Expected primaryBpm within 128 ± 1, got ${mir.primaryBpm}",
                abs(mir.primaryBpm - 128f) <= 1.0f,
            )

            // Round-trip .kfmir v2 gzip codec
            val mirWriteStartNs = System.nanoTime()
            KfMirBinaryCodec.write(mirFile, mir)
            val mirWriteMs = (System.nanoTime() - mirWriteStartNs) / 1_000_000L
            val compressedKb = mirFile.length() / 1024.0

            val mirReadStartNs = System.nanoTime()
            val roundTripMir = KfMirBinaryCodec.read(mirFile)
            val mirReadMs = (System.nanoTime() - mirReadStartNs) / 1_000_000L

            Log.i(
                TAG,
                "kfmir v2 round-trip -> size=${"%.1f".format(Locale.US, compressedKb)}KB write=${mirWriteMs}ms read=${mirReadMs}ms",
            )

            assertNotNull("Expected .kfmir read to succeed", roundTripMir)
            roundTripMir!!
            assertMirRoundTripEquivalent(mir, roundTripMir)

            // Phase B synthesis & .kfchart round-trip for HARD/TWO_THUMB and HARD/FOUR_FINGER
            val benchConfigs = listOf(
                Triple(Difficulty.HARD, GripMode.TWO_THUMB, chart2tFile),
                Triple(Difficulty.HARD, GripMode.FOUR_FINGER, chart4fFile),
            )
            for ((difficulty, gripMode, chartFile) in benchConfigs) {
                val coldStartNs = System.nanoTime()
                val chart = PhaseBChartSynthesizer.synthesize(
                    mir = roundTripMir,
                    difficulty = difficulty,
                    gripMode = gripMode,
                )
                val coldMs = (System.nanoTime() - coldStartNs) / 1_000_000L

                // Warm up ART JIT under debuggable=true before timing steady-state latency
                repeat(4) {
                    PhaseBChartSynthesizer.synthesize(roundTripMir, difficulty, gripMode)
                }
                var warmBestMs = Long.MAX_VALUE
                var warmTotalMs = 0L
                val warmRuns = 5
                repeat(warmRuns) {
                    val ws = System.nanoTime()
                    PhaseBChartSynthesizer.synthesize(roundTripMir, difficulty, gripMode)
                    val dt = (System.nanoTime() - ws) / 1_000_000L
                    if (dt < warmBestMs) warmBestMs = dt
                    warmTotalMs += dt
                }
                val warmAvgMs = warmTotalMs / warmRuns

                Log.i(
                    TAG,
                    "PhaseB ${difficulty.name}/${gripMode.name} -> cold=${coldMs}ms warmBest=${warmBestMs}ms warmAvg=${warmAvgMs}ms " +
                        "notes=${chart.size} holds=${chart.count { it.isLong }} chords=${chart.count { it.isChord }} gold=${chart.count { it.isGold }}",
                )

                assertTrue("${difficulty.name}/${gripMode.name}: expected non-empty chart", chart.isNotEmpty())
                assertTrue(
                    "${difficulty.name}/${gripMode.name}: warm synthesis took ${warmBestMs}ms (expected < 100ms on debuggable ART)",
                    warmBestMs < 100L,
                )

                val violations = findErgonomicViolations(chart, gripMode, difficulty)
                assertTrue(
                    "${difficulty.name}/${gripMode.name}: expected 0 ergonomic violations, found ${violations.size}: ${violations.take(5)}",
                    violations.isEmpty(),
                )

                KfChartBinaryCodec.write(
                    file = chartFile,
                    notes = chart,
                    durationSec = roundTripMir.durationSec,
                    difficulty = difficulty,
                    gripMode = gripMode,
                )
                val decodedChart = KfChartBinaryCodec.read(chartFile, difficulty, gripMode)
                Log.i(
                    TAG,
                    "kfchart ${difficulty.name}/${gripMode.name} -> size=${chartFile.length()}B",
                )
                assertNotNull("Expected .kfchart read to succeed for ${difficulty.name}/${gripMode.name}", decodedChart)
                assertEquals(
                    "Round-trip .kfchart mismatch for ${difficulty.name}/${gripMode.name}",
                    chart,
                    decodedChart,
                )
            }
        } finally {
            wavFile.delete()
            mirFile.delete()
            chart2tFile.delete()
            chart4fFile.delete()
        }
    }

    @Test
    fun bundledBeatThisOnnx_runsRealInferenceOnDevice() {
        assertTrue("Expected libkeyfall_dsp.so to be available for Mel-128 extraction", NativeDspBridge.isAvailable)

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wavFile = File(ctx.cacheDir, "kf_v2_beatthis_30s_120bpm.wav")
        var dspHandle = 0L
        val backend = OnnxBeatThisBackend(ctx)

        try {
            writeSynthetic120BpmDrumBassWav(wavFile, durationSec = 30, sampleRate = 22_050)

            dspHandle = NativeDspBridge.createDspSession(inputSampleRate = 22_050, emitBeatThisMel = true)
            assertTrue("Expected valid native DSP session handle", dspHandle != 0L)

            val streamInfo = AudioStreamDecoder.decodeWavStream(wavFile) { chunk, count, _ ->
                NativeDspBridge.pushPcm(dspHandle, chunk, 0, count)
            }
            assertEquals("Expected 22050 Hz synthetic WAV", 22_050, streamInfo.sampleRate)

            val features: MirDspFrameFeatures? = NativeDspBridge.finishDspSession(dspHandle)
            assertNotNull("Expected non-null native DSP features", features)
            features!!

            assertTrue(
                "Expected >1400 Beat This! 50 fps mel frames for 30s audio, got ${features.beatThisMelFrames}",
                features.beatThisMelFrames > 1400,
            )
            assertEquals(
                "Unexpected beatThisMel128 flattened length",
                features.beatThisMelFrames * OnnxBeatThisBackend.MEL_BINS,
                features.beatThisMel128.size,
            )

            assertTrue("Expected bundled Beat This! INT8 ONNX backend to be available", backend.isAvailable)

            val prediction = backend.predictBeatsAndDownbeats(
                logMel128Frames = features.beatThisMel128,
                numFrames = features.beatThisMelFrames,
            )
            assertNotNull("Expected non-null Beat This! prediction", prediction)
            prediction!!

            val beats = prediction.beatTimesSec
            val downbeats = prediction.downbeatTimesSec
            assertTrue("Expected at least 2 predicted beats, got ${beats.size}", beats.size >= 2)

            val ibis = FloatArray(beats.size - 1) { i -> beats[i + 1] - beats[i] }
            ibis.sort()
            val medianIbi = ibis[ibis.size / 2]

            Log.i(
                TAG,
                "BeatThis INT8 (${prediction.backendName}) -> inferenceMs=${prediction.inferenceMs}ms " +
                    "melFrames=${features.beatThisMelFrames} beats=${beats.size} " +
                    "medianIbi=${"%.4f".format(Locale.US, medianIbi)}s downbeats=${downbeats.size} " +
                    "firstBeats=${beats.take(6).map { "%.3f".format(Locale.US, it) }} " +
                    "firstDownbeats=${downbeats.take(4).map { "%.3f".format(Locale.US, it) }}",
            )

            assertTrue(
                "Expected median IBI within 0.500 ± 0.03s for 120 BPM, got ${medianIbi}s",
                abs(medianIbi - 0.500f) <= 0.03f,
            )
            assertTrue("Expected non-empty downbeatTimesSec", downbeats.isNotEmpty())
        } finally {
            if (dspHandle != 0L) {
                NativeDspBridge.destroyDspSession(dspHandle)
            }
            backend.close()
            wavFile.delete()
        }
    }

    @Test
    fun nativeOboeSynth_opensLowLatencyAtNativeSampleRate() {
        val synth = PianoSynth()
        // CRITICAL: keep muted BEFORE start() so zero sound is emitted while the user sleeps.
        synth.isMuted = true
        try {
            synth.start()
            if (NativeOboeSynth.isLibraryLoaded) {
                NativeOboeSynth.nativeSetMuted(true)
            }
            assertTrue("Expected PianoSynth to use native Oboe backend", synth.usingNativeOboe)

            // Trigger muted test note & sustained lifecycle (must stay completely silent)
            synth.playNote(60, velocity = 0.8)
            val voiceId = synth.startSustainedNote(64)
            synth.stopSustainedNote(voiceId)

            val sampleRate = synth.nativeSampleRate
            val framesPerBurst = NativeOboeSynth.nativeGetFramesPerBurst()
            val performanceMode = NativeOboeSynth.nativeGetPerformanceMode()
            val sharingMode = NativeOboeSynth.nativeGetSharingMode()
            val isLowLatency = NativeOboeSynth.nativeIsLowLatency()

            val bands = FloatArray(3)
            synth.pollSpectrum(bands)

            Log.i(
                TAG,
                "NativeOboeSynth -> sampleRate=$sampleRate framesPerBurst=$framesPerBurst " +
                    "performanceMode=$performanceMode sharingMode=$sharingMode " +
                    "isLowLatency=$isLowLatency muted=${synth.isMuted} bands=${bands.toList()}",
            )

            assertTrue("Expected nativeSampleRate >= 44100, got $sampleRate", sampleRate >= 44_100)
            assertTrue("Expected positive framesPerBurst, got $framesPerBurst", framesPerBurst > 0)
            assertEquals("Expected silent spectrum bass while muted", 0f, bands[0], 0f)
            assertEquals("Expected silent spectrum mid while muted", 0f, bands[1], 0f)
            assertEquals("Expected silent spectrum high while muted", 0f, bands[2], 0f)
        } finally {
            synth.isMuted = true
            synth.stop()
        }
    }

    @Test
    fun audioStreamDecoder_decodes24BitWavAndVerifiesFlacCodecLookup() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wav24File = File(ctx.cacheDir, "kf_v2_test_24bit_stereo_48k.wav")

        try {
            val sampleRate = 48_000
            val channels = 2
            val durationSec = 1
            val amplitude = 0.5
            writeSynthetic24BitStereoWav(
                file = wav24File,
                sampleRate = sampleRate,
                durationSec = durationSec,
                freqHz = 440.0,
                amplitude = amplitude,
            )

            val (probedDur, probedSr) = AudioStreamDecoder.decodeDurationAndSampleRate(wav24File)
            assertEquals("Expected probed 24-bit WAV sampleRate=48000", sampleRate, probedSr)
            assertTrue("Expected probed duration ~1.0s, got $probedDur", abs(probedDur - 1.0f) < 0.005f)

            var maxAbs = 0f
            var sumSq = 0.0
            var decodedCount = 0L
            val info = AudioStreamDecoder.decodeWavStream(wav24File) { chunk, count, sr ->
                assertEquals("Unexpected chunk sampleRate", sampleRate, sr)
                for (i in 0 until count) {
                    val v = chunk[i]
                    assertTrue("Decoded 24-bit sample must be finite: $v", v.isFinite())
                    val a = abs(v)
                    if (a > maxAbs) maxAbs = a
                    sumSq += v.toDouble() * v.toDouble()
                }
                decodedCount += count
            }

            val rms = sqrt(sumSq / decodedCount.coerceAtLeast(1L)).toFloat()
            val expectedRms = (amplitude / sqrt(2.0)).toFloat()

            Log.i(
                TAG,
                "AudioStreamDecoder 24-bit stereo WAV -> decoder=${info.decoderName} sr=${info.sampleRate} " +
                    "ch=${info.sourceChannels} samples=${info.totalSamples} dur=${"%.3f".format(Locale.US, info.durationSec)}s " +
                    "maxAbs=${"%.4f".format(Locale.US, maxAbs)} rms=${"%.4f".format(Locale.US, rms)}",
            )

            assertEquals("Unexpected decoderName", "jvm-wav", info.decoderName)
            assertEquals("Unexpected sampleRate", sampleRate, info.sampleRate)
            assertEquals("Unexpected sourceChannels", channels, info.sourceChannels)
            assertEquals("Unexpected totalSamples", (sampleRate * durationSec).toLong(), info.totalSamples)
            assertEquals("Decoded callback count mismatch", info.totalSamples, decodedCount)
            assertTrue("Expected peak ~0.5, got $maxAbs", abs(maxAbs - amplitude.toFloat()) < 0.005f)
            assertTrue("Expected RMS ~$expectedRms, got $rms", abs(rms - expectedRms) < 0.01f)

            // Inspect MediaCodecList for Android 17+ c2.android.inproc.* audio decoders
            val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
            val inprocAudioDecoders = decoders.filter { infoCodec ->
                infoCodec.name.startsWith("c2.android.inproc.", ignoreCase = true) &&
                    infoCodec.supportedTypes.any { it.startsWith("audio/", ignoreCase = true) }
            }
            val flacDecoders = decoders.filter { infoCodec ->
                infoCodec.supportedTypes.any {
                    it.equals("audio/flac", ignoreCase = true) || it.equals("audio/x-flac", ignoreCase = true)
                }
            }
            val hasInprocFlac = inprocAudioDecoders.any {
                it.name.equals("c2.android.inproc.flac.decoder", ignoreCase = true)
            }
            val hasInprocMp3 = inprocAudioDecoders.any {
                it.name.equals("c2.android.inproc.mp3.decoder", ignoreCase = true)
            }
            val hasInprocAac = inprocAudioDecoders.any {
                it.name.equals("c2.android.inproc.aac.decoder", ignoreCase = true)
            }
            val hasInprocOpus = inprocAudioDecoders.any {
                it.name.equals("c2.android.inproc.opus.decoder", ignoreCase = true)
            }

            Log.i(
                TAG,
                "MediaCodecList SDK=${Build.VERSION.SDK_INT} -> " +
                    "inprocAudio=${inprocAudioDecoders.map { "${it.name}${it.supportedTypes.toList()}" }} " +
                    "flacDecoders=${flacDecoders.map { it.name }} " +
                    "inprocFlags(flac=$hasInprocFlac mp3=$hasInprocMp3 aac=$hasInprocAac opus=$hasInprocOpus)",
            )

            assertTrue("Expected at least one FLAC decoder in MediaCodecList", flacDecoders.isNotEmpty())
            if (Build.VERSION.SDK_INT >= 37) {
                assertTrue(
                    "Expected c2.android.inproc.* audio decoders on Android 17 (API 37+)",
                    inprocAudioDecoders.isNotEmpty(),
                )
            }
        } finally {
            wav24File.delete()
        }
    }

    @Test
    fun audioClockKalman_onRealMedia3ExoPlayer_isStrictlyMonotonicMuted() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val wavFile = File(ctx.cacheDir, "kf_v2_clock_5s_muted.wav")
        val player = AudioClockPlayer(ctx)
        var errorMessage: String? = null
        player.setErrorListener { msg -> errorMessage = msg }

        try {
            writeSyntheticSineWav16(wavFile, sampleRate = 44_100, durationSec = 5, freqHz = 440.0)

            // CRITICAL: muted = true so zero sound is produced during overnight verification.
            player.prepare(wavFile.absolutePath, muted = true)
            player.start(1.0f)

            val readyDeadlineMs = SystemClock.elapsedRealtime() + 4000L
            while (!player.isPlaying && errorMessage == null && SystemClock.elapsedRealtime() < readyDeadlineMs) {
                SystemClock.sleep(16L)
            }
            assertNull("Unexpected AudioClockPlayer error: $errorMessage", errorMessage)
            assertTrue("Expected AudioClockPlayer to start playing", player.isPlaying)

            var prevTime = 0f
            var minStepSec = Float.POSITIVE_INFINITY
            var maxStepSec = 0f
            var firstNonZeroSec = -1f
            var lastTime = 0f

            for (frame in 0 until 60) {
                SystemClock.sleep(16L)
                val t = player.pollSmoothTimeSec(0.016f)
                assertTrue("Frame $frame: non-finite clock timestamp $t", t.isFinite())
                assertTrue(
                    "Frame $frame: clock rolled backward from $prevTime to $t",
                    t >= prevTime,
                )
                val step = t - prevTime
                if (step < minStepSec) minStepSec = step
                if (step > maxStepSec) maxStepSec = step
                if (firstNonZeroSec < 0f && t > 0f) firstNonZeroSec = t
                prevTime = t
                lastTime = t
            }

            assertNull("Unexpected AudioClockPlayer error during polling: $errorMessage", errorMessage)

            Log.i(
                TAG,
                "KalmanAudioClock ExoPlayer (muted) -> frames=60 first=${"%.4f".format(Locale.US, firstNonZeroSec)}s " +
                    "final=${"%.4f".format(Locale.US, lastTime)}s " +
                    "minStep=${"%.2f".format(Locale.US, minStepSec * 1000f)}ms " +
                    "maxStep=${"%.2f".format(Locale.US, maxStepSec * 1000f)}ms completed=${player.hasCompleted}",
            )

            assertTrue(
                "Expected realistic playback progression over 60 frames (~0.96s), got ${lastTime}s",
                lastTime in 0.40f..3.00f,
            )
        } finally {
            player.release()
            wavFile.delete()
        }
    }

    // -------------------------------------------------------------------------
    // Verification Helpers
    // -------------------------------------------------------------------------

    private fun assertMirRoundTripEquivalent(expected: KfMirData, actual: KfMirData) {
        assertEquals("frameCount mismatch", expected.frameCount, actual.frameCount)
        assertEquals("sampleRate mismatch", expected.sampleRate, actual.sampleRate)
        assertEquals("hopHz mismatch", expected.hopHz, actual.hopHz)
        assertEquals("durationSec mismatch", expected.durationSec, actual.durationSec, 0f)
        assertEquals("primaryBpm mismatch", expected.primaryBpm, actual.primaryBpm, 0f)
        assertEquals("timeSignature mismatch", expected.timeSignature, actual.timeSignature)
        assertEquals("swingAlpha mismatch", expected.swingAlpha, actual.swingAlpha, 0f)
        assertEquals("proMlUsed mismatch", expected.proMlUsed, actual.proMlUsed)
        assertEquals("beats mismatch", expected.beats, actual.beats)
        assertEquals("sections mismatch", expected.sections, actual.sections)
        assertEquals("motifLinks mismatch", expected.motifLinks, actual.motifLinks)
        assertTrue(
            "goldCandidateTimesSec mismatch",
            expected.goldCandidateTimesSec.contentEquals(actual.goldCandidateTimesSec),
        )

        val expectedTracks = arrayOf(
            expected.onsetKick,
            expected.onsetSnare,
            expected.onsetHat,
            expected.onsetMelody,
            expected.harmonicEnergy,
            expected.percussiveEnergy,
            expected.spectralFlatness,
            expected.pitchMidi,
            expected.pitchConfidence,
            expected.visBass,
            expected.visMid,
            expected.visHigh,
        )
        val actualTracks = arrayOf(
            actual.onsetKick,
            actual.onsetSnare,
            actual.onsetHat,
            actual.onsetMelody,
            actual.harmonicEnergy,
            actual.percussiveEnergy,
            actual.spectralFlatness,
            actual.pitchMidi,
            actual.pitchConfidence,
            actual.visBass,
            actual.visMid,
            actual.visHigh,
        )
        for (t in expectedTracks.indices) {
            val e = expectedTracks[t]
            val a = actualTracks[t]
            assertEquals("Track $t size mismatch", e.size, a.size)
            for (i in e.indices) {
                val ev = e[i]
                val av = a[i]
                assertTrue("Track $t[$i] non-finite after round-trip: $av", av.isFinite())
                // IEEE-754 float16 has ~0.05% relative precision (2^-11) + tiny subnormal floor.
                val tol = maxOf(0.002f, abs(ev) * 0.002f)
                assertTrue(
                    "Track $t[$i] float16 round-trip error too large: expected=$ev actual=$av tol=$tol",
                    abs(ev - av) <= tol,
                )
            }
        }
    }

    private fun findErgonomicViolations(
        notes: List<TimedBeatNote>,
        gripMode: GripMode,
        difficulty: Difficulty,
    ): List<String> {
        val violations = ArrayList<String>()
        val isTwoThumb = gripMode == GripMode.TWO_THUMB
        val jackGap = if (isTwoThumb) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC

        var activeHoldEnd = -1f
        var activeHoldHalf = -1
        var activeHoldLane = -1
        var prevEventTime = -10f
        var prevEventMask = 0

        var idx = 0
        while (idx < notes.size) {
            val t = notes[idx].timeSec
            if (!t.isFinite() || t < KfMirData.MIN_FIRST_NOTE_SEC - TIME_EPS) {
                violations.add("note[$idx]: invalid timeSec=$t")
            }
            if (idx > 0 && t < notes[idx - 1].timeSec - TIME_EPS) {
                violations.add("note[$idx]: non-monotonic timeSec=$t < ${notes[idx - 1].timeSec}")
            }

            if (activeHoldEnd > 0f && t >= activeHoldEnd - 0.001f) {
                activeHoldEnd = -1f
                activeHoldHalf = -1
                activeHoldLane = -1
            }

            var endIdx = idx + 1
            while (endIdx < notes.size && abs(notes[endIdx].timeSec - t) <= TIME_EPS) {
                endIdx++
            }

            var groupMask = 0
            var groupNoteCount = 0
            var groupHoldDur = 0f
            var groupHoldLane = -1

            for (k in idx until endIdx) {
                val n = notes[k]
                if (n.lane !in 0..3) {
                    violations.add("note[$k]: invalid lane=${n.lane}")
                    continue
                }
                if (n.holdPath.isNotEmpty()) {
                    for (node in n.holdPath) {
                        if (node.lane !in 0..3 || !node.progress.isFinite() || node.progress !in 0f..1f) {
                            violations.add("note[$k]: invalid holdNode=$node")
                        }
                    }
                }
                if (n.isLong && n.isChord && n.chordLane in 0..3) {
                    violations.add("note[$k]: hold tile must not be a chord (t=$t)")
                }
                if (n.isChord && n.chordLane in 0..3) {
                    if (n.chordLane == n.lane) {
                        violations.add("note[$k]: duplicate chord lane=${n.lane} (t=$t)")
                    }
                    if (isTwoThumb && ((n.lane < 2) == (n.chordLane < 2))) {
                        violations.add("note[$k]: illegal 2T one-hand chord (${n.lane},${n.chordLane}) at t=$t")
                    }
                    groupMask = groupMask or (1 shl n.lane) or (1 shl n.chordLane)
                    groupNoteCount += 2
                } else {
                    groupMask = groupMask or (1 shl n.lane)
                    groupNoteCount += 1
                }
                if (n.durationSec >= MIN_HOLD_SEC) {
                    if (groupHoldDur > 0f) {
                        violations.add("note[$k]: simultaneous double hold at t=$t")
                    }
                    groupHoldDur = n.durationSec
                    groupHoldLane = n.lane
                }
            }

            if (isTwoThumb && groupNoteCount > 2) {
                violations.add("t=$t: illegal 2T chord size=$groupNoteCount")
            }
            if (!isTwoThumb && difficulty != Difficulty.HARD && groupNoteCount > 2) {
                violations.add("t=$t: unexpected 4F triple chord on $difficulty")
            }

            if (activeHoldEnd > 0f) {
                if (groupHoldDur >= MIN_HOLD_SEC) {
                    violations.add("t=$t: overlapping hold started while hold active until $activeHoldEnd")
                }
                if (isTwoThumb) {
                    val holdHalfMask = if (activeHoldHalf == 0) 0b0011 else 0b1100
                    if ((groupMask and holdHalfMask) != 0) {
                        violations.add("t=$t: 2T active hold half conflict (half=$activeHoldHalf mask=$groupMask)")
                    }
                } else {
                    if ((groupMask and (1 shl activeHoldLane)) != 0) {
                        violations.add("t=$t: 4F active hold lane conflict (lane=$activeHoldLane mask=$groupMask)")
                    }
                }
            }

            if (prevEventMask != 0 && (t - prevEventTime) < jackGap - TIME_EPS) {
                val laneConflict = (prevEventMask and groupMask) != 0
                val halfConflict = isTwoThumb && (
                    ((prevEventMask and 0b0011) != 0 && (groupMask and 0b0011) != 0) ||
                        ((prevEventMask and 0b1100) != 0 && (groupMask and 0b1100) != 0)
                    )
                if (laneConflict || halfConflict) {
                    violations.add(
                        "t=$t: anti-jack violation dt=${t - prevEventTime}s < ${jackGap}s " +
                            "(prevMask=$prevEventMask curMask=$groupMask)",
                    )
                }
            }

            if (groupHoldDur >= MIN_HOLD_SEC && groupHoldLane in 0..3) {
                activeHoldEnd = t + groupHoldDur
                activeHoldHalf = if (groupHoldLane < 2) 0 else 1
                activeHoldLane = groupHoldLane
            }

            prevEventTime = t
            prevEventMask = groupMask
            idx = endIdx
        }

        return violations
    }

    // -------------------------------------------------------------------------
    // Deterministic Synthetic Audio Generators (O(1) buffered streaming writes)
    // -------------------------------------------------------------------------

    private fun writeSynthetic128BpmEdmWav(file: File, durationSec: Int, sampleRate: Int) {
        val totalFrames = sampleRate.toLong() * durationSec.toLong()
        val dataBytes = totalFrames * 2L
        val beatSec = 60.0 / 128.0
        val invSr = 1.0 / sampleRate
        val halfBeatSec = beatSec * 0.5
        val barSec = beatSec * 4.0

        val chordRootsHz = doubleArrayOf(220.00, 174.61, 261.63, 196.00) // Am - F - C - G
        val melodyOffsets = doubleArrayOf(2.0, 2.5, 3.0, 2.0, 1.5, 2.0, 1.0, 1.5)

        var padPhase = 0.0
        var padFifthPhase = 0.0
        var bassPhase = 0.0
        var leadPhase = 0.0
        var rngState = 0x1357_9BDF
        var prevNoise = 0.0

        val buf = ByteArray(WAV_BUFFER_BYTES)
        var pos = 0

        BufferedOutputStream(FileOutputStream(file), WAV_BUFFER_BYTES).use { out ->
            writeWavHeader(out, sampleRate, channels = 1, bitsPerSample = 16, dataBytes = dataBytes)

            for (i in 0L until totalFrames) {
                val t = i.toDouble() * invSr
                val bar = floor(t / barSec).toInt()
                val beatIdxLong = floor(t / beatSec).toLong()
                val beatInBar = (beatIdxLong % 4L).toInt()
                val beatPos = t - beatIdxLong * beatSec
                val halfBeatPos = t - floor(t / halfBeatSec) * halfBeatSec
                val chordRoot = chordRootsHz[bar % chordRootsHz.size]

                // Deterministic white + high-pass noise for snare & hi-hat
                rngState = rngState * 1_664_525 + 1_013_904_223
                val noise = ((rngState ushr 8) and 0xFFFF) / 32768.0 - 1.0
                val hpNoise = (noise - prevNoise) * 0.5
                prevNoise = noise

                // Section arrangement across 96 bars (180 s @ 128 BPM)
                val barMod = bar % 96
                val hasKick: Boolean
                val hasSnare: Boolean
                val hasHat: Boolean
                val hasLead: Boolean
                val padGain: Double
                val bassGain: Double
                when {
                    barMod < 8 -> { // Intro
                        hasKick = true; hasSnare = false; hasHat = false; hasLead = false
                        padGain = 0.14; bassGain = 0.12
                    }
                    barMod < 24 -> { // Verse
                        hasKick = true; hasSnare = true; hasHat = true; hasLead = false
                        padGain = 0.16; bassGain = 0.20
                    }
                    barMod < 40 -> { // Drop 1
                        hasKick = true; hasSnare = true; hasHat = true; hasLead = true
                        padGain = 0.18; bassGain = 0.26
                    }
                    barMod < 48 -> { // Harmonic breakdown (sustained chord tones)
                        hasKick = false; hasSnare = false; hasHat = false; hasLead = false
                        padGain = 0.28; bassGain = 0.10
                    }
                    barMod < 64 -> { // Buildup / Verse 2
                        hasKick = true; hasSnare = true; hasHat = true; hasLead = false
                        padGain = 0.18; bassGain = 0.22
                    }
                    barMod < 80 -> { // Drop 2 (repeats Drop 1 motif)
                        hasKick = true; hasSnare = true; hasHat = true; hasLead = true
                        padGain = 0.18; bassGain = 0.26
                    }
                    else -> { // Outro
                        hasKick = true; hasSnare = false; hasHat = true; hasLead = false
                        padGain = 0.12; bassGain = 0.10
                    }
                }

                var sample = 0.0

                // Analytic 909-style kick on every beat (0.46875s spacing)
                if (hasKick && beatPos < 0.22) {
                    val kickTau = 0.030
                    val kickPhi = TWO_PI * (50.0 * beatPos + 105.0 * kickTau * (1.0 - exp(-beatPos / kickTau)))
                    val kickEnv = exp(-beatPos / 0.075)
                    val downbeatBoost = if (beatInBar == 0) 1.12 else 1.0
                    sample += sin(kickPhi) * kickEnv * 0.50 * downbeatBoost
                }

                // Snare on beats 1 and 3
                if (hasSnare && (beatInBar == 1 || beatInBar == 3) && beatPos < 0.16) {
                    val snareEnv = exp(-beatPos / 0.045)
                    val snareBody = sin(TWO_PI * 195.0 * beatPos) * exp(-beatPos / 0.030)
                    sample += (noise * 0.22 * snareEnv) + (snareBody * 0.16)
                }

                // Crisp off-beat 8th-note hi-hat
                if (hasHat && beatPos >= halfBeatSec) {
                    val ht = beatPos - halfBeatSec
                    if (ht < 0.08) {
                        sample += hpNoise * exp(-ht / 0.018) * 0.20
                    }
                }

                // Sustained harmonic pad (clean tones for HPSS separation)
                val padFreq = chordRoot
                padPhase += padFreq * invSr
                if (padPhase >= 1.0) padPhase -= 1.0
                padFifthPhase += (padFreq * 1.4983) * invSr
                if (padFifthPhase >= 1.0) padFifthPhase -= 1.0
                sample += (sin(TWO_PI * padPhase) * 0.70 + sin(TWO_PI * padFifthPhase) * 0.30) * padGain

                // Sidechained bassline
                val bassFreq = chordRoot * 0.5
                bassPhase += bassFreq * invSr
                if (bassPhase >= 1.0) bassPhase -= 1.0
                val sidechain = if (hasKick) (0.35 + 0.65 * (beatPos / beatSec).coerceIn(0.0, 1.0)) else 1.0
                sample += sin(TWO_PI * bassPhase) * bassGain * sidechain

                // Plucky drop melody on 8th-note steps
                if (hasLead) {
                    val eighthIdx = (floor(t / halfBeatSec).toInt()) % melodyOffsets.size
                    val leadFreq = chordRoot * melodyOffsets[eighthIdx]
                    leadPhase += leadFreq * invSr
                    if (leadPhase >= 1.0) leadPhase -= 1.0
                    val leadEnv = exp(-halfBeatPos / 0.11)
                    sample += (sin(TWO_PI * leadPhase) + 0.35 * sin(2.0 * TWO_PI * leadPhase)) * leadEnv * 0.16
                }

                // Gentle fade-out over the last 0.8 s
                val remainingSec = (totalFrames - i) * invSr
                if (remainingSec < 0.8) {
                    sample *= (remainingSec / 0.8).coerceIn(0.0, 1.0)
                }

                val pcm16 = (sample.coerceIn(-0.95, 0.95) * 32767.0).roundToInt()
                buf[pos++] = (pcm16 and 0xFF).toByte()
                buf[pos++] = ((pcm16 ushr 8) and 0xFF).toByte()
                if (pos == buf.size) {
                    out.write(buf, 0, pos)
                    pos = 0
                }
            }
            if (pos > 0) {
                out.write(buf, 0, pos)
            }
        }
    }

    private fun writeSynthetic120BpmDrumBassWav(file: File, durationSec: Int, sampleRate: Int) {
        val totalFrames = sampleRate.toLong() * durationSec.toLong()
        val dataBytes = totalFrames * 2L
        val beatSec = 0.500 // 120.0 BPM
        val halfBeatSec = 0.250
        val barSec = 2.000 // 4/4
        val invSr = 1.0 / sampleRate
        val bassRootsHz = doubleArrayOf(65.41, 55.00, 43.65, 49.00) // C2 - A1 - F1 - G1

        var bassPhase = 0.0
        var chordPhase = 0.0
        var rngState = 0x2468_ACE1
        var prevNoise = 0.0

        val buf = ByteArray(WAV_BUFFER_BYTES)
        var pos = 0

        BufferedOutputStream(FileOutputStream(file), WAV_BUFFER_BYTES).use { out ->
            writeWavHeader(out, sampleRate, channels = 1, bitsPerSample = 16, dataBytes = dataBytes)

            for (i in 0L until totalFrames) {
                val t = i.toDouble() * invSr
                val bar = floor(t / barSec).toInt()
                val beatIdxLong = floor(t / beatSec).toLong()
                val beatInBar = (beatIdxLong % 4L).toInt()
                val beatPos = t - beatIdxLong * beatSec
                val halfPos = t - floor(t / halfBeatSec) * halfBeatSec
                val isOffBeat = (floor(t / halfBeatSec).toLong() and 1L) == 1L

                rngState = rngState * 1_664_525 + 1_013_904_223
                val noise = ((rngState ushr 8) and 0xFFFF) / 32768.0 - 1.0
                val hpNoise = (noise - prevNoise) * 0.5
                prevNoise = noise

                var sample = 0.0

                // Strong 4-on-the-floor kick with extra downbeat accent on beat 0
                if (beatPos < 0.25) {
                    val kickTau = 0.032
                    val kickPhi = TWO_PI * (48.0 * beatPos + 112.0 * kickTau * (1.0 - exp(-beatPos / kickTau)))
                    val kickGain = if (beatInBar == 0) 0.58 else 0.44
                    sample += sin(kickPhi) * exp(-beatPos / 0.085) * kickGain
                }

                // Snare backbeat on beats 1 and 3
                if ((beatInBar == 1 || beatInBar == 3) && beatPos < 0.18) {
                    val snareEnv = exp(-beatPos / 0.048)
                    val snareBody = sin(TWO_PI * 190.0 * beatPos) * exp(-beatPos / 0.032)
                    sample += noise * 0.24 * snareEnv + snareBody * 0.18
                }

                // Off-beat hi-hat
                if (isOffBeat && halfPos < 0.09) {
                    sample += hpNoise * exp(-halfPos / 0.020) * 0.20
                }

                // Subtle crash / bar-start cue on beat 0 of each bar to reinforce downbeat tracking
                if (beatInBar == 0 && beatPos < 0.30) {
                    sample += hpNoise * exp(-beatPos / 0.090) * 0.14
                }

                // Harmonic bass + chord change exactly on bar downbeats
                val rootHz = bassRootsHz[bar % bassRootsHz.size]
                bassPhase += rootHz * invSr
                if (bassPhase >= 1.0) bassPhase -= 1.0
                chordPhase += (rootHz * 4.0) * invSr
                if (chordPhase >= 1.0) chordPhase -= 1.0
                val bassEnv = if (beatInBar == 0) exp(-beatPos / 0.40) * 0.32 + 0.12 else exp(-halfPos / 0.18) * 0.20
                sample += (sin(TWO_PI * bassPhase) * 0.72 + sin(2.0 * TWO_PI * bassPhase) * 0.28) * bassEnv
                sample += sin(TWO_PI * chordPhase) * exp(- (t - bar * barSec) / 0.65) * 0.12

                val pcm16 = (sample.coerceIn(-0.95, 0.95) * 32767.0).roundToInt()
                buf[pos++] = (pcm16 and 0xFF).toByte()
                buf[pos++] = ((pcm16 ushr 8) and 0xFF).toByte()
                if (pos == buf.size) {
                    out.write(buf, 0, pos)
                    pos = 0
                }
            }
            if (pos > 0) {
                out.write(buf, 0, pos)
            }
        }
    }

    private fun writeSynthetic24BitStereoWav(
        file: File,
        sampleRate: Int,
        durationSec: Int,
        freqHz: Double,
        amplitude: Double,
    ) {
        val totalFrames = sampleRate.toLong() * durationSec.toLong()
        val dataBytes = totalFrames * 2L * 3L // stereo * 24-bit packed
        val buf = ByteArray(WAV_BUFFER_BYTES - (WAV_BUFFER_BYTES % 6))
        var pos = 0

        BufferedOutputStream(FileOutputStream(file), WAV_BUFFER_BYTES).use { out ->
            writeWavHeader(out, sampleRate, channels = 2, bitsPerSample = 24, dataBytes = dataBytes)

            for (i in 0L until totalFrames) {
                val s = amplitude * sin(TWO_PI * freqHz * i.toDouble() / sampleRate.toDouble())
                val pcm24 = (s.coerceIn(-1.0, 0.999999) * 8_388_607.0).roundToInt()
                    .coerceIn(-8_388_608, 8_388_607)
                val b0 = (pcm24 and 0xFF).toByte()
                val b1 = ((pcm24 ushr 8) and 0xFF).toByte()
                val b2 = ((pcm24 ushr 16) and 0xFF).toByte()
                // Left
                buf[pos++] = b0
                buf[pos++] = b1
                buf[pos++] = b2
                // Right (identical so mono downmix preserves exact amplitude)
                buf[pos++] = b0
                buf[pos++] = b1
                buf[pos++] = b2

                if (pos == buf.size) {
                    out.write(buf, 0, pos)
                    pos = 0
                }
            }
            if (pos > 0) {
                out.write(buf, 0, pos)
            }
        }
    }

    private fun writeSyntheticSineWav16(
        file: File,
        sampleRate: Int,
        durationSec: Int,
        freqHz: Double,
    ) {
        val totalFrames = sampleRate.toLong() * durationSec.toLong()
        val dataBytes = totalFrames * 2L
        val buf = ByteArray(WAV_BUFFER_BYTES)
        var pos = 0

        BufferedOutputStream(FileOutputStream(file), WAV_BUFFER_BYTES).use { out ->
            writeWavHeader(out, sampleRate, channels = 1, bitsPerSample = 16, dataBytes = dataBytes)

            for (i in 0L until totalFrames) {
                val s = 0.25 * sin(TWO_PI * freqHz * i.toDouble() / sampleRate.toDouble())
                val pcm16 = (s * 32767.0).roundToInt()
                buf[pos++] = (pcm16 and 0xFF).toByte()
                buf[pos++] = ((pcm16 ushr 8) and 0xFF).toByte()
                if (pos == buf.size) {
                    out.write(buf, 0, pos)
                    pos = 0
                }
            }
            if (pos > 0) {
                out.write(buf, 0, pos)
            }
        }
    }

    private fun writeWavHeader(
        out: BufferedOutputStream,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        dataBytes: Long,
    ) {
        val blockAlign = channels * (bitsPerSample / 8)
        val byteRate = sampleRate.toLong() * blockAlign.toLong()
        val riffChunkSize = 36L + dataBytes
        val header = ByteArray(44)
        // "RIFF"
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        putU32LE(header, 4, riffChunkSize)
        // "WAVE"
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        // "fmt "
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        putU32LE(header, 16, 16L)
        putU16LE(header, 20, 1) // WAVE_FORMAT_PCM
        putU16LE(header, 22, channels)
        putU32LE(header, 24, sampleRate.toLong())
        putU32LE(header, 28, byteRate)
        putU16LE(header, 32, blockAlign)
        putU16LE(header, 34, bitsPerSample)
        // "data"
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        putU32LE(header, 40, dataBytes)
        out.write(header)
    }

    @Test
    fun realUserTracks_verifyBeatThisHoldsNoOverlaps() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        AudioBeatAnalyzer.ensureMlBackendInitialized(ctx)
        val customDir = File(ctx.filesDir, "custom_tracks")
        val preferred = listOf("custom_cfa6b8eb.flac", "custom_6cf52a22.flac", "custom_1b64e9f3.mp3")
            .map { File(customDir, it) }
            .filter { it.exists() && it.isFile }
        val fallback = customDir.listFiles { f ->
            f.isFile && (f.extension.equals("flac", true) || f.extension.equals("mp3", true))
        }?.sortedBy { it.name }?.take(3).orEmpty()
        val targets = if (preferred.isNotEmpty()) preferred else fallback
        assertTrue("Expected real user audio files in custom_tracks", targets.isNotEmpty())

        for (file in targets) {
            val mirMl = AudioBeatAnalyzer.analyzePhaseA(file, useProMl = true)
            val mirDsp = AudioBeatAnalyzer.analyzePhaseA(file, useProMl = false)

            fun beatGapStats(mir: KfMirData): Pair<Float, Float> {
                if (mir.beats.size < 2) return 0f to 0f
                var minG = Float.MAX_VALUE
                var maxG = 0f
                for (i in 1 until mir.beats.size) {
                    val g = mir.beats[i].timeSec - mir.beats[i - 1].timeSec
                    if (g < minG) minG = g
                    if (g > maxG) maxG = g
                }
                return minG to maxG
            }

            val (mlMinG, mlMaxG) = beatGapStats(mirMl)
            val (dspMinG, dspMaxG) = beatGapStats(mirDsp)
            val sfmSorted = mirMl.spectralFlatness.filter { it.isFinite() }.sorted()
            val hSorted = mirMl.harmonicEnergy.filter { it.isFinite() }.sorted()
            fun pct(a: List<Float>, p: Float) = if (a.isEmpty()) 0f else a[(a.size * p).toInt().coerceIn(0, a.lastIndex)]
            Log.i(
                TAG,
                "REAL_MIR ${file.name} dur=${"%.1f".format(Locale.US, mirMl.durationSec)}s | " +
                    "ML(used=${mirMl.proMlUsed}, bpm=${"%.2f".format(Locale.US, mirMl.primaryBpm)}, beats=${mirMl.beats.size}, gap=${"%.3f".format(Locale.US, mlMinG)}..${"%.3f".format(Locale.US, mlMaxG)}s) | " +
                    "DSP(bpm=${"%.2f".format(Locale.US, mirDsp.primaryBpm)}, beats=${mirDsp.beats.size}, gap=${"%.3f".format(Locale.US, dspMinG)}..${"%.3f".format(Locale.US, dspMaxG)}s) | " +
                    "SFM(p10=${"%.3f".format(Locale.US, pct(sfmSorted, 0.1f))},p50=${"%.3f".format(Locale.US, pct(sfmSorted, 0.5f))},p90=${"%.3f".format(Locale.US, pct(sfmSorted, 0.9f))}) " +
                    "H(p50=${"%.3f".format(Locale.US, pct(hSorted, 0.5f))},p90=${"%.3f".format(Locale.US, pct(hSorted, 0.9f))}) | " +
                    "sections=${mirMl.sections.joinToString { "${it.kind.name}@${"%.1f".format(Locale.US, it.startSec)}..${"%.1f".format(Locale.US, it.endSec)}" }}",
            )

            assertTrue("${file.name}: expected ML proMlUsed=true", mirMl.proMlUsed)
            assertTrue("${file.name}: ML max beat gap ${mlMaxG}s > 1.2s!", mlMaxG <= 1.2f)

            for (diff in listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD)) {
                val cMl = PhaseBChartSynthesizer.synthesize(mirMl, diff, GripMode.TWO_THUMB)
                val cMl4f = PhaseBChartSynthesizer.synthesize(mirMl, diff, GripMode.FOUR_FINGER)
                val cDsp = PhaseBChartSynthesizer.synthesize(mirDsp, diff, GripMode.TWO_THUMB)
                assertEquals("${file.name} $diff: unified grip parity failed", cMl, cMl4f)

                val holds = cMl.count { it.isLong }
                val chords = cMl.count { it.isChord }
                val maxHold = cMl.maxOfOrNull { if (it.isLong) it.durationSec else 0f } ?: 0f
                val rawTileSec = com.keyfall.app.game.ChartGenerator.BASE_TILE_HEIGHT /
                    com.keyfall.app.game.ChartGenerator.defaultAudioBaseSpeed(diff)
                val laneAvail = FloatArray(4) { -10f }
                var overlaps = 0
                var maxPause = 0f
                var minDt = Float.MAX_VALUE
                for (i in cMl.indices) {
                    val n = cMl[i]
                    if (i > 0) {
                        val dt = n.timeSec - cMl[i - 1].timeSec
                        if (dt > maxPause) maxPause = dt
                        if (dt > 1e-4f && dt < minDt) minDt = dt
                    }
                    val endT = if (n.isLong) n.timeSec + n.durationSec else n.timeSec
                    val used = ArrayList<Int>(4).apply {
                        add(n.lane)
                        if (n.isChord && n.chordLane in 0..3) add(n.chordLane)
                        n.holdPath.forEach { if (it.lane in 0..3 && it.lane !in this) add(it.lane) }
                    }
                    for (l in used) {
                        if (n.timeSec + 1e-3f < laneAvail[l]) overlaps++
                    }
                    for (l in used) {
                        laneAvail[l] = maxOf(laneAvail[l], endT + rawTileSec)
                    }
                }
                val verseSecs = mirMl.sections.filter { it.kind == SectionKind.VERSE }
                val chorusSecs = mirMl.sections.filter { it.kind == SectionKind.CHORUS_DROP }
                val verseDur = verseSecs.sumOf { (it.endSec - it.startSec).coerceAtLeast(0f).toDouble() }.toFloat()
                val chorusDur = chorusSecs.sumOf { (it.endSec - it.startSec).coerceAtLeast(0f).toDouble() }.toFloat()
                val verseNotes = cMl.count { n -> verseSecs.any { s -> n.timeSec >= s.startSec && n.timeSec < s.endSec } }
                val chorusNotes = cMl.count { n -> chorusSecs.any { s -> n.timeSec >= s.startSec && n.timeSec < s.endSec } }
                val verseNps = if (verseDur > 0.1f) verseNotes / verseDur else 0f
                val chorusNps = if (chorusDur > 0.1f) chorusNotes / chorusDur else 0f

                val ergo = findErgonomicViolations(cMl, GripMode.TWO_THUMB, diff)
                Log.i(
                    TAG,
                    "REAL_CHART ${file.name} [$diff] -> ML_notes=${cMl.size} (DSP=${cDsp.size}) " +
                        "holds=$holds (${"%.1f".format(Locale.US, 100f * holds / cMl.size.coerceAtLeast(1))}%, max=${"%.2f".format(Locale.US, maxHold)}s) " +
                        "chords=$chords minDt=${"%.3f".format(Locale.US, minDt)}s maxPause=${"%.2f".format(Locale.US, maxPause)}s " +
                        "overlaps=$overlaps ergo=${ergo.size} " +
                        "verse=$verseNotes(${"%.2f".format(Locale.US, verseNps)}/s) " +
                        "chorus=$chorusNotes(${"%.2f".format(Locale.US, chorusNps)}/s)",
                )
                assertEquals("${file.name} [$diff]: expected 0 same-lane visual overlaps", 0, overlaps)
                assertTrue("${file.name} [$diff]: ergonomic violations: ${ergo.take(3)}", ergo.isEmpty())
                if (file.name == "custom_cfa6b8eb.flac") {
                    assertTrue("${file.name} [$diff]: expected real Hold notes > 0!", holds > 0)
                }
                if (file.name == "custom_1b64e9f3.mp3" && diff == Difficulty.HARD) {
                    assertTrue(
                        "${file.name} [HARD]: expected chorusNotes >= 25, got $chorusNotes (chorusDur=${chorusDur}s)",
                        chorusNotes >= 25,
                    )
                    if (verseDur >= 5f && chorusDur >= 5f) {
                        assertTrue(
                            "${file.name} [HARD]: expected chorusNps ($chorusNps/s) >= 0.90 * verseNps ($verseNps/s)",
                            chorusNps >= verseNps * 0.90f,
                        )
                    }
                }
                assertTrue(
                    "${file.name} [$diff]: ML notes (${cMl.size}) dropped drastically below DSP (${cDsp.size})",
                    cMl.size >= (cDsp.size * 0.72f).toInt(),
                )
            }
        }
    }

    private fun putU16LE(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32LE(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }
}
