package com.keyfall.app.game

import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.ui.AppUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

class V22GameplayPolishTest {

    private class FakeAudioClockController(
        private val durationSec: Float = 4.0f,
    ) : AudioClockController {
        override var isPlaying: Boolean = false
            private set
        override var hasCompleted: Boolean = false

        var currentTimeSec: Float = 0f
        var startCount: Int = 0
        var pauseCount: Int = 0
        var resumeCount: Int = 0

        override fun prepare(filePath: String, muted: Boolean) {
            currentTimeSec = 0f
            isPlaying = false
            hasCompleted = false
        }

        override fun start(speed: Float) {
            startCount++
            currentTimeSec = 0f
            isPlaying = true
            hasCompleted = false
        }

        override fun setPlaybackSpeed(speed: Float) = Unit

        override fun pause() {
            pauseCount++
            isPlaying = false
        }

        override fun resume() {
            resumeCount++
            isPlaying = true
        }

        override fun stopAndReset() {
            currentTimeSec = 0f
            isPlaying = false
            hasCompleted = false
        }

        override fun pollSmoothTimeSec(dt: Float): Float {
            if (isPlaying && !hasCompleted) {
                currentTimeSec += dt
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
        override fun setErrorListener(listener: ((String) -> Unit)?) = Unit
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

    private fun readLastHitTickNs(synth: PianoSynth): Long {
        val field = PianoSynth::class.java.getDeclaredField("lastHitTickNs")
        field.isAccessible = true
        return (field.get(synth) as AtomicLong).get()
    }

    private fun makeAudioTrack(notes: List<TimedBeatNote>, durationSec: Float = 4.0f): Track = Track(
        id = "v22_audio",
        title = "V22 Audio",
        composer = "Test",
        difficulty = Difficulty.MEDIUM,
        baseSpeed = 0.64f,
        maxSpeed = 1.40f,
        speedStepPerLap = 0.10f,
        notes = emptyList(),
        audioFilePath = "/tmp/v22_audio.flac",
        durationSec = durationSec,
        timedNotes = notes,
    )

    @Test
    fun resumeWithCountdownFreezesTilesAndAudioUntilTimerExpires() {
        val clock = FakeAudioClockController(durationSec = 5.0f)
        val track = makeAudioTrack(
            notes = listOf(
                TimedBeatNote(timeSec = 2.0f, durationSec = 0f, lane = 1),
                TimedBeatNote(timeSec = 3.2f, durationSec = 0f, lane = 2),
            ),
            durationSec = 5.0f,
        )
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
        )
        tapStartTile(engine)

        // Run until audio playback starts and at least one beat tile is on screen.
        repeat(60) {
            engine.update(0.05f)
        }
        assertTrue("Expected custom audio to have started", clock.startCount == 1 && clock.isPlaying)

        engine.pause()
        assertEquals(GamePhase.PAUSED, engine.phase)
        assertEquals(1, clock.pauseCount)
        assertEquals(0, clock.resumeCount)

        val frozenSongTime = engine.currentSongTimeSec
        val frozenPositions = engine.tiles.associate { it.id to it.topY }
        assertTrue("Expected active beat tiles to snapshot", frozenPositions.isNotEmpty())

        engine.resumeWithCountdown(durationSec = 1.8f)
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals(1.8f, engine.resumeCountdownSec, 0.001f)
        assertEquals(3, engine.resumeCountdownStep)
        assertEquals(0, clock.resumeCount)

        // Step through 3 -> 2 -> 1 while tiles and audio clock stay completely frozen.
        repeat(13) { engine.update(0.05f) } // ~0.65s elapsed -> ~1.15s left -> step 2
        assertEquals(2, engine.resumeCountdownStep)
        assertEquals(0, clock.resumeCount)
        assertEquals(frozenSongTime, engine.currentSongTimeSec, 0.0001f)
        engine.tiles.forEach { assertEquals(frozenPositions[it.id]!!, it.topY, 0.0001f) }

        repeat(12) { engine.update(0.05f) } // ~1.25s elapsed -> ~0.55s left -> step 1
        assertEquals(1, engine.resumeCountdownStep)
        assertEquals(0, clock.resumeCount)
        assertEquals(frozenSongTime, engine.currentSongTimeSec, 0.0001f)
        engine.tiles.forEach { assertEquals(frozenPositions[it.id]!!, it.topY, 0.0001f) }

        // Tapping an empty lane during countdown must be ignored (no WRONG_TAP game over).
        engine.onPointerDown(99L, 0.125f, 0.85f)
        assertEquals(GamePhase.PLAYING, engine.phase)

        // Finish remaining countdown -> audioPlayer.resume() fires once.
        repeat(13) { engine.update(0.05f) }
        assertEquals(0f, engine.resumeCountdownSec, 0.0001f)
        assertEquals(0, engine.resumeCountdownStep)
        assertEquals(1, clock.resumeCount)

        // Subsequent frame resumes tile movement and audio clock.
        engine.update(0.05f)
        assertTrue(engine.currentSongTimeSec > frozenSongTime)
        val moved = engine.tiles.any { tile ->
            val before = frozenPositions[tile.id]
            before != null && tile.topY > before
        }
        assertTrue("Expected tiles to move once countdown completed", moved)

        // Pausing during an active countdown cancels it cleanly; resume() remains instant.
        engine.pause()
        engine.resumeWithCountdown(1.8f)
        assertTrue(engine.resumeCountdownSec > 0f)
        engine.pause()
        assertEquals(GamePhase.PAUSED, engine.phase)
        assertEquals(0f, engine.resumeCountdownSec, 0.0001f)

        engine.resume()
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals(0f, engine.resumeCountdownSec, 0.0001f)
        assertEquals(2, clock.resumeCount)
    }

    @Test
    fun fingerHandoffTransfersHoldToSecondFingerAndHandlesEarlySecondLift() {
        val clock = FakeAudioClockController(durationSec = 4.0f)
        val track = makeAudioTrack(
            notes = listOf(
                TimedBeatNote(timeSec = 0.50f, durationSec = 1.40f, lane = 1),
            ),
            durationSec = 4.0f,
        )
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
        )
        tapStartTile(engine)

        var holdTile: Tile? = null
        for (i in 0 until 200) {
            engine.update(0.016f)
            val candidate = engine.tiles.firstOrNull { !it.isStartTile && it.isLong && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            if (candidate != null) {
                holdTile = candidate
                val tapY = (candidate.bottomY - 0.04f).coerceIn(candidate.topY, candidate.bottomY)
                engine.onPointerDown(1L, (1 + 0.5f) / GameEngine.LANE_COUNT, tapY)
                break
            }
        }
        val activeHold = holdTile!!
        assertEquals(TileState.HOLDING, activeHold.state)
        assertEquals(1L, activeHold.holdingPointerId)

        // Second finger lands in active holding tile zone, then first finger lifts -> seamless handoff!
        val holdMidY = ((activeHold.topY + activeHold.bottomY) * 0.5f).coerceIn(activeHold.topY, activeHold.bottomY)
        engine.onPointerDown(2L, (1 + 0.5f) / GameEngine.LANE_COUNT, holdMidY)
        assertEquals(TileState.HOLDING, activeHold.state)
        assertEquals(GamePhase.PLAYING, engine.phase)

        engine.onPointerMove(2L, 0.39f, holdMidY)
        engine.onPointerUp(1L)

        assertEquals(TileState.HOLDING, activeHold.state)
        assertEquals(2L, activeHold.holdingPointerId)
        assertEquals(0.39f, activeHold.holdingPointerX, 0.001f)

        // Advance briefly, then test lifting finger 3 BEFORE finger 2 leaves finger 2 holding.
        engine.update(0.05f)
        engine.onPointerDown(3L, (1 + 0.5f) / GameEngine.LANE_COUNT, holdMidY)
        engine.onPointerUp(3L)
        assertEquals(TileState.HOLDING, activeHold.state)
        assertEquals(2L, activeHold.holdingPointerId)

        // Releasing final finger early (< 0.72f) ends hold and displays "РАНО".
        assertTrue(activeHold.holdProgress < 0.72f)
        engine.onPointerUp(2L)
        assertEquals(TileState.HIT, activeHold.state)
        assertTrue(
            "Expected РАНО label on early release after handoff, got ${engine.floatingLabels.map { it.text }}",
            engine.floatingLabels.any { it.text == "РАНО" },
        )
    }

    @Test
    fun earlyReleaseHintAppearsOnlyForPlayerAbortOrOffTrackBreak() {
        val synth = PianoSynth().apply { isMuted = true }
        val rng = Random(42)

        // 1. Slant off-track break before 0.72f -> shows "РАНО".
        val slantTile = Tile(
            id = 10L,
            lane = 0,
            topY = 0.2f,
            height = 0.6f,
            midiNote = 60,
            isLong = true,
            state = TileState.HOLDING,
            holdProgress = 0.30f,
            holdingPointerId = 1L,
            holdingPointerX = 0.90f, // far off track from lane 0
            holdPath = listOf(HoldNode(0f, 0), HoldNode(1f, 3)),
        )
        val slantEffects = EffectsSystem()
        val broke = HoldTracker.updateHoldingTile(
            tile = slantTile,
            targetProgress = 0.32f,
            dt = GameEngine.SLANT_OFF_TRACK_GRACE_SEC + 0.05f,
            scoreKeeper = ScoreKeeper(),
            effects = slantEffects,
            synth = synth,
            random = rng,
        )
        assertTrue(broke)
        assertTrue(slantEffects.floatingLabels.any { it.text == "РАНО" })

        // 2. Direct finishHoldTile with default showEarlyReleaseHint=false -> no "РАНО".
        val pauseEffects = EffectsSystem()
        val pauseTile = Tile(
            id = 11L,
            lane = 1,
            topY = 0.3f,
            height = 0.5f,
            midiNote = 62,
            isLong = true,
            state = TileState.HOLDING,
            holdProgress = 0.25f,
        )
        HoldTracker.finishHoldTile(
            tile = pauseTile,
            fullBonus = false,
            synth = synth,
            scoreKeeper = ScoreKeeper(),
            effects = pauseEffects,
            random = rng,
        )
        assertTrue(pauseEffects.floatingLabels.none { it.text == "РАНО" })

        // 3. Engine pause during early hold must NOT show "РАНО".
        val track = makeAudioTrack(
            notes = listOf(TimedBeatNote(timeSec = 0.40f, durationSec = 1.40f, lane = 2)),
            durationSec = 3.0f,
        )
        val engine = GameEngine(track = track, synth = synth, audioPlayer = FakeAudioClockController(3.0f))
        tapStartTile(engine)
        for (i in 0 until 200) {
            engine.update(0.016f)
            val candidate = engine.tiles.firstOrNull { !it.isStartTile && it.isLong && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            if (candidate != null) {
                val tapY = (candidate.bottomY - 0.03f).coerceIn(candidate.topY, candidate.bottomY)
                engine.onPointerDown(1L, (2 + 0.5f) / GameEngine.LANE_COUNT, tapY)
                assertEquals(TileState.HOLDING, candidate.state)
                break
            }
        }
        engine.pause()
        assertTrue("Pause must not emit РАНО hint", engine.floatingLabels.none { it.text == "РАНО" })
    }

    @Test
    fun hitSoundsEnabledControlsPlayHitTickCalls() {
        val track = makeAudioTrack(
            notes = listOf(TimedBeatNote(timeSec = 0.30f, durationSec = 0f, lane = 0)),
            durationSec = 2.0f,
        )

        // Disabled -> playHitTick must never be invoked.
        val synthMutedHits = PianoSynth().apply { isMuted = false }
        val engineOff = GameEngine(
            track = track,
            synth = synthMutedHits,
            audioPlayer = FakeAudioClockController(2.0f),
        )
        engineOff.setHitSoundsEnabled(false)
        assertFalse(engineOff.hitSoundsEnabled)
        tapStartTile(engineOff)
        for (i in 0 until 200) {
            engineOff.update(0.016f)
            val beat = engineOff.tiles.firstOrNull { !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            if (beat != null) {
                engineOff.onPointerDown(2L, (beat.lane + 0.5f) / GameEngine.LANE_COUNT, (beat.topY + beat.bottomY) * 0.5f)
                break
            }
        }
        assertEquals(0L, readLastHitTickNs(synthMutedHits))

        // Enabled (default) -> playHitTick must be invoked.
        val synthActiveHits = PianoSynth().apply { isMuted = false }
        val engineOn = GameEngine(
            track = track,
            synth = synthActiveHits,
            audioPlayer = FakeAudioClockController(2.0f),
        )
        assertTrue(engineOn.hitSoundsEnabled)
        tapStartTile(engineOn)
        for (i in 0 until 200) {
            engineOn.update(0.016f)
            val beat = engineOn.tiles.firstOrNull { !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.72f }
            if (beat != null) {
                engineOn.onPointerDown(2L, (beat.lane + 0.5f) / GameEngine.LANE_COUNT, (beat.topY + beat.bottomY) * 0.5f)
                break
            }
        }
        assertTrue("Expected synth.playHitTick to fire when hitSoundsEnabled=true", readLastHitTickNs(synthActiveHits) > 0L)
    }

    @Test
    fun reduceMotionZeroesHighwayTiltPitchAndCameraShakeAndUiStateDefaults() {
        val state = AppUiState()
        assertTrue(state.hitSoundsEnabled)
        assertFalse(state.reduceMotion)

        val engine = GameEngine(
            track = TrackLibrary.tracks.first(),
            synth = PianoSynth().apply { isMuted = true },
        )

        // First verify motion effects actually produce non-zero values when reduceMotion is false.
        engine.effects.triggerCameraShake(amplitudeDp = 3.5f, durationSec = 0.25f)
        engine.effects.update(dt = 0.016f, isFever = false, isPlaying = true)
        engine.effects.updateAudioReactivity(
            rawBass = 0.95f,
            rawMid = 0.6f,
            rawHigh = 0.4f,
            targetDrop = 1.0f,
            dt = 0.05f,
            isPlaying = true,
        )
        assertTrue(engine.effects.highwayPitchDeg > 0f)
        assertTrue(engine.cameraShakeOffsetXDp != 0f || engine.cameraShakeOffsetYDp != 0f)

        // Enabling reduceMotion immediately zeroes all motion state and suppresses future triggers/updates.
        engine.setReduceMotion(true)
        assertTrue(engine.reduceMotion)
        assertEquals(0f, engine.effects.highwayTiltDeg, 0f)
        assertEquals(0f, engine.effects.highwayPitchDeg, 0f)
        assertEquals(0f, engine.cameraShakeOffsetXDp, 0f)
        assertEquals(0f, engine.cameraShakeOffsetYDp, 0f)
        assertEquals(0f, engine.screenShake, 0f)

        engine.effects.triggerCameraShake(amplitudeDp = 4.0f, durationSec = 0.30f)
        engine.effects.update(dt = 0.016f, isFever = true, isPlaying = true)
        engine.effects.updateAudioReactivity(
            rawBass = 1.0f,
            rawMid = 0.9f,
            rawHigh = 0.8f,
            targetDrop = 1.0f,
            dt = 0.05f,
            isPlaying = true,
        )
        assertEquals(0f, engine.effects.highwayTiltDeg, 0f)
        assertEquals(0f, engine.effects.highwayPitchDeg, 0f)
        assertEquals(0f, engine.cameraShakeOffsetXDp, 0f)
        assertEquals(0f, engine.cameraShakeOffsetYDp, 0f)
        assertEquals(0f, engine.screenShake, 0f)

        // reduceMotion persists across reset().
        engine.reset()
        assertTrue(engine.reduceMotion)
        assertTrue(engine.effects.reduceMotion)
    }
}
