package com.keyfall.app.game

import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HitJudgmentAndVisualStateTest {

    private class ManualAudioClock(private val durationSec: Float = 5f) : AudioClockController {
        override var isPlaying: Boolean = false
            private set
        override var hasCompleted: Boolean = false
        var clockSec: Float = 0f

        override fun prepare(filePath: String, muted: Boolean) {
            clockSec = 0f
            isPlaying = false
            hasCompleted = false
        }

        override fun start(speed: Float) {
            clockSec = 0f
            isPlaying = true
            hasCompleted = false
        }

        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun pause() { isPlaying = false }
        override fun resume() { isPlaying = true }
        override fun stopAndReset() {
            clockSec = 0f
            isPlaying = false
            hasCompleted = false
        }

        override fun pollSmoothTimeSec(dt: Float): Float {
            if (clockSec >= durationSec) hasCompleted = true
            return clockSec
        }

        override fun prepareStandbyAsync(filePath: String, muted: Boolean) = Unit
        override fun activateStandbyAndStart(speed: Float) = start(speed)
        override fun setErrorListener(listener: ((String) -> Unit)?) = Unit
        override fun release() { isPlaying = false }
    }

    @Test
    fun classifyHit_respectsNormalAndSniperThresholds() {
        // Normal thresholds: <=45 PERFECT, <=95 GREAT, >95 GOOD
        assertEquals(HitJudgment.PERFECT, ScoreKeeper.classifyHit(0f, sniperActive = false))
        assertEquals(HitJudgment.PERFECT, ScoreKeeper.classifyHit(-45f, sniperActive = false))
        assertEquals(HitJudgment.PERFECT, ScoreKeeper.classifyHit(45f, sniperActive = false))
        assertEquals(HitJudgment.GREAT, ScoreKeeper.classifyHit(-46f, sniperActive = false))
        assertEquals(HitJudgment.GREAT, ScoreKeeper.classifyHit(95f, sniperActive = false))
        assertEquals(HitJudgment.GOOD, ScoreKeeper.classifyHit(-96f, sniperActive = false))
        assertEquals(HitJudgment.GOOD, ScoreKeeper.classifyHit(140f, sniperActive = false))

        // Sniper thresholds: <=28 PERFECT, <=62 GREAT, >62 GOOD
        assertEquals(HitJudgment.PERFECT, ScoreKeeper.classifyHit(28f, sniperActive = true))
        assertEquals(HitJudgment.GREAT, ScoreKeeper.classifyHit(-29f, sniperActive = true))
        assertEquals(HitJudgment.GREAT, ScoreKeeper.classifyHit(62f, sniperActive = true))
        assertEquals(HitJudgment.GOOD, ScoreKeeper.classifyHit(63f, sniperActive = true))

        // Start tile and synthCenterFallback always award PERFECT
        assertEquals(HitJudgment.PERFECT, ScoreKeeper.classifyHit(120f, sniperActive = true, isStartTile = true))
        assertEquals(HitJudgment.PERFECT, ScoreKeeper.classifyHit(120f, sniperActive = false, synthCenterFallback = true))
    }

    @Test
    fun scoreKeeper_tracksGreatAndGoodCountsAndResetsThem() {
        val keeper = ScoreKeeper()
        keeper.registerTapHit(isPerfect = true, countsTowardProgress = true, hitOffsetMs = 10f, judgment = HitJudgment.PERFECT)
        keeper.registerTapHit(isPerfect = false, countsTowardProgress = true, hitOffsetMs = -60f, judgment = HitJudgment.GREAT)
        keeper.registerTapHit(isPerfect = false, countsTowardProgress = true, hitOffsetMs = 110f, judgment = HitJudgment.GOOD)
        keeper.registerChillMiss()

        assertEquals(1, keeper.perfectHits)
        assertEquals(1, keeper.greatHits)
        assertEquals(1, keeper.goodHits)
        assertEquals(3, keeper.totalHits)
        assertEquals(1, keeper.missCount)

        keeper.reset()
        assertEquals(0, keeper.perfectHits)
        assertEquals(0, keeper.greatHits)
        assertEquals(0, keeper.goodHits)
        assertEquals(0, keeper.totalHits)
        assertEquals(0, keeper.missCount)
    }

    @Test
    fun gameEngine_triggersLiveJudgmentPopupWithEarlyLateOffsetAndExpires() {
        val clock = ManualAudioClock()
        val track = Track(
            id = "judgment_popup_test",
            title = "Timing",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.7f,
            maxSpeed = 1.4f,
            speedStepPerLap = 0.1f,
            notes = emptyList(),
            audioFilePath = "/tmp/timing_nonexistent.flac",
            durationSec = 5f,
            timedNotes = listOf(
                TimedBeatNote(timeSec = 1.00f, durationSec = 0f, lane = 1),
                TimedBeatNote(timeSec = 1.60f, durationSec = 0f, lane = 2),
                TimedBeatNote(timeSec = 2.20f, durationSec = 0f, lane = 3),
            ),
        )
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            audioPlayer = clock,
        )

        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(1L, (startTile.lane + 0.5f) / GameEngine.LANE_COUNT, (startTile.topY + startTile.bottomY) * 0.5f)
        // Start tile should not trigger live judgment popup
        assertFalse(engine.effects.activeJudgment.active)

        // Advance past lead-in into audio playback, then jump to 0.94s (-60 ms early for note at 1.00s)
        var guard = 0
        while (engine.currentSongTimeSec < 0.0f && guard < 200) {
            engine.update(0.02f)
            guard++
        }
        clock.clockSec = 0.94f
        engine.update(0.001f)
        engine.onPointerDown(2L, (1 + 0.5f) / GameEngine.LANE_COUNT, GameEngine.HIT_ZONE_Y)
        assertEquals(HitJudgment.GREAT, engine.effects.activeJudgment.judgment)
        assertTrue(engine.effects.activeJudgment.active)
        assertTrue((engine.effects.activeJudgment.offsetMs ?: 0f) < -45f)
        assertEquals(1, engine.greatHits)

        // Hit second note late (+115 ms -> GOOD)
        clock.clockSec = 1.715f
        engine.update(0.001f)
        engine.onPointerDown(3L, (2 + 0.5f) / GameEngine.LANE_COUNT, GameEngine.HIT_ZONE_Y)
        assertEquals(HitJudgment.GOOD, engine.effects.activeJudgment.judgment)
        assertTrue((engine.effects.activeJudgment.offsetMs ?: 0f) > 95f)
        assertEquals(1, engine.goodHits)

        // Advance until popup expires
        repeat(40) { engine.update(0.03f) }
        assertFalse(engine.effects.activeJudgment.active)

        engine.effects.showJudgment(HitJudgment.MISS, null)
        assertTrue(engine.effects.activeJudgment.active)
        engine.effects.reset()
        assertFalse(engine.effects.activeJudgment.active)
        assertNull(engine.effects.activeJudgment.offsetMs)
    }
}
