package com.keyfall.app.game

import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PracticeModeAndAutoplayTest {

    private class FakePracticeAudioClock(
        private val durationSec: Float,
    ) : AudioClockController {
        override var isPlaying: Boolean = false
            private set
        override var hasCompleted: Boolean = false

        var currentTimeSec: Float = 0f
        var currentRate: Float = 1.0f
        val seekHistory = mutableListOf<Float>()
        val speedHistory = mutableListOf<Float>()
        var startCount: Int = 0
        var pauseCount: Int = 0

        override fun prepare(filePath: String, muted: Boolean) {
            currentTimeSec = 0f
            currentRate = 1.0f
            isPlaying = false
            hasCompleted = false
        }

        override fun start(speed: Float) {
            startCount++
            currentRate = speed.coerceIn(0.5f, 1.5f)
            speedHistory.add(currentRate)
            currentTimeSec = 0f
            isPlaying = true
            hasCompleted = false
        }

        override fun setPlaybackSpeed(speed: Float) {
            currentRate = speed.coerceIn(0.5f, 1.5f)
            speedHistory.add(currentRate)
        }

        override fun seekTo(positionSec: Float) {
            val safe = positionSec.coerceAtLeast(0f)
            seekHistory.add(safe)
            currentTimeSec = safe
            hasCompleted = false
        }

        override fun pause() {
            pauseCount++
            isPlaying = false
        }

        override fun resume() {
            isPlaying = true
        }

        override fun stopAndReset() {
            currentTimeSec = 0f
            currentRate = 1.0f
            isPlaying = false
            hasCompleted = false
        }

        override fun pollSmoothTimeSec(dt: Float): Float {
            if (isPlaying && !hasCompleted) {
                currentTimeSec += dt * currentRate
                if (currentTimeSec >= durationSec) {
                    currentTimeSec = durationSec
                    hasCompleted = true
                    isPlaying = false
                }
            }
            return currentTimeSec
        }

        override fun prepareStandbyAsync(filePath: String, muted: Boolean) = Unit
        override fun activateStandbyAndStart(speed: Float) = start(speed)
        override fun release() {
            isPlaying = false
        }
    }

    private fun tapStartTile(engine: GameEngine, pointerId: Long = 1L) {
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(
            pointerId,
            (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
            (startTile.topY + startTile.bottomY) * 0.5f,
        )
        engine.onPointerUp(pointerId)
    }

    private fun makeAudioTrack(notes: List<TimedBeatNote>, durationSec: Float): Track = Track(
        id = "practice_audio",
        title = "Practice Audio",
        composer = "Test",
        difficulty = Difficulty.MEDIUM,
        baseSpeed = 0.64f,
        maxSpeed = 1.40f,
        speedStepPerLap = 0.10f,
        notes = emptyList(),
        audioFilePath = "/tmp/practice_audio.flac",
        durationSec = durationSec,
        timedNotes = notes,
    )

    @Test
    fun practiceConfigValidationAcceptsValidBoundsAndRejectsInvalidOnes() {
        val defaults = PracticeConfig()
        assertEquals(0f, defaults.startFrac, 0f)
        assertEquals(1f, defaults.endFrac, 0f)
        assertEquals(1.0f, defaults.audioTempoMultiplier, 0f)
        assertFalse(defaults.autoPlay)
        assertTrue(defaults.isFullTrack)

        val custom = PracticeConfig(
            startFrac = 0.80f,
            endFrac = 0.85f,
            audioTempoMultiplier = 0.75f,
            autoPlay = true,
        )
        assertFalse(custom.isFullTrack)
        assertTrue(custom.autoPlay)

        val invalidConfigs = listOf(
            { PracticeConfig(startFrac = -0.1f, endFrac = 0.5f) },
            { PracticeConfig(startFrac = 0.2f, endFrac = 1.1f) },
            { PracticeConfig(startFrac = 0.4f, endFrac = 0.44f) },
            { PracticeConfig(startFrac = 0.6f, endFrac = 0.5f) },
            { PracticeConfig(audioTempoMultiplier = 0.4f) },
            { PracticeConfig(audioTempoMultiplier = 1.6f) },
            { PracticeConfig(startFrac = Float.NaN) },
            { PracticeConfig(audioTempoMultiplier = Float.POSITIVE_INFINITY) },
        )
        invalidConfigs.forEachIndexed { idx, builder ->
            var threw = false
            try {
                builder()
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for invalid config #$idx", threw)
        }
    }

    @Test
    fun audioPracticeModeSeeksToStartLoopsABAt075xAndNeverTriggersGameOverOrFinished() {
        val durationSec = 10.0f
        val track = makeAudioTrack(
            notes = listOf(
                TimedBeatNote(timeSec = 1.0f, lane = 0), // before A (2.5s)
                TimedBeatNote(timeSec = 3.0f, lane = 1), // inside [2.5s..5.5s]
                TimedBeatNote(timeSec = 4.5f, lane = 2), // inside [2.5s..5.5s]
                TimedBeatNote(timeSec = 8.0f, lane = 3), // after B (5.5s)
            ),
            durationSec = durationSec,
        )
        val clock = FakePracticeAudioClock(durationSec)
        var finishedCalls = 0
        var completedCalls = 0
        val config = PracticeConfig(
            startFrac = 0.25f,
            endFrac = 0.55f,
            audioTempoMultiplier = 0.75f,
            autoPlay = false,
        )
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(tracks = listOf(track), practiceConfig = config),
            onGameFinished = { _, _, _ ->
                finishedCalls++
                true
            },
            onTrackCompleted = { completedCalls++ },
        )

        assertTrue(engine.isPracticeMode)
        assertFalse(engine.isAutoPlay)
        assertFalse(engine.isEndlessMode)
        assertEquals(1, engine.practiceLoopCount)
        assertEquals(0.75f, clock.currentRate, 0.001f)
        assertTrue("Expected initial seekTo(2.5s), got ${clock.seekHistory}", clock.seekHistory.any { kotlin.math.abs(it - 2.5f) < 0.01f })
        assertTrue(
            "Notes outside [A..B] window must not spawn",
            engine.tiles.filter { !it.isStartTile }.all { it.beatTimeSec in 2.49f..5.51f },
        )

        tapStartTile(engine)
        // Wrong tap on an empty lane must NOT trigger GameOver in practice mode.
        engine.onPointerDown(99L, 0.125f, 0.85f)
        engine.onPointerUp(99L)
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals(0, finishedCalls)

        // Advance without hitting any notes; verify loop #1 -> #2 -> #3 and banner.
        var sawLoop2Banner = false
        var sawLoop3Banner = false
        for (i in 0 until 600) {
            engine.update(0.04f)
            assertEquals("Practice mode must never trigger GAME_OVER", GamePhase.PLAYING, engine.phase)
            if (engine.practiceLoopCount == 2 && engine.speedBannerText == "ПЕТЛЯ A–B · #2") {
                sawLoop2Banner = true
            }
            if (engine.practiceLoopCount == 3 && engine.speedBannerText == "ПЕТЛЯ A–B · #3") {
                sawLoop3Banner = true
                break
            }
        }

        assertTrue("Expected A-B loop #2 banner", sawLoop2Banner)
        assertTrue("Expected A-B loop #3 banner", sawLoop3Banner)
        assertTrue("Expected loop counter >= 3, got ${engine.practiceLoopCount}", engine.practiceLoopCount >= 3)
        assertTrue("Expected audio tempo locked to 0.75x", clock.speedHistory.all { kotlin.math.abs(it - 0.75f) < 0.001f })
        assertTrue("Expected multiple seekTo(2.5s) calls across loops", clock.seekHistory.count { kotlin.math.abs(it - 2.5f) < 0.01f } >= 3)
        assertEquals(0, finishedCalls)
        assertEquals(0, completedCalls)
    }

    @Test
    fun audioPracticeModeAutoPlayHitsNotesFollowsSlantedHoldAndCompletesHold() {
        val slantPath = listOf(HoldNode(0f, 0), HoldNode(1f, 3))
        val track = makeAudioTrack(
            notes = listOf(
                TimedBeatNote(timeSec = 0.40f, lane = 1),
                TimedBeatNote(timeSec = 0.85f, durationSec = 1.15f, lane = 0, holdPath = slantPath),
                TimedBeatNote(timeSec = 1.30f, lane = 3, isAccompaniment = true),
                TimedBeatNote(timeSec = 2.35f, lane = 0, isChord = true, chordLane = 2),
            ),
            durationSec = 3.0f,
        )
        val clock = FakePracticeAudioClock(3.0f)
        var finishedCalls = 0
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
            launchConfig = GameLaunchConfig(
                tracks = listOf(track),
                practiceConfig = PracticeConfig(
                    startFrac = 0f,
                    endFrac = 1f,
                    audioTempoMultiplier = 0.75f,
                    autoPlay = true,
                ),
            ),
            onGameFinished = { _, _, _ ->
                finishedCalls++
                true
            },
        )

        assertTrue(engine.isAutoPlay)
        tapStartTile(engine)

        var sawPerfectHoldLabel = false
        var slantedHoldCompleted = false
        for (i in 0 until 450) {
            engine.update(0.025f)
            if (engine.floatingLabels.any { it.text.startsWith("PERFECT") }) {
                sawPerfectHoldLabel = true
            }
            if (engine.tiles.any { it.isLong && it.hasSlant && it.state == TileState.HIT && it.holdProgress >= 0.94f }) {
                slantedHoldCompleted = true
            }
            if (engine.practiceLoopCount >= 2) break
        }

        assertEquals(GamePhase.PLAYING, engine.phase)
        assertTrue("Expected slanted hold to complete via autoplay", slantedHoldCompleted)
        assertTrue("Expected PERFECT bonus label from autoplay hold completion", sawPerfectHoldLabel)
        assertEquals("Autoplay must not miss any tiles", 0, engine.missCount)
        assertTrue("Expected autoplay to build score & combo", engine.score > 10 && engine.maxCombo >= 5)
        assertTrue("Expected A-B loop to wrap cleanly at endFrac=1.0", engine.practiceLoopCount >= 2)
        assertEquals(0, finishedCalls)
    }

    @Test
    fun synthPracticeModeSkipsStartNotesUses075xTempoAndLoopsWithoutGameOver() {
        val synthTrack = Track(
            id = "practice_synth",
            title = "Practice Synth",
            composer = "Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.60f,
            maxSpeed = 1.20f,
            speedStepPerLap = 0.12f,
            notes = List(20) { MelodyNote(60 + (it % 8), 1.0f) },
        )
        var finishedCalls = 0
        var completedCalls = 0

        val normalEngine = GameEngine(
            track = synthTrack,
            synth = PianoSynth().apply { isMuted = true },
        )
        val practiceEngine = GameEngine(
            track = synthTrack,
            synth = PianoSynth().apply { isMuted = true },
            launchConfig = GameLaunchConfig(
                tracks = listOf(synthTrack),
                practiceConfig = PracticeConfig(
                    startFrac = 0.25f,
                    endFrac = 0.55f,
                    audioTempoMultiplier = 0.75f,
                    autoPlay = false,
                ),
            ),
            onGameFinished = { _, _, _ ->
                finishedCalls++
                true
            },
            onTrackCompleted = { completedCalls++ },
        )

        assertTrue(practiceEngine.isPracticeMode)
        assertTrue(
            "Expected synth practice speed (${practiceEngine.currentSpeed}) to be slower than normal (${normalEngine.currentSpeed})",
            practiceEngine.currentSpeed < normalEngine.currentSpeed * 0.85f,
        )
        assertEquals(0.25f, practiceEngine.melodyProgress, 0.001f)

        tapStartTile(practiceEngine)
        // Wrong tap in synth practice mode must not end the game.
        practiceEngine.onPointerDown(77L, 0.125f, 0.85f)
        practiceEngine.onPointerUp(77L)
        assertEquals(GamePhase.PLAYING, practiceEngine.phase)

        var sawLoop2 = false
        for (i in 0 until 400) {
            practiceEngine.update(0.05f)
            assertEquals(GamePhase.PLAYING, practiceEngine.phase)
            if (practiceEngine.practiceLoopCount >= 2 && practiceEngine.speedBannerText == "ПЕТЛЯ A–B · #2") {
                sawLoop2 = true
                break
            }
        }

        assertTrue("Expected synth A-B loop #2 with banner", sawLoop2)
        assertEquals(0, finishedCalls)
        assertEquals(0, completedCalls)
    }

    @Test
    fun synthPracticeModeAutoPlayHitsNotesAndLoopsCleanly() {
        val synthTrack = TrackLibrary.tracks.first { !it.isEndless && it.notes.size >= 16 }
        var finishedCalls = 0
        val engine = GameEngine(
            track = synthTrack,
            synth = PianoSynth().apply { isMuted = true },
            launchConfig = GameLaunchConfig(
                tracks = listOf(synthTrack),
                practiceConfig = PracticeConfig(
                    startFrac = 0.20f,
                    endFrac = 0.50f,
                    audioTempoMultiplier = 1.0f,
                    autoPlay = true,
                ),
            ),
            onGameFinished = { _, _, _ ->
                finishedCalls++
                true
            },
        )

        tapStartTile(engine)
        var sawLoop2Banner = false
        for (i in 0 until 2500) {
            engine.update(0.03f)
            if (engine.practiceLoopCount >= 2) {
                sawLoop2Banner = engine.speedBannerText == "ПЕТЛЯ A–B · #2"
                break
            }
        }

        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals("Synth autoplay must not miss tiles", 0, engine.missCount)
        assertTrue("Expected autoplay score & combo", engine.score > 5 && engine.maxCombo >= 4)
        assertTrue("Expected synth autoplay loop wrap (progress=${engine.melodyProgress}, loop=${engine.practiceLoopCount})", engine.practiceLoopCount >= 2)
        assertTrue("Expected synth autoplay loop #2 banner", sawLoop2Banner)
        assertEquals(0, finishedCalls)
    }
}
