package com.keyfall.app.audio

import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class ChartQuantizationTest {

    private data class BandSeries(
        val bass: MutableList<Float>,
        val mid: MutableList<Float>,
        val high: MutableList<Float>,
        val durationSec: Float,
    )

    private fun buildSynthetic120BpmClickTrack(durationSec: Float = 20f, frameMs: Int = 20): BandSeries {
        val frames = (durationSec * 1000f / frameMs).toInt()
        val bass = MutableList(frames) { 0.04f }
        val mid = MutableList(frames) { 0.01f }
        val high = MutableList(frames) { 0.005f }

        // 120 BPM = 0.500s = 25 frames per beat at 20 ms/frame
        var beat = 1
        while (true) {
            val jitter = when (beat % 4) {
                1 -> 1   // +20 ms jitter
                3 -> -1  // -20 ms jitter
                else -> 0
            }
            val center = beat * 25 + jitter
            if (center >= frames - 20) break

            // Main beat pulse
            bass[center] = 0.90f
            mid[center] = 0.35f
            high[center] = 0.25f
            bass[center + 1] = maxOf(bass[center + 1], 0.62f)
            mid[center + 1] = maxOf(mid[center + 1], 0.24f)

            // Weak off-grid peak +15 frames (+300 ms from beat center: >60 ms away from any 1/4-beat grid point)
            if (beat % 2 == 0 && center + 15 < frames - 5) {
                val off = beat * 25 + 15
                bass[off] = 0.28f
                mid[off] = 0.14f
                high[off] = 0.10f
            }

            beat++
        }

        return BandSeries(bass, mid, high, durationSec)
    }

    @Test
    fun synthetic120BpmTrack_detectsAccurateTempoWithinOneBpm() {
        val series = buildSynthetic120BpmClickTrack()
        val estimate = AudioBeatAnalyzer.estimateTempoFromBandEnergies(
            bass = series.bass,
            mid = series.mid,
            high = series.high,
            frameMs = 20,
        )

        assertNotNull("Expected TempoEstimate for 120 BPM click track", estimate)
        val bpm = estimate!!.bpm
        assertTrue("Expected detected BPM within 120 +/- 1, got $bpm", abs(bpm - 120f) <= 1.0f)
    }

    @Test
    fun quantizedNotes_alignToGridAndDropOffGridPeaksOnEasyButKeepOnHard() {
        val series = buildSynthetic120BpmClickTrack()
        val estimate = AudioBeatAnalyzer.estimateTempoFromBandEnergies(
            bass = series.bass,
            mid = series.mid,
            high = series.high,
            frameMs = 20,
        )!!

        val beatSec = 60f / estimate.bpm
        val phaseSec = estimate.phaseFrames * 0.020f
        val halfBeatStep = beatSec * 0.5f

        val easyNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = series.bass,
            mid = series.mid,
            high = series.high,
            difficulty = Difficulty.EASY,
            durationSec = series.durationSec,
            frameMs = 20,
        )
        val hardNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = series.bass,
            mid = series.mid,
            high = series.high,
            difficulty = Difficulty.HARD,
            durationSec = series.durationSec,
            frameMs = 20,
        )

        assertTrue("Expected >= 20 notes on EASY, got ${easyNotes.size}", easyNotes.size >= 20)
        assertTrue(
            "Expected HARD (${hardNotes.size}) to retain off-grid peaks dropped by EASY (${easyNotes.size})",
            hardNotes.size >= easyNotes.size + 10,
        )

        // Every EASY note must sit squarely on the 1/2-beat grid (not jittered ±20 ms off)
        for (note in easyNotes) {
            val k = ((note.timeSec - phaseSec) / halfBeatStep).roundToInt()
            val gridTime = phaseSec + k * halfBeatStep
            val gridErr = abs(note.timeSec - gridTime)
            assertTrue(
                "EASY note at ${note.timeSec}s deviated from 1/2-beat grid ($gridTime) by $gridErr s",
                gridErr <= 0.003f,
            )
        }

        // HARD must retain at least some off-grid peaks (> 40 ms away from any 1/4-beat grid point)
        val quarterBeatStep = beatSec * 0.25f
        val retainedOffGridCount = hardNotes.count { note ->
            val k = ((note.timeSec - phaseSec) / quarterBeatStep).roundToInt()
            val gridTime = phaseSec + k * quarterBeatStep
            abs(note.timeSec - gridTime) > 0.040f
        }
        assertTrue(
            "Expected HARD to retain off-grid peaks (>40ms from 1/4-beat grid), found $retainedOffGridCount",
            retainedOffGridCount >= 10,
        )
    }

    private fun buildSyntheticBpmClickTrack(
        bpm: Float,
        durationSec: Float = 24f,
        frameMs: Int = 20,
    ): BandSeries {
        val frames = (durationSec * 1000f / frameMs).toInt()
        val bass = MutableList(frames) { 0.04f }
        val mid = MutableList(frames) { 0.01f }
        val high = MutableList(frames) { 0.005f }

        val periodFrames = (60f / bpm) / (frameMs / 1000f)
        var beat = 1
        while (true) {
            val center = (beat * periodFrames).roundToInt()
            if (center >= frames - 4) break
            bass[center] = 0.90f
            mid[center] = 0.35f
            high[center] = 0.25f
            beat++
        }

        return BandSeries(bass, mid, high, durationSec)
    }

    @Test
    fun shortAndSilentTracks_produceSafeOutputWithoutCrashOrNaN() {
        // Short track (< 1.5s, e.g. 1.0s = 50 frames at 20ms/frame) with impulses
        val shortFrames = 50
        val shortBass = MutableList(shortFrames) { idx -> if (idx == 15 || idx == 35) 0.9f else 0.02f }
        val shortMid = MutableList(shortFrames) { idx -> if (idx == 15 || idx == 35) 0.4f else 0.01f }
        val shortHigh = MutableList(shortFrames) { idx -> if (idx == 15 || idx == 35) 0.3f else 0.005f }

        val shortTempo = AudioBeatAnalyzer.estimateTempoFromBandEnergies(
            bass = shortBass,
            mid = shortMid,
            high = shortHigh,
            frameMs = 20,
        )
        assertNull("Expected tempo == null for < 1.5s track", shortTempo)

        for (difficulty in Difficulty.entries) {
            val shortNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
                bass = shortBass,
                mid = shortMid,
                high = shortHigh,
                difficulty = difficulty,
                durationSec = 1.0f,
                frameMs = 20,
            )
            for (note in shortNotes) {
                assertTrue("Short track note time must be finite & >= 0", note.timeSec.isFinite() && note.timeSec >= 0f)
                assertTrue("Short track note duration must be finite & >= 0", note.durationSec.isFinite() && note.durationSec >= 0f)
                assertTrue("Short track note lane must be valid", note.lane in 0 until ChartGenerator.LANE_COUNT)
            }
        }

        // Silent all-zero track (20s = 1000 frames)
        val silentFrames = 1000
        val zeroBand = List(silentFrames) { 0f }
        val silentTempo = AudioBeatAnalyzer.estimateTempoFromBandEnergies(
            bass = zeroBand,
            mid = zeroBand,
            high = zeroBand,
            frameMs = 20,
        )
        assertNull("Expected tempo == null for silent all-zero track", silentTempo)

        val silentNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = zeroBand,
            mid = zeroBand,
            high = zeroBand,
            difficulty = Difficulty.MEDIUM,
            durationSec = 20f,
            frameMs = 20,
        )
        assertTrue("Expected empty note list for silent all-zero track, got ${silentNotes.size}", silentNotes.isEmpty())
    }

    @Test
    fun boundary70And180BpmClickTracks_detectedWithinTwoBpm() {
        val series70 = buildSyntheticBpmClickTrack(bpm = 70f, durationSec = 24f)
        val est70 = AudioBeatAnalyzer.estimateTempoFromBandEnergies(
            bass = series70.bass,
            mid = series70.mid,
            high = series70.high,
            frameMs = 20,
        )
        assertNotNull("Expected TempoEstimate for 70 BPM boundary click track", est70)
        assertTrue("Expected 70 BPM +/- 2, got ${est70!!.bpm}", abs(est70.bpm - 70f) <= 2.0f)

        val series180 = buildSyntheticBpmClickTrack(bpm = 180f, durationSec = 20f)
        val est180 = AudioBeatAnalyzer.estimateTempoFromBandEnergies(
            bass = series180.bass,
            mid = series180.mid,
            high = series180.high,
            frameMs = 20,
        )
        assertNotNull("Expected TempoEstimate for 180 BPM boundary click track", est180)
        assertTrue("Expected 180 BPM +/- 2, got ${est180!!.bpm}", abs(est180.bpm - 180f) <= 2.0f)
    }

    @Test
    fun extendedDurationBeyond1200Sec_clampsAnalyzedBeatmapDurationAndNotes() {
        assertEquals(1200f, AudioBeatAnalyzer.MAX_ANALYZE_SEC, 1e-5f)

        // Verify zero-sample-rate guard + extended duration clamping (> 1200f)
        val zeroSrDuration = AudioBeatAnalyzer.clampAnalyzedDurationSec(
            totalDecodedSamples = 0L,
            sampleRate = 0,
            durationUs = 1_500_000_000L, // 1500s
        )
        assertTrue("Expected finite duration even with sampleRate=0", zeroSrDuration.isFinite())
        assertEquals(1200f, zeroSrDuration, 1e-5f)

        // Build 1250s worth of energy frames with periodic beats at 120 BPM
        val extendedDurationSec = 1250f
        val series = buildSyntheticBpmClickTrack(bpm = 120f, durationSec = extendedDurationSec, frameMs = 20)

        val beatmap = AudioBeatAnalyzer.buildAnalyzedBeatmapFromEnergies(
            totalDecodedSamples = (extendedDurationSec * 44100f).toLong(),
            sampleRate = 44100,
            durationUs = (extendedDurationSec * 1_000_000f).toLong(),
            bass = series.bass,
            mid = series.mid,
            high = series.high,
            difficulty = Difficulty.MEDIUM,
            frameMs = 20,
        )

        assertEquals(
            "AnalyzedBeatmap.durationSec must be clamped to MAX_ANALYZE_SEC (1200f)",
            1200f,
            beatmap.durationSec,
            1e-5f,
        )
        assertTrue("Expected notes within clamped 1200s window", beatmap.notes.isNotEmpty())
        assertTrue(
            "All notes must fall within clamped MAX_ANALYZE_SEC (1200f)",
            beatmap.notes.all { it.timeSec <= AudioBeatAnalyzer.MAX_ANALYZE_SEC && (it.timeSec + it.durationSec) <= AudioBeatAnalyzer.MAX_ANALYZE_SEC },
        )

        // Direct extractNotesFromBandEnergies verification when caller passes durationSec > 1200f
        val directNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = series.bass,
            mid = series.mid,
            high = series.high,
            difficulty = Difficulty.HARD,
            durationSec = extendedDurationSec,
            frameMs = 20,
        )
        assertTrue("Expected direct extractNotesFromBandEnergies to yield notes", directNotes.isNotEmpty())
        assertTrue(
            "Direct extractNotesFromBandEnergies must clamp notes to <= MAX_ANALYZE_SEC (1200f)",
            directNotes.all { it.timeSec <= AudioBeatAnalyzer.MAX_ANALYZE_SEC && (it.timeSec + it.durationSec) <= AudioBeatAnalyzer.MAX_ANALYZE_SEC },
        )
    }

    @Test
    fun multibandBeatGrid_snapsJitteredDownbeatsAcrossBassAndMidSections() {
        val frames = 1000 // 20s at 20ms/frame
        val bass = MutableList(frames) { 0.03f }
        val mid = MutableList(frames) { 0.02f }
        val high = MutableList(frames) { 0.01f }

        // 125 BPM = 0.48s = 24 frames per beat; first half is LOW kick, second half is MID lead
        for (beat in 1..38) {
            val jitter = when (beat % 4) {
                1 -> 1  // +20ms
                3 -> -1 // -20ms
                else -> 0
            }
            val center = beat * 24 + jitter
            if (center >= frames - 5) break
            if (beat <= 19) {
                bass[center] = 0.90f
                bass[center + 1] = 0.60f
            } else {
                mid[center] = 0.88f
                mid[center + 1] = 0.58f
            }
        }

        val est = AudioBeatAnalyzer.estimateTempoFromBandEnergies(bass, mid, high, frameMs = 20)
        assertNotNull("Expected TempoEstimate for 125 BPM cross-section track", est)
        assertTrue("Expected BPM near 125 +/- 1.5, got ${est!!.bpm}", abs(est.bpm - 125f) <= 1.5f)

        val notes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = bass,
            mid = mid,
            high = high,
            difficulty = Difficulty.MEDIUM,
            durationSec = 20f,
            frameMs = 20,
        )
        assertTrue("Expected notes across both bass and mid sections, got ${notes.size}", notes.size >= 28)
        assertTrue("Expected notes in first 10s bass section", notes.any { it.timeSec < 9.0f })
        assertTrue("Expected notes in second 10s mid section", notes.any { it.timeSec > 10.5f })

        val beatSec = 60f / est.bpm
        val phaseSec = est.phaseFrames * 0.020f
        val step2 = beatSec * 0.5f
        for (note in notes) {
            val k = ((note.timeSec - phaseSec) / step2).roundToInt()
            val grid = phaseSec + k * step2
            assertTrue(
                "Note at ${note.timeSec}s drifted from beat grid ($grid)",
                abs(note.timeSec - grid) <= 0.005f,
            )
        }
    }
}
