package com.keyfall.app.mir

import com.keyfall.app.audio.CalibrationAnalyzer
import com.keyfall.app.audio.KalmanAudioClock
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

class RhythmViterbiKalmanTest {

    // -------------------------------------------------------------------------
    // 1. Ellis DP: +8% tempo ramp + 4-second silent breakdown
    // -------------------------------------------------------------------------

    @Test
    fun ellisDp_tracksTempoDriftAndBridgesSilentBreakdown() {
        val durationSec = 40.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val f0 = 118.0 / 60.0 // 118.0 -> 127.44 BPM (+8% linear ramp)
        val rampSlope = (f0 * 0.08) / durationSec
        val aQuad = 0.5 * rampSlope
        val tStart = 0.50
        val breakdownStart = 18.0
        val breakdownEnd = 22.0

        val trueBeatsList = ArrayList<Float>(96)
        var k = 0
        while (true) {
            val dt = (-f0 + sqrt(f0 * f0 + 4.0 * aQuad * k)) / (2.0 * aQuad)
            val t = tStart + dt
            if (t >= durationSec - 0.30) break
            trueBeatsList.add(t.toFloat())
            k++
        }
        val trueBeats = trueBeatsList.toFloatArray()

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val visBass = FloatArray(frameCount)
        for (tb in trueBeats) {
            if (tb >= breakdownStart.toFloat() && tb <= breakdownEnd.toFloat()) {
                continue // 4-second completely silent breakdown
            }
            addGaussianPulse(kick, tb, 1.0f, hopHz)
            addGaussianPulse(visBass, tb, 0.8f, hopHz, sigmaFrames = 1.4f)
        }

        val features = buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = hat,
            onsetMelody = melody,
            visBass = visBass,
        )

        val result = RhythmGridTracker.analyze(features)
        val detTimes = FloatArray(result.beats.size) { result.beats[it].timeSec }
        assertTrue("Expected >= 60 tracked beats, got ${detTimes.size}", detTimes.size >= 60)
        assertStrictlyIncreasing(detTimes, "Ellis DP beats")

        val allErrorsMs = FloatArray(trueBeats.size) { i ->
            nearestAbsDiffMs(trueBeats[i], detTimes)
        }
        val breakdownErrorsList = ArrayList<Float>()
        for (tb in trueBeats) {
            if (tb >= breakdownStart.toFloat() && tb <= breakdownEnd.toFloat()) {
                breakdownErrorsList.add(nearestAbsDiffMs(tb, detTimes))
            }
        }
        assertTrue(
            "Expected >= 6 true beats inside the 4 s breakdown, got ${breakdownErrorsList.size}",
            breakdownErrorsList.size >= 6,
        )

        val overallMedianMs = median(allErrorsMs)
        val breakdownMedianMs = median(breakdownErrorsList.toFloatArray())

        assertTrue(
            "Expected overall median beat error < 15 ms, got $overallMedianMs ms",
            overallMedianMs < 15f,
        )
        assertTrue(
            "Expected breakdown median beat error < 15 ms, got $breakdownMedianMs ms",
            breakdownMedianMs < 15f,
        )

        // Ensure beats immediately after the breakdown re-lock cleanly
        val postBreakdownErrors = trueBeats
            .filter { it > breakdownEnd.toFloat() + 0.5f }
            .map { nearestAbsDiffMs(it, detTimes) }
            .toFloatArray()
        assertTrue(
            "Expected post-breakdown median error < 10 ms, got ${median(postBreakdownErrors)} ms",
            median(postBreakdownErrors) < 10f,
        )
    }

    // -------------------------------------------------------------------------
    // 2. PLP Fourier Tempogram: abrupt 120 -> 150 BPM switch
    // -------------------------------------------------------------------------

    @Test
    fun plp_detectsAbrupt120To150BpmTempoShift() {
        val durationSec = 40.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val kick = FloatArray(frameCount)
        val visBass = FloatArray(frameCount)

        var t = 0.0f
        while (t < 20.0f - 0.01f) {
            addGaussianPulse(kick, t, 1.0f, hopHz)
            addGaussianPulse(visBass, t, 0.7f, hopHz, sigmaFrames = 1.4f)
            t += 0.50f // 120 BPM
        }
        t = 20.0f
        while (t < durationSec - 0.05f) {
            addGaussianPulse(kick, t, 1.0f, hopHz)
            addGaussianPulse(visBass, t, 0.7f, hopHz, sigmaFrames = 1.4f)
            t += 0.40f // 150 BPM
        }

        val features = buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = kick,
            visBass = visBass,
        )

        val result = RhythmGridTracker.analyze(features)
        val beats = result.beats
        assertTrue("Expected substantial beat grid, got ${beats.size}", beats.size >= 75)
        assertStrictlyIncreasing(FloatArray(beats.size) { beats[it].timeSec }, "PLP stitched beats")

        val earlyBeats = beats.filter { it.timeSec in 2.0f..17.0f }
        val lateBeats = beats.filter { it.timeSec in 23.0f..37.0f }
        assertTrue("Expected >= 25 early beats, got ${earlyBeats.size}", earlyBeats.size >= 25)
        assertTrue("Expected >= 30 late beats, got ${lateBeats.size}", lateBeats.size >= 30)

        val earlyMeanBpm = meanBpmFromIntervals(earlyBeats)
        val lateMeanBpm = meanBpmFromIntervals(lateBeats)
        val earlyMeanLocalBpm = meanOf(earlyBeats) { it.localBpm }
        val lateMeanLocalBpm = meanOf(lateBeats) { it.localBpm }

        assertEquals("Early interval BPM should be ~120", 120f, earlyMeanBpm, 3.0f)
        assertEquals("Early localBpm should be ~120", 120f, earlyMeanLocalBpm, 3.0f)
        assertEquals("Late interval BPM should be ~150", 150f, lateMeanBpm, 3.0f)
        assertEquals("Late localBpm should be ~150", 150f, lateMeanLocalBpm, 3.0f)
    }

    // -------------------------------------------------------------------------
    // 3. Meter & downbeat phase detection: 4/4, 3/4, and 6/8
    // -------------------------------------------------------------------------

    @Test
    fun meterDetector_distinguishes44_34_And_68() {
        val res44 = RhythmGridTracker.analyze(
            buildMeterFeatures(
                beatCount = 48,
                beatPeriodSec = 0.50f,
                barBeats = 4,
                downbeatPhase = 1,
                tripleSubdivision = false,
            ),
        )
        assertEquals(TimeSignature.FOUR_FOUR, res44.timeSignature)
        assertDownbeatPhase(res44.beats, barBeats = 4, beatPeriodSec = 0.50f, firstBeatSec = 0.50f, downbeatPhase = 1)

        val res34 = RhythmGridTracker.analyze(
            buildMeterFeatures(
                beatCount = 48,
                beatPeriodSec = 0.50f,
                barBeats = 3,
                downbeatPhase = 1,
                tripleSubdivision = false,
            ),
        )
        assertEquals(TimeSignature.THREE_FOUR, res34.timeSignature)
        assertDownbeatPhase(res34.beats, barBeats = 3, beatPeriodSec = 0.50f, firstBeatSec = 0.50f, downbeatPhase = 1)

        val res68 = RhythmGridTracker.analyze(
            buildMeterFeatures(
                beatCount = 48,
                beatPeriodSec = 0.50f,
                barBeats = 3,
                downbeatPhase = 2,
                tripleSubdivision = true,
            ),
        )
        assertEquals(TimeSignature.SIX_EIGHT, res68.timeSignature)
        assertDownbeatPhase(res68.beats, barBeats = 3, beatPeriodSec = 0.50f, firstBeatSec = 0.50f, downbeatPhase = 2)
    }

    // -------------------------------------------------------------------------
    // 4. Phrase subdivision detector: BINARY, TRIPLET, and SWING (alpha ~ 0.62)
    // -------------------------------------------------------------------------

    @Test
    fun phraseSubdivision_detectsBinaryTripletAnd62Swing() {
        val beatCount = 33
        val period = 0.50f
        val beats = List(beatCount) { idx ->
            BeatGridPoint(
                timeSec = idx * period,
                beatIndex = idx,
                isDownbeat = (idx % 4 == 0),
                localBpm = 120f,
            )
        }
        val phraseStart = 0.0f
        val phraseEnd = (beatCount - 1) * period

        val binaryOnsets = buildSubdivisionOnsets(beats, floatArrayOf(0.0f, 0.25f, 0.50f, 0.75f), jitterAmp = 0.005f)
        val binaryEst = RhythmGridTracker.estimatePhraseSubdivision(binaryOnsets, beats, phraseStart, phraseEnd)
        assertEquals(GridSubdivisionModel.BINARY, binaryEst.model)

        val tripletOnsets = buildSubdivisionOnsets(beats, floatArrayOf(0.0f, 1f / 3f, 2f / 3f), jitterAmp = 0.005f)
        val tripletEst = RhythmGridTracker.estimatePhraseSubdivision(tripletOnsets, beats, phraseStart, phraseEnd)
        assertEquals(GridSubdivisionModel.TRIPLET, tripletEst.model)

        val swingOnsets = buildSubdivisionOnsets(beats, floatArrayOf(0.0f, 0.62f), jitterAmp = 0.004f)
        val swingEst = RhythmGridTracker.estimatePhraseSubdivision(swingOnsets, beats, phraseStart, phraseEnd)
        assertEquals(GridSubdivisionModel.SWING, swingEst.model)
        assertEquals("Expected swing alpha ~ 0.62", 0.62f, swingEst.swingAlpha, 0.025f)
    }

    // -------------------------------------------------------------------------
    // 5. Structure SSM: 6-section EDM structure, motif links, gold spacing
    // -------------------------------------------------------------------------

    @Test
    fun structureSsm_detectsDropsMotifLinksAndGoldSpacing() {
        val beatCount = 96 // 6 sections x 16 beats @ 120 BPM = 48.0 s
        val beatPeriod = 0.50f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val durationSec = beatCount * beatPeriod
        val frameCount = (durationSec * hopHz).toInt()

        val beats = List(beatCount) { i ->
            BeatGridPoint(
                timeSec = i * beatPeriod,
                beatIndex = i,
                isDownbeat = (i % 4 == 0),
                localBpm = 120f,
            )
        }

        val beatChroma = FloatArray(beatCount * 12)
        val chroma12 = FloatArray(frameCount * 12)
        val visBass = FloatArray(frameCount)
        val visMid = FloatArray(frameCount)
        val visHigh = FloatArray(frameCount)
        val harm = FloatArray(frameCount)
        val perc = FloatArray(frameCount)
        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)

        for (i in 0 until beatCount) {
            val cBase = i * 12
            val bassV: Float
            val midV: Float
            val highV: Float
            val harmV: Float
            val percV: Float
            val kickV: Float
            val snareV: Float

            when {
                i < 16 -> { // INTRO
                    beatChroma[cBase + 0] = 1.0f
                    bassV = 0.15f; midV = 0.20f; highV = 0.15f
                    harmV = 0.35f; percV = 0.05f; kickV = 0.10f; snareV = 0.05f
                }
                i < 32 || i in 64 until 80 -> { // BREAKDOWN 1 & BREAKDOWN 2 (repeated motif)
                    beatChroma[cBase + 4] = 1.0f
                    bassV = 0.18f; midV = 0.35f; highV = 0.22f
                    harmV = 0.80f; percV = 0.06f; kickV = 0.08f; snareV = 0.04f
                }
                i < 48 -> { // BUILDUP (rising high energy & snare roll)
                    val prog = (i - 32) / 15.0f
                    beatChroma[cBase + 7] = 1.0f
                    bassV = 0.25f; midV = 0.40f; highV = 0.15f + 0.80f * prog
                    harmV = 0.70f; percV = 0.20f; kickV = 0.25f; snareV = 0.05f + 0.90f * prog
                }
                else -> { // CHORUS_DROP 1 (48..63) & CHORUS_DROP 2 (80..95) (repeated motif)
                    beatChroma[cBase + 9] = 0.85f
                    beatChroma[cBase + 11] = 0.5268f
                    bassV = 1.0f; midV = 0.85f; highV = 0.90f
                    harmV = 0.40f; percV = 0.95f; kickV = 1.0f; snareV = 0.45f
                }
            }

            val f0 = (i * beatPeriod * hopHz).roundToInt()
            val f1 = (((i + 1) * beatPeriod) * hopHz).roundToInt().coerceAtMost(frameCount)
            for (f in f0 until f1) {
                visBass[f] = bassV
                visMid[f] = midV
                visHigh[f] = highV
                harm[f] = harmV
                perc[f] = percV
                kick[f] = kickV
                snare[f] = snareV
                val cf = f * 12
                for (c in 0 until 12) {
                    chroma12[cf + c] = beatChroma[cBase + c]
                }
            }
        }

        val features = buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = kick,
            onsetSnare = snare,
            harmonicEnergy = harm,
            percussiveEnergy = perc,
            visBass = visBass,
            visMid = visMid,
            visHigh = visHigh,
            chroma12 = chroma12,
        )

        val result = StructureSsmAnalyzer.analyze(features, beats, beatChroma)
        val sections = result.sections
        val drops = sections.filter { it.kind == SectionKind.CHORUS_DROP }

        assertTrue(
            "Expected >= 2 CHORUS_DROP sections, got ${drops.size} (kinds=${sections.map { it.kind }})",
            drops.size >= 2,
        )
        assertTrue(
            "Expected INTRO section in ${sections.map { it.kind }}",
            sections.any { it.kind == SectionKind.INTRO },
        )
        assertTrue(
            "Expected BREAKDOWN section in ${sections.map { it.kind }}",
            sections.any { it.kind == SectionKind.BREAKDOWN },
        )
        assertTrue(
            "Expected BUILDUP section in ${sections.map { it.kind }}",
            sections.any { it.kind == SectionKind.BUILDUP },
        )

        assertTrue("Expected non-empty motifLinks", result.motifLinks.isNotEmpty())
        for (link in result.motifLinks) {
            assertTrue(
                "Motif link similarity must be >= 0.85, got ${link.similarity}",
                link.similarity >= 0.85f,
            )
        }
        val dropIndices = sections.indices.filter { sections[it].kind == SectionKind.CHORUS_DROP }.toSet()
        assertTrue(
            "Expected motif link connecting repeated CHORUS_DROP sections, got ${result.motifLinks}",
            result.motifLinks.any { it.sourceSectionIdx in dropIndices && it.targetSectionIdx in dropIndices },
        )

        val golds = result.goldCandidateTimesSec
        assertTrue("Expected non-empty goldCandidateTimesSec", golds.isNotEmpty())
        for (i in 1 until golds.size) {
            val spacing = golds[i] - golds[i - 1]
            assertTrue(
                "Gold candidate spacing must be >= 2.2 s, got $spacing s between ${golds[i - 1]} and ${golds[i]}",
                spacing >= 2.2f - 1e-4f,
            )
        }
        for (gt in golds) {
            assertTrue(
                "Gold candidate $gt s must fall strictly inside a CHORUS_DROP section",
                drops.any { gt >= it.startSec && gt < it.endSec },
            )
        }
    }

    // -------------------------------------------------------------------------
    // 6. Phase B Viterbi benchmark: 3-minute 128 BPM track < 10 ms (20 ms CI guard)
    // -------------------------------------------------------------------------

    @Test
    fun phaseBViterbi_synthesizes3MinTrackUnder10Ms() {
        val mir = buildSynthetic128BpmMir(durationSec = 180.0f)

        // Warm up JIT for both grip modes
        var sink = 0
        repeat(5) {
            sink += PhaseBChartSynthesizer.synthesize(mir, Difficulty.HARD, GripMode.TWO_THUMB).size
            sink += PhaseBChartSynthesizer.synthesize(mir, Difficulty.HARD, GripMode.FOUR_FINGER).size
        }
        assertTrue("Warmup charts must not be empty", sink > 0)

        val runs = 15
        var twoThumbCount = 0
        val t0 = System.nanoTime()
        repeat(runs) {
            twoThumbCount = PhaseBChartSynthesizer.synthesize(mir, Difficulty.HARD, GripMode.TWO_THUMB).size
        }
        val avgTwoThumbMs = (System.nanoTime() - t0) / 1e6 / runs

        var fourFingerCount = 0
        val t1 = System.nanoTime()
        repeat(runs) {
            fourFingerCount = PhaseBChartSynthesizer.synthesize(mir, Difficulty.HARD, GripMode.FOUR_FINGER).size
        }
        val avgFourFingerMs = (System.nanoTime() - t1) / 1e6 / runs

        println(
            "PhaseBChartSynthesizer 3-min 128 BPM benchmark: " +
                "HARD/TWO_THUMB=%.3f ms (%d notes), HARD/FOUR_FINGER=%.3f ms (%d notes)"
                    .format(avgTwoThumbMs, twoThumbCount, avgFourFingerMs, fourFingerCount),
        )

        assertTrue("Expected non-empty HARD/TWO_THUMB chart", twoThumbCount >= 100)
        assertTrue("Expected non-empty HARD/FOUR_FINGER chart", fourFingerCount >= 100)
        assertTrue(
            "Expected HARD/TWO_THUMB < 20.0 ms (target < 10 ms), got %.3f ms".format(avgTwoThumbMs),
            avgTwoThumbMs < 20.0,
        )
        assertTrue(
            "Expected HARD/FOUR_FINGER < 20.0 ms (target < 10 ms), got %.3f ms".format(avgFourFingerMs),
            avgFourFingerMs < 20.0,
        )
    }

    // -------------------------------------------------------------------------
    // 7. Phase B Viterbi ergonomics & pitch contour
    // -------------------------------------------------------------------------

    @Test
    fun phaseBViterbi_twoThumbAndFourFingerErgonomicsAndPitchContour() {
        // Part A: TWO_THUMB forbids {0,1}/{2,3} chords, hold-half overlaps, and <165 ms jacks on EASY/MEDIUM
        val twoThumbMir128 = buildTwoThumbStressMir(bpm = 128f, durationSec = 20.0f)
        for (diff in listOf(Difficulty.EASY, Difficulty.MEDIUM)) {
            val notes = PhaseBChartSynthesizer.synthesize(twoThumbMir128, diff, GripMode.TWO_THUMB)
            val minExpected = if (diff == Difficulty.EASY) 10 else 15
            assertTrue("Expected non-trivial 2T $diff chart, got ${notes.size}", notes.size >= minExpected)
            assertTwoThumbInvariants(notes, checkAntiJack = true, label = "2T/$diff@128")
        }
        val medium2T = PhaseBChartSynthesizer.synthesize(twoThumbMir128, Difficulty.MEDIUM, GripMode.TWO_THUMB)
        assertTrue("Expected at least one harmonic hold note in 2T/MEDIUM stress fixture", medium2T.any { it.isLong })

        // Verify EASY also forbids <165 ms jacks even on rapid 190 BPM 8th-note bursts (~158 ms)
        val fastEasyMir = buildFastBurstMir(bpm = 190f, burstStepBeats = 0.5f, burstNotes = 4)
        val fastEasy2T = PhaseBChartSynthesizer.synthesize(fastEasyMir, Difficulty.EASY, GripMode.TWO_THUMB)
        assertTrue("Expected non-empty 2T/EASY fast-burst chart", fastEasy2T.isNotEmpty())
        assertTwoThumbInvariants(fastEasy2T, checkAntiJack = true, label = "2T/EASY@190")

        // Also ensure HARD TWO_THUMB forbids {0,1}/{2,3} chords and hold-half overlaps
        val hard2T = PhaseBChartSynthesizer.synthesize(twoThumbMir128, Difficulty.HARD, GripMode.TWO_THUMB)
        assertTwoThumbInvariants(hard2T, checkAntiJack = false, label = "2T/HARD@128")

        // Part B: FOUR_FINGER enforces <130 ms anti-jack across rapid 128 BPM 16th-note bursts (~117 ms)
        val rapid4FMir = buildFastBurstMir(bpm = 128f, burstStepBeats = 0.25f, burstNotes = 6)
        for (diff in listOf(Difficulty.MEDIUM, Difficulty.HARD)) {
            val notes4F = PhaseBChartSynthesizer.synthesize(rapid4FMir, diff, GripMode.FOUR_FINGER)
            assertTrue("Expected non-empty 4F/$diff rapid chart", notes4F.size >= 4)
            assertFourFingerAntiJack(notes4F, label = "4F/$diff@128-16ths")
        }

        // Part C: FOUR_FINGER rewards ascending and descending pitch contour (Delta p_i)
        val ascContourNotes = PhaseBChartSynthesizer.synthesize(
            buildPitchContourMir(patternMidi = floatArrayOf(48f, 56f, 64f, 72f), repeats = 5),
            Difficulty.MEDIUM,
            GripMode.FOUR_FINGER,
        )
        assertPitchContourFollowed(ascContourNotes, expectedPattern = floatArrayOf(48f, 56f, 64f, 72f), label = "4F/ascending")

        val descContourNotes = PhaseBChartSynthesizer.synthesize(
            buildPitchContourMir(patternMidi = floatArrayOf(72f, 64f, 56f, 48f), repeats = 5),
            Difficulty.MEDIUM,
            GripMode.FOUR_FINGER,
        )
        assertPitchContourFollowed(descContourNotes, expectedPattern = floatArrayOf(72f, 64f, 56f, 48f), label = "4F/descending")
    }

    // -------------------------------------------------------------------------
    // 8. KalmanAudioClock: 12 ms HAL noise, +80 ms outlier, drift clamp, reset
    // -------------------------------------------------------------------------

    @Test
    fun kalmanAudioClock_suppresses12MsHalNoiseRejects80MsOutlierClampsDriftAndResetsOnSeek() {
        val clock = KalmanAudioClock(startTimeSec = 0f)
        val rng = Random(42L)
        val dtSec = 1f / 120f
        val trueDrift = 1.00003 // +30 ppm
        val trueDt = trueDrift * dtSec.toDouble()
        val totalFrames = 60 * 120 // 60 seconds @ 120 Hz
        val steadyStartFrame = 15 * 120 // Evaluate scroll jitter after initial covariance convergence

        var truePosSec = 0.0
        var elapsedSinceUpdate = 0f
        var prevOut = 0f
        val steadyJitterMs = ArrayList<Double>(totalFrames - steadyStartFrame + 1)

        for (frame in 1..totalFrames) {
            truePosSec += trueDt
            clock.predict(dtSec)
            elapsedSinceUpdate += dtSec
            if (elapsedSinceUpdate >= 0.060f) {
                elapsedSinceUpdate -= 0.060f
                val noisyHalPos = (truePosSec + rng.nextGaussian() * 0.012).toFloat()
                clock.update(noisyHalPos)
            }

            val curOut = clock.currentTimeSec
            assertTrue(
                "Backward clock step at frame $frame: cur=$curOut < prev=$prevOut",
                curOut >= prevOut,
            )
            assertTrue(
                "Estimated drift rate out of [0.999, 1.001] at frame $frame: ${clock.estimatedDriftRate}",
                clock.estimatedDriftRate in KalmanAudioClock.MIN_DRIFT_RATE..KalmanAudioClock.MAX_DRIFT_RATE,
            )

            if (frame >= steadyStartFrame) {
                val dtOut = curOut.toDouble() - prevOut.toDouble()
                steadyJitterMs.add((dtOut - trueDt) * 1000.0)
            }
            prevOut = curOut
        }

        val meanJitterMs = steadyJitterMs.average()
        var varSum = 0.0
        var maxAbsJitterMs = 0.0
        for (j in steadyJitterMs) {
            val d = j - meanJitterMs
            varSum += d * d
            val a = abs(j)
            if (a > maxAbsJitterMs) maxAbsJitterMs = a
        }
        val sdJitterMs = sqrt(varSum / steadyJitterMs.size)

        assertTrue(
            "Expected steady-state frame jitter SD <= 0.15 ms, got %.4f ms".format(sdJitterMs),
            sdJitterMs <= 0.15,
        )
        assertTrue(
            "Expected steady-state max frame jitter < 1.0 ms, got %.4f ms".format(maxAbsJitterMs),
            maxAbsJitterMs < 1.0,
        )

        // Inject +80 ms glitch spike -> must be rejected
        val beforeOutliers = clock.rejectedOutliersCount
        val beforeTime = clock.currentTimeSec
        val acceptedSpike = clock.update(beforeTime + 0.080f)
        assertFalse("+80 ms glitch spike must be rejected", acceptedSpike)
        assertTrue("Expected rejectedOutliersCount >= 1", clock.rejectedOutliersCount >= 1)
        assertEquals(beforeOutliers + 1, clock.rejectedOutliersCount)
        assertTrue("Rejected spike must not pull clock backward", clock.currentTimeSec >= beforeTime)

        // Stress drift clamp in both directions with repeated in-gate innovations (+/-35 ms)
        repeat(200) {
            clock.predict(0.060f)
            clock.update(clock.currentTimeSec + 0.035f)
            assertTrue(
                "Positive drift clamp violated: ${clock.estimatedDriftRate}",
                clock.estimatedDriftRate in KalmanAudioClock.MIN_DRIFT_RATE..KalmanAudioClock.MAX_DRIFT_RATE,
            )
        }
        repeat(200) {
            clock.predict(0.060f)
            clock.update(clock.currentTimeSec - 0.035f)
            assertTrue(
                "Negative drift clamp violated: ${clock.estimatedDriftRate}",
                clock.estimatedDriftRate in KalmanAudioClock.MIN_DRIFT_RATE..KalmanAudioClock.MAX_DRIFT_RATE,
            )
        }

        // Verify clean reset on seek to 12.5 s
        clock.reset(12.5f)
        assertEquals(12.5f, clock.currentTimeSec, 1e-5f)
        assertEquals(1.0f, clock.estimatedDriftRate, 1e-6f)
        assertEquals(0, clock.rejectedOutliersCount)
    }

    // -------------------------------------------------------------------------
    // 9. CalibrationAnalyzer: isolates 120 ms BT audio offset from +22 ms motor bias
    // -------------------------------------------------------------------------

    @Test
    fun calibrationAnalyzer_isolatesAudioLatencyFromMotorReaction() {
        val flashErrorsMs = floatArrayOf(18f, 20f, 21f, 22f, 22f, 23f, 24f, 26f)
        val clickErrorsMs = floatArrayOf(137f, 139f, 141f, 142f, 142f, 143f, 145f, 147f, 900f)

        val result = CalibrationAnalyzer.analyze(flashErrorsMs, clickErrorsMs)
        assertTrue(
            "Expected audioOffsetMs in 115..125 (120 +/- 5 ms), got ${result.audioOffsetMs}",
            result.audioOffsetMs in 115..125,
        )
        assertEquals(22f, result.flashMedianMs, 1.5f)
        assertEquals(142f, result.clickMedianMs, 1.5f)
        assertTrue("Expected +900 ms outlier rejected (small IQR spread), got ${result.spreadMs}", result.spreadMs < 15f)
    }

    // -------------------------------------------------------------------------
    // 10. Hybrid ML beat stabilizer: missed-beat gaps + octave flips
    // -------------------------------------------------------------------------

    @Test
    fun mlBeatStabilizer_fillsMissedBeatGapsAndUnifiesOctaveFlips() {
        val durationSec = 40.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val baseIbi = 0.705f // ~85.1 BPM

        // Construct beats with:
        // - missed beats at 2.115s and 6.345s (1.41s gaps!)
        // - sudden double-time octave flip (0.3525s = 170.2 BPM) from 20..36s
        val rawBeats = ArrayList<Float>()
        var t = 0.0f
        var idx = 0
        while (t < 20.0f) {
            addGaussianPulse(if (idx % 2 == 0) kick else snare, t, 0.9f, hopHz)
            if (idx != 3 && idx != 9 && idx != 10) {
                rawBeats.add(t)
            }
            t += baseIbi
            idx++
        }
        // Double-time 170.2 BPM flip from 20..38s
        var td = 20.0f
        var j = 0
        while (td < 38.0f) {
            if (j % 2 == 0) {
                addGaussianPulse(if ((j / 2) % 2 == 0) kick else snare, td, 0.95f, hopHz)
            } else {
                addGaussianPulse(kick, td, 0.25f, hopHz)
            }
            rawBeats.add(td)
            td += baseIbi * 0.5f
            j++
        }

        val features = buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = kick,
            onsetSnare = snare,
        )
        val ml = MlBeatPrediction(
            beatTimesSec = rawBeats.toFloatArray(),
            downbeatTimesSec = floatArrayOf(0f, 2.82f, 5.64f, 8.46f, 11.28f, 14.10f, 16.92f, 20.0f, 22.82f, 25.64f, 28.46f, 31.28f, 34.10f),
            inferenceMs = 12L,
            backendName = "test_ml",
        )
        val grid = RhythmGridTracker.analyze(features, mlOverride = ml)
        assertTrue("Expected ML grid accepted", grid.usedProMl)
        assertTrue("Expected BPM near 85.1 (not 170 or 43), got ${grid.primaryBpm}", grid.primaryBpm in 80f..92f)
        for (i in 1 until grid.beats.size) {
            val gap = grid.beats[i].timeSec - grid.beats[i - 1].timeSec
            assertTrue("Expected zero missed-beat gaps > 0.90s, got ${gap}s at beat $i", gap <= 0.90f)
        }
    }

    // -------------------------------------------------------------------------
    // 11. Unified ergonomic profile parity + zero same-lane visual overlaps
    // -------------------------------------------------------------------------

    @Test
    fun unifiedProfile_hasParityAndZeroSameLaneVisualOverlaps() {
        val mir = buildSynthetic128BpmMir(durationSec = 32f)
        for (diff in listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD)) {
            val c2t = PhaseBChartSynthesizer.synthesize(mir, diff, GripMode.TWO_THUMB)
            val c4f = PhaseBChartSynthesizer.synthesize(mir, diff, GripMode.FOUR_FINGER)
            assertEquals("Unified profile must produce identical charts for TWO_THUMB & FOUR_FINGER on $diff", c2t, c4f)
            assertTwoThumbInvariants(c2t, checkAntiJack = true, label = "Unified/$diff")

            val rawTileSec = com.keyfall.app.game.ChartGenerator.BASE_TILE_HEIGHT /
                com.keyfall.app.game.ChartGenerator.defaultAudioBaseSpeed(diff)
            val laneAvail = FloatArray(4) { -10f }
            for (n in c2t) {
                val t = n.timeSec
                val endT = if (n.isLong) t + n.durationSec else t
                val used = ArrayList<Int>(4).apply {
                    add(n.lane)
                    if (n.isChord && n.chordLane in 0..3) add(n.chordLane)
                    n.holdPath.forEach { if (it.lane in 0..3 && it.lane !in this) add(it.lane) }
                }
                for (l in used) {
                    assertTrue(
                        "Visual same-lane overlap on $diff lane=$l at t=$t < avail=${laneAvail[l]}",
                        t + 1e-3f >= laneAvail[l],
                    )
                }
                for (l in used) {
                    laneAvail[l] = maxOf(laneAvail[l], endT + rawTileSec)
                }
            }
            assertTrue("Expected zero 3-note chords on $diff", c2t.none { it.isChord && it.chordLane < 0 })
        }
    }

    // -------------------------------------------------------------------------
    // Assertions & Test Fixture Helpers (pure Kotlin, zero Android deps)
    // -------------------------------------------------------------------------

    private fun assertTwoThumbInvariants(
        notes: List<TimedBeatNote>,
        checkAntiJack: Boolean,
        label: String,
    ) {
        // 1. Forbid same-hand chords ({0,1} or {2,3}) both on paired flags and same-timestamp records
        for (n in notes) {
            if (n.isChord && n.chordLane in 0..3) {
                assertTrue(
                    "[$label] Illegal same-hand chord (${n.lane}, ${n.chordLane}) at t=${n.timeSec}",
                    (n.lane < 2) != (n.chordLane < 2),
                )
            }
        }
        val events = groupNoteEvents(notes)
        for (ev in events) {
            val leftCnt = Integer.bitCount(ev.mask and 0b0011)
            val rightCnt = Integer.bitCount(ev.mask and 0b1100)
            assertTrue("[$label] Left half chord at t=${ev.timeSec}: mask=${ev.mask}", leftCnt <= 1)
            assertTrue("[$label] Right half chord at t=${ev.timeSec}: mask=${ev.mask}", rightCnt <= 1)
        }

        // 2. Forbid hold-half overlaps
        for (i in notes.indices) {
            val h = notes[i]
            if (!h.isLong) continue
            assertFalse("[$label] Hold note must not be a chord at t=${h.timeSec}", h.isChord)
            val hHalf = if (h.lane < 2) 0 else 1
            val hEnd = h.timeSec + h.durationSec
            if (h.holdPath.isNotEmpty()) {
                for (node in h.holdPath) {
                    assertEquals(
                        "[$label] 2T glissando node crossed hand half at t=${h.timeSec}",
                        hHalf,
                        if (node.lane < 2) 0 else 1,
                    )
                }
            }
            for (j in (i + 1) until notes.size) {
                val other = notes[j]
                if (other.timeSec >= hEnd - 0.002f) break
                val otherHalf = if (other.lane < 2) 0 else 1
                assertTrue(
                    "[$label] Hold-half overlap: hold lane=${h.lane} [${h.timeSec}..$hEnd] vs note lane=${other.lane} at ${other.timeSec}",
                    otherHalf != hHalf,
                )
                if (other.isChord && other.chordLane in 0..3) {
                    val chordHalf = if (other.chordLane < 2) 0 else 1
                    assertTrue(
                        "[$label] Hold-half chord overlap: hold lane=${h.lane} vs chordLane=${other.chordLane} at ${other.timeSec}",
                        chordHalf != hHalf,
                    )
                }
            }
        }

        // 3. Forbid <165 ms jacks (same lane OR same hand half)
        if (checkAntiJack) {
            for (i in 1 until events.size) {
                val prev = events[i - 1]
                val cur = events[i]
                val dt = cur.timeSec - prev.timeSec
                if (dt < 0.165f - 1e-4f) {
                    assertEquals(
                        "[$label] Same-lane jack with dt=${dt * 1000f} ms at ${cur.timeSec}",
                        0,
                        prev.mask and cur.mask,
                    )
                    val bothLeft = (prev.mask and 0b0011) != 0 && (cur.mask and 0b0011) != 0
                    val bothRight = (prev.mask and 0b1100) != 0 && (cur.mask and 0b1100) != 0
                    assertFalse(
                        "[$label] Same-hand jack (L=$bothLeft, R=$bothRight) with dt=${dt * 1000f} ms at ${cur.timeSec}",
                        bothLeft || bothRight,
                    )
                }
            }
        }
    }

    private fun assertFourFingerAntiJack(notes: List<TimedBeatNote>, label: String) {
        val events = groupNoteEvents(notes)
        for (i in 1 until events.size) {
            val prev = events[i - 1]
            val cur = events[i]
            val dt = cur.timeSec - prev.timeSec
            if (dt < 0.130f - 1e-4f) {
                assertEquals(
                    "[$label] 4F same-lane jack with dt=${dt * 1000f} ms at ${cur.timeSec}",
                    0,
                    prev.mask and cur.mask,
                )
            }
        }
    }

    private fun assertPitchContourFollowed(
        notes: List<TimedBeatNote>,
        expectedPattern: FloatArray,
        label: String,
    ) {
        val events = groupNoteEvents(notes)
        assertTrue("[$label] Expected >= 12 notes following pitch contour, got ${events.size}", events.size >= 12)
        var concordant = 0
        var total = 0
        var upOnPos = 0
        var downOnPos = 0
        var downOnNeg = 0
        var upOnNeg = 0

        for (i in 1 until events.size) {
            val prevIdx = ((events[i - 1].timeSec - 0.80f) / 0.40f).roundToInt()
            val curIdx = ((events[i].timeSec - 0.80f) / 0.40f).roundToInt()
            if (prevIdx < 0 || curIdx < 0 || curIdx != prevIdx + 1) continue
            val dPitch = expectedPattern[curIdx % expectedPattern.size] - expectedPattern[prevIdx % expectedPattern.size]
            val dLane = events[i].primaryLane - events[i - 1].primaryLane
            total++
            if (dPitch > 0f) {
                if (dLane > 0) {
                    concordant++
                    upOnPos++
                } else if (dLane < 0) {
                    downOnPos++
                }
            } else if (dPitch < 0f) {
                if (dLane < 0) {
                    concordant++
                    downOnNeg++
                } else if (dLane > 0) {
                    upOnNeg++
                }
            }
        }
        assertTrue("[$label] Expected >= 10 pitch-step transitions, got $total", total >= 10)
        val ratio = concordant.toFloat() / total.toFloat()
        assertTrue(
            "[$label] Expected pitch contour concordance >= 0.80, got $ratio ($concordant/$total)",
            ratio >= 0.80f,
        )
        assertTrue("[$label] Expected upOnPos ($upOnPos) > downOnPos ($downOnPos)", upOnPos > downOnPos)
        assertTrue("[$label] Expected downOnNeg ($downOnNeg) > upOnNeg ($upOnNeg)", downOnNeg > upOnNeg)
    }

    private class GroupedEvent(val timeSec: Float, val mask: Int, val primaryLane: Int)

    private fun groupNoteEvents(notes: List<TimedBeatNote>): List<GroupedEvent> {
        val out = ArrayList<GroupedEvent>(notes.size)
        var i = 0
        while (i < notes.size) {
            val t = notes[i].timeSec
            var mask = 1 shl notes[i].lane
            if (notes[i].isChord && notes[i].chordLane in 0..3) {
                mask = mask or (1 shl notes[i].chordLane)
            }
            val primary = notes[i].lane
            var j = i + 1
            while (j < notes.size && abs(notes[j].timeSec - t) < 0.001f) {
                mask = mask or (1 shl notes[j].lane)
                if (notes[j].isChord && notes[j].chordLane in 0..3) {
                    mask = mask or (1 shl notes[j].chordLane)
                }
                j++
            }
            out.add(GroupedEvent(t, mask, primary))
            i = j
        }
        return out
    }

    private fun buildMeterFeatures(
        beatCount: Int,
        beatPeriodSec: Float,
        barBeats: Int,
        downbeatPhase: Int,
        tripleSubdivision: Boolean,
    ): MirDspFrameFeatures {
        val hopHz = KfMirData.TARGET_HOP_HZ
        val firstBeatSec = 0.50f
        val durationSec = firstBeatSec + beatCount * beatPeriodSec + 0.50f
        val frameCount = (durationSec * hopHz).toInt()

        val kick = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val visBass = FloatArray(frameCount)
        val harm = FloatArray(frameCount) { 1.0f }
        val chroma12 = FloatArray(frameCount * 12)
        val barPitchClasses = intArrayOf(0, 4, 8, 2)

        for (b in 0 until beatCount) {
            val beatTime = firstBeatSec + b * beatPeriodSec
            val isDb = (b % barBeats) == downbeatPhase
            addGaussianPulse(kick, beatTime, if (isDb) 1.0f else 0.45f, hopHz)

            val bFrame0 = (beatTime * hopHz).roundToInt().coerceIn(0, frameCount - 1)
            val bFrame1 = ((beatTime + beatPeriodSec) * hopHz).roundToInt().coerceIn(bFrame0 + 1, frameCount)
            val barIdx = if (b < downbeatPhase) 0 else ((b - downbeatPhase) / barBeats) + 1
            val pitchClass = barPitchClasses[barIdx % barPitchClasses.size]
            for (f in bFrame0 until bFrame1) {
                chroma12[f * 12 + pitchClass] = 1.0f
                visBass[f] = if (isDb && f < bFrame0 + 20) 1.0f else 0.15f
            }

            if (tripleSubdivision) {
                addGaussianPulse(hat, beatTime + beatPeriodSec * (1f / 3f), 0.50f, hopHz)
                addGaussianPulse(melody, beatTime + beatPeriodSec * (1f / 3f), 0.25f, hopHz)
                addGaussianPulse(hat, beatTime + beatPeriodSec * (2f / 3f), 0.50f, hopHz)
                addGaussianPulse(melody, beatTime + beatPeriodSec * (2f / 3f), 0.25f, hopHz)
            } else {
                addGaussianPulse(hat, beatTime + beatPeriodSec * 0.50f, 0.45f, hopHz)
            }
        }

        return buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = kick,
            onsetHat = hat,
            onsetMelody = melody,
            harmonicEnergy = harm,
            visBass = visBass,
            chroma12 = chroma12,
        )
    }

    private fun buildSubdivisionOnsets(
        beats: List<BeatGridPoint>,
        fractions: FloatArray,
        jitterAmp: Float,
    ): FloatArray {
        val list = ArrayList<Float>((beats.size - 1) * fractions.size)
        val rng = Random(123L)
        for (i in 0 until beats.size - 1) {
            val b0 = beats[i].timeSec
            val dt = beats[i + 1].timeSec - b0
            for (frac in fractions) {
                val jitter = (rng.nextFloat() * 2f - 1f) * jitterAmp
                val t = b0 + (frac + jitter).coerceIn(0f, 0.99f) * dt
                list.add(t)
            }
        }
        return list.toFloatArray()
    }

    private fun buildSynthetic128BpmMir(durationSec: Float): KfMirData {
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val bpm = 128f
        val beatPeriod = 60f / bpm
        val beatCount = floor(durationSec / beatPeriod).toInt()

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val harm = FloatArray(frameCount) { 0.25f }
        val perc = FloatArray(frameCount) { 0.35f }
        val flatness = FloatArray(frameCount) { 0.35f }
        val pitchMidi = FloatArray(frameCount) { 60f }
        val pitchConf = FloatArray(frameCount) { 0.85f }
        val visBass = FloatArray(frameCount) { 0.45f }
        val visMid = FloatArray(frameCount) { 0.45f }
        val visHigh = FloatArray(frameCount) { 0.40f }

        val beats = List(beatCount) { i ->
            BeatGridPoint(
                timeSec = i * beatPeriod,
                beatIndex = i,
                isDownbeat = (i % 4 == 0),
                localBpm = bpm,
            )
        }

        val melodyScale = floatArrayOf(52f, 55f, 57f, 60f, 62f, 64f, 67f, 64f, 60f, 57f)
        for (i in 1 until beatCount) {
            val t = i * beatPeriod
            addGaussianPulse(kick, t, if (i % 4 == 0) 1.0f else 0.82f, hopHz)
            if (i % 2 == 1) addGaussianPulse(snare, t, 0.85f, hopHz)
            addGaussianPulse(hat, t + beatPeriod * 0.5f, 0.60f, hopHz)
            if (i % 4 == 2) {
                addGaussianPulse(hat, t + beatPeriod * 0.25f, 0.50f, hopHz)
            }
            val midi = melodyScale[i % melodyScale.size]
            val f0 = (t * hopHz).roundToInt().coerceIn(0, frameCount - 1)
            val f1 = (((i + 1) * beatPeriod) * hopHz).roundToInt().coerceIn(f0 + 1, frameCount)
            for (f in f0 until f1) {
                pitchMidi[f] = midi
                pitchConf[f] = 0.88f
            }
            if (i % 6 == 0 && i + 2 < beatCount) {
                // Plant a harmonic sustain for Hold detection
                addGaussianPulse(melody, t, 0.90f, hopHz)
                val endF = ((t + beatPeriod * 1.4f) * hopHz).roundToInt().coerceAtMost(frameCount)
                for (f in f0 until endF) {
                    harm[f] = 0.85f
                    perc[f] = 0.08f
                    flatness[f] = 0.12f
                }
            } else {
                addGaussianPulse(melody, t, 0.78f, hopHz)
            }
        }

        val sections = ArrayList<StructuralSection>()
        val sectionBeats = 32
        var bIdx = 0
        var sIdx = 0
        while (bIdx < beatCount) {
            val endB = (bIdx + sectionBeats).coerceAtMost(beatCount)
            val kind = when (sIdx % 4) {
                0 -> SectionKind.INTRO
                1 -> SectionKind.BUILDUP
                2 -> SectionKind.CHORUS_DROP
                else -> SectionKind.BREAKDOWN
            }
            val energy = if (kind == SectionKind.CHORUS_DROP) 0.95f else 0.45f
            sections.add(
                StructuralSection(
                    startSec = bIdx * beatPeriod,
                    endSec = endB * beatPeriod,
                    startBeatIdx = bIdx,
                    endBeatIdx = endB,
                    kind = kind,
                    energy = energy,
                ),
            )
            bIdx = endB
            sIdx++
        }

        val dropIndices = sections.indices.filter { sections[it].kind == SectionKind.CHORUS_DROP }
        val motifLinks = ArrayList<MotifLink>()
        if (dropIndices.size >= 2) {
            val src = dropIndices[0]
            for (k in 1 until dropIndices.size) {
                motifLinks.add(
                    MotifLink(
                        sourceSectionIdx = src,
                        targetSectionIdx = dropIndices[k],
                        similarity = 0.92f,
                        mirrorLanes = (k % 2 == 1),
                    ),
                )
            }
        }

        val golds = ArrayList<Float>()
        for (di in dropIndices) {
            val sec = sections[di]
            var gt = sec.startSec
            while (gt < sec.endSec - 0.5f) {
                if (gt >= KfMirData.MIN_FIRST_NOTE_SEC) golds.add(gt)
                gt += 3.0f
            }
        }

        return KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = bpm,
            timeSignature = TimeSignature.FOUR_FOUR,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = hat,
            onsetMelody = melody,
            harmonicEnergy = harm,
            percussiveEnergy = perc,
            spectralFlatness = flatness,
            pitchMidi = pitchMidi,
            pitchConfidence = pitchConf,
            visBass = visBass,
            visMid = visMid,
            visHigh = visHigh,
            beats = beats,
            sections = sections,
            motifLinks = motifLinks,
            goldCandidateTimesSec = golds.toFloatArray(),
        )
    }

    private fun buildTwoThumbStressMir(bpm: Float, durationSec: Float): KfMirData {
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val beatPeriod = 60f / bpm
        val beatCount = floor(durationSec / beatPeriod).toInt()

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val harm = FloatArray(frameCount) { 0.15f }
        val perc = FloatArray(frameCount) { 0.50f }
        val flatness = FloatArray(frameCount) { 0.45f }
        val pitchMidi = FloatArray(frameCount) { 60f }
        val pitchConf = FloatArray(frameCount) { 0.90f }

        val beats = List(beatCount) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, bpm)
        }

        // Downbeat chord candidates (kick + snare + melody simultaneously)
        val chordBeats = intArrayOf(2, 6, 10, 14)
        for (cb in chordBeats) {
            if (cb >= beatCount) continue
            val t = cb * beatPeriod
            addGaussianPulse(kick, t, 1.0f, hopHz)
            addGaussianPulse(snare, t, 1.0f, hopHz)
            addGaussianPulse(melody, t, 1.0f, hopHz)
        }

        // Harmonic sustain notes with accompaniment hat taps inside their hold windows
        val holdStarts = floatArrayOf(1.8f, 6.0f, 10.5f, 15.0f)
        for (hs in holdStarts) {
            if (hs + 1.1f >= durationSec) continue
            addGaussianPulse(melody, hs, 0.95f, hopHz)
            val f0 = (hs * hopHz).roundToInt().coerceIn(0, frameCount - 1)
            val f1 = ((hs + 1.0f) * hopHz).roundToInt().coerceAtMost(frameCount)
            for (f in f0 until f1) {
                harm[f] = 0.92f
                perc[f] = 0.04f
                flatness[f] = 0.09f
                pitchMidi[f] = 60f
                pitchConf[f] = 0.92f
            }
            addGaussianPulse(hat, hs + 0.25f, 0.90f, hopHz)
            addGaussianPulse(hat, hs + 0.50f, 0.90f, hopHz)
        }

        // Rapid 16th-note drum bursts (117 ms < 165 ms at 128 BPM)
        val burstStart = 12.5f
        for (step in 0 until 6) {
            val bt = burstStart + step * (beatPeriod * 0.25f)
            if (bt < durationSec - 0.2f) {
                addGaussianPulse(if (step % 2 == 0) kick else snare, bt, 0.95f, hopHz)
            }
        }

        return KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = bpm,
            timeSignature = TimeSignature.FOUR_FOUR,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = hat,
            onsetMelody = melody,
            harmonicEnergy = harm,
            percussiveEnergy = perc,
            spectralFlatness = flatness,
            pitchMidi = pitchMidi,
            pitchConfidence = pitchConf,
            visBass = FloatArray(frameCount) { 0.7f },
            visMid = FloatArray(frameCount) { 0.7f },
            visHigh = FloatArray(frameCount) { 0.7f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beatCount, SectionKind.CHORUS_DROP, 0.95f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = FloatArray(0),
        )
    }

    private fun buildFastBurstMir(bpm: Float, burstStepBeats: Float, burstNotes: Int): KfMirData {
        val durationSec = 10.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val beatPeriod = 60f / bpm
        val beatCount = floor(durationSec / beatPeriod).toInt()

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val beats = List(beatCount) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, bpm)
        }

        // Sparse anchor beats plus one concentrated rapid burst inside the NPS budget
        val anchorBeats = intArrayOf(2, 4, 14, 16)
        for (ab in anchorBeats) {
            if (ab < beatCount) {
                addGaussianPulse(kick, ab * beatPeriod, 0.95f, hopHz)
            }
        }
        val burstBeatStart = 8
        for (k in 0 until burstNotes) {
            val bt = (burstBeatStart + k * burstStepBeats) * beatPeriod
            if (bt < durationSec - 0.2f) {
                addGaussianPulse(if (k % 2 == 0) kick else snare, bt, 1.0f, hopHz)
            }
        }

        return KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = bpm,
            timeSignature = TimeSignature.FOUR_FOUR,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = hat,
            onsetMelody = melody,
            harmonicEnergy = FloatArray(frameCount) { 0.1f },
            percussiveEnergy = FloatArray(frameCount) { 0.6f },
            spectralFlatness = FloatArray(frameCount) { 0.5f },
            pitchMidi = FloatArray(frameCount),
            pitchConfidence = FloatArray(frameCount),
            visBass = FloatArray(frameCount) { 0.7f },
            visMid = FloatArray(frameCount) { 0.5f },
            visHigh = FloatArray(frameCount) { 0.5f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beatCount, SectionKind.CHORUS_DROP, 0.90f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = FloatArray(0),
        )
    }

    private fun buildPitchContourMir(patternMidi: FloatArray, repeats: Int): KfMirData {
        val totalNotes = patternMidi.size * repeats
        val beatPeriod = 0.40f // 150 BPM -> 0.40 s/note (well above 130 ms anti-jack & inside NPS cap)
        val firstNoteSec = 0.80f
        val durationSec = firstNoteSec + totalNotes * beatPeriod + 1.20f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val beatCount = floor(durationSec / beatPeriod).toInt()

        val melody = FloatArray(frameCount)
        val pitchMidi = FloatArray(frameCount) { patternMidi[0] }
        val pitchConf = FloatArray(frameCount) { 0.95f }

        for (i in 0 until totalNotes) {
            val t = firstNoteSec + i * beatPeriod
            addGaussianPulse(melody, t, 1.0f, hopHz)
            val midi = patternMidi[i % patternMidi.size]
            val f0 = ((t - 0.05f) * hopHz).roundToInt().coerceIn(0, frameCount - 1)
            val f1 = ((t + beatPeriod - 0.05f) * hopHz).roundToInt().coerceIn(f0 + 1, frameCount)
            for (f in f0 until f1) {
                pitchMidi[f] = midi
                pitchConf[f] = 0.95f
            }
        }

        val beats = List(beatCount) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, 150f)
        }

        return KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = 150f,
            timeSignature = TimeSignature.FOUR_FOUR,
            onsetKick = FloatArray(frameCount),
            onsetSnare = FloatArray(frameCount),
            onsetHat = FloatArray(frameCount),
            onsetMelody = melody,
            harmonicEnergy = FloatArray(frameCount) { 0.2f },
            percussiveEnergy = FloatArray(frameCount) { 0.5f }, // Suppress holds so every onset stays a tap
            spectralFlatness = FloatArray(frameCount) { 0.5f },
            pitchMidi = pitchMidi,
            pitchConfidence = pitchConf,
            visBass = FloatArray(frameCount) { 0.3f },
            visMid = FloatArray(frameCount) { 0.6f },
            visHigh = FloatArray(frameCount) { 0.4f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beatCount, SectionKind.VERSE, 0.6f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = FloatArray(0),
        )
    }

    private fun buildFrameFeatures(
        frameCount: Int,
        durationSec: Float,
        onsetKick: FloatArray = FloatArray(frameCount),
        onsetSnare: FloatArray = FloatArray(frameCount),
        onsetHat: FloatArray = FloatArray(frameCount),
        onsetMelody: FloatArray = FloatArray(frameCount),
        harmonicEnergy: FloatArray = FloatArray(frameCount),
        percussiveEnergy: FloatArray = FloatArray(frameCount),
        spectralFlatness: FloatArray = FloatArray(frameCount),
        pitchMidi: FloatArray = FloatArray(frameCount),
        pitchConfidence: FloatArray = FloatArray(frameCount),
        visBass: FloatArray = FloatArray(frameCount),
        visMid: FloatArray = FloatArray(frameCount),
        visHigh: FloatArray = FloatArray(frameCount),
        chroma12: FloatArray = FloatArray(frameCount * 12),
    ): MirDspFrameFeatures = MirDspFrameFeatures(
        frameCount = frameCount,
        durationSec = durationSec,
        onsetKick = onsetKick,
        onsetSnare = onsetSnare,
        onsetHat = onsetHat,
        onsetMelody = onsetMelody,
        harmonicEnergy = harmonicEnergy,
        percussiveEnergy = percussiveEnergy,
        spectralFlatness = spectralFlatness,
        pitchMidi = pitchMidi,
        pitchConfidence = pitchConfidence,
        visBass = visBass,
        visMid = visMid,
        visHigh = visHigh,
        chroma12 = chroma12,
    )

    private fun addGaussianPulse(
        arr: FloatArray,
        timeSec: Float,
        amplitude: Float,
        hopHz: Int,
        sigmaFrames: Float = 0.65f,
    ) {
        val center = timeSec * hopHz
        val radius = (sigmaFrames * 3.0f).toInt().coerceAtLeast(2)
        val lo = (floor(center).toInt() - radius).coerceAtLeast(0)
        val hi = (floor(center).toInt() + radius + 1).coerceAtMost(arr.size - 1)
        val invTwoVar = 0.5 / (sigmaFrames.toDouble() * sigmaFrames.toDouble())
        for (f in lo..hi) {
            val d = f - center
            val v = (amplitude * exp(-d * d * invTwoVar)).toFloat()
            if (v > arr[f]) arr[f] = v
        }
    }

    private fun assertStrictlyIncreasing(arr: FloatArray, label: String) {
        for (i in 1 until arr.size) {
            assertTrue(
                "$label must be strictly increasing at index $i: ${arr[i - 1]} vs ${arr[i]}",
                arr[i] > arr[i - 1],
            )
        }
    }

    private fun assertDownbeatPhase(
        beats: List<BeatGridPoint>,
        barBeats: Int,
        beatPeriodSec: Float,
        firstBeatSec: Float,
        downbeatPhase: Int,
    ) {
        val downbeats = beats.filter { it.isDownbeat }
        assertTrue("Expected >= 8 downbeats, got ${downbeats.size}", downbeats.size >= 8)

        val dbIndices = beats.indices.filter { beats[it].isDownbeat }
        for (i in 1 until dbIndices.size) {
            assertEquals(
                "Consecutive downbeats must be spaced by $barBeats beats",
                barBeats,
                dbIndices[i] - dbIndices[i - 1],
            )
        }

        val barPeriod = barBeats * beatPeriodSec
        val downbeatAnchor = firstBeatSec + downbeatPhase * beatPeriodSec
        for (db in downbeats) {
            val rem = ((db.timeSec - downbeatAnchor) % barPeriod + barPeriod) % barPeriod
            val phaseErrSec = minOf(rem, barPeriod - rem)
            assertTrue(
                "Downbeat at ${db.timeSec} s misaligned with phase anchor $downbeatAnchor s (err=${phaseErrSec * 1000f} ms)",
                phaseErrSec <= 0.030f,
            )
        }
    }

    private fun nearestAbsDiffMs(targetSec: Float, sortedTimes: FloatArray): Float {
        var best = Float.POSITIVE_INFINITY
        for (t in sortedTimes) {
            val d = abs(t - targetSec)
            if (d < best) best = d
        }
        return best * 1000f
    }

    private fun median(values: FloatArray): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.copyOf()
        sorted.sort()
        val mid = sorted.size ushr 1
        return if ((sorted.size and 1) == 1) {
            sorted[mid]
        } else {
            0.5f * (sorted[mid - 1] + sorted[mid])
        }
    }

    private fun meanBpmFromIntervals(beats: List<BeatGridPoint>): Float {
        var sum = 0.0
        var count = 0
        for (i in 1 until beats.size) {
            val dt = beats[i].timeSec - beats[i - 1].timeSec
            if (dt > 0.1f) {
                sum += 60.0 / dt
                count++
            }
        }
        return if (count > 0) (sum / count).toFloat() else 0f
    }

    private fun meanOf(beats: List<BeatGridPoint>, selector: (BeatGridPoint) -> Float): Float {
        if (beats.isEmpty()) return 0f
        var sum = 0.0
        for (b in beats) sum += selector(b)
        return (sum / beats.size).toFloat()
    }
}
