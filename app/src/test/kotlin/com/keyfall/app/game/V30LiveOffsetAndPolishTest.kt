package com.keyfall.app.game

import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.ui.AudioOffsetLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V30LiveOffsetAndPolishTest {

    private class FakeAudioClock(
        private val durationSec: Float = 10.0f,
    ) : AudioClockController {
        override var isPlaying: Boolean = false
            private set
        override var hasCompleted: Boolean = false

        var currentTimeSec: Float = 0f
        var startCount: Int = 0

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
            isPlaying = false
        }

        override fun resume() {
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
        override fun release() {
            isPlaying = false
        }
    }

    private fun makeAudioTrack(): Track = Track(
        id = "v30_audio",
        title = "V30 Audio",
        composer = "Test",
        difficulty = Difficulty.MEDIUM,
        baseSpeed = 0.64f,
        maxSpeed = 1.40f,
        speedStepPerLap = 0.10f,
        notes = emptyList(),
        audioFilePath = "/tmp/v30_audio.flac",
        durationSec = 10.0f,
        timedNotes = listOf(
            TimedBeatNote(timeSec = 1.5f, lane = 1),
            TimedBeatNote(timeSec = 3.0f, lane = 2),
        ),
    )

    private fun makeSynthTrack(): Track = Track(
        id = "v30_synth",
        title = "V30 Synth",
        composer = "Test",
        difficulty = Difficulty.EASY,
        baseSpeed = 0.60f,
        maxSpeed = 1.20f,
        speedStepPerLap = 0.10f,
        notes = List(12) { MelodyNote(60 + (it % 5), 1.0f) },
    )

    private fun tapStartTile(engine: GameEngine, pointerId: Long = 1L) {
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(
            pointerId,
            (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
            (startTile.topY + startTile.bottomY) * 0.5f,
        )
        engine.onPointerUp(pointerId)
    }

    @Test
    fun updateAudioOffsetMsClampsToBoundsAndShiftsEffectiveClockImmediately() {
        val track = makeAudioTrack()
        val clock = FakeAudioClock()
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioOffsetMs = 0,
            audioPlayer = clock,
        )

        val baseClock = engine.currentSongTimeSec
        assertEquals(0, engine.currentAudioOffsetMs)

        engine.updateAudioOffsetMs(120)
        assertEquals(120, engine.currentAudioOffsetMs)
        assertEquals(baseClock - 0.120f, engine.currentSongTimeSec, 1e-4f)

        engine.updateAudioOffsetMs(9_999)
        assertEquals(AudioOffsetLimits.MAX_AUDIO_OFFSET_MS, engine.currentAudioOffsetMs)
        assertEquals(
            baseClock - (AudioOffsetLimits.MAX_AUDIO_OFFSET_MS / 1000f),
            engine.currentSongTimeSec,
            1e-4f,
        )

        engine.updateAudioOffsetMs(-9_999)
        assertEquals(AudioOffsetLimits.MIN_AUDIO_OFFSET_MS, engine.currentAudioOffsetMs)
        assertEquals(
            baseClock - (AudioOffsetLimits.MIN_AUDIO_OFFSET_MS / 1000f),
            engine.currentSongTimeSec,
            1e-4f,
        )

        val clampedAtInit = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioOffsetMs = 10_000,
            audioPlayer = FakeAudioClock(),
        )
        assertEquals(AudioOffsetLimits.MAX_AUDIO_OFFSET_MS, clampedAtInit.currentAudioOffsetMs)
    }

    @Test
    fun updateAudioOffsetMsAppliesLiveMidTrackWithoutRestart() {
        val track = makeAudioTrack()
        val clock = FakeAudioClock()
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioOffsetMs = 0,
            audioPlayer = clock,
        )

        tapStartTile(engine)
        // Advance past lead-in so ExoPlayer clock is actively playing.
        for (i in 0 until 80) {
            engine.update(0.03f)
        }
        assertEquals(1, clock.startCount)
        assertEquals(GamePhase.PLAYING, engine.phase)

        val targetTile = engine.tiles.first { !it.isStartTile && it.beatTimeSec == 1.5f }
        val clockBefore = engine.currentSongTimeSec
        val tileTopBefore = targetTile.topY
        val ticksBefore = engine.frameTick

        engine.updateAudioOffsetMs(200)
        assertEquals(200, engine.currentAudioOffsetMs)
        assertTrue("frameTick must advance on offset change", engine.frameTick > ticksBefore)
        assertEquals(clockBefore - 0.200f, engine.currentSongTimeSec, 1e-4f)

        engine.update(0.0f)
        assertEquals(1, clock.startCount)
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertTrue(
            "Positive offset must delay tile visually (move topY upward), before=$tileTopBefore after=${targetTile.topY}",
            targetTile.topY < tileTopBefore - 0.05f,
        )
    }

    @Test
    fun isEligibleForRecordsReflectsPracticeAndAutoplayFlags() {
        val track = makeSynthTrack()
        val synth = PianoSynth().apply { isMuted = true }

        val normal = GameEngine(track = track, synth = synth)
        assertTrue(normal.isEligibleForRecords)

        val chill = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(tracks = listOf(track), chillMode = true),
        )
        assertTrue(chill.isEligibleForRecords)

        val practice = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(
                tracks = listOf(track),
                practiceConfig = PracticeConfig(autoPlay = false),
            ),
        )
        assertFalse(practice.isEligibleForRecords)

        val autoplay = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(
                tracks = listOf(track),
                practiceConfig = PracticeConfig(autoPlay = true),
            ),
        )
        assertFalse(autoplay.isEligibleForRecords)
    }

    @Test
    fun isFullComboAndIsAllPerfectEnforceEligibilityAndZeroMisses() {
        val track = makeSynthTrack()
        val synth = PianoSynth().apply { isMuted = true }

        // 1. Normal run: false before hits, true after clean perfect hit, false after miss
        var normalFinishCalls = 0
        val normal = GameEngine(
            track = track,
            synth = synth,
            onGameFinished = { _, _, _ ->
                normalFinishCalls++
                true
            },
        )
        assertFalse(normal.isFullCombo)
        assertFalse(normal.isAllPerfect)

        tapStartTile(normal)
        assertTrue(normal.isFullCombo)
        assertTrue(normal.isAllPerfect)

        // Wrong tap on empty lane triggers miss & game over
        val emptyLane = (0 until GameEngine.LANE_COUNT).first { lane ->
            normal.tiles.none { it.lane == lane && it.bottomY >= 0.55f }
        }
        normal.onPointerDown(99L, (emptyLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)
        normal.onPointerUp(99L)
        assertEquals(GamePhase.GAME_OVER, normal.phase)
        assertTrue(normal.missCount > 0)
        assertFalse(normal.isFullCombo)
        assertFalse(normal.isAllPerfect)
        assertEquals(1, normalFinishCalls)

        // 2. Chill run: miss invalidates FC/AP without ending the game
        val chill = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(tracks = listOf(track), chillMode = true),
        )
        tapStartTile(chill)
        assertTrue(chill.isFullCombo)
        assertTrue(chill.isAllPerfect)
        val chillEmptyLane = (0 until GameEngine.LANE_COUNT).first { lane ->
            chill.tiles.none { it.lane == lane && it.bottomY >= 0.55f }
        }
        chill.onPointerDown(88L, (chillEmptyLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)
        chill.onPointerUp(88L)
        assertEquals(GamePhase.PLAYING, chill.phase)
        assertEquals(1, chill.missCount)
        assertFalse(chill.isFullCombo)
        assertFalse(chill.isAllPerfect)

        // 3. Practice + Autoplay: even with 0 misses and multiple hits, FC/AP must stay false
        var practiceFinishCalls = 0
        var practiceCompletedCalls = 0
        val autoplay = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(
                tracks = listOf(track),
                practiceConfig = PracticeConfig(autoPlay = true),
            ),
            onGameFinished = { _, _, _ ->
                practiceFinishCalls++
                true
            },
            onTrackCompleted = { practiceCompletedCalls++ },
        )
        tapStartTile(autoplay)
        for (i in 0 until 200) {
            autoplay.update(0.03f)
            if (autoplay.totalHits >= 3) break
        }
        assertTrue("Expected autoplay to land hits", autoplay.totalHits >= 3)
        assertEquals(0, autoplay.missCount)
        assertFalse(autoplay.isEligibleForRecords)
        assertFalse(autoplay.isFullCombo)
        assertFalse(autoplay.isAllPerfect)
        assertEquals(0, practiceFinishCalls)
        assertEquals(0, practiceCompletedCalls)

        // 4. Manual Practice (no autoplay): FC/AP must also stay false
        val manualPractice = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(
                tracks = listOf(track),
                practiceConfig = PracticeConfig(autoPlay = false),
            ),
        )
        tapStartTile(manualPractice)
        assertTrue(manualPractice.totalHits > 0)
        assertEquals(0, manualPractice.missCount)
        assertFalse(manualPractice.isEligibleForRecords)
        assertFalse(manualPractice.isFullCombo)
        assertFalse(manualPractice.isAllPerfect)
    }
}
