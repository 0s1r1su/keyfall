package com.keyfall.app.mir

import com.keyfall.app.game.Difficulty
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PhaseBV21UpgradeTest {

    @Test
    fun expertUnlocksFourFingerProfileAndFasterSixteenths() {
        // 170 BPM -> beatDur = 0.3529s, 16th = 0.0882s (allowed on EXPERT <= 0.082f, suppressed on HARD > 0.094f)
        val bpm = 170f
        val beatDur = 60f / bpm
        val step16 = beatDur * 0.25f
        val durationSec = 12.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()

        val beats = ArrayList<BeatGridPoint>()
        var bt = 0.5f
        var bIdx = 0
        while (bt < durationSec - 0.1f) {
            beats.add(BeatGridPoint(bt, bIdx, bIdx % 4 == 0, bpm))
            bt += beatDur
            bIdx++
        }

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val pitch = FloatArray(frameCount) { 60f }
        val conf = FloatArray(frameCount) { 0.8f }
        val harm = FloatArray(frameCount) { 0.08f }

        var t = 0.5f
        var stepIdx = 0
        while (t < durationSec - 0.3f) {
            val f = (t * hopHz).toInt().coerceIn(0, frameCount - 1)
            if (stepIdx % 4 == 0) kick[f] = 0.9f
            if (stepIdx % 8 == 4) snare[f] = 0.85f
            melody[f] = 0.75f
            pitch[f] = 52f + (stepIdx % 4) * 7f
            t += step16
            stepIdx++
        }

        val mir = KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = bpm,
            timeSignature = TimeSignature.FOUR_FOUR,
            proMlUsed = false,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = hat,
            onsetMelody = melody,
            harmonicEnergy = harm,
            percussiveEnergy = FloatArray(frameCount) { 0.15f },
            spectralFlatness = FloatArray(frameCount) { 0.12f },
            pitchMidi = pitch,
            pitchConfidence = conf,
            visBass = FloatArray(frameCount) { 0.4f },
            visMid = FloatArray(frameCount) { 0.4f },
            visHigh = FloatArray(frameCount) { 0.2f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beats.lastIndex, SectionKind.CHORUS_DROP, 0.9f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = floatArrayOf(),
        )

        val hardNotes = PhaseBChartSynthesizer.synthesize(mir, Difficulty.HARD, GripMode.TWO_THUMB)
        val expertNotes = PhaseBChartSynthesizer.synthesize(mir, Difficulty.EXPERT, GripMode.TWO_THUMB)

        assertTrue(
            "EXPERT (${expertNotes.size}) should emit significantly more notes than HARD (${hardNotes.size}) on 170 BPM 16ths",
            expertNotes.size > hardNotes.size + 10,
        )

        // HARD remains unified 2-thumb-safe (no one-hand chords {0,1}/{2,3}, no 3-note chords)
        for (n in hardNotes) {
            if (n.isChord && n.chordLane in 0..3) {
                assertTrue(
                    "HARD chord must remain cross-hand, got (${n.lane}, ${n.chordLane})",
                    (n.lane < 2) != (n.chordLane < 2),
                )
            }
            assertTrue("HARD must not emit 3-note chord tail markers", !(n.isChord && n.chordLane < 0))
        }

        // Verify EXPERT respects 4F 130 ms anti-jack on identical lane
        val lastLaneTime = FloatArray(4) { -10f }
        for (n in expertNotes) {
            val l0 = n.lane.coerceIn(0, 3)
            if (abs(n.timeSec - lastLaneTime[l0]) > 1e-4f) {
                assertTrue(
                    "EXPERT 4F anti-jack violated on lane $l0 at ${n.timeSec}s (prev=${lastLaneTime[l0]}s)",
                    n.timeSec - lastLaneTime[l0] >= 0.129f,
                )
            }
            lastLaneTime[l0] = n.timeSec
            if (n.isChord && n.chordLane in 0..3) {
                val l1 = n.chordLane
                if (abs(n.timeSec - lastLaneTime[l1]) > 1e-4f) {
                    assertTrue(
                        "EXPERT 4F anti-jack violated on chordLane $l1 at ${n.timeSec}s",
                        n.timeSec - lastLaneTime[l1] >= 0.129f,
                    )
                }
                lastLaneTime[l1] = n.timeSec
            }
        }
    }

    @Test
    fun adaptivePitchQuantilesSpreadHighVocalContourAcrossAllFourLanes() {
        val durationSec = 12.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val beats = ArrayList<BeatGridPoint>()
        var bt = 0.5f
        var bIdx = 0
        while (bt < durationSec - 0.1f) {
            beats.add(BeatGridPoint(bt, bIdx, bIdx % 4 == 0, 120f))
            bt += 0.5f
            bIdx++
        }

        val melody = FloatArray(frameCount)
        val pitch = FloatArray(frameCount) { 78f }
        val conf = FloatArray(frameCount) { 0.9f }
        val harm = FloatArray(frameCount) { 0.10f }

        // High soprano vocal strictly above old hardcoded 78 MIDI top (MIDI 76..88)!
        val pattern = floatArrayOf(76f, 80f, 84f, 88f)
        for (i in 0 until frameCount) {
            val beatIdx = ((i.toFloat() / hopHz - 0.5f) / 0.5f).toInt().coerceAtLeast(0)
            pitch[i] = pattern[beatIdx % pattern.size]
        }
        for (b in beats) {
            val f = (b.timeSec * hopHz).toInt().coerceIn(0, frameCount - 1)
            melody[f] = 0.85f
        }

        val mir = KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = 120f,
            timeSignature = TimeSignature.FOUR_FOUR,
            proMlUsed = false,
            onsetKick = FloatArray(frameCount),
            onsetSnare = FloatArray(frameCount),
            onsetHat = FloatArray(frameCount),
            onsetMelody = melody,
            harmonicEnergy = harm,
            percussiveEnergy = FloatArray(frameCount) { 0.05f },
            spectralFlatness = FloatArray(frameCount) { 0.10f },
            pitchMidi = pitch,
            pitchConfidence = conf,
            visBass = FloatArray(frameCount) { 0.1f },
            visMid = FloatArray(frameCount) { 0.5f },
            visHigh = FloatArray(frameCount) { 0.3f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beats.lastIndex, SectionKind.VERSE, 0.5f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = floatArrayOf(),
        )

        val notes = PhaseBChartSynthesizer.synthesize(mir, Difficulty.MEDIUM, GripMode.TWO_THUMB)
        val distinctLanes = notes.map { it.lane }.toSet()
        assertTrue(
            "Expected high soprano vocal (MIDI 76..88) to span >= 3 lanes via adaptive p10..p90 quantiles, got $distinctLanes",
            distinctLanes.size >= 3,
        )
    }

    @Test
    fun mlHoldProbAbove078RescuesQuietHarmonicHolds() {
        val durationSec = 10.0f
        val hopHz = KfMirData.TARGET_HOP_HZ
        val frameCount = (durationSec * hopHz).toInt()
        val beats = ArrayList<BeatGridPoint>()
        var bt = 0.5f
        var bIdx = 0
        while (bt < durationSec - 0.1f) {
            beats.add(BeatGridPoint(bt, bIdx, bIdx % 4 == 0, 120f))
            bt += 0.5f
            bIdx++
        }

        val melody = FloatArray(frameCount)
        val mlNote = FloatArray(frameCount)
        val mlHold = FloatArray(frameCount)
        // Quiet harmonic energy strictly BELOW HARMONIC_ABS_FLOOR (0.055f)
        val harm = FloatArray(frameCount) { 0.030f }
        val perc = FloatArray(frameCount) { 0.040f }

        // Place sparse notes at t=1.0, 3.0, 5.0, 7.0 with 1.0 s quiet sustain
        for (sec in listOf(1.0f, 3.0f, 5.0f, 7.0f)) {
            val f0 = (sec * hopHz).toInt()
            melody[f0] = 0.90f
            mlNote[f0] = 0.92f
            for (k in f0..(f0 + 95)) {
                if (k < frameCount) mlHold[k] = 0.88f
            }
        }

        val baseMir = KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = 120f,
            timeSignature = TimeSignature.FOUR_FOUR,
            proMlUsed = true,
            onsetKick = FloatArray(frameCount),
            onsetSnare = FloatArray(frameCount),
            onsetHat = FloatArray(frameCount),
            onsetMelody = melody,
            harmonicEnergy = harm,
            percussiveEnergy = perc,
            spectralFlatness = FloatArray(frameCount) { 0.18f },
            pitchMidi = FloatArray(frameCount) { 64f },
            pitchConfidence = FloatArray(frameCount) { 0.7f },
            visBass = FloatArray(frameCount) { 0.2f },
            visMid = FloatArray(frameCount) { 0.3f },
            visHigh = FloatArray(frameCount) { 0.1f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beats.lastIndex, SectionKind.VERSE, 0.5f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = floatArrayOf(),
            mlNoteProb = mlNote,
            mlHoldProb = FloatArray(frameCount),
            mlChordProb = FloatArray(frameCount),
        )
        val rescueMir = baseMir.copy(mlHoldProb = mlHold)

        val withoutRescue = PhaseBChartSynthesizer.synthesize(baseMir, Difficulty.MEDIUM, GripMode.TWO_THUMB)
        val withRescue = PhaseBChartSynthesizer.synthesize(rescueMir, Difficulty.MEDIUM, GripMode.TWO_THUMB)

        assertTrue("Without mlHoldProb quiet notes (<0.055) should not produce holds", withoutRescue.none { it.isLong })
        assertTrue("With mlHoldProb >= 0.78f quiet harmonic notes should be rescued as holds", withRescue.any { it.isLong })
    }
}
