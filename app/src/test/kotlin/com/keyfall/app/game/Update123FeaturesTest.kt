package com.keyfall.app.game

import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.DropWindow
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.AlbumArtExtractor
import com.keyfall.app.data.CompletionAndSpeedPolicy
import com.keyfall.app.ui.theme.DarkKeyfallColors
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.WinterDarkKeyfallColors
import com.keyfall.app.ui.theme.defaultGameThemeForMonth
import com.keyfall.app.ui.theme.resolveThemeColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Update123FeaturesTest {

    private fun makeAudioTrack(
        id: String,
        title: String,
        path: String,
        durationSec: Float = 1.6f,
        notes: List<TimedBeatNote> = listOf(
            TimedBeatNote(timeSec = 0.30f, lane = 1),
            TimedBeatNote(timeSec = 0.85f, lane = 2),
        ),
    ) = Track(
        id = id,
        title = title,
        composer = "Tester",
        difficulty = Difficulty.MEDIUM,
        baseSpeed = 0.74f,
        maxSpeed = 1.50f,
        speedStepPerLap = 0.08f,
        notes = emptyList(),
        audioFilePath = path,
        durationSec = durationSec,
        timedNotes = notes,
    )

    private fun tapStartTile(engine: GameEngine) {
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(
            1L,
            (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
            (startTile.topY + startTile.bottomY) * 0.5f,
        )
        engine.onPointerUp(1L)
    }

    @Test
    fun chillModeSurvivesMissedTilesAndWrongTapsWhileResettingComboAndBreakingFc() {
        val synth = PianoSynth().apply { isMuted = true }
        val track = Track(
            id = "chill_test",
            title = "Chill Synth",
            composer = "Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.60f,
            maxSpeed = 1.20f,
            speedStepPerLap = 0.10f,
            notes = List(6) { MelodyNote(60 + it, 1.0f) },
        )
        val engine = GameEngine(
            track = track,
            synth = synth,
            launchConfig = GameLaunchConfig(
                tracks = listOf(track),
                chillMode = true,
            ),
        )
        assertTrue(engine.chillMode)
        tapStartTile(engine)

        // Hit 2 active tiles to build combo
        var nextPtr = 2L
        repeat(2) {
            val lowest = engine.tiles.filter { !it.isStartTile && it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            engine.onPointerDown(
                nextPtr,
                (lowest.lane + 0.5f) / GameEngine.LANE_COUNT,
                (lowest.topY + lowest.bottomY) * 0.5f,
            )
            engine.onPointerUp(nextPtr++)
        }
        assertEquals(3, engine.combo)

        // Wrong tap in empty space resets combo & adds miss without GAME_OVER
        val activeLanes = engine.tiles.filter { it.state == TileState.ACTIVE }.map { it.lane }.toSet()
        val emptyLane = (0 until GameEngine.LANE_COUNT).firstOrNull { it !in activeLanes }
            ?: ((engine.tiles.first().lane + 2) % GameEngine.LANE_COUNT)
        engine.onPointerDown(nextPtr++, (emptyLane + 0.5f) / GameEngine.LANE_COUNT, 0.96f)
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertEquals(0, engine.combo)
        assertEquals(1, engine.missCount)

        // Let remaining tiles fall off bottom — must never trigger GAME_OVER, and still finish melody
        for (tick in 0 until 800) {
            if (engine.phase == GamePhase.GAME_OVER) break
            engine.update(0.02f)
        }
        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertNull("Chill Zone must never fail with GameOverReason", engine.gameOverReason)
        assertTrue(engine.canContinueEndless)
        assertTrue(engine.missCount >= 2)
        assertFalse("Full Combo must be false when misses occurred", engine.isFullCombo)
        assertFalse("All Perfect must be false when misses occurred", engine.isAllPerfect)
    }

    @Test
    fun completionUnlocksStartInEndlessOnlyForCompletedTracksAndPostFinishForkWorks() {
        val completedIds = emptySet<String>()
        assertFalse(CompletionAndSpeedPolicy.isSpeedSelectionUnlocked("canon_in_d", completedIds))

        val completedTrackIds = setOf("canon_in_d")
        assertTrue(CompletionAndSpeedPolicy.isSpeedSelectionUnlocked("canon_in_d", completedTrackIds))

        val synth = PianoSynth().apply { isMuted = true }
        val shortTrack = Track(
            id = "fork_track",
            title = "Fork Track",
            composer = "Test",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.55f,
            maxSpeed = 1.25f,
            speedStepPerLap = 0.12f,
            notes = List(5) { MelodyNote(60 + it, 1.0f) },
        )
        val completedEvents = mutableListOf<String>()
        val engine = GameEngine(
            track = shortTrack,
            synth = synth,
            onTrackCompleted = { completedEvents.add(it) },
        )

        var ptr = 1L
        repeat(5) {
            val lowest = engine.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            engine.onPointerDown(ptr, (lowest.lane + 0.5f) / GameEngine.LANE_COUNT, (lowest.topY + lowest.bottomY) * 0.5f)
            engine.onPointerUp(ptr++)
            engine.update(0.016f)
        }

        // First completion pauses at Finish fork with Continue Endless option
        assertEquals(GamePhase.GAME_OVER, engine.phase)
        assertNull(engine.gameOverReason)
        assertTrue(engine.canContinueEndless)
        assertFalse(engine.isEndlessMode)
        assertEquals(listOf("fork_track"), completedEvents)
        val scoreBeforeEndless = engine.score
        val comboBeforeEndless = engine.combo

        engine.continueInEndlessMode()
        assertEquals(GamePhase.PLAYING, engine.phase)
        assertFalse(engine.canContinueEndless)
        assertTrue(engine.isEndlessMode)
        assertEquals(scoreBeforeEndless, engine.score)
        assertEquals(comboBeforeEndless, engine.combo)
        assertTrue(engine.tiles.any { it.state == TileState.ACTIVE })

        // Launching directly in Endless mode skips Finish fork on lap 1
        val endlessStartEngine = GameEngine(
            track = shortTrack,
            synth = synth,
            launchConfig = GameLaunchConfig(tracks = listOf(shortTrack), startInEndless = true),
        )
        assertTrue(endlessStartEngine.isEndlessMode)
        ptr = 10L
        repeat(5) {
            val lowest = endlessStartEngine.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            endlessStartEngine.onPointerDown(ptr, (lowest.lane + 0.5f) / GameEngine.LANE_COUNT, (lowest.topY + lowest.bottomY) * 0.5f)
            endlessStartEngine.onPointerUp(ptr++)
            endlessStartEngine.update(0.016f)
        }
        assertEquals(GamePhase.PLAYING, endlessStartEngine.phase)
        assertFalse(endlessStartEngine.canContinueEndless)
        assertEquals(2, endlessStartEngine.lap)
    }

    @Test
    fun playlistShuffleOrderAndMarathonCarryScoreAndAvoidImmediateRepeat() {
        val t1 = makeAudioTrack("a", "Track A", "/tmp/a.mp3")
        val t2 = makeAudioTrack("b", "Track B", "/tmp/b.mp3")
        val t3 = makeAudioTrack("c", "Track C", "/tmp/c.mp3")

        val config = GameLaunchConfig(
            tracks = listOf(t1, t2, t3),
            playlistId = "pl_mix",
            playlistName = "Holiday Mix",
            playOrder = PlaylistPlayOrder.SHUFFLE,
            shuffleSeed = 777L,
        )
        val controller = PlaylistController(config)
        val shuffledOrder = controller.orderedTrackIds()
        assertEquals(3, shuffledOrder.size)
        assertEquals(setOf("a", "b", "c"), shuffledOrder.toSet())

        // Advance to end of initial playlist pass -> stages marathon avoiding back-to-back repeat
        val second = controller.stageNextTrack()
        assertNotNull(second)
        controller.commitStagedTrack()
        val third = controller.stageNextTrack()
        assertNotNull(third)
        controller.commitStagedTrack()
        val lastIdBeforeMarathon = controller.currentTrack.id
        val marathonFirst = controller.stageNextTrack()
        assertNotNull(marathonFirst)
        assertTrue(
            "First marathon track must avoid repeating final track $lastIdBeforeMarathon",
            marathonFirst!!.id != lastIdBeforeMarathon,
        )
        controller.commitStagedTrack()
        assertTrue(controller.isMarathonMode)
        assertEquals(1, controller.marathonLap)
    }

    @Test
    fun goldTilesGrantDoubleScoreAndDoubleFeverCharge() {
        val normalKeeper = ScoreKeeper()
        val goldKeeper = ScoreKeeper()

        val nPts = normalKeeper.registerTapHit(isPerfect = true, countsTowardProgress = true, isGold = false, hitOffsetMs = 0f)
        val gPts = goldKeeper.registerTapHit(isPerfect = true, countsTowardProgress = true, isGold = true, hitOffsetMs = 0f)

        assertEquals(nPts * 2, gPts)
        assertEquals(1, normalKeeper.feverCharge)
        assertEquals(2, goldKeeper.feverCharge)

        // With Gold notes, FEVER threshold (25 charge) is reached in 13 hits instead of 25
        repeat(12) {
            goldKeeper.registerTapHit(isPerfect = true, countsTowardProgress = true, isGold = true, hitOffsetMs = 5f)
        }
        assertTrue("Gold notes must accelerate Fever entry (13 hits -> isFever=true)", goldKeeper.isFever)

        // Spectrum gold enrichment marks peak/drop notes without touching chords/accompaniment
        val spectrum = AudioSpectrumTimeline(
            frameMs = 20,
            bass = FloatArray(100) { if (it in 40..60) 0.9f else 0.2f },
            mid = FloatArray(100) { if (it in 40..60) 0.8f else 0.2f },
            high = FloatArray(100) { if (it in 40..60) 0.8f else 0.2f },
            drops = listOf(DropWindow(startSec = 0.8f, endSec = 1.2f, intensity = 0.9f)),
        )
        val inputNotes = List(12) { idx ->
            TimedBeatNote(timeSec = 0.16f + idx * 0.16f, lane = idx % 4)
        }
        val enriched = ChartGenerator.enrichGoldNotesFromSpectrum(inputNotes, spectrum)
        assertTrue("Drop peak notes should be tagged as gold", enriched.any { it.isGold })
    }

    @Test
    fun scoreKeeperHitErrorBarAndFcApBadgesComputeAccurately() {
        val keeper = ScoreKeeper()
        keeper.registerTapHit(isPerfect = true, countsTowardProgress = true, hitOffsetMs = -18f)
        keeper.registerTapHit(isPerfect = true, countsTowardProgress = true, hitOffsetMs = 6f)
        assertTrue(keeper.isFullCombo)
        assertTrue(keeper.isAllPerfect)
        assertEquals(listOf(-18f, 6f), keeper.hitOffsetsMs)
        assertEquals(-6f, keeper.averageHitOffsetMs, 0.01f)

        // One non-perfect hit breaks AP but keeps FC
        keeper.registerTapHit(isPerfect = false, countsTowardProgress = true, hitOffsetMs = 96f)
        assertTrue(keeper.isFullCombo)
        assertFalse(keeper.isAllPerfect)
        assertEquals(28f, keeper.averageHitOffsetMs, 0.01f)

        // Chill miss breaks FC too
        keeper.registerChillMiss()
        assertFalse(keeper.isFullCombo)
        assertFalse(keeper.isAllPerfect)
    }

    @Test
    fun holidayThemesPackSnowfallShakeAndAlbumPaletteWorkCleanly() {
        assertEquals(GameTheme.WINTER_HOLIDAY, defaultGameThemeForMonth(12))
        assertEquals(GameTheme.WINTER_HOLIDAY, defaultGameThemeForMonth(1))
        assertEquals(GameTheme.NEON, defaultGameThemeForMonth(7))

        // ALBUM_ADAPTIVE with null albumPalette falls back cleanly to NEON palette
        assertEquals(
            DarkKeyfallColors,
            resolveThemeColors(GameTheme.ALBUM_ADAPTIVE, darkTheme = true, albumPalette = null),
        )
        assertEquals(
            WinterDarkKeyfallColors,
            resolveThemeColors(GameTheme.WINTER_HOLIDAY, darkTheme = true, albumPalette = null),
        )

        val holidayIds = TrackLibrary.tracks.filter { it.isHoliday }.map { it.id }.toSet()
        assertEquals(
            setOf("jingle_bells", "carol_of_the_bells", "we_wish_you_merry", "yolochka"),
            holidayIds,
        )

        // Zero-allocation snowfall + decaying camera shake simulation
        val effects = EffectsSystem()
        effects.fftBass = 0.85f
        effects.dropIntensity = 0.90f
        effects.triggerCameraShake(amplitudeDp = 3.5f, durationSec = 0.20f)
        effects.update(dt = 0.02f, isFever = true, isPlaying = true)
        assertTrue(effects.cameraShakeOffsetXDp != 0f || effects.cameraShakeOffsetYDp != 0f)
        repeat(20) {
            effects.update(dt = 0.02f, isFever = true, isPlaying = true)
        }
        assertEquals(0f, effects.cameraShakeOffsetXDp, 0.001f)
        assertEquals(0f, effects.cameraShakeOffsetYDp, 0.001f)
        for (flake in effects.snowPool) {
            assertTrue(flake.x in -0.05f..1.05f)
            assertTrue(flake.y in -0.05f..1.05f)
        }

        // Pure-JVM dominant pixel color extractor picks saturated vibrant red
        val crimsonPixels = IntArray(256) { 0xFFE11D48.toInt() }
        val palette = AlbumArtExtractor.extractDominantColorsFromPixels(crimsonPixels)
        val red = (palette.primaryArgb ushr 16) and 0xFF
        val green = (palette.primaryArgb ushr 8) and 0xFF
        assertTrue("Expected dominant crimson channel ($red > $green)", red > green + 40)
    }
}
