package com.keyfall.app

import android.os.SystemClock
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.keyfall.app.audio.AudioBeatAnalyzer
import com.keyfall.app.audio.AudioClockPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameOverReason
import com.keyfall.app.game.GamePhase
import com.keyfall.app.game.TileState
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.game.GameScreenContent
import com.keyfall.app.ui.theme.KeyfallTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DeviceRealMusicAndUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun findStagedMusicFiles(): List<File> {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val stagedDir = File(ctx.getExternalFilesDir(null), "test_music")
        val staged = stagedDir.listFiles { f ->
            f.isFile && (f.extension.equals("mp3", true) || f.extension.equals("flac", true))
        }?.sortedBy { it.name }.orEmpty()
        if (staged.isNotEmpty()) return staged

        // Fallback to already-imported custom tracks inside app sandbox
        val customDir = File(ctx.filesDir, "custom_tracks")
        return customDir.listFiles { f ->
            f.isFile && (f.extension.equals("mp3", true) || f.extension.equals("flac", true))
        }?.sortedBy { it.name }?.take(3).orEmpty()
    }

    @Test
    fun analyzeRealTelegramTracks_extractsBeatsFftSpectrumAndDropsCleanly() {
        val files = findStagedMusicFiles()
        assertTrue("Expected staged music files from Music/Telegram on device", files.isNotEmpty())

        for (file in files) {
            val beatmap = AudioBeatAnalyzer.analyze(file, Difficulty.MEDIUM)
            assertTrue("${file.name}: expected durationSec > 10s, got ${beatmap.durationSec}", beatmap.durationSec > 10f)
            assertTrue("${file.name}: expected >= 15 beat notes, got ${beatmap.notes.size}", beatmap.notes.size >= 15)

            for (i in 0 until beatmap.notes.lastIndex) {
                assertTrue(
                    "${file.name}: non-decreasing timestamps failed at $i",
                    beatmap.notes[i].timeSec <= beatmap.notes[i + 1].timeSec,
                )
            }

            val spectrum = beatmap.spectrum
            assertTrue("${file.name}: expected non-null FFT AudioSpectrumTimeline", spectrum != null)
            assertTrue("${file.name}: expected spectrum frameCount > 100", spectrum!!.frameCount > 100)

            val bands = FloatArray(3)
            spectrum.sampleAt(beatmap.durationSec * 0.5f, bands)
            assertTrue(
                "${file.name}: FFT bands must be finite in [0..1]: ${bands.toList()}",
                bands.all { it.isFinite() && it in 0f..1f },
            )
            assertTrue(
                "${file.name}: expected non-zero spectral energy mid-track: ${bands.toList()}",
                bands[0] + bands[1] + bands[2] > 0.01f,
            )
        }
    }

    @Test
    fun realAudioClockPlayer_mp3AndFlacPlaybackIsStrictlyMonotonicAtOneX() {
        val files = findStagedMusicFiles()
        val mp3Files = files.filter { it.extension.equals("mp3", true) }
        val flacFiles = files.filter { it.extension.equals("flac", true) }
        val testTargets = (mp3Files + flacFiles.take(1)).ifEmpty { files.take(2) }
        assertTrue("Expected at least 1 real audio file to test", testTargets.isNotEmpty())

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        for (file in testTargets) {
            val player = AudioClockPlayer(ctx)
            var errorMessage: String? = null
            player.setErrorListener { msg -> errorMessage = msg }
            try {
                player.prepare(file.absolutePath, muted = true)
                player.start(1.8f) // Must stay locked at 1.0x internally

                // Wait for async MediaPlayer prepare & playback start
                val waitDeadline = SystemClock.elapsedRealtime() + 4000L
                while (!player.isPlaying && errorMessage == null && SystemClock.elapsedRealtime() < waitDeadline) {
                    SystemClock.sleep(16)
                }
                assertNull("${file.name}: unexpected AudioClockPlayer error: $errorMessage", errorMessage)
                assertTrue("${file.name}: AudioClockPlayer failed to start playing", player.isPlaying)

                // Try dynamic setPlaybackSpeed (must be ignored so audio stays at 1.0x)
                player.setPlaybackSpeed(2.0f)

                var prevTime = 0f
                var pausedOnce = false
                val startWallMs = SystemClock.elapsedRealtime()
                while (SystemClock.elapsedRealtime() - startWallMs < 2400L) {
                    SystemClock.sleep(16)
                    val elapsedMs = SystemClock.elapsedRealtime() - startWallMs
                    if (!pausedOnce && elapsedMs >= 1000L) {
                        pausedOnce = true
                        player.pause()
                        SystemClock.sleep(180)
                        player.resume()
                    }
                    val t = player.pollSmoothTimeSec(0.016f)
                    assertTrue(
                        "${file.name}: monotonic violation! $t < $prevTime",
                        t >= prevTime,
                    )
                    prevTime = t
                }

                // Active playback was ~2.22s (2.40s minus 0.18s pause) at 1.0x, definitely NOT 2.0x (~4.4s)
                assertTrue(
                    "${file.name}: expected 1.0x monotonic time around 1.7s..2.6s, got $prevTime",
                    prevTime in 1.4f..2.75f,
                )
                assertNull("${file.name}: error during playback: $errorMessage", errorMessage)
            } finally {
                player.release()
            }
        }
    }

    @Test
    fun realGameEngineWithTelegramMp3_decoupledHighwaySpeedAndSoftHitboxes() {
        val files = findStagedMusicFiles()
        val targetFile = files.firstOrNull { it.extension.equals("mp3", true) } ?: files.first()
        val beatmap = AudioBeatAnalyzer.analyze(targetFile, Difficulty.EASY)
        assertTrue(beatmap.notes.isNotEmpty())

        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val specFile = com.keyfall.app.audio.AudioSpectrumTimeline.sidecarFileFor(targetFile.absolutePath)
        beatmap.spectrum?.writeToFile(specFile)

        val track = Track(
            id = "device_test_${targetFile.nameWithoutExtension}",
            title = targetFile.nameWithoutExtension,
            composer = "Telegram Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.64f,
            maxSpeed = 1.60f,
            speedStepPerLap = 0.08f,
            notes = emptyList(),
            audioFilePath = targetFile.absolutePath,
            durationSec = beatmap.durationSec,
            timedNotes = beatmap.notes,
        )

        val synth = PianoSynth().apply { isMuted = true }
        val player = AudioClockPlayer(ctx)
        val engine = GameEngine(
            track = track,
            synth = synth,
            audioOffsetMs = 0,
            audioPlayer = player,
        )
        try {
            val startTile = engine.tiles.first { it.isStartTile }
            engine.onPointerDown(1L, (startTile.lane + 0.5f) / GameEngine.LANE_COUNT, (startTile.topY + startTile.bottomY) * 0.5f)
            engine.onPointerUp(1L)
            assertEquals(GamePhase.PLAYING, engine.phase)

            var prevClock = engine.currentSongTimeSec
            var hitCount = 0
            var testedSoftGrace = false
            var maxFftSeen = 0f
            var nextPtr = 2L
            val deadlineMs = SystemClock.elapsedRealtime() + 8000L

            while (SystemClock.elapsedRealtime() < deadlineMs && hitCount < 4) {
                SystemClock.sleep(16)
                engine.update(0.016f)

                val curClock = engine.currentSongTimeSec
                assertTrue("GameEngine song clock rolled back: $curClock < $prevClock", curClock >= prevClock)
                prevClock = curClock

                val fftSum = engine.effects.fftBass + engine.effects.fftMid + engine.effects.fftHigh
                if (fftSum > maxFftSeen) maxFftSeen = fftSum

                if (hitCount == 1 && engine.userHighwaySpeedMultiplier < 1.5f) {
                    engine.setHighwaySpeedMultiplier(1.7f)
                }

                val candidate = engine.tiles.firstOrNull {
                    !it.isStartTile && it.state == TileState.ACTIVE && it.bottomY >= 0.66f
                }
                if (candidate != null) {
                    // On first note, tap 0.09f BELOW the tile's bottom edge to verify soft hitbox grace
                    val tapY = if (!testedSoftGrace) {
                        testedSoftGrace = true
                        (candidate.bottomY + 0.09f).coerceAtMost(0.96f)
                    } else {
                        (candidate.topY + candidate.bottomY) * 0.5f
                    }
                    engine.onPointerDown(nextPtr, (candidate.lane + 0.5f) / GameEngine.LANE_COUNT, tapY)
                    engine.onPointerUp(nextPtr++)
                    assertEquals("Tile must be hit cleanly (testedSoftGrace=$testedSoftGrace)", TileState.HIT, candidate.state)
                    assertEquals(GamePhase.PLAYING, engine.phase)
                    hitCount++
                }
            }

            assertTrue("Expected >= 2 real beat hits on ${targetFile.name}, got $hitCount", hitCount >= 2)
            assertTrue("Expected soft hitbox grace test to execute", testedSoftGrace)
            assertTrue("Expected non-zero real-time FFT reactivity during playback, got $maxFftSeen", maxFftSeen > 0.01f)
            assertEquals(1.7f, engine.userHighwaySpeedMultiplier, 0.01f)
        } finally {
            engine.dispose()
            specFile.delete()
            File(ctx.filesDir, "custom_tracks").listFiles() // no-op safety check
        }
    }

    @Test
    fun composeGameScreen_restartUnmountsFinishOverlayAtomicallyWithoutFlicker() {
        val synth = PianoSynth().apply { isMuted = true }
        val engine = GameEngine(
            track = TrackLibrary.tracks.first(),
            synth = synth,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )

        composeRule.setContent {
            KeyfallTheme(darkTheme = true) {
                GameScreenContent(
                    engine = engine,
                    bestScoreBefore = 50,
                    onExitToMenu = {},
                )
            }
        }

        // Start game on main thread
        composeRule.runOnUiThread {
            val startTile = engine.tiles.first { it.isStartTile }
            engine.onPointerDown(
                1L,
                (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
                (startTile.topY + startTile.bottomY) * 0.5f,
            )
            engine.onPointerUp(1L)

            val wrongLane = (startTile.lane + 1) % GameEngine.LANE_COUNT
            engine.onPointerDown(2L, (wrongLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)
        }

        composeRule.waitForIdle()
        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertEquals(GameOverReason.WRONG_TAP, engine.gameOverReason)

        composeRule.onNodeWithText("Сыграть ещё раз").assertIsDisplayed()
        composeRule.onNodeWithText("ПРОМАХ МИМО ПЛИТКИ").assertIsDisplayed()

        // Tap "Сыграть ещё раз" and verify immediate atomic unmount of GameOverOverlay
        composeRule.onNodeWithText("Сыграть ещё раз").performClick()
        composeRule.waitForIdle()

        assertEquals(GamePhase.READY, engine.phase)
        assertNull(engine.gameOverReason)
        assertEquals(0, engine.score)
        composeRule.onNodeWithText("Сыграть ещё раз").assertDoesNotExist()
        composeRule.onNodeWithText("ФИНИШ").assertDoesNotExist()
        composeRule.onNodeWithText("Нажми «СТАРТ» · Удерживай длинные плитки").assertIsDisplayed()

        composeRule.runOnUiThread { engine.dispose() }
    }
}
