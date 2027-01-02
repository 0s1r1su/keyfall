package com.keyfall.app.mir

import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.TrackLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

class MirV22MusicalityTest {

    private companion object {
        const val HOP_HZ = KfMirData.TARGET_HOP_HZ
    }

    @Test
    fun brickwallTrackDetectsChorusDropFromPercussiveDriveAndHighBrightness() {
        val beatCount = 96 // 6 sections x 16 beats @ 120 BPM = 48 s
        val beatPeriod = 0.50f
        val durationSec = beatCount * beatPeriod
        val frameCount = (durationSec * HOP_HZ).toInt()
        val beats = List(beatCount) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, 120f)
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

        // Brickwall-compressed dynamic envelope: overall visEnergy spread stays strictly < 0.15,
        // while percussiveEnergy + visHigh clearly separate the CHORUS_DROP sections.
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
                i < 16 -> { // INTRO (flat loud brickwall bass/mid, softer perc/high)
                    beatChroma[cBase + 0] = 1.0f
                    bassV = 0.88f; midV = 0.88f; highV = 0.56f
                    harmV = 0.65f; percV = 0.40f; kickV = 0.58f; snareV = 0.25f
                }
                i in 16 until 32 || i in 64 until 80 -> { // VERSE 1 & 2
                    beatChroma[cBase + 4] = 1.0f
                    bassV = 0.90f; midV = 0.88f; highV = 0.60f
                    harmV = 0.62f; percV = 0.48f; kickV = 0.65f; snareV = 0.45f
                }
                i in 32 until 48 -> { // BUILDUP
                    val u = (i - 32) / 15f
                    beatChroma[cBase + 7] = 1.0f
                    bassV = 0.88f; midV = 0.88f; highV = 0.54f + 0.34f * u
                    harmV = 0.58f; percV = 0.46f + 0.36f * u; kickV = 0.62f; snareV = 0.35f + 0.55f * u
                }
                else -> { // CHORUS_DROP 1 (48..63) & 2 (80..95)
                    beatChroma[cBase + 9] = 0.85f
                    beatChroma[cBase + 11] = 0.5268f
                    bassV = 0.92f; midV = 0.90f; highV = 0.90f
                    harmV = 0.55f; percV = 0.95f; kickV = 0.95f; snareV = 0.72f
                }
            }

            val f0 = (i * beatPeriod * HOP_HZ).roundToInt()
            val f1 = ((i + 1) * beatPeriod * HOP_HZ).roundToInt().coerceAtMost(frameCount)
            for (f in f0 until f1) {
                visBass[f] = bassV
                visMid[f] = midV
                visHigh[f] = highV
                harm[f] = harmV
                perc[f] = percV
                kick[f] = kickV
                snare[f] = snareV
                val cf = f * 12
                for (c in 0 until 12) chroma12[cf + c] = beatChroma[cBase + c]
            }
        }

        // Verify test fixture genuinely has energySpread < 0.15f
        val secEnergies = listOf(
            0.40f * 0.88f + 0.35f * 0.88f + 0.25f * 0.56f,
            0.40f * 0.90f + 0.35f * 0.88f + 0.25f * 0.60f,
            0.40f * 0.92f + 0.35f * 0.90f + 0.25f * 0.90f,
        )
        val maxE = secEnergies.max()
        val spread = (maxE - secEnergies.min()) / maxE
        assertTrue("Fixture energySpread ($spread) must be < 0.15f", spread < 0.15f)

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

        val res = StructureSsmAnalyzer.analyze(features, beats, beatChroma)
        val drops = res.sections.filter { it.kind == SectionKind.CHORUS_DROP }
        assertTrue(
            "Expected >= 2 CHORUS_DROP sections on brickwall EDM, got ${drops.size} (${res.sections.map { it.kind }})",
            drops.size >= 2,
        )
        assertTrue(
            "Expected BUILDUP before brickwall drop, got ${res.sections.map { it.kind }}",
            res.sections.any { it.kind == SectionKind.BUILDUP },
        )
        assertTrue("Expected gold candidates inside brickwall drops", res.goldCandidateTimesSec.isNotEmpty())
        for (gt in res.goldCandidateTimesSec) {
            assertTrue(
                "Gold candidate $gt s must lie inside a CHORUS_DROP",
                drops.any { gt >= it.startSec && gt < it.endSec },
            )
        }

        // Negative control: completely flat brickwall track must NOT fabricate CHORUS_DROP sections
        val flatFeatures = buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = FloatArray(frameCount) { 0.8f },
            onsetSnare = FloatArray(frameCount) { 0.6f },
            harmonicEnergy = FloatArray(frameCount) { 0.6f },
            percussiveEnergy = FloatArray(frameCount) { 0.8f },
            visBass = FloatArray(frameCount) { 0.9f },
            visMid = FloatArray(frameCount) { 0.9f },
            visHigh = FloatArray(frameCount) { 0.9f },
            chroma12 = chroma12,
        )
        val flatRes = StructureSsmAnalyzer.analyze(flatFeatures, beats, beatChroma)
        assertTrue(
            "Completely flat brickwall track must not detect CHORUS_DROP (${flatRes.sections.map { it.kind }})",
            flatRes.sections.none { it.kind == SectionKind.CHORUS_DROP },
        )
    }

    @Test
    fun motifLinksSurvivePlusMinusOneAndTwoSemitoneKeyModulation() {
        val beatCount = 80 // 5 sections x 16 beats @ 120 BPM
        val beatPeriod = 0.50f
        val durationSec = beatCount * beatPeriod
        val frameCount = (durationSec * HOP_HZ).toInt()
        val beats = List(beatCount) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, 120f)
        }

        val beatChroma = FloatArray(beatCount * 12)
        val chroma12 = FloatArray(frameCount * 12)
        val visBass = FloatArray(frameCount)
        val visMid = FloatArray(frameCount)
        val visHigh = FloatArray(frameCount)
        val harm = FloatArray(frameCount)
        val perc = FloatArray(frameCount)
        val kick = FloatArray(frameCount)

        // Base chorus triad: C-E-G; modulated +2 semitones: D-F#-A
        val chorusBase = intArrayOf(0, 4, 7)
        // Base verse dyad: F-A; modulated -1 semitone: E-G#
        val verseBase = intArrayOf(5, 9)
        // Unrelated bridge (tritone-ish B-F / G-C# shifted far from both)
        val unrelated = intArrayOf(1, 6, 10)

        for (i in 0 until beatCount) {
            val cBase = i * 12
            val isChorusA = i in 0 until 16
            val isVerseA = i in 16 until 32
            val isBridge = i in 32 until 48
            val isVerseB = i in 48 until 64
            val isChorusB = i in 64 until 80

            when {
                isChorusA -> {
                    for (pc in chorusBase) beatChroma[cBase + pc] = 1f
                }
                isChorusB -> {
                    for (pc in chorusBase) beatChroma[cBase + ((pc + 2) % 12)] = 1f
                }
                isVerseA -> {
                    for (pc in verseBase) beatChroma[cBase + pc] = 1f
                }
                isVerseB -> {
                    for (pc in verseBase) beatChroma[cBase + ((pc - 1 + 12) % 12)] = 1f
                }
                else -> {
                    for (pc in unrelated) beatChroma[cBase + pc] = 1f
                }
            }

            val bassV = if (isChorusA || isChorusB) 0.95f else if (isBridge) 0.25f else 0.50f
            val midV = if (isChorusA || isChorusB) 0.85f else if (isBridge) 0.30f else 0.55f
            val highV = if (isChorusA || isChorusB) 0.90f else if (isBridge) 0.20f else 0.45f
            val harmV = if (isChorusA || isChorusB) 0.40f else if (isBridge) 0.90f else 0.65f
            val percV = if (isChorusA || isChorusB) 0.90f else if (isBridge) 0.10f else 0.35f
            val kickV = if (isChorusA || isChorusB) 0.95f else 0.30f

            val f0 = (i * beatPeriod * HOP_HZ).roundToInt()
            val f1 = ((i + 1) * beatPeriod * HOP_HZ).roundToInt().coerceAtMost(frameCount)
            for (f in f0 until f1) {
                visBass[f] = bassV
                visMid[f] = midV
                visHigh[f] = highV
                harm[f] = harmV
                perc[f] = percV
                kick[f] = kickV
                val cf = f * 12
                for (c in 0 until 12) chroma12[cf + c] = beatChroma[cBase + c]
            }
        }

        val features = buildFrameFeatures(
            frameCount = frameCount,
            durationSec = durationSec,
            onsetKick = kick,
            harmonicEnergy = harm,
            percussiveEnergy = perc,
            visBass = visBass,
            visMid = visMid,
            visHigh = visHigh,
            chroma12 = chroma12,
        )

        val res = StructureSsmAnalyzer.analyze(features, beats, beatChroma)
        val sections = res.sections
        assertTrue("Expected >= 5 sections, got ${sections.size}", sections.size >= 5)

        val chorusAIdx = sections.indexOfFirst { 4.0f >= it.startSec && 4.0f < it.endSec }
        val verseAIdx = sections.indexOfFirst { 12.0f >= it.startSec && 12.0f < it.endSec }
        val bridgeIdx = sections.indexOfFirst { 20.0f >= it.startSec && 20.0f < it.endSec }
        val verseBIdx = sections.indexOfFirst { 28.0f >= it.startSec && 28.0f < it.endSec }
        val chorusBIdx = sections.indexOfFirst { 36.0f >= it.startSec && 36.0f < it.endSec }

        assertTrue(
            "Expected +2 semitone motif link between chorus A ($chorusAIdx) and B ($chorusBIdx), got ${res.motifLinks}",
            res.motifLinks.any {
                it.sourceSectionIdx == chorusAIdx && it.targetSectionIdx == chorusBIdx && it.similarity >= 0.85f
            },
        )
        assertTrue(
            "Expected -1 semitone motif link between verse A ($verseAIdx) and B ($verseBIdx), got ${res.motifLinks}",
            res.motifLinks.any {
                it.sourceSectionIdx == verseAIdx && it.targetSectionIdx == verseBIdx && it.similarity >= 0.85f
            },
        )
        assertFalse(
            "Unrelated bridge ($bridgeIdx) must not link to chorus or verse",
            res.motifLinks.any { it.sourceSectionIdx == bridgeIdx || it.targetSectionIdx == bridgeIdx },
        )
    }

    @Test
    fun quietAcousticTrackProducesHoldsWithoutMlUsingAdaptiveFloor() {
        val durationSec = 16.0f
        val frameCount = (durationSec * HOP_HZ).toInt()
        val beats = List(32) { i ->
            BeatGridPoint(0.5f + i * 0.5f, i, i % 4 == 0, 120f)
        }

        val melody = FloatArray(frameCount)
        // Quiet acoustic/orchestral sustain: harmonicEnergy = 0.032f (< old 0.055f floor, > 0.018f),
        // percussiveEnergy = 0.008f, proMlUsed = false.
        val harm = FloatArray(frameCount) { 0.032f }
        val perc = FloatArray(frameCount) { 0.008f }
        val flatness = FloatArray(frameCount) { 0.12f }
        val pitch = FloatArray(frameCount) { 64f }
        val conf = FloatArray(frameCount) { 0.85f }

        for (onsetSec in floatArrayOf(1.0f, 3.0f, 5.0f, 7.0f, 9.0f, 11.0f, 13.0f)) {
            addGaussianPulse(melody, onsetSec, 0.90f)
        }

        val quietMir = KfMirData(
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
            percussiveEnergy = perc,
            spectralFlatness = flatness,
            pitchMidi = pitch,
            pitchConfidence = conf,
            visBass = FloatArray(frameCount) { 0.15f },
            visMid = FloatArray(frameCount) { 0.35f },
            visHigh = FloatArray(frameCount) { 0.10f },
            beats = beats,
            sections = listOf(StructuralSection(0f, durationSec, 0, beats.size, SectionKind.VERSE, 0.45f)),
            motifLinks = emptyList(),
            goldCandidateTimesSec = FloatArray(0),
        )

        for (diff in listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD, Difficulty.EXPERT)) {
            val notes = PhaseBChartSynthesizer.synthesize(quietMir, diff, GripMode.TWO_THUMB)
            assertTrue("Expected notes on quiet acoustic $diff", notes.isNotEmpty())
            assertTrue(
                "Expected harmonic holds on quiet acoustic $diff without ML (harm=0.032 < 0.055)",
                notes.any { it.isLong },
            )
            val holdRatio = notes.count { it.isLong }.toFloat() / notes.size
            assertTrue("Hold ratio $holdRatio exceeded 0.30 on $diff", holdRatio <= 0.30f + 1e-4f)
        }

        // Ultra-quiet floor guard: harmonicEnergy below 0.018f minimum clamp must still yield 0 holds
        val ultraQuietMir = quietMir.copy(harmonicEnergy = FloatArray(frameCount) { 0.008f })
        val ultraQuietNotes = PhaseBChartSynthesizer.synthesize(ultraQuietMir, Difficulty.MEDIUM, GripMode.TWO_THUMB)
        assertTrue(
            "Ultra-quiet harmonicEnergy (0.008 < 0.018) must not fabricate holds",
            ultraQuietNotes.none { it.isLong },
        )
    }

    @Test
    fun buildupCrescendoRampsDensityTowardDrop() {
        val durationSec = 32.0f
        val frameCount = (durationSec * HOP_HZ).toInt()
        val beatPeriod = 0.50f // 120 BPM
        val beats = List(64) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, 120f)
        }

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val hat = FloatArray(frameCount)
        val melody = FloatArray(frameCount)

        // Uniform dense 16th-note drum/synth grid throughout BUILDUP (8..20 s) so only the
        // crescendo shaping drives density upward toward the CHORUS_DROP entry at 20 s.
        var t = 0.50f
        var step = 0
        while (t < durationSec - 0.25f) {
            if (step % 4 == 0) addGaussianPulse(kick, t, 0.90f)
            if (step % 8 == 4) addGaussianPulse(snare, t, 0.85f)
            if (t in 8.0f..19.95f) {
                addGaussianPulse(snare, t, 0.72f)
                addGaussianPulse(melody, t, 0.65f)
            } else if (t >= 20.0f) {
                addGaussianPulse(melody, t, 0.82f)
            } else if (step % 2 == 0) {
                addGaussianPulse(melody, t, 0.70f)
            }
            t += 0.125f // 16th notes
            step++
        }

        val sections = listOf(
            StructuralSection(0f, 8f, 0, 16, SectionKind.VERSE, 0.55f),
            StructuralSection(8f, 20f, 16, 40, SectionKind.BUILDUP, 0.78f),
            StructuralSection(20f, durationSec, 40, 64, SectionKind.CHORUS_DROP, 0.95f),
        )

        val mir = KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = 120f,
            timeSignature = TimeSignature.FOUR_FOUR,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = hat,
            onsetMelody = melody,
            harmonicEnergy = FloatArray(frameCount) { 0.12f },
            percussiveEnergy = FloatArray(frameCount) { 0.65f },
            spectralFlatness = FloatArray(frameCount) { 0.35f },
            pitchMidi = FloatArray(frameCount) { 60f },
            pitchConfidence = FloatArray(frameCount) { 0.6f },
            visBass = FloatArray(frameCount) { 0.6f },
            visMid = FloatArray(frameCount) { 0.65f },
            visHigh = FloatArray(frameCount) { 0.7f },
            beats = beats,
            sections = sections,
            motifLinks = emptyList(),
            goldCandidateTimesSec = FloatArray(0),
        )

        for (diff in listOf(Difficulty.MEDIUM, Difficulty.HARD, Difficulty.EXPERT)) {
            val notes = PhaseBChartSynthesizer.synthesize(mir, diff, GripMode.TWO_THUMB)
            val firstHalf = notes.count { it.timeSec in 8.0f..13.999f }
            val secondHalf = notes.count { it.timeSec in 14.0f..19.999f }
            assertTrue(
                "BUILDUP crescendo expected more notes in 2nd half ($secondHalf) than 1st half ($firstHalf) on $diff",
                secondHalf > firstHalf,
            )
        }
    }

    @Test
    fun dropEntryDownbeatGetsImpactChordAndGoldAcrossMediumHardExpert() {
        val durationSec = 28.0f
        val frameCount = (durationSec * HOP_HZ).toInt()
        val beatPeriod = 0.50f // 120 BPM
        val beats = List(56) { i ->
            BeatGridPoint(i * beatPeriod, i, i % 4 == 0, 120f)
        }

        val kick = FloatArray(frameCount)
        val snare = FloatArray(frameCount)
        val melody = FloatArray(frameCount)
        val harm = FloatArray(frameCount) { 0.10f }
        val perc = FloatArray(frameCount) { 0.45f }
        val flatness = FloatArray(frameCount) { 0.28f }

        // Single-channel melody peaks on every beat (no multi-layer chord candidate at t=16.0s!)
        // plus a harmonic sustain tail right on the drop entry to confirm impact overrides hold creation.
        for (i in 1 until beats.size) {
            val bt = beats[i].timeSec
            if (bt >= durationSec - 0.5f) continue
            addGaussianPulse(melody, bt, if (bt == 16.0f) 1.0f else 0.78f)
            if (bt < 16.0f && i % 2 == 0) addGaussianPulse(kick, bt, 0.72f)
            if (bt > 16.0f && i % 2 == 1) addGaussianPulse(snare, bt, 0.70f)
        }
        val dropF0 = (16.0f * HOP_HZ).roundToInt()
        val dropF1 = (17.2f * HOP_HZ).roundToInt()
        for (f in dropF0 until dropF1) {
            harm[f] = 0.85f
            perc[f] = 0.10f
            flatness[f] = 0.10f
        }

        val sections = listOf(
            StructuralSection(0f, 8f, 0, 16, SectionKind.VERSE, 0.55f),
            StructuralSection(8f, 16f, 16, 32, SectionKind.BUILDUP, 0.75f),
            StructuralSection(16f, durationSec, 32, 56, SectionKind.CHORUS_DROP, 0.96f),
        )

        val mir = KfMirData(
            frameCount = frameCount,
            durationSec = durationSec,
            primaryBpm = 120f,
            timeSignature = TimeSignature.FOUR_FOUR,
            onsetKick = kick,
            onsetSnare = snare,
            onsetHat = FloatArray(frameCount),
            onsetMelody = melody,
            harmonicEnergy = harm,
            percussiveEnergy = perc,
            spectralFlatness = flatness,
            pitchMidi = FloatArray(frameCount) { 64f },
            pitchConfidence = FloatArray(frameCount) { 0.8f },
            visBass = FloatArray(frameCount) { 0.65f },
            visMid = FloatArray(frameCount) { 0.65f },
            visHigh = FloatArray(frameCount) { 0.65f },
            beats = beats,
            sections = sections,
            motifLinks = emptyList(),
            // Place a competing regular gold candidate just 1.0 s later (must yield to drop entry!)
            goldCandidateTimesSec = floatArrayOf(17.0f, 20.0f),
        )

        for (diff in listOf(Difficulty.MEDIUM, Difficulty.HARD, Difficulty.EXPERT)) {
            val notes = PhaseBChartSynthesizer.synthesize(mir, diff, GripMode.TWO_THUMB)
            val entryNotes = notes.filter { abs(it.timeSec - 16.0f) <= 0.02f }
            assertTrue("Expected note at CHORUS_DROP entry 16.0s on $diff", entryNotes.isNotEmpty())
            val primary = entryNotes.first()
            assertTrue("Expected impact CHORD at drop entry 16.0s on $diff, got $entryNotes", primary.isChord)
            assertTrue("Expected GOLD flag at drop entry 16.0s on $diff, got $entryNotes", primary.isGold)
            assertFalse("Drop-entry impact must be a crisp chord, not a hold, on $diff", primary.isLong)

            if (diff != Difficulty.EXPERT) {
                assertTrue(
                    "MEDIUM/HARD impact chord must remain cross-hand, got (${primary.lane}, ${primary.chordLane})",
                    primary.chordLane in 0..3 && (primary.lane < 2) != (primary.chordLane < 2),
                )
            }

            // Gold spacing invariant >= 2.2 s must still hold
            val goldTimes = notes.filter { it.isGold }.map { it.timeSec }.sorted()
            for (k in 1 until goldTimes.size) {
                assertTrue(
                    "Gold spacing violated on $diff: ${goldTimes[k] - goldTimes[k - 1]}s",
                    goldTimes[k] - goldTimes[k - 1] >= 2.2f - 1e-4f,
                )
            }
        }

        // EASY should keep entry accessible (no forced impact chord)
        val easyNotes = PhaseBChartSynthesizer.synthesize(mir, Difficulty.EASY, GripMode.TWO_THUMB)
        val easyEntry = easyNotes.firstOrNull { abs(it.timeSec - 16.0f) <= 0.02f }
        if (easyEntry != null) {
            assertFalse("EASY should not force a drop-entry impact chord on a single-layer beat", easyEntry.isChord)
        }
    }

    @Test
    fun builtInTracksScaleCleanlyAcrossEasyMediumHardExpert() {
        val finiteTracks = TrackLibrary.tracks.filter { !it.isEndless }
        val targetDiffs = listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD, Difficulty.EXPERT)

        for (track in finiteTracks) {
            val scaledSpeeds = targetDiffs.map { d -> track.withDifficulty(d).baseSpeed }
            for (i in 0 until scaledSpeeds.lastIndex) {
                assertTrue(
                    "${track.id} baseSpeed must increase monotonically with difficulty: $scaledSpeeds",
                    scaledSpeeds[i + 1] > scaledSpeeds[i],
                )
            }

            for (diff in targetDiffs) {
                val variant = track.copy(difficulty = diff)
                val events = ChartGenerator.generateSynthChart(variant, seed = track.id.hashCode().toLong())
                assertEquals(track.notes.size, events.size)

                val laneCounts = IntArray(ChartGenerator.LANE_COUNT)
                for (i in events.indices) {
                    val ev = events[i]
                    laneCounts[ev.lane]++
                    if (ev.isChord) {
                        laneCounts[ev.chordLane]++
                        if (i < events.lastIndex) {
                            val next = events[i + 1]
                            assertTrue(
                                "Post-chord gap too small for ${track.id}/$diff idx=$i",
                                next.preGapY >= ChartGenerator.BASE_TILE_HEIGHT * 0.50f,
                            )
                            assertFalse(
                                "Next note overlaps chord for ${track.id}/$diff idx=$i",
                                next.lane == ev.lane || next.lane == ev.chordLane,
                            )
                        }
                    }
                    for (tap in ev.accompanimentTaps) {
                        laneCounts[tap.lane]++
                    }
                }
                val total = laneCounts.sum()
                for (lane in 0 until ChartGenerator.LANE_COUNT) {
                    val share = laneCounts[lane].toFloat() / total
                    assertTrue(
                        "Lane $lane share $share out of 17%..33% for ${track.id}/$diff",
                        share in 0.17f..0.33f,
                    )
                }
            }
        }

        // Verify smooth monotonic accompaniment + chord density climb on fur_elise across 5 seeds
        val furElise = TrackLibrary.byId("fur_elise")
        val extrasByDiff = targetDiffs.map { diff ->
            val variant = furElise.withDifficulty(diff)
            listOf(1L, 7L, 42L, 99L, 1234L).sumOf { seed ->
                val evs = ChartGenerator.generateSynthChart(variant, seed)
                evs.count { it.isChord } + evs.sumOf { it.accompanimentTaps.size }
            }
        }
        assertTrue(
            "Expected strictly increasing chord+accompaniment density across EASY..EXPERT: $extrasByDiff",
            extrasByDiff[0] < extrasByDiff[1] && extrasByDiff[1] < extrasByDiff[2] && extrasByDiff[2] < extrasByDiff[3],
        )
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun addGaussianPulse(
        dst: FloatArray,
        timeSec: Float,
        amp: Float,
        sigmaFrames: Float = 1.0f,
    ) {
        val center = timeSec * HOP_HZ
        val lo = (center - 4f * sigmaFrames).toInt().coerceAtLeast(0)
        val hi = (center + 4f * sigmaFrames).toInt().coerceAtMost(dst.size - 1)
        val invTwoVar = 1f / (2f * sigmaFrames * sigmaFrames)
        for (f in lo..hi) {
            val d = f - center
            val v = amp * exp(-d * d * invTwoVar)
            if (v > dst[f]) dst[f] = v
        }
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
}
