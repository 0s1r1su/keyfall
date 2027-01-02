package com.keyfall.app.game

import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.TrackRank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class GameEngineTest {

    private class FakeAudioClockController(
        private val trackDurationsByPath: Map<String, Float> = emptyMap(),
    ) : AudioClockController {
        override var isPlaying: Boolean = false
            private set
        override var hasCompleted: Boolean = false

        var currentTimeSec: Float = 0f
        var currentFilePath: String? = null
        var prepareCount: Int = 0
        var startCount: Int = 0
        var pauseCount: Int = 0
        var resumeCount: Int = 0
        var startedSpeed: Float = 1.0f
        val standbyPreparedPaths = mutableListOf<String>()
        var activateStandbyCount: Int = 0
        val speedHistory = mutableListOf<Float>()
        var currentRate: Float = 1.0f
        private var errorCallback: ((String) -> Unit)? = null

        fun emitError(message: String) {
            errorCallback?.invoke(message)
        }

        override fun prepare(filePath: String, muted: Boolean) {
            prepareCount++
            currentFilePath = filePath
            currentTimeSec = 0f
            isPlaying = false
            hasCompleted = false
        }

        override fun start(speed: Float) {
            startCount++
            startedSpeed = speed
            currentRate = speed
            speedHistory.add(speed)
            currentTimeSec = 0f
            isPlaying = true
            hasCompleted = false
        }

        override fun setPlaybackSpeed(speed: Float) {
            currentRate = speed
            if (speedHistory.lastOrNull() != speed) {
                speedHistory.add(speed)
            }
        }

        override fun pause() {
            pauseCount++
            isPlaying = false
        }

        override fun resume() {
            resumeCount++
            isPlaying = true
        }

        override fun stopAndReset() {
            isPlaying = false
            hasCompleted = false
            currentTimeSec = 0f
        }

        override fun pollSmoothTimeSec(dt: Float): Float {
            if (isPlaying && !hasCompleted) {
                currentTimeSec += dt * currentRate
                val dur = trackDurationsByPath[currentFilePath]
                if (dur != null && currentTimeSec >= dur) {
                    currentTimeSec = dur
                    hasCompleted = true
                    isPlaying = false
                }
            }
            return currentTimeSec
        }

        override fun prepareStandbyAsync(filePath: String, muted: Boolean) {
            standbyPreparedPaths.add(filePath)
        }

        override fun activateStandbyAndStart(speed: Float) {
            activateStandbyCount++
            currentFilePath = standbyPreparedPaths.lastOrNull() ?: currentFilePath
            start(speed)
        }

        override fun setErrorListener(listener: ((String) -> Unit)?) {
            errorCallback = listener
        }

        override fun release() {
            isPlaying = false
        }
    }

    private fun createEngine(): GameEngine {
        val synth = PianoSynth().apply { isMuted = true }
        return GameEngine(
            track = TrackLibrary.tracks.first(),
            synth = synth,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> true },
        )
    }

    private fun tapStartTile(engine: GameEngine, pointerId: Long = 1L) {
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(
            pointerId,
            (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
            (startTile.topY + startTile.bottomY) * 0.5f,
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
        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertNull(engine.gameOverReason)
        assertTrue(engine.canContinueEndless)
        assertFalse(engine.isEndlessMode)

        engine.continueInEndlessMode()
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertFalse(engine.canContinueEndless)
        assertTrue(engine.isEndlessMode)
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
        assertEquals(TrackRank.S, TrackRank.compute(score = 150, accuracyPct = 85, finishedMelody = true))
        assertEquals(TrackRank.A, TrackRank.compute(score = 130, accuracyPct = 70, finishedMelody = false))
        assertEquals(TrackRank.A, TrackRank.compute(score = 150, accuracyPct = 70, finishedMelody = true))
        assertEquals(TrackRank.B, TrackRank.compute(score = 70, accuracyPct = 40, finishedMelody = false))
        assertEquals(TrackRank.C, TrackRank.compute(score = 20, accuracyPct = 20, finishedMelody = false))
        assertEquals(TrackRank.NONE, TrackRank.compute(score = 5, accuracyPct = 10, finishedMelody = false))
    }

    @Test
    fun slantedHoldAwardsPerfectBonusWhenFollowedAndBreaksEarlyWhenStationary() {
        val slantPath = listOf(HoldNode(0f, 0), HoldNode(1f, 2))
        val slantTrack = Track(
            id = "slant_test",
            title = "Slant",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/slant.flac",
            durationSec = 3.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.40f, durationSec = 1.20f, lane = 0, holdPath = slantPath),
            ),
        )

        // Case A: follow the interpolated slant with onPointerMove -> full completion + PERFECT bonus
        val clockA = FakeAudioClockController(mapOf("/tmp/slant.flac" to 3.0f))
        val engineA = GameEngine(
            track = slantTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clockA,
        )
        tapStartTile(engineA, pointerId = 1L)

        var holdTileA: Tile? = null
        for (tick in 0 until 240) {
            engineA.update(0.016f)
            val candidate = engineA.tiles.firstOrNull { !it.isStartTile && it.isLong && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            if (candidate != null) {
                holdTileA = candidate
                val tapY = (candidate.bottomY - 0.03f).coerceIn(candidate.topY, candidate.bottomY)
                engineA.onPointerDown(2L, candidate.centerXAtY(tapY), tapY)
            }
            val holding = holdTileA
            if (holding != null) {
                if (holding.state == TileState.HOLDING) {
                    engineA.onPointerMove(2L, holding.centerXAtProgress(holding.holdProgress), GameEngine.HIT_ZONE_Y)
                } else if (holding.state == TileState.HIT) {
                    break
                }
            }
        }

        val completedHold = holdTileA!!
        assertEquals(TileState.HIT, completedHold.state)
        assertTrue("Expected slanted hold to reach completion, got ${completedHold.holdProgress}", completedHold.holdProgress >= 0.94f)
        assertTrue(
            "Expected PERFECT bonus label on slanted hold completion",
            engineA.floatingLabels.any { it.text.startsWith("PERFECT") },
        )
        assertEquals(GamePhase.PLAYING, engineA.phase)

        // Case B: stationary finger stays on lane 0 -> breaks hold early without full bonus
        val clockB = FakeAudioClockController(mapOf("/tmp/slant.flac" to 3.0f))
        val engineB = GameEngine(
            track = slantTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clockB,
        )
        tapStartTile(engineB, pointerId = 1L)

        var holdTileB: Tile? = null
        var brokeEarly = false
        for (tick in 0 until 240) {
            engineB.update(0.016f)
            if (holdTileB == null) {
                val candidate = engineB.tiles.firstOrNull { !it.isStartTile && it.isLong && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
                if (candidate != null) {
                    holdTileB = candidate
                    val tapY = (candidate.bottomY - 0.03f).coerceIn(candidate.topY, candidate.bottomY)
                    engineB.onPointerDown(2L, (0 + 0.5f) / GameEngine.LANE_COUNT, tapY)
                }
            } else if (holdTileB.state == TileState.HIT) {
                brokeEarly = true
                break
            }
        }

        val brokenHold = holdTileB!!
        assertTrue("Expected stationary finger to break slanted hold early", brokeEarly)
        assertTrue(
            "Broken hold progress ${brokenHold.holdProgress} should be < 0.85f",
            brokenHold.holdProgress < 0.85f,
        )
        assertTrue(
            "Early break must not award PERFECT completion label",
            engineB.floatingLabels.none { it.text.startsWith("PERFECT") },
        )
    }

    @Test
    fun multiTouchAllowsIndependentOppositeTapsDuringActiveLongHold() {
        val multiTrack = Track(
            id = "multitouch_test",
            title = "MultiTouch",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/multi.flac",
            durationSec = 3.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.40f, durationSec = 1.10f, lane = 3),
                TimedBeatNote(timeSec = 0.75f, durationSec = 0f, lane = 0, isAccompaniment = true),
                TimedBeatNote(timeSec = 1.10f, durationSec = 0f, lane = 1, isAccompaniment = true),
            ),
        )

        val clock = FakeAudioClockController(mapOf("/tmp/multi.flac" to 3.0f))
        val engine = GameEngine(
            track = multiTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
        )
        tapStartTile(engine, pointerId = 10L)

        var holdStarted = false
        var tappedAccCount = 0
        var holdTile: Tile? = null
        val tappedIds = HashSet<Long>()

        for (tick in 0 until 240) {
            engine.update(0.016f)
            if (!holdStarted) {
                val longCandidate = engine.tiles.firstOrNull { !it.isStartTile && it.isLong && it.state == TileState.ACTIVE && it.bottomY >= 0.74f }
                if (longCandidate != null) {
                    holdTile = longCandidate
                    holdStarted = true
                    val tapY = (longCandidate.bottomY - 0.03f).coerceIn(longCandidate.topY, longCandidate.bottomY)
                    engine.onPointerDown(1L, (3 + 0.5f) / GameEngine.LANE_COUNT, tapY)
                    assertEquals(TileState.HOLDING, longCandidate.state)
                }
            }

            val accCandidates = engine.tiles.filter {
                !it.isStartTile && !it.isLong && !it.countsTowardProgress &&
                    it.state == TileState.ACTIVE && it.bottomY >= 0.72f && it.id !in tappedIds
            }
            for (acc in accCandidates) {
                assertEquals(
                    "Active hold on lane 3 must remain HOLDING during accompaniment tap",
                    TileState.HOLDING,
                    holdTile?.state,
                )
                val ptr = 2L + tappedAccCount
                engine.onPointerDown(ptr, (acc.lane + 0.5f) / GameEngine.LANE_COUNT, (acc.topY + acc.bottomY) * 0.5f)
                engine.onPointerUp(ptr)
                assertEquals(TileState.HIT, acc.state)
                assertEquals(TileState.HOLDING, holdTile?.state)
                tappedIds.add(acc.id)
                tappedAccCount++
            }
            if (tappedAccCount == 2 && holdTile?.state == TileState.HIT) break
        }

        assertEquals(2, tappedAccCount)
        assertEquals(TileState.HIT, holdTile?.state)
        assertTrue((holdTile?.holdProgress ?: 0f) >= 0.94f)
        assertTrue(engine.totalHits >= 3)
        assertTrue("melodyProgress=${engine.melodyProgress} must remain <= 1f", engine.melodyProgress <= 1.0f)
        assertEquals(GamePhase.PLAYING, engine.phase)
    }

    @Test
    fun playlistPlaysCustomTracksSequentiallyAndCompletesCleanly() {
        fun makePlTrack(id: String, path: String) = Track(
            id = id,
            title = "Track $id",
            composer = "Artist",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = path,
            durationSec = 1.20f,
            timedNotes = listOf(TimedBeatNote(timeSec = 0.35f, durationSec = 0f, lane = 1)),
        )

        val t1 = makePlTrack("t1", "/tmp/p1.flac")
        val t2 = makePlTrack("t2", "/tmp/p2.flac")
        val t3 = makePlTrack("t3", "/tmp/p3.flac")

        val clock = FakeAudioClockController(
            mapOf("/tmp/p1.flac" to 1.20f, "/tmp/p2.flac" to 1.20f, "/tmp/p3.flac" to 1.20f)
        )
        val completedOrder = mutableListOf<String>()
        var gameFinishedCalled = false

        val engine = GameEngine(
            track = t1,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(
                tracks = listOf(t1, t2, t3),
                playlistId = "pl_1",
                playlistName = "Test PL",
            ),
            onGameFinished = { _, _, _ ->
                gameFinishedCalled = true
                true
            },
            onTrackCompleted = { completedOrder.add(it) },
        )

        assertTrue(engine.isPlaylistMode)
        assertEquals(3, engine.playlistTotal)
        tapStartTile(engine, pointerId = 1L)

        val visitedTrackIds = linkedSetOf(engine.track.id)
        val transitionTrackSequence = mutableListOf(engine.track.id)
        var lastTrack = engine.track.id
        var nextPtr = 2L
        for (tick in 0 until 1500) {
            if (engine.isMarathonMode && engine.marathonLap >= 1 && clock.activateStandbyCount >= 3) break
            engine.update(0.016f)
            visitedTrackIds.add(engine.track.id)
            if (engine.track.id != lastTrack) {
                lastTrack = engine.track.id
                transitionTrackSequence.add(lastTrack)
            }

            val activeReady = engine.tiles.filter {
                !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.72f
            }
            for (tile in activeReady) {
                engine.onPointerDown(nextPtr, (tile.lane + 0.5f) / GameEngine.LANE_COUNT, (tile.topY + tile.bottomY) * 0.5f)
                engine.onPointerUp(nextPtr)
                nextPtr++
            }
        }

        assertEquals(listOf("t1", "t2", "t3"), transitionTrackSequence.take(3))
        assertEquals(listOf("t1", "t2", "t3"), completedOrder.distinct())
        assertTrue(engine.isPlaylistCompleted)
        assertTrue("Playlist must transition automatically into endless shuffled marathon", engine.isMarathonMode)
        assertTrue("Marathon must continue playing non-stop carrying score & combo", engine.phase == GamePhase.PLAYING && engine.score > 0 && engine.combo > 0)
        assertTrue("Marathon start must not immediately repeat last track t3", transitionTrackSequence.size >= 4 && transitionTrackSequence[3] != "t3")
        assertTrue("Expected standby audio swaps across playlist tracks", clock.activateStandbyCount >= 3)
    }

    @Test
    fun startMultiplierAndIntraTrackAccelerationApplyToBothSynthAndCustomAudio() {
        // 1. Custom audio intra-track monotonic ramp + immediate lap-1 completion callback
        val audioTrack = Track(
            id = "speed_audio",
            title = "Speed Audio",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.60f,
            speedStepPerLap = 0.12f,
            notes = emptyList(),
            audioFilePath = "/tmp/speed.flac",
            durationSec = 4.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.50f, lane = 0),
                TimedBeatNote(timeSec = 1.50f, lane = 1),
                TimedBeatNote(timeSec = 2.50f, lane = 2),
                TimedBeatNote(timeSec = 3.50f, lane = 3),
            ),
        )
        val clock = FakeAudioClockController(mapOf("/tmp/speed.flac" to 4.0f))
        val audioCompleted = mutableListOf<String>()
        val audioEngine = GameEngine(
            track = audioTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(
                tracks = listOf(audioTrack),
                startSpeedMultiplier = 1.3f,
                startInEndless = true,
            ),
            onTrackCompleted = { audioCompleted.add(it) },
        )

        assertEquals(0.74f * 1.3f, audioEngine.currentSpeed, 0.001f)
        assertEquals(1.3f, audioEngine.speedRatio, 0.001f)
        tapStartTile(audioEngine, pointerId = 1L)

        var speedAt25 = -1f
        var speedAt50 = -1f
        var speedAt75 = -1f
        var nextPtr = 2L

        for (tick in 0 until 450) {
            if (audioEngine.lap >= 2) break
            audioEngine.update(0.016f)
            val p = audioEngine.melodyProgress
            if (speedAt25 < 0f && p >= 0.25f) speedAt25 = audioEngine.currentSpeed
            if (speedAt50 < 0f && p >= 0.50f) speedAt50 = audioEngine.currentSpeed
            if (speedAt75 < 0f && p >= 0.75f) speedAt75 = audioEngine.currentSpeed

            val due = audioEngine.tiles.filter { !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            for (t in due) {
                audioEngine.onPointerDown(nextPtr, (t.lane + 0.5f) / GameEngine.LANE_COUNT, (t.topY + t.bottomY) * 0.5f)
                audioEngine.onPointerUp(nextPtr++)
            }
        }

        assertEquals(1.0f, clock.startedSpeed, 0.001f)
        assertTrue("Audio playback rate must stay strictly locked at 1.0x", clock.speedHistory.all { it == 1.0f })
        assertTrue("Expected samples at 25/50/75% progress", speedAt25 > 0f && speedAt50 > 0f && speedAt75 > 0f)
        assertTrue("Audio speed must strictly increase during lap 1: $speedAt25 < $speedAt50 < $speedAt75",
            speedAt25 > 0.74f * 1.3f && speedAt50 > speedAt25 && speedAt75 > speedAt50)
        assertEquals(listOf("speed_audio"), audioCompleted)
        assertEquals(GamePhase.PLAYING, audioEngine.phase)
        assertEquals(2, audioEngine.lap)

        // 2. Built-in synth intra-track monotonic ramp + immediate lap-1 completion callback
        val synthTrack = Track(
            id = "speed_synth",
            title = "Speed Synth",
            composer = "Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.56f,
            maxSpeed = 1.42f,
            speedStepPerLap = 0.14f,
            notes = List(20) { MelodyNote(60 + (it % 8), 1.0f) },
        )
        val synthCompleted = mutableListOf<String>()
        val synthEngine = GameEngine(
            track = synthTrack,
            synth = PianoSynth().apply { isMuted = true },
            launchConfig = GameLaunchConfig(
                tracks = listOf(synthTrack),
                startSpeedMultiplier = 1.3f,
                startInEndless = true,
            ),
            onTrackCompleted = { synthCompleted.add(it) },
        )

        assertEquals(0.56f * 1.3f, synthEngine.currentSpeed, 0.001f)
        val speeds = mutableListOf<Float>()
        var hitCount = 0
        for (tick in 0 until 800) {
            if (hitCount >= 20) break
            val lowest = synthEngine.tiles
                .filter { it.state == TileState.ACTIVE && it.bottomY >= 0.55f }
                .maxByOrNull { it.bottomY }
            if (lowest != null) {
                synthEngine.onPointerDown(
                    hitCount + 1L,
                    (lowest.lane + 0.5f) / GameEngine.LANE_COUNT,
                    (lowest.topY + lowest.bottomY) * 0.5f,
                )
                synthEngine.onPointerUp(hitCount + 1L)
                if (hitCount in listOf(0, 4, 9, 14)) {
                    speeds.add(synthEngine.currentSpeed)
                }
                hitCount++
            }
            synthEngine.update(0.016f)
        }
        assertEquals(20, hitCount)

        assertEquals(4, speeds.size)
        for (i in 0 until speeds.lastIndex) {
            assertTrue("Synth speed must increase strictly within lap 1: $speeds", speeds[i + 1] > speeds[i])
        }
        assertEquals(listOf("speed_synth"), synthCompleted)
        assertEquals(GamePhase.PLAYING, synthEngine.phase)
        assertTrue(synthEngine.isEndlessMode)
    }

    @Test
    fun customTrackLoopEnforcesPauseAndSmoothTopEntryWithNegativeOffset() {
        val loopTrack = Track(
            id = "loop_test",
            title = "Loop Track",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.50f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/loop.flac",
            durationSec = 1.60f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.25f, lane = 1),
                TimedBeatNote(timeSec = 1.00f, lane = 2),
            ),
        )

        val clock = FakeAudioClockController(mapOf("/tmp/loop.flac" to 1.60f))
        val engine = GameEngine(
            track = loopTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioOffsetMs = -150,
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(tracks = listOf(loopTrack), startInEndless = true),
        )
        assertEquals(1, clock.prepareCount)
        tapStartTile(engine, pointerId = 1L)

        var nextPtr = 2L
        var enteredLoopPause = false
        for (tick in 0 until 350) {
            engine.update(0.016f)
            val due = engine.tiles.filter { !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            for (t in due) {
                engine.onPointerDown(nextPtr, (t.lane + 0.5f) / GameEngine.LANE_COUNT, (t.topY + t.bottomY) * 0.5f)
                engine.onPointerUp(nextPtr++)
            }
            if (engine.lap == 2 && engine.loopTransitionRemainingSec > 0f) {
                enteredLoopPause = true
                break
            }
        }

        assertTrue("Expected custom track to enter loop transition pause", enteredLoopPause)
        assertTrue("Loop pause must be noticeable (>= 1.0s)", engine.loopTransitionRemainingSec >= 1.0f)
        assertTrue("Standby player must have been requested asynchronously", clock.standbyPreparedPaths.contains("/tmp/loop.flac"))
        assertEquals("Synchronous prepare() must NOT be called for loop", 1, clock.prepareCount)

        // During pause (~0.80s), zero new loop tiles may pop in
        repeat(50) {
            engine.update(0.016f)
            assertTrue("Loop pause still active", engine.loopTransitionRemainingSec > 0f)
            assertTrue("No active tiles may spawn during pause", engine.tiles.none { it.state == TileState.ACTIVE })
        }

        // Advance until transition pause ends and loop 2 spawns its lead-in tiles
        while (engine.loopTransitionRemainingSec > 0f) {
            engine.update(0.016f)
        }

        val loop2Tiles = engine.tiles.filter { !it.isStartTile && it.state == TileState.ACTIVE }
        assertTrue("Loop 2 beat tiles should spawn into lead-in", loop2Tiles.isNotEmpty())
        assertTrue(
            "All loop 2 tiles must enter above top edge (bottomY <= 0f) even with -150ms offset, got ${loop2Tiles.map { it.bottomY }}",
            loop2Tiles.all { it.bottomY <= 0.001f },
        )

        // Verify tiles glide downward smoothly and activateStandbyAndStart is used when audioClock reaches 0
        var prevBottomY = loop2Tiles.first().bottomY
        for (tick in 0 until 150) {
            engine.update(0.016f)
            val tracked = engine.tiles.firstOrNull { !it.isStartTile && it.beatTimeSec == 0.25f && it.state == TileState.ACTIVE }
            if (tracked != null) {
                assertTrue("Tile must glide downward smoothly without jumping upward", tracked.bottomY >= prevBottomY - 0.0001f)
                prevBottomY = tracked.bottomY
            }
            if (clock.activateStandbyCount > 0) break
        }

        assertEquals("activateStandbyAndStart must be called for loop 2", 1, clock.activateStandbyCount)
        assertEquals("No synchronous prepare() on loop", 1, clock.prepareCount)
    }

    @Test
    fun trailingTileAdvancesAndLoopsWhenAudioCompletesWithPositiveBluetoothOffset() {
        val btTrack = Track(
            id = "bt_offset_test",
            title = "BT Offset",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.50f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/bt_offset.flac",
            durationSec = 1.00f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.30f, lane = 0),
                TimedBeatNote(timeSec = 0.98f, lane = 2),
            ),
        )

        val clock = FakeAudioClockController(mapOf("/tmp/bt_offset.flac" to 1.00f))
        val engine = GameEngine(
            track = btTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioOffsetMs = 135,
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(tracks = listOf(btTrack), startInEndless = true),
        )
        tapStartTile(engine, pointerId = 1L)

        var firstTapped = false
        var trailingTapped = false
        var sawBottomYAfterAudioComplete = false
        var lastTrailingBottomYAfterComplete = Float.NEGATIVE_INFINITY
        var enteredLoopPause = false

        for (tick in 0 until 400) {
            engine.update(0.016f)

            if (!firstTapped) {
                val first = engine.tiles.firstOrNull { !it.isStartTile && it.beatTimeSec == 0.30f && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
                if (first != null) {
                    engine.onPointerDown(2L, (first.lane + 0.5f) / GameEngine.LANE_COUNT, (first.topY + first.bottomY) * 0.5f)
                    engine.onPointerUp(2L)
                    firstTapped = true
                }
            }

            val trailing = engine.tiles.firstOrNull { !it.isStartTile && it.beatTimeSec == 0.98f && it.state == TileState.ACTIVE }
            if (clock.hasCompleted && trailing != null && !trailingTapped) {
                if (lastTrailingBottomYAfterComplete > Float.NEGATIVE_INFINITY && trailing.bottomY > lastTrailingBottomYAfterComplete + 0.0001f) {
                    sawBottomYAfterAudioComplete = true
                }
                lastTrailingBottomYAfterComplete = trailing.bottomY

                if (trailing.bottomY >= GameEngine.HIT_ZONE_Y - 0.02f) {
                    engine.onPointerDown(3L, (trailing.lane + 0.5f) / GameEngine.LANE_COUNT, (trailing.topY + trailing.bottomY) * 0.5f)
                    engine.onPointerUp(3L)
                    assertEquals(TileState.HIT, trailing.state)
                    trailingTapped = true
                }
            }

            if (engine.lap == 2 && engine.loopTransitionRemainingSec > 0f) {
                enteredLoopPause = true
                break
            }
        }

        assertTrue("First beat tile must be hit", firstTapped)
        assertTrue("FakeAudioClockController must reach hasCompleted", clock.hasCompleted)
        assertTrue("Trailing tile must keep falling after clock freezes at hasCompleted", sawBottomYAfterAudioComplete)
        assertTrue("Trailing tile must reach HIT_ZONE_Y and be hit cleanly", trailingTapped)
        assertTrue("Loop transition must trigger without hanging", enteredLoopPause)
        assertEquals(GamePhase.PLAYING, engine.phase)
    }

    @Test
    fun hostPause_pausesPlayingGame() {
        val holdTrack = Track(
            id = "host_pause_test",
            title = "Host Pause",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/host_pause.flac",
            durationSec = 3.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.40f, durationSec = 1.20f, lane = 1),
            ),
        )
        val clock = FakeAudioClockController(mapOf("/tmp/host_pause.flac" to 3.0f))
        val engine = GameEngine(
            track = holdTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
        )
        tapStartTile(engine, pointerId = 1L)
        assertEquals(GamePhase.PLAYING, engine.phase)

        var holdTile: Tile? = null
        for (tick in 0 until 240) {
            engine.update(0.016f)
            val candidate = engine.tiles.firstOrNull {
                !it.isStartTile && it.isLong && it.state == TileState.ACTIVE && it.bottomY >= 0.72f
            }
            if (clock.isPlaying && candidate != null) {
                val tapY = (candidate.bottomY - 0.03f).coerceIn(candidate.topY, candidate.bottomY)
                engine.onPointerDown(2L, (candidate.lane + 0.5f) / GameEngine.LANE_COUNT, tapY)
                holdTile = candidate
                break
            }
        }

        val activeHold = holdTile!!
        assertTrue("Audio clock should be playing before host pause", clock.isPlaying)
        assertEquals(TileState.HOLDING, activeHold.state)
        assertEquals(2L, activeHold.holdingPointerId)

        engine.onHostPaused()

        assertEquals(GamePhase.PAUSED, engine.phase)
        assertFalse(clock.isPlaying)
        assertTrue("AudioClockController.pause() must be called", clock.pauseCount >= 1)
        assertEquals(TileState.HIT, activeHold.state)
        assertTrue(
            "All tiles must have cleared pointer state on pause",
            engine.tiles.all { it.holdingPointerId == -1L && it.holdingPointerX == -1f && it.offTrackSec == 0f },
        )
    }

    @Test
    fun hostPause_ignoredInReadyAndGameOver() {
        val engine = createEngine()
        assertEquals(GamePhase.READY, engine.phase)
        engine.onHostPaused()
        assertEquals(GamePhase.READY, engine.phase)

        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(1L, (startTile.lane + 0.5f) / GameEngine.LANE_COUNT, (startTile.topY + startTile.bottomY) * 0.5f)
        assertEquals(GamePhase.PLAYING, engine.phase)

        val wrongLane = (startTile.lane + 1) % GameEngine.LANE_COUNT
        engine.onPointerDown(2L, (wrongLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)
        assertEquals(GamePhase.GAME_OVER, engine.phase)

        engine.onHostPaused()
        assertEquals(GamePhase.GAME_OVER, engine.phase)
    }

    @Test
    fun audioErrorAndDisposeGuardsWorkCleanly() {
        val track = Track(
            id = "err_test",
            title = "Err",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/err.flac",
            durationSec = 2.0f,
            timedNotes = listOf(TimedBeatNote(timeSec = 0.5f, lane = 0)),
        )
        val clock = FakeAudioClockController(mapOf("/tmp/err.flac" to 2.0f))
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(tracks = listOf(track), startInEndless = true),
        )

        assertNull(engine.audioError)
        clock.emitError("Ошибка декодера")
        assertEquals("Ошибка декодера", engine.audioError)
        engine.dismissAudioError()
        assertNull(engine.audioError)

        assertFalse(engine.isDisposed)
        engine.dispose()
        assertTrue(engine.isDisposed)
        val tickBefore = engine.frameTick
        engine.update(0.016f)
        assertEquals(tickBefore, engine.frameTick)
    }

    @Test
    fun hostPauseAndResumeDuringCustomAudioLeadInDoesNotResumeAudioClockPrematurely() {
        val track = Track(
            id = "leadin_pause_test",
            title = "Lead-In Pause",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/leadin_pause.flac",
            durationSec = 2.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.50f, lane = 1),
            ),
        )
        val clock = FakeAudioClockController(mapOf("/tmp/leadin_pause.flac" to 2.0f))
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(tracks = listOf(track), startInEndless = true),
        )

        tapStartTile(engine, pointerId = 1L)
        assertEquals(GamePhase.PLAYING, engine.phase)
        engine.update(0.016f)
        assertEquals("Audio must not have started during lead-in", 0, clock.startCount)
        assertFalse(clock.isPlaying)

        engine.onHostPaused()
        assertEquals(GamePhase.PAUSED, engine.phase)
        assertEquals(1, clock.pauseCount)

        engine.resume()
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals("AudioClockController.resume() must NOT be called during lead-in (!audioStarted)", 0, clock.resumeCount)
        assertFalse(clock.isPlaying)

        // Advance past lead-in and confirm normal start still fires once
        for (tick in 0 until 200) {
            engine.update(0.016f)
            if (clock.startCount > 0) break
        }
        assertEquals(1, clock.startCount)
        assertTrue(clock.isPlaying)
        assertEquals(0, clock.resumeCount)
    }

    @Test
    fun hostPauseAndResumeDuringLoopTransitionPauseDoesNotResumeAudioClockPrematurely() {
        val track = Track(
            id = "loop_pause_test",
            title = "Loop Pause",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.50f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/loop_pause.flac",
            durationSec = 1.20f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.25f, lane = 1),
            ),
        )
        val clock = FakeAudioClockController(mapOf("/tmp/loop_pause.flac" to 1.20f))
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(tracks = listOf(track), startInEndless = true),
        )

        tapStartTile(engine, pointerId = 1L)

        var nextPtr = 2L
        var enteredTransition = false
        for (tick in 0 until 350) {
            engine.update(0.016f)
            val due = engine.tiles.filter { !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            for (t in due) {
                engine.onPointerDown(nextPtr, (t.lane + 0.5f) / GameEngine.LANE_COUNT, (t.topY + t.bottomY) * 0.5f)
                engine.onPointerUp(nextPtr++)
            }
            if (engine.lap == 2 && engine.loopTransitionRemainingSec > 0f) {
                enteredTransition = true
                break
            }
        }

        assertTrue("Expected loop transition pause to begin", enteredTransition)
        assertTrue(engine.loopTransitionRemainingSec > 0f)
        assertEquals(0, clock.resumeCount)

        engine.onHostPaused()
        assertEquals(GamePhase.PAUSED, engine.phase)
        assertFalse(clock.isPlaying)

        engine.resume()
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertTrue(engine.loopTransitionRemainingSec > 0f)
        assertEquals("AudioClockController.resume() must NOT be called while loopTransitionRemainingSec > 0f", 0, clock.resumeCount)
        assertFalse(clock.isPlaying)

        // Finish transition pause and lead-in, confirming standby activation works cleanly
        for (tick in 0 until 300) {
            engine.update(0.016f)
            if (clock.activateStandbyCount > 0) break
        }
        assertEquals(1, clock.activateStandbyCount)
        assertEquals(0, clock.resumeCount)
    }

    @Test
    fun effectsSystemParticlePoolWraparoundCapsActiveCountAndRecyclesCleanly() {
        val effects = EffectsSystem()
        val random = Random(12345)

        effects.spawnParticles(
            lane = 1,
            centerY = 0.78f,
            count = 180,
            accent = true,
            gold = false,
            random = random,
        )
        effects.spawnParticles(
            lane = 2,
            centerY = 0.78f,
            count = 160,
            accent = false,
            gold = true,
            random = random,
        )

        val activeAfterBurst = effects.particlePool.count { it.active }
        assertTrue("Active particle count ($activeAfterBurst) must not exceed pool capacity", activeAfterBurst <= EffectsSystem.PARTICLE_POOL_SIZE)
        assertEquals(EffectsSystem.PARTICLE_POOL_SIZE, activeAfterBurst)
        assertEquals(activeAfterBurst, effects.activeParticlesSnapshot().size)
        assertTrue(effects.particlePool.all { it.active && it.life == 1f && it.radiusDp > 0f })

        effects.update(dt = 0.016f, isFever = true, isPlaying = true)
        effects.spawnParticles(
            lane = 0,
            centerY = 0.78f,
            count = 100,
            accent = true,
            random = random,
        )
        val activeAfterSecondBurst = effects.particlePool.count { it.active }
        assertTrue(activeAfterSecondBurst <= EffectsSystem.PARTICLE_POOL_SIZE)

        repeat(40) {
            effects.update(dt = 0.03f, isFever = false, isPlaying = true)
        }
        assertEquals(0, effects.particlePool.count { it.active })
    }

    @Test
    fun softHitboxGraceMarginCatchesSlightlyBelowTileEdgeWithoutWrongTap() {
        val synth = PianoSynth().apply { isMuted = true }
        val track = Track(
            id = "grace_test",
            title = "Grace",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.10f,
            notes = emptyList(),
            audioFilePath = "/tmp/grace.mp3",
            durationSec = 3.0f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 0.50f, lane = 2),
            ),
        )
        val clock = FakeAudioClockController(mapOf("/tmp/grace.mp3" to 3.0f))
        val engine = GameEngine(
            track = track,
            synth = synth,
            audioPlayer = clock,
        )
        tapStartTile(engine, pointerId = 1L)

        var hitNote = false
        for (tick in 0 until 200) {
            engine.update(0.016f)
            val noteTile = engine.tiles.firstOrNull { !it.isStartTile && it.state == TileState.ACTIVE }
            if (noteTile != null && noteTile.bottomY >= 0.68f) {
                // Tap 0.095f BELOW the tile's bottom edge (outside old 0.075f padding, inside soft grace)
                val belowEdgeY = (noteTile.bottomY + 0.095f).coerceAtMost(0.98f)
                engine.onPointerDown(2L, (noteTile.lane + 0.5f) / GameEngine.LANE_COUNT, belowEdgeY)
                assertEquals(TileState.HIT, noteTile.state)
                assertEquals(GamePhase.PLAYING, engine.phase)
                hitNote = true
                break
            }
        }
        assertTrue("Expected tap slightly below bottom edge to hit cleanly", hitNote)
    }

    @Test
    fun atomicResetClearsGameOverReasonScoreAndRestoresStartTileImmediately() {
        val engine = createEngine()
        tapStartTile(engine, pointerId = 1L)
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertTrue(engine.score > 0)

        val startTile = engine.tiles.first { it.isStartTile }
        val wrongLane = (startTile.lane + 1) % GameEngine.LANE_COUNT
        engine.onPointerDown(2L, (wrongLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)

        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertEquals(GameOverReason.WRONG_TAP, engine.gameOverReason)
        assertTrue(engine.score > 0)
        assertTrue(engine.maxCombo > 0)

        // Pressing "Сыграть ещё раз" invokes engine.reset() atomically
        engine.reset()

        assertEquals(GamePhase.READY, engine.phase)
        assertNull(engine.gameOverReason)
        assertEquals(0, engine.score)
        assertEquals(0, engine.combo)
        assertEquals(0, engine.maxCombo)
        assertEquals(0, engine.totalHits)
        assertEquals(TrackRank.NONE, engine.achievedRank)
        assertFalse(engine.isNewRecord)
        assertNull(engine.speedBannerText)
        assertEquals(1, engine.tiles.count { it.isStartTile && it.state == TileState.ACTIVE })
    }

    @Test
    fun longTenPlusMinuteSessionMaintainsExactNoteCountZeroDesyncAndFixedOneXAudio() {
        // 12 minutes (720s), 1200 notes spaced every 0.58s starting at 1.0s (last note at 696.42s)
        val totalNotes = 1200
        val notes = List(totalNotes) { idx ->
            TimedBeatNote(
                timeSec = 1.0f + idx * 0.58f,
                durationSec = 0f,
                lane = idx % GameEngine.LANE_COUNT,
            )
        }
        val durationSec = 720.0f
        val longTrack = Track(
            id = "long_12min",
            title = "12 Min Session",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.74f,
            maxSpeed = 1.80f,
            speedStepPerLap = 0.08f,
            notes = emptyList(),
            audioFilePath = "/tmp/long_12min.mp3",
            durationSec = durationSec,
            timedNotes = notes,
        )

        val clock = FakeAudioClockController(mapOf("/tmp/long_12min.mp3" to durationSec))
        val engine = GameEngine(
            track = longTrack,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
        )
        tapStartTile(engine, pointerId = 1L)

        var hitCount = 0
        var maxTimingDesyncAtHitZoneSec = 0f
        val dt = 0.02f // 50 FPS fixed simulation step -> ~36,200 frames for >12 minutes
        var nextPtr = 2L
        var speedChangesDone = 0

        for (step in 0 until 38_000) {
            if (engine.phase == GamePhase.GAME_OVER || engine.lap >= 2 || engine.loopTransitionRemainingSec > 0f) break
            engine.update(dt)

            // Dynamically alter Highway Speed several times mid-song without touching audio 1.0x
            when (step) {
                5_000 -> { engine.setHighwaySpeedMultiplier(1.6f); speedChangesDone++ }
                12_000 -> { engine.setHighwaySpeedMultiplier(1.1f); speedChangesDone++ }
                20_000 -> { engine.setHighwaySpeedMultiplier(2.0f); speedChangesDone++ }
                28_000 -> { engine.setHighwaySpeedMultiplier(1.4f); speedChangesDone++ }
            }

            // Hit any active beat tile as it crosses HIT_ZONE_Y
            for (i in engine.tiles.indices) {
                val tile = engine.tiles[i]
                if (!tile.isStartTile && tile.state == TileState.ACTIVE && tile.bottomY >= GameEngine.HIT_ZONE_Y) {
                    val timingErr = kotlin.math.abs(engine.currentSongTimeSec - tile.beatTimeSec)
                    if (timingErr > maxTimingDesyncAtHitZoneSec) {
                        maxTimingDesyncAtHitZoneSec = timingErr
                    }
                    engine.onPointerDown(
                        nextPtr,
                        (tile.lane + 0.5f) / GameEngine.LANE_COUNT,
                        GameEngine.HIT_ZONE_Y,
                    )
                    engine.onPointerUp(nextPtr++)
                    hitCount++
                }
            }
        }

        assertEquals(4, speedChangesDone)
        assertEquals("Every note in the 12-minute track must spawn & hit cleanly", totalNotes, hitCount)
        assertTrue(
            "Audio playback must remain locked at 1.0x despite HighwaySpeed changes: ${clock.speedHistory}",
            clock.speedHistory.all { it == 1.0f },
        )
        assertTrue(
            "Timing desync at HIT_ZONE_Y must not accumulate (< 1 frame = 0.025s), got $maxTimingDesyncAtHitZoneSec",
            maxTimingDesyncAtHitZoneSec <= 0.025f,
        )
        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertNull(engine.gameOverReason)
        assertTrue(engine.canContinueEndless)
        engine.continueInEndlessMode()
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertTrue(engine.isEndlessMode)
    }
}
