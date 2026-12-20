package com.keyfall.app.game

import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.TrackRank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameEngineTest {

    private fun createEngine(): GameEngine {
        val synth = PianoSynth().apply { isMuted = true }
        return GameEngine(
            track = TrackLibrary.tracks.first(),
            synth = synth,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> true },
        )
    }

    @Test
    fun startsInReadyPhaseAndBeginsOnStartTileTap() {
        val engine = createEngine()
        assertEquals(GamePhase.READY, engine.phase)
        val startTile = engine.tiles.first { it.isStartTile }

        val tapX = (startTile.lane + 0.5f) / GameEngine.LANE_COUNT
        val tapY = (startTile.topY + startTile.bottomY) * 0.5f
        engine.onPointerDown(1L, tapX, tapY)

        assertEquals(GamePhase.PLAYING, engine.phase)
        assertTrue(engine.score >= 1)
        assertEquals(1, engine.combo)
    }

    @Test
    fun wrongLaneTapTriggersGameOver() {
        val engine = createEngine()
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(1L, (startTile.lane + 0.5f) / GameEngine.LANE_COUNT, (startTile.topY + startTile.bottomY) * 0.5f)

        val wrongLane = (startTile.lane + 1) % GameEngine.LANE_COUNT
        engine.onPointerDown(2L, (wrongLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)

        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertEquals(GameOverReason.WRONG_TAP, engine.gameOverReason)
    }

    @Test
    fun missedTileTriggersGameOver() {
        val engine = createEngine()
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(1L, (startTile.lane + 0.5f) / GameEngine.LANE_COUNT, (startTile.topY + startTile.bottomY) * 0.5f)

        repeat(120) {
            engine.update(0.05f)
        }
        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertEquals(GameOverReason.MISSED_TILE, engine.gameOverReason)
    }

    @Test
    fun completingFullMelodyEntersEndlessMode() {
        val synth = PianoSynth().apply { isMuted = true }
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
        val engine = GameEngine(
            track = miniTrack,
            synth = synth,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )

        assertEquals(false, engine.isEndlessMode)
        assertEquals(0f, engine.melodyProgress, 0.001f)

        repeat(4) {
            val lowest = engine.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            engine.onPointerDown(it.toLong() + 1L, (lowest.lane + 0.5f) / GameEngine.LANE_COUNT, (lowest.topY + lowest.bottomY) * 0.5f)
            engine.update(0.016f)
        }

        assertEquals(1f, engine.melodyProgress, 0.001f)
        assertEquals(true, engine.isEndlessMode)
        assertTrue(engine.currentSpeed > miniTrack.baseSpeed)
    }

    @Test
    fun customAudioTrackTilesStartAboveScreenAndSyncToBeatTimes() {
        val synth = PianoSynth().apply { isMuted = true }
        val customTrack = Track(
            id = "custom_test",
            title = "Test FLAC",
            composer = "Artist",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.2f,
            speedStepPerLap = 0.08f,
            notes = emptyList(),
            audioFilePath = "/tmp/nonexistent.flac",
            durationSec = 2.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.30f, durationSec = 0f, lane = 0),
                TimedBeatNote(timeSec = 0.80f, durationSec = 0f, lane = 2),
            ),
        )
        val engine = GameEngine(
            track = customTrack,
            synth = synth,
            audioOffsetMs = 80,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            audioPlayer = null,
        )

        val beatTiles = engine.tiles.filter { !it.isStartTile }
        assertTrue(beatTiles.isNotEmpty())
        assertTrue(beatTiles.all { it.bottomY <= 0.05f })

        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(1L, (startTile.lane + 0.5f) / GameEngine.LANE_COUNT, (startTile.topY + startTile.bottomY) * 0.5f)
        assertEquals(GamePhase.PLAYING, engine.phase)

        repeat(45) {
            engine.update(0.016f)
        }
        assertEquals(GamePhase.PLAYING, engine.phase)

        var hitFirst = false
        repeat(120) {
            if (!hitFirst) {
                val firstBeat = engine.tiles.firstOrNull { !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.68f }
                if (firstBeat != null) {
                    engine.onPointerDown(2L, (firstBeat.lane + 0.5f) / GameEngine.LANE_COUNT, (firstBeat.topY + firstBeat.bottomY) * 0.5f)
                    hitFirst = true
                }
            }
            engine.update(0.016f)
        }
        assertTrue(hitFirst)
        assertTrue(engine.score >= 2)
    }

    @Test
    fun rankComputationMatchesThresholds() {
        assertEquals(TrackRank.S, TrackRank.compute(score = 150, accuracyPct = 70, finishedMelody = true))
        assertEquals(TrackRank.A, TrackRank.compute(score = 130, accuracyPct = 50, finishedMelody = false))
        assertEquals(TrackRank.B, TrackRank.compute(score = 70, accuracyPct = 40, finishedMelody = false))
        assertEquals(TrackRank.C, TrackRank.compute(score = 20, accuracyPct = 20, finishedMelody = false))
        assertEquals(TrackRank.NONE, TrackRank.compute(score = 5, accuracyPct = 10, finishedMelody = false))
    }
}
