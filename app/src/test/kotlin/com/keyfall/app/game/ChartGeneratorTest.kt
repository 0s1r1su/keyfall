package com.keyfall.app.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartGeneratorTest {

    private val finiteTracks: List<Track> = TrackLibrary.tracks.filter { !it.isEndless }
    private val testSeeds: List<Long> = listOf(1L, 7L, 42L, 99L, 1234L)

    @Test
    fun builtInFiniteTracksHaveSafePostChordGapAndNonOverlappingNextLane() {
        assertEquals(12, finiteTracks.size)

        var totalChordsChecked = 0
        for (track in finiteTracks) {
            for (seed in testSeeds) {
                val events = ChartGenerator.generateSynthChart(track, seed)
                assertEquals(
                    "Event count must match notes count for ${track.id}",
                    track.notes.size,
                    events.size,
                )

                for (i in 0 until events.lastIndex) {
                    val current = events[i]
                    if (current.isChord) {
                        totalChordsChecked++
                        assertTrue(
                            "Invalid chordLane ${current.chordLane} in ${track.id} seed=$seed",
                            current.chordLane in 0 until ChartGenerator.LANE_COUNT &&
                                current.chordLane != current.lane,
                        )
                        val next = events[i + 1]
                        assertTrue(
                            "Post-chord gap too small in ${track.id} seed=$seed idx=$i: preGapY=${next.preGapY}",
                            next.preGapY >= ChartGenerator.BASE_TILE_HEIGHT * 0.50f,
                        )
                        assertFalse(
                            "Next tile lane ${next.lane} overlaps chord (${current.lane}, ${current.chordLane}) in ${track.id} seed=$seed idx=$i",
                            next.lane in setOf(current.lane, current.chordLane),
                        )
                    }
                }
            }
        }

        assertTrue("Expected chords to be generated across MEDIUM/HARD finite tracks", totalChordsChecked > 0)
    }

    @Test
    fun builtInFiniteTracksMaintainBalancedFourLaneDistribution() {
        for (track in finiteTracks) {
            assertTrue("${track.id} expected >= 24 notes", track.notes.size >= 24)
            for (seed in testSeeds) {
                val events = ChartGenerator.generateSynthChart(track, seed)
                val laneCounts = IntArray(ChartGenerator.LANE_COUNT)
                for (event in events) {
                    laneCounts[event.lane]++
                    if (event.isChord) {
                        laneCounts[event.chordLane]++
                    }
                    for (tap in event.accompanimentTaps) {
                        laneCounts[tap.lane]++
                    }
                }

                val total = laneCounts.sum()
                assertTrue("Total emitted tiles should be >= 24 for ${track.id}", total >= 24)

                for (lane in 0 until ChartGenerator.LANE_COUNT) {
                    val share = laneCounts[lane].toFloat() / total
                    assertTrue(
                        "Lane $lane share $share out of 17%..33% for ${track.id} seed=$seed (counts=${laneCounts.toList()})",
                        share in 0.17f..0.33f,
                    )
                }

                val leftShare = (laneCounts[0] + laneCounts[1]).toFloat() / total
                assertTrue(
                    "Left-half share $leftShare out of 42%..58% for ${track.id} seed=$seed (counts=${laneCounts.toList()})",
                    leftShare in 0.42f..0.58f,
                )
            }
        }
    }

    @Test
    fun laneBalancerResistsSevereInputSkew() {
        val balancer = ChartGenerator.LaneBalancer()
        repeat(64) {
            balancer.pickLane(preferredLane = 0)
        }
        val counts = balancer.snapshotCounts()
        val total = counts.sum()
        assertEquals(64, total)
        for (lane in 0 until ChartGenerator.LANE_COUNT) {
            val share = counts[lane].toFloat() / total
            assertTrue("Lane $lane share $share out of 17%..33%", share in 0.17f..0.33f)
        }
        val leftShare = (counts[0] + counts[1]).toFloat() / total
        assertTrue("Left-half share $leftShare out of 42%..58%", leftShare in 0.42f..0.58f)
    }

    @Test
    fun builtInChartsIncludeSlantedHoldsAndOppositeHalfAccompanimentTaps() {
        var slantedHoldCount = 0
        var bentHoldCount = 0
        var holdWithTapsCount = 0

        for (track in finiteTracks) {
            for (seed in testSeeds) {
                val events = ChartGenerator.generateSynthChart(track, seed)
                for (event in events) {
                    if (event.holdPath.isNotEmpty()) {
                        assertTrue("Hold path must have >= 2 nodes", event.holdPath.size >= 2)
                        assertEquals("Hold path must start at event.lane", event.lane, event.holdPath.first().lane)
                        assertEquals(0f, event.holdPath.first().progress, 0.001f)
                        assertEquals(1f, event.holdPath.last().progress, 0.001f)
                        for (k in 0 until event.holdPath.lastIndex) {
                            assertTrue(
                                "Hold progress must be non-decreasing",
                                event.holdPath[k].progress <= event.holdPath[k + 1].progress,
                            )
                            assertTrue(
                                "Hold node lane out of range",
                                event.holdPath[k].lane in 0 until ChartGenerator.LANE_COUNT,
                            )
                        }
                        if (event.holdPath.any { it.lane != event.holdPath.first().lane }) {
                            slantedHoldCount++
                        }
                        if (event.holdPath.size >= 3) {
                            bentHoldCount++
                        }
                    }

                    if (event.accompanimentTaps.isNotEmpty()) {
                        holdWithTapsCount++
                        assertTrue("Accompaniment taps may only attach to long holds", event.isLong)

                        val holdLanes = if (event.holdPath.isNotEmpty()) {
                            event.holdPath.map { it.lane }
                        } else {
                            listOf(event.lane)
                        }
                        val holdOnLeft = holdLanes.all { it <= 1 }
                        val holdOnRight = holdLanes.all { it >= 2 }
                        assertTrue(
                            "Hold with accompaniment taps must stay on one half, got $holdLanes",
                            holdOnLeft || holdOnRight,
                        )

                        val sortedTaps = event.accompanimentTaps.sortedBy { it.offsetFractionFromBottom }
                        for (tap in sortedTaps) {
                            if (holdOnLeft) {
                                assertTrue("Tap lane ${tap.lane} must be on right half 2..3", tap.lane in 2..3)
                            } else {
                                assertTrue("Tap lane ${tap.lane} must be on left half 0..1", tap.lane in 0..1)
                            }
                            assertTrue(
                                "Tap offset ${tap.offsetFractionFromBottom} out of 0.22..0.78",
                                tap.offsetFractionFromBottom in 0.22f..0.78f,
                            )
                        }
                        for (k in 0 until sortedTaps.lastIndex) {
                            val verticalSpacing =
                                (sortedTaps[k + 1].offsetFractionFromBottom - sortedTaps[k].offsetFractionFromBottom) *
                                    event.height
                            assertTrue(
                                "Accompaniment tap spacing $verticalSpacing < 1.10 * BASE_TILE_HEIGHT",
                                verticalSpacing >= ChartGenerator.BASE_TILE_HEIGHT * 1.10f - 0.0005f,
                            )
                        }
                    }
                }
            }
        }

        assertTrue("Expected slanted holds in built-in charts", slantedHoldCount > 0)
        assertTrue("Expected 3-node bent holds in built-in charts", bentHoldCount > 0)
        assertTrue("Expected long holds with opposite-half accompaniment taps", holdWithTapsCount > 0)
    }

    @Test
    fun hardChartsExhibitHigherVarietyAndDensityThanEasy() {
        val baseNotes = TrackLibrary.byId("fur_elise").notes
        val easyTrack = Track(
            id = "cmp_easy",
            title = "Compare Easy",
            composer = "Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.56f,
            maxSpeed = 1.42f,
            speedStepPerLap = 0.14f,
            notes = baseNotes,
        )
        val hardTrack = easyTrack.copy(id = "cmp_hard", difficulty = Difficulty.HARD)

        var easyExtras = 0
        var hardExtras = 0
        var easyBentHolds = 0
        var hardBentHolds = 0

        for (seed in testSeeds) {
            val easyEvents = ChartGenerator.generateSynthChart(easyTrack, seed)
            val hardEvents = ChartGenerator.generateSynthChart(hardTrack, seed)

            easyExtras += easyEvents.count { it.isChord } + easyEvents.sumOf { it.accompanimentTaps.size }
            hardExtras += hardEvents.count { it.isChord } + hardEvents.sumOf { it.accompanimentTaps.size }

            easyBentHolds += easyEvents.count { it.holdPath.size >= 3 }
            hardBentHolds += hardEvents.count { it.holdPath.size >= 3 }
        }

        assertTrue("HARD must produce more chords/accompaniment density ($hardExtras) than EASY ($easyExtras)", hardExtras > easyExtras)
        assertTrue("HARD must produce more bent holds ($hardBentHolds) than EASY ($easyBentHolds)", hardBentHolds > easyBentHolds)

        val expertTrack = easyTrack.copy(id = "cmp_expert", difficulty = Difficulty.EXPERT)
        var expertExtras = 0
        for (seed in testSeeds) {
            val expertEvents = ChartGenerator.generateSynthChart(expertTrack, seed)
            expertExtras += expertEvents.count { it.isChord } + expertEvents.sumOf { it.accompanimentTaps.size }
        }
        assertTrue("EXPERT must produce higher density ($expertExtras) than EASY ($easyExtras)", expertExtras > easyExtras)
    }

    @Test
    fun difficultyOrdinalsPreserveBinaryChartCompatibility() {
        assertEquals(0, Difficulty.EASY.ordinal)
        assertEquals(1, Difficulty.MEDIUM.ordinal)
        assertEquals(2, Difficulty.HARD.ordinal)
        assertEquals(3, Difficulty.ENDLESS.ordinal)
        assertEquals(4, Difficulty.EXPERT.ordinal)
        assertEquals("Эксперт", Difficulty.EXPERT.label)
    }

    @Test
    fun synthChartFeederIsDeterministicForFiniteBuiltInTracks() {
        val track = TrackLibrary.byId("fur_elise")
        var nextIdA = 1L
        var nextIdB = 1L
        val tilesA = mutableListOf<Tile>()
        val tilesB = mutableListOf<Tile>()
        val feederA = SynthChartFeeder(track, kotlin.random.Random(101))
        val feederB = SynthChartFeeder(track, kotlin.random.Random(9999))
        feederA.reset()
        feederB.reset()
        feederA.spawnUpTo(horizon = -4.0f, tiles = tilesA) { nextIdA++ }
        feederB.spawnUpTo(horizon = -4.0f, tiles = tilesB) { nextIdB++ }

        assertTrue("Expected non-empty spawned tiles", tilesA.size >= 16)
        assertEquals(tilesA.size, tilesB.size)
        for (i in tilesA.indices) {
            assertEquals(tilesA[i].lane, tilesB[i].lane)
            assertEquals(tilesA[i].midiNote, tilesB[i].midiNote)
            assertEquals(tilesA[i].isLong, tilesB[i].isLong)
            assertEquals(tilesA[i].isChord, tilesB[i].isChord)
            assertEquals(tilesA[i].holdPath, tilesB[i].holdPath)
        }
    }

    @Test
    fun shortEasyNonHoldMiniTrackRemainsCleanSingleTileSequence() {
        val miniTrack = Track(
            id = "mini",
            title = "Mini",
            composer = "Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.5f,
            maxSpeed = 1.2f,
            speedStepPerLap = 0.1f,
            notes = List(4) { MelodyNote(60 + it, 1.0f) },
        )

        val events = ChartGenerator.generateSynthChart(miniTrack, seed = 42L)
        assertEquals(4, events.size)
        assertTrue(events.none { it.isChord })
        assertTrue(events.none { it.isLong })
        assertTrue(events.all { it.holdPath.isEmpty() })
        assertTrue(events.all { it.accompanimentTaps.isEmpty() })
        assertTrue(events.all { it.preGapY == 0f })
        assertTrue(events.all { it.countsTowardMelodyProgress })
    }

    @Test
    fun speedProgressionAppliesStartMultiplierIsMonotonicAndContinuousAcrossLaps() {
        val baseSpeed = 0.64f
        val maxSpeed = 1.50f
        val step = 0.14f
        val progressSamples = listOf(0.0f, 0.2f, 0.4f, 0.6f, 0.8f, 1.0f)

        for (mult in SpeedProgression.START_PRESETS) {
            val lap1Speeds = progressSamples.map { p ->
                SpeedProgression.computeSynthSpeed(baseSpeed, maxSpeed, step, mult, lap = 1, lapProgress = p)
            }
            assertEquals(baseSpeed * mult, lap1Speeds.first(), 0.0001f)
            for (i in 0 until lap1Speeds.lastIndex) {
                assertTrue(
                    "Synth speed must increase strictly during lap 1 for mult=$mult: $lap1Speeds",
                    lap1Speeds[i + 1] > lap1Speeds[i],
                )
            }

            val lap1End = lap1Speeds.last()
            val lap2Start = SpeedProgression.computeSynthSpeed(baseSpeed, maxSpeed, step, mult, lap = 2, lapProgress = 0.0f)
            assertEquals("No speed drop across lap 1 -> lap 2 boundary", lap1End, lap2Start, 0.0001f)

            val lap2Mid = SpeedProgression.computeSynthSpeed(baseSpeed, maxSpeed, step, mult, lap = 2, lapProgress = 0.5f)
            assertTrue("Lap 2 speed must continue climbing until cap", lap2Mid >= lap2Start)

            val lap1Rates = progressSamples.map { p ->
                SpeedProgression.computeAudioPlaybackRate(startMultiplier = mult, lap = 1, lapProgress = p)
            }
            assertEquals(mult, lap1Rates.first(), 0.0001f)
            for (i in 0 until lap1Rates.lastIndex) {
                assertTrue(
                    "Audio playback rate must increase strictly during lap 1 for mult=$mult: $lap1Rates",
                    lap1Rates[i + 1] > lap1Rates[i],
                )
            }

            val rateLap1End = lap1Rates.last()
            val rateLap2Start = SpeedProgression.computeAudioPlaybackRate(startMultiplier = mult, lap = 2, lapProgress = 0.0f)
            assertEquals("No playback rate drop across lap 1 -> lap 2 boundary", rateLap1End, rateLap2Start, 0.0001f)
        }

        // Clamping outside [1.0f, 1.5f]
        assertEquals(1.0f, SpeedProgression.computeAudioPlaybackRate(0.5f, lap = 1, lapProgress = 0f), 0.0001f)
        assertEquals(1.5f, SpeedProgression.computeAudioPlaybackRate(2.0f, lap = 1, lapProgress = 0f), 0.0001f)
    }

    @Test
    fun rebalanceAndEnrichTimedNotesPreventsHoldHeadTailAndExcessEdgeOverlaps() {
        val rawNotes = listOf(
            com.keyfall.app.audio.TimedBeatNote(timeSec = 0.30f, durationSec = 0f, lane = 1),
            // Sustained hold from 1.00s to 2.40s
            com.keyfall.app.audio.TimedBeatNote(timeSec = 1.00f, durationSec = 1.40f, lane = 0),
            // Head unsafe overlap: holdStart + 0.12f
            com.keyfall.app.audio.TimedBeatNote(timeSec = 1.12f, durationSec = 0f, lane = 2),
            // 4 inner candidates (4th exceeds max 3 accompaniment taps)
            com.keyfall.app.audio.TimedBeatNote(timeSec = 1.30f, durationSec = 0f, lane = 3),
            com.keyfall.app.audio.TimedBeatNote(timeSec = 1.58f, durationSec = 0f, lane = 2),
            com.keyfall.app.audio.TimedBeatNote(timeSec = 1.86f, durationSec = 0f, lane = 3),
            com.keyfall.app.audio.TimedBeatNote(timeSec = 2.12f, durationSec = 0f, lane = 2),
            // Tail unsafe overlap: holdEnd - 0.08f
            com.keyfall.app.audio.TimedBeatNote(timeSec = 2.32f, durationSec = 0f, lane = 1),
            // Post-hold tail margin overlap: holdEnd + 0.05f
            com.keyfall.app.audio.TimedBeatNote(timeSec = 2.45f, durationSec = 0f, lane = 3),
            com.keyfall.app.audio.TimedBeatNote(timeSec = 3.00f, durationSec = 0f, lane = 0),
        )

        for (difficulty in listOf(Difficulty.MEDIUM, Difficulty.HARD)) {
            val result = ChartGenerator.rebalanceAndEnrichTimedNotes(rawNotes, difficulty = difficulty)
            val holds = result.filter { it.isLong }
            assertTrue("Expected at least one hold to survive ($difficulty)", holds.isNotEmpty())

            for (hold in holds) {
                val holdEndMargin = hold.timeSec + hold.durationSec + 0.14f
                for (other in result) {
                    if (other === hold || other.isAccompaniment) continue
                    val overlaps = other.timeSec >= hold.timeSec && other.timeSec < holdEndMargin
                    assertFalse(
                        "Non-accompaniment note at ${other.timeSec}s overlaps hold [${hold.timeSec}, $holdEndMargin) ($difficulty)",
                        overlaps,
                    )
                }

                val innerAcc = result.filter {
                    it.isAccompaniment && it.timeSec >= hold.timeSec && it.timeSec <= hold.timeSec + hold.durationSec
                }
                assertTrue("At most 3 accompaniment taps per hold ($difficulty)", innerAcc.size <= 3)
                if (innerAcc.isNotEmpty()) {
                    val holdLanes = if (hold.holdPath.isNotEmpty()) hold.holdPath.map { it.lane } else listOf(hold.lane)
                    val holdOnLeft = holdLanes.all { it <= 1 }
                    val holdOnRight = holdLanes.all { it >= 2 }
                    assertTrue("Hold with accompaniment must stay strictly on one half ($difficulty): $holdLanes", holdOnLeft || holdOnRight)
                    for (acc in innerAcc) {
                        if (holdOnLeft) {
                            assertTrue("Accompaniment tap lane ${acc.lane} must be on right half 2..3", acc.lane in 2..3)
                        } else {
                            assertTrue("Accompaniment tap lane ${acc.lane} must be on left half 0..1", acc.lane in 0..1)
                        }
                    }
                }
            }
        }
    }
}
