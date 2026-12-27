package com.keyfall.app.mir

import com.keyfall.app.data.KfMirBinaryCodec
import com.keyfall.app.game.Difficulty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class KeyfallNetIntegrationTest {

    @Test
    fun chunkBlendWeight_rampsSmoothlyAcrossInteriorOverlapsAndPinsEdges() {
        val overlap = 300
        val valid = 1500
        assertEquals(1.0f, OnnxBeatThisBackend.chunkBlendWeight(0, valid, isFirst = true, isLast = false, overlap), 1e-5f)
        assertEquals(1.0f, OnnxBeatThisBackend.chunkBlendWeight(750, valid, isFirst = false, isLast = false, overlap), 1e-5f)
        assertEquals(0.05f, OnnxBeatThisBackend.chunkBlendWeight(0, valid, isFirst = false, isLast = false, overlap), 1e-5f)
        assertEquals(0.05f, OnnxBeatThisBackend.chunkBlendWeight(valid - 1, valid, isFirst = false, isLast = false, overlap), 1e-5f)
        assertEquals(1.0f, OnnxBeatThisBackend.chunkBlendWeight(valid - 1, valid, isFirst = false, isLast = true, overlap), 1e-5f)

        val midRamp = OnnxBeatThisBackend.chunkBlendWeight(149, valid, isFirst = false, isLast = false, overlap)
        assertTrue("Expected mid-overlap ramp near 0.52, got $midRamp", midRamp in 0.45f..0.60f)
    }

    @Test
    fun snapDownbeatsToNearestBeat_snapsWithinToleranceAndDeduplicates() {
        val beats = floatArrayOf(0.50f, 1.00f, 1.50f, 2.00f, 2.50f)
        val downbeats = floatArrayOf(0.53f, 0.54f, 1.96f, 3.40f)
        val snapped = OnnxBeatThisBackend.snapDownbeatsToNearestBeat(downbeats, beats, maxSnapSec = 0.08f)

        assertEquals(3, snapped.size)
        assertEquals(0.50f, snapped[0], 1e-4f)
        assertEquals(2.00f, snapped[1], 1e-4f)
        assertEquals(3.40f, snapped[2], 1e-4f)
    }

    @Test
    fun kfMirCodecV5_roundTripsMlGameplayTracksAndRejectsCorruptPayload() {
        val frameCount = 120
        val mlNote = FloatArray(frameCount) { i -> if (i % 15 == 0) 0.92f else 0.05f }
        val mlHold = FloatArray(frameCount) { i -> if (i in 40..70) 0.84f else 0.02f }
        val mlChord = FloatArray(frameCount) { i -> if (i == 30 || i == 90) 0.77f else 0.01f }

        val mir = KfMirData(
            schemaVersion = KfMirData.CURRENT_SCHEMA_VERSION,
            sampleRate = KfMirData.TARGET_SAMPLE_RATE,
            hopHz = KfMirData.TARGET_HOP_HZ,
            frameCount = frameCount,
            durationSec = 1.20f,
            primaryBpm = 120f,
            timeSignature = TimeSignature.FOUR_FOUR,
            swingAlpha = 0.5f,
            proMlUsed = true,
            onsetKick = FloatArray(frameCount),
            onsetSnare = FloatArray(frameCount),
            onsetHat = FloatArray(frameCount),
            onsetMelody = FloatArray(frameCount),
            harmonicEnergy = FloatArray(frameCount) { 0.4f },
            percussiveEnergy = FloatArray(frameCount) { 0.2f },
            spectralFlatness = FloatArray(frameCount) { 0.1f },
            pitchMidi = FloatArray(frameCount) { 64f },
            pitchConfidence = FloatArray(frameCount) { 0.8f },
            visBass = FloatArray(frameCount) { 0.3f },
            visMid = FloatArray(frameCount) { 0.3f },
            visHigh = FloatArray(frameCount) { 0.2f },
            beats = listOf(BeatGridPoint(0.5f, 0, true, 120f), BeatGridPoint(1.0f, 1, false, 120f)),
            sections = listOf(StructuralSection(0f, 1.2f, 0, 2, SectionKind.VERSE, 0.5f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = floatArrayOf(0.5f),
            mlNoteProb = mlNote,
            mlHoldProb = mlHold,
            mlChordProb = mlChord,
        )

        val f = File.createTempFile("kfmir_v5_", ".kfmir")
        try {
            KfMirBinaryCodec.write(f, mir)
            val decoded = KfMirBinaryCodec.read(f)
            assertNotNull(decoded)
            decoded!!
            assertEquals(KfMirData.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
            assertEquals(frameCount, decoded.mlNoteProb.size)
            assertEquals(frameCount, decoded.mlHoldProb.size)
            assertEquals(frameCount, decoded.mlChordProb.size)
            for (i in 0 until frameCount) {
                assertEquals(mlNote[i], decoded.mlNoteProb[i], 2e-3f)
                assertEquals(mlHold[i], decoded.mlHoldProb[i], 2e-3f)
                assertEquals(mlChord[i], decoded.mlChordProb[i], 2e-3f)
            }

            // Flip last byte -> must be rejected
            val bytes = f.readBytes()
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
            f.writeBytes(bytes)
            assertNull(KfMirBinaryCodec.read(f))
        } finally {
            f.delete()
        }
    }

    @Test
    fun phaseB_neuralOnsetRescueAddsMissedMusicalBeatsOnGrid() {
        val durationSec = 10.0f
        val frameCount = (durationSec * KfMirData.TARGET_HOP_HZ).toInt()
        val beats = ArrayList<BeatGridPoint>()
        var idx = 0
        var t = 0.5f
        while (t < durationSec - 0.1f) {
            beats.add(BeatGridPoint(t, idx, idx % 4 == 0, 120f))
            t += 0.5f
            idx++
        }

        val dspKick = FloatArray(frameCount)
        val dspMelody = FloatArray(frameCount)
        val mlNote = FloatArray(frameCount)
        // Put only 4 sparse DSP kicks at t=0.5, 2.5, 4.5, 6.5 (leaving huge gaps between!)
        for (bt in listOf(0.5f, 2.5f, 4.5f, 6.5f)) {
            dspKick[(bt * 100).toInt()] = 0.8f
        }
        // Keyfall-Net strongly hears playable notes on EVERY beat (0.5, 1.0, 1.5, ..., 9.0)
        for (b in beats) {
            val f = (b.timeSec * 100).toInt().coerceIn(0, frameCount - 1)
            mlNote[f] = 0.90f
            if (f > 0) mlNote[f - 1] = 0.55f
            if (f + 1 < frameCount) mlNote[f + 1] = 0.55f
        }

        val baseMir = KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = 120f,
            timeSignature = TimeSignature.FOUR_FOUR,
            proMlUsed = true,
            onsetKick = dspKick,
            onsetSnare = FloatArray(frameCount),
            onsetHat = FloatArray(frameCount),
            onsetMelody = dspMelody,
            harmonicEnergy = FloatArray(frameCount) { 0.1f },
            percussiveEnergy = FloatArray(frameCount) { 0.1f },
            spectralFlatness = FloatArray(frameCount) { 0.1f },
            pitchMidi = FloatArray(frameCount) { 60f },
            pitchConfidence = FloatArray(frameCount) { 0.6f },
            visBass = FloatArray(frameCount) { 0.3f },
            visMid = FloatArray(frameCount) { 0.3f },
            visHigh = FloatArray(frameCount) { 0.1f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beats.lastIndex, SectionKind.VERSE, 0.5f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = floatArrayOf(),
        )
        val neuralMir = baseMir.copy(
            mlNoteProb = mlNote,
            mlHoldProb = FloatArray(frameCount),
            mlChordProb = FloatArray(frameCount),
        )

        val dspOnly = PhaseBChartSynthesizer.synthesize(baseMir, Difficulty.HARD, GripMode.FOUR_FINGER)
        val neuralNotes = PhaseBChartSynthesizer.synthesize(neuralMir, Difficulty.HARD, GripMode.FOUR_FINGER)

        assertTrue(
            "Expected Keyfall-Net onset rescue (${neuralNotes.size}) > sparse DSP (${dspOnly.size})",
            neuralNotes.size >= dspOnly.size + 10,
        )
        // Verify every rescued note stays snapped to 0.5s beat grid (0.0 ms drift)
        for (n in neuralNotes) {
            val gridErr = abs(((n.timeSec / 0.5f) - Math.round(n.timeSec / 0.5f)) * 0.5f)
            assertTrue("Expected note at ${n.timeSec}s snapped to beat grid, err=$gridErr", gridErr < 0.005f)
        }
    }
}
