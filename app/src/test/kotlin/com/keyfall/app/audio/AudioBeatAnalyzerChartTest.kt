package com.keyfall.app.audio

import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioBeatAnalyzerChartTest {

    private data class BandSeries(
        val bass: FloatArray,
        val mid: FloatArray,
        val high: FloatArray,
        val durationSec: Float,
    )

    private fun emptySeries(durationSec: Float, frameMs: Int = 20): BandSeries {
        val frames = (durationSec * 1000f / frameMs).toInt()
        return BandSeries(
            bass = FloatArray(frames) { 0.04f },
            mid = FloatArray(frames) { 0.01f },
            high = FloatArray(frames) { 0.005f },
            durationSec = durationSec,
        )
    }

    private fun addPulse(
        series: BandSeries,
        frame: Int,
        bassAmp: Float,
        midAmp: Float,
        highAmp: Float,
        sustainFrames: Int = 2,
    ) {
        for (offset in 0 until sustainFrames) {
            val idx = frame + offset
            if (idx in series.bass.indices) {
                val decay = if (offset == 0) 1.0f else 0.72f
                series.bass[idx] = maxOf(series.bass[idx], bassAmp * decay)
                series.mid[idx] = maxOf(series.mid[idx], midAmp * decay)
                series.high[idx] = maxOf(series.high[idx], highAmp * decay)
            }
        }
    }

    @Test
    fun denseAndBassHeavyTracksNeverProducePostChordOverlap() {
        // Mixed dense (0.18s) and wider (0.44s) beats across 18 seconds
        val mixed = emptySeries(durationSec = 18f)
        var f = 14
        var stepIdx = 0
        while (f < mixed.bass.size - 15) {
            val brightMod = (stepIdx % 4) * 0.08f
            addPulse(
                series = mixed,
                frame = f,
                bassAmp = 0.85f,
                midAmp = 0.08f + brightMod,
                highAmp = 0.03f + brightMod * 0.5f,
                sustainFrames = 3,
            )
            f += if (stepIdx % 3 == 0) 22 else 9 // alternates 0.44s and 0.18s
            stepIdx++
        }

        // Pure ultra-dense beats every 0.18s (below safe post-chord threshold)
        val ultraDense = emptySeries(durationSec = 14f)
        var uf = 14
        var uIdx = 0
        while (uf < ultraDense.bass.size - 15) {
            val brightMod = (uIdx % 4) * 0.07f
            addPulse(
                series = ultraDense,
                frame = uf,
                bassAmp = 0.80f,
                midAmp = 0.08f + brightMod,
                highAmp = 0.04f + brightMod * 0.5f,
                sustainFrames = 2,
            )
            uf += 9
            uIdx++
        }

        var chordsObservedOnMixed = 0
        for (difficulty in listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD)) {
            val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(difficulty)
            val mixedNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
                bass = mixed.bass.toList(),
                mid = mixed.mid.toList(),
                high = mixed.high.toList(),
                difficulty = difficulty,
                durationSec = mixed.durationSec,
                baseSpeed = baseSpeed,
            )
            assertTrue("Expected non-empty beatmap for $difficulty", mixedNotes.size >= 16)
            assertPostChordSafety(mixedNotes, baseSpeed, difficulty)
            chordsObservedOnMixed += mixedNotes.count { it.isChord }

            val denseNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
                bass = ultraDense.bass.toList(),
                mid = ultraDense.mid.toList(),
                high = ultraDense.high.toList(),
                difficulty = difficulty,
                durationSec = ultraDense.durationSec,
                baseSpeed = baseSpeed,
            )
            assertTrue("Expected non-empty ultra-dense beatmap for $difficulty", denseNotes.size >= 16)
            assertPostChordSafety(denseNotes, baseSpeed, difficulty)
        }

        assertTrue("Expected chords on wider-gap beats in MEDIUM/HARD", chordsObservedOnMixed > 0)
    }

    private fun assertPostChordSafety(
        notes: List<TimedBeatNote>,
        baseSpeed: Float,
        difficulty: Difficulty,
    ) {
        for (i in notes.indices) {
            val note = notes[i]
            if (!note.isChord) continue
            assertTrue("Chord cannot be the last note without safe post-gap ($difficulty)", i + 1 < notes.size)
            assertTrue(
                "Invalid chordLane ${note.chordLane} for chord lane ${note.lane} ($difficulty)",
                note.chordLane in 0 until ChartGenerator.LANE_COUNT && note.chordLane != note.lane,
            )
            val next = notes[i + 1]
            val gapSec = next.timeSec - note.timeSec
            assertTrue(
                "Post-chord time gap $gapSec < 0.35s ($difficulty)",
                gapSec >= 0.35f,
            )
            assertTrue(
                "Post-chord spatial gap ${gapSec * baseSpeed} < BASE_TILE_HEIGHT ($difficulty)",
                gapSec * baseSpeed >= ChartGenerator.BASE_TILE_HEIGHT,
            )
            assertFalse(
                "Next note lane ${next.lane} overlaps chord (${note.lane}, ${note.chordLane}) ($difficulty)",
                next.lane in setOf(note.lane, note.chordLane),
            )
        }
    }

    @Test
    fun bassHeavyTrackProducesBalancedFourLaneDistribution() {
        val bassSkewed = emptySeries(durationSec = 22f)
        var f = 14
        var idx = 0
        while (f < bassSkewed.bass.size - 15) {
            // Bass always dominates (bass >> mid + high)
            val bassAmp = 0.85f + (idx % 3) * 0.05f
            val midAmp = 0.04f + (idx % 5) * 0.02f
            val highAmp = 0.02f + (idx % 4) * 0.01f
            addPulse(bassSkewed, f, bassAmp, midAmp, highAmp, sustainFrames = 3)
            f += 18 // 0.36s intervals -> ~58 notes
            idx++
        }

        for (difficulty in listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD)) {
            val notes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
                bass = bassSkewed.bass.toList(),
                mid = bassSkewed.mid.toList(),
                high = bassSkewed.high.toList(),
                difficulty = difficulty,
                durationSec = bassSkewed.durationSec,
            )
            assertTrue("Expected >= 24 notes for $difficulty, got ${notes.size}", notes.size >= 24)

            val counts = IntArray(ChartGenerator.LANE_COUNT)
            for (n in notes) {
                counts[n.lane]++
                if (n.isChord) {
                    counts[n.chordLane]++
                }
            }
            val total = counts.sum()
            for (lane in 0 until ChartGenerator.LANE_COUNT) {
                val share = counts[lane].toFloat() / total
                assertTrue(
                    "Bass-heavy lane $lane share $share out of 17%..33% ($difficulty, counts=${counts.toList()})",
                    share in 0.17f..0.33f,
                )
            }
            val leftShare = (counts[0] + counts[1]).toFloat() / total
            assertTrue(
                "Bass-heavy left-half share $leftShare out of 42%..58% ($difficulty, counts=${counts.toList()})",
                leftShare in 0.42f..0.58f,
            )
        }
    }

    @Test
    fun hardDifficultyIncreasesNoteDensityAndVarietyOverEasy() {
        val series = emptySeries(durationSec = 16f)
        var f = 14
        var idx = 0
        while (f < series.bass.size - 20) {
            // Main downbeat every 0.44s (22 frames)
            addPulse(series, f, bassAmp = 0.90f, midAmp = 0.35f, highAmp = 0.25f, sustainFrames = 3)
            // Crisp off-beat hi-hat/snare 0.20s (10 frames) later: skipped by EASY (minGap=16), captured by HARD (minGap=7)
            if (idx % 2 == 0) {
                addPulse(series, f + 10, bassAmp = 0.15f, midAmp = 0.45f, highAmp = 0.55f, sustainFrames = 2)
            }
            f += 22
            idx++
        }

        val easyNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = series.bass.toList(),
            mid = series.mid.toList(),
            high = series.high.toList(),
            difficulty = Difficulty.EASY,
            durationSec = series.durationSec,
        )
        val hardNotes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = series.bass.toList(),
            mid = series.mid.toList(),
            high = series.high.toList(),
            difficulty = Difficulty.HARD,
            durationSec = series.durationSec,
        )

        assertTrue("HARD note count (${hardNotes.size}) must exceed EASY (${easyNotes.size})", hardNotes.size > easyNotes.size)
        val hardVariety = hardNotes.count { it.isChord } + hardNotes.count { it.hasSlant }
        val easyVariety = easyNotes.count { it.isChord } + easyNotes.count { it.hasSlant }
        assertTrue("HARD pattern variety ($hardVariety) should be >= EASY ($easyVariety)", hardVariety >= easyVariety)
    }

    @Test
    fun sustainedPadWithCrispOppositePeaksProducesSlantedHoldsAndOppositeSideAccompanimentTaps() {
        val series = emptySeries(durationSec = 14f)

        // Block 1 & 2: Sustained bass holds (~1.10s = 55 frames) with 2 crisp mid/high peaks inside
        for (startFrame in listOf(15, 160, 310)) {
            series.bass[startFrame] = 0.65f
            series.mid[startFrame] = 0.06f
            series.high[startFrame] = 0.03f
            for (k in 1..55) {
                val idx = startFrame + k
                series.bass[idx] = 0.46f
                series.mid[idx] = 0.05f
                series.high[idx] = 0.02f
            }
            // Crisp mid/high tap #1 at +0.36s (18 frames)
            series.mid[startFrame + 18] = 0.50f
            series.high[startFrame + 18] = 0.48f
            // Crisp mid/high tap #2 at +0.72s (36 frames)
            series.mid[startFrame + 36] = 0.52f
            series.high[startFrame + 36] = 0.50f
        }

        // Block 3: Standalone sustained hold (~0.90s = 45 frames) without inner peaks
        for (startFrame in listOf(450, 560)) {
            series.bass[startFrame] = 0.70f
            series.mid[startFrame] = 0.35f
            series.high[startFrame] = 0.25f
            for (k in 1..45) {
                val idx = startFrame + k
                series.bass[idx] = 0.55f
                series.mid[idx] = 0.25f
                series.high[idx] = 0.15f
            }
        }

        val notes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = series.bass.toList(),
            mid = series.mid.toList(),
            high = series.high.toList(),
            difficulty = Difficulty.HARD,
            durationSec = series.durationSec,
        )

        val holds = notes.filter { it.isLong }
        val slantedHolds = holds.filter { it.hasSlant }
        val accompanimentTaps = notes.filter { it.isAccompaniment }

        assertTrue("Expected sustained holds to be detected", holds.isNotEmpty())
        assertTrue("Expected slanted/bent holdPath on sustained holds", slantedHolds.isNotEmpty())
        assertTrue("Expected inner mid/high peaks to become isAccompaniment taps", accompanimentTaps.isNotEmpty())

        for (acc in accompanimentTaps) {
            val parentHold = holds.firstOrNull { hold ->
                acc.timeSec >= hold.timeSec + 0.20f && acc.timeSec <= hold.timeSec + hold.durationSec
            }
            assertTrue("Accompaniment tap at ${acc.timeSec}s must fall inside a parent hold", parentHold != null)
            if (parentHold != null) {
                val holdLanes = if (parentHold.holdPath.isNotEmpty()) {
                    parentHold.holdPath.map { it.lane }
                } else {
                    listOf(parentHold.lane)
                }
                val holdOnLeft = holdLanes.all { it <= 1 }
                val holdOnRight = holdLanes.all { it >= 2 }
                assertTrue("Parent hold with accompaniment must stay on one half, got $holdLanes", holdOnLeft || holdOnRight)
                if (holdOnLeft) {
                    assertTrue("Accompaniment tap must be on right half 2..3", acc.lane in 2..3)
                } else {
                    assertTrue("Accompaniment tap must be on left half 0..1", acc.lane in 0..1)
                }
            }
        }
    }

    @Test
    fun quietLowDynamicTrackFallsBackToPlayableGrid() {
        val frames = 400 // 8 seconds at 20ms/frame
        // Flat low-dynamic signal -> zero flux peaks (< 8), but totalE / maxEnergy = 1.0 > 0.08f
        val bass = List(frames) { 0.20f }
        val mid = List(frames) { 0.12f }
        val high = List(frames) { 0.06f }

        val notes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = bass,
            mid = mid,
            high = high,
            difficulty = Difficulty.MEDIUM,
            durationSec = 8.0f,
        )

        assertTrue("Quiet-track fallback should produce playable notes, got ${notes.size}", notes.size >= 8)
        assertTrue("All lanes must be valid 0..3", notes.all { it.lane in 0 until ChartGenerator.LANE_COUNT })
        for (i in 0 until notes.lastIndex) {
            assertTrue("Note times must be non-decreasing", notes[i].timeSec <= notes[i + 1].timeSec)
        }
    }

    @Test
    fun phraseFocusHysteresis_preventsChaoticJumpingOnBriefBurstAndSwitchesOnSustainedSolo() {
        val frames = 1200 // 24 seconds at 20ms/frame (3 phrases of ~8s / 400 frames)
        val bass = MutableList(frames) { 0.03f }
        val mid = MutableList(frames) { 0.02f }
        val high = MutableList(frames) { 0.01f }

        // Phrase 1 (0..8s, frames 0..400): strong 120 BPM kick/bass groove every 25 frames (0.5s)
        var f = 15
        while (f < 400) {
            bass[f] = 0.90f
            bass[f + 1] = 0.62f
            f += 25
        }
        // Inject brief off-beat stray vocal/mid wiggles inside Phrase 1 (should NOT break LOW focus)
        for (strayFrame in listOf(103, 128, 228)) {
            mid[strayFrame] = 0.14f
        }

        // Phrase 2 (8..16s, frames 400..800): sustained lead/vocal solo in MID (250..4000 Hz)
        f = 415
        while (f < 800) {
            mid[f] = 0.88f
            mid[f + 1] = 0.60f
            bass[f] = 0.08f
            f += 25
        }

        // Phrase 3 (16..24s, frames 800..1200): return to strong LOW groove with minor mid bleed
        f = 815
        while (f < 1185) {
            bass[f] = 0.92f
            bass[f + 1] = 0.65f
            mid[f] = 0.22f
            f += 25
        }

        val analysis = AudioBeatAnalyzer.computeMultibandOnsetAnalysis(
            bass = bass,
            mid = mid,
            high = high,
            difficulty = Difficulty.MEDIUM,
            frameMs = 20,
            tempoPeriodFrames = 25f, // 120 BPM -> 4 bars = 400 frames
        )

        // Phrase 1 stays locked on LOW despite brief stray mid wiggles
        val phrase1MidCount = (50 until 380).count { analysis.frameFocus[it] == FocusBand.MID }
        assertEquals("Phrase 1 must stay focused on LOW", 0, phrase1MidCount)
        assertEquals(FocusBand.LOW, analysis.frameFocus[200])

        // Phrase 2 switches cleanly to MID for the sustained solo
        val phrase2MidCount = (420 until 780).count { analysis.frameFocus[it] == FocusBand.MID }
        assertTrue("Phrase 2 must switch focus to MID solo, got $phrase2MidCount/360", phrase2MidCount >= 320)

        // Phrase 3 returns to LOW
        assertEquals(FocusBand.LOW, analysis.frameFocus[1000])

        // Generated notes should stay rhythmic across all 3 phrases without stray off-beat vocal misfires
        val notes = AudioBeatAnalyzer.extractNotesFromBandEnergies(
            bass = bass,
            mid = mid,
            high = high,
            difficulty = Difficulty.MEDIUM,
            durationSec = 24f,
            frameMs = 20,
        )
        assertTrue("Expected notes across all 3 phrases, got ${notes.size}", notes.size >= 36)
        // Stray mid wiggle at 103*0.02=2.06s (between beats 1.80s and 2.30s) must be suppressed
        assertTrue(
            "Stray weak off-beat mid wiggle at ~2.06s should not spawn an off-rhythm note",
            notes.none { it.timeSec in 1.98f..2.14f },
        )
    }

    @Test
    fun multibandFftSpectralFlux_separatesLowMidHighBandsAcrossFrequencies() {
        val fft = FftProcessor(1024)
        val sr = 44100
        val silence = FloatArray(1024)
        val lin = FloatArray(3)
        val flux = FloatArray(3)

        fun tone(freqHz: Float): FloatArray = FloatArray(1024) { i ->
            sin(2.0 * PI * freqHz * i / sr).toFloat() * 0.8f
        }

        // Baseline silence -> 90 Hz bass onset
        fft.resetAgc()
        fft.analyzeMultibandFlux(silence, sr, lin, flux)
        fft.analyzeMultibandFlux(tone(90f), sr, lin, flux)
        assertTrue("90 Hz onset flux should peak in LOW (20-250 Hz): ${flux.toList()}", flux[0] > flux[1] && flux[0] > flux[2])

        // Baseline silence -> 1200 Hz mid onset
        fft.resetAgc()
        fft.analyzeMultibandFlux(silence, sr, lin, flux)
        fft.analyzeMultibandFlux(tone(1200f), sr, lin, flux)
        assertTrue("1200 Hz onset flux should peak in MID (250-4000 Hz): ${flux.toList()}", flux[1] > flux[0] && flux[1] > flux[2])

        // Baseline silence -> 6500 Hz high onset
        fft.resetAgc()
        fft.analyzeMultibandFlux(silence, sr, lin, flux)
        fft.analyzeMultibandFlux(tone(6500f), sr, lin, flux)
        assertTrue("6500 Hz onset flux should peak in HIGH (4000+ Hz): ${flux.toList()}", flux[2] > flux[0] && flux[2] > flux[1])
    }
}
