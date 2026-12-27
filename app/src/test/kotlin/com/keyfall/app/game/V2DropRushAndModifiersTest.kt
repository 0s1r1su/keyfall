package com.keyfall.app.game

import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.KfMirBinaryCodec
import com.keyfall.app.mir.BeatGridPoint
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.SectionKind
import com.keyfall.app.mir.StructuralSection
import com.keyfall.app.mir.TimeSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V2DropRushAndModifiersTest {

    private class FakeAudioClock(
        private val durationSec: Float = 10f,
    ) : AudioClockController {
        override var isPlaying: Boolean = false
            private set
        override var hasCompleted: Boolean = false
        var currentTimeSec: Float = 0f

        override fun prepare(filePath: String, muted: Boolean) {
            currentTimeSec = 0f
            isPlaying = false
            hasCompleted = false
        }

        override fun start(speed: Float) {
            currentTimeSec = 0f
            isPlaying = true
            hasCompleted = false
        }

        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun pause() { isPlaying = false }
        override fun resume() { isPlaying = true }
        override fun stopAndReset() {
            isPlaying = false
            hasCompleted = false
            currentTimeSec = 0f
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
        override fun release() { isPlaying = false }
    }

    private fun tapStartTile(engine: GameEngine, pointerId: Long = 1L) {
        val startTile = engine.tiles.first { it.isStartTile }
        engine.onPointerDown(
            pointerId,
            (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
            (startTile.topY + startTile.bottomY) * 0.5f,
        )
    }

    private fun miniSynthTrack(
        count: Int = 20,
        difficulty: Difficulty = Difficulty.MEDIUM,
    ): Track = Track(
        id = "mini_v2",
        title = "Mini V2",
        composer = "Test",
        difficulty = difficulty,
        baseSpeed = 0.55f,
        maxSpeed = 1.2f,
        speedStepPerLap = 0.1f,
        notes = List(count) { MelodyNote(60 + (it % 8), 1.0f) },
    )

    @Test
    fun synthDropRush_populatesDropZoneAndBoostsMultiplierUpTo5() {
        val track = miniSynthTrack(count = 60, difficulty = Difficulty.EASY)
        val engine = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )

        assertEquals(listOf(NormalizedDropZone(0.55f, 0.80f)), engine.dropZones)
        assertFalse(engine.isDropRush)
        assertFalse(engine.isDropBuildup)

        var sawBuildup = false
        var sawDropRush = false
        var maxMult = 1

        // Hit 48 notes out of 60 (80% progress) -> passes buildup [0.48, 0.55) and drop [0.55, 0.80],
        // reaching feverCharge >= 50 inside DROP RUSH so multiplier hits x5.
        repeat(48) { idx ->
            while (engine.phase == GamePhase.READY ||
                (engine.phase == GamePhase.PLAYING && engine.tiles.none { it.state == TileState.ACTIVE && it.bottomY >= 0.65f })
            ) {
                if (engine.phase == GamePhase.READY) break
                engine.update(0.02f)
                if (engine.isDropBuildup) sawBuildup = true
                if (engine.isDropRush) sawDropRush = true
                if (engine.multiplier > maxMult) maxMult = engine.multiplier
            }
            val lowest = engine.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            engine.onPointerDown(
                idx.toLong() + 1L,
                (lowest.lane + 0.5f) / GameEngine.LANE_COUNT,
                (lowest.topY + lowest.bottomY) * 0.5f,
            )
            if (lowest.isLong) {
                engine.onPointerUp(idx.toLong() + 1L)
            }
            engine.update(0.016f)
            if (engine.isDropBuildup) sawBuildup = true
            if (engine.isDropRush) sawDropRush = true
            if (engine.multiplier > maxMult) maxMult = engine.multiplier
        }

        assertTrue("Expected buildup state before synth drop zone", sawBuildup)
        assertTrue("Expected DROP RUSH active inside synth climax [0.55, 0.80]", sawDropRush)
        assertEquals("Expected Fever + DROP RUSH multiplier to reach x5", 5, maxMult)
        assertTrue("Expected dropRushHits > 0, got ${engine.dropRushHits}", engine.dropRushHits > 0)
    }

    @Test
    fun customAudioDropZones_readsKfmirSidecarBeforeLegacy() {
        val tmpDir = File.createTempFile("kf_v2_drop_", "").apply { delete(); mkdirs() }
        val audioFile = File(tmpDir, "song.flac").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val mirFile = KfMirBinaryCodec.sidecarFileFor(audioFile.absolutePath)
        try {
            val frameCount = 1000 // 10.0 s @ 100 Hz
            val mir = KfMirData(
                schemaVersion = KfMirData.CURRENT_SCHEMA_VERSION,
                sampleRate = KfMirData.TARGET_SAMPLE_RATE,
                hopHz = KfMirData.TARGET_HOP_HZ,
                frameCount = frameCount,
                durationSec = 10.0f,
                primaryBpm = 128f,
                timeSignature = TimeSignature.FOUR_FOUR,
                swingAlpha = 0.5f,
                proMlUsed = true,
                onsetKick = FloatArray(frameCount),
                onsetSnare = FloatArray(frameCount),
                onsetHat = FloatArray(frameCount),
                onsetMelody = FloatArray(frameCount),
                harmonicEnergy = FloatArray(frameCount) { 0.4f },
                percussiveEnergy = FloatArray(frameCount) { 0.4f },
                spectralFlatness = FloatArray(frameCount) { 0.1f },
                pitchMidi = FloatArray(frameCount) { 60f },
                pitchConfidence = FloatArray(frameCount) { 0.8f },
                visBass = FloatArray(frameCount) { i -> if (i in 400..700) 0.9f else 0.1f },
                visMid = FloatArray(frameCount) { i -> if (i in 400..700) 0.85f else 0.1f },
                visHigh = FloatArray(frameCount) { i -> if (i in 400..700) 0.8f else 0.1f },
                beats = listOf(BeatGridPoint(0.5f, 0, true, 128f), BeatGridPoint(1.0f, 1, false, 128f)),
                sections = listOf(
                    StructuralSection(0f, 4f, 0, 1, SectionKind.VERSE, 0.35f),
                    StructuralSection(4f, 7f, 1, 2, SectionKind.CHORUS_DROP, 0.95f),
                    StructuralSection(7f, 10f, 2, 3, SectionKind.BREAKDOWN, 0.25f),
                ),
                motifLinks = emptyList(),
                goldCandidateTimesSec = floatArrayOf(),
            )
            KfMirBinaryCodec.write(mirFile, mir)

            val track = Track(
                id = "custom_drop",
                title = "Drop Test",
                composer = "Artist",
                difficulty = Difficulty.HARD,
                baseSpeed = 0.7f,
                maxSpeed = 1.4f,
                speedStepPerLap = 0.1f,
                notes = emptyList(),
                audioFilePath = audioFile.absolutePath,
                durationSec = 10.0f,
                timedNotes = listOf(
                    TimedBeatNote(timeSec = 1.0f, durationSec = 0f, lane = 0),
                    TimedBeatNote(timeSec = 5.0f, durationSec = 0f, lane = 2),
                ),
            )
            val engine = GameEngine(
                track = track,
                synth = PianoSynth().apply { isMuted = true },
                onHapticTick = {},
                onGameFinished = { _, _, _ -> false },
                audioPlayer = FakeAudioClock(durationSec = 10f),
            )

            assertEquals(1, engine.dropZones.size)
            assertEquals(0.4f, engine.dropZones[0].startFrac, 0.03f)
            assertEquals(0.7f, engine.dropZones[0].endFrac, 0.03f)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun shieldModifier_absorbsFirstMissAndFirstWrongTapThenFailsOnSecond() {
        // Case A: missed tiles
        val missTrack = miniSynthTrack(count = 10)
        val engineMiss = GameEngine(
            track = missTrack,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            launchConfig = GameLaunchConfig(tracks = listOf(missTrack), modifiers = setOf(GameplayModifier.SHIELD)),
        )
        assertEquals(1, engineMiss.shieldCharges)
        assertEquals(0, engineMiss.shieldSavedCount)

        tapStartTile(engineMiss, pointerId = 1L)
        assertEquals(1, engineMiss.combo)

        // Advance until first active tile passes bottom and gets absorbed by Shield
        var absorbed = false
        repeat(80) {
            if (engineMiss.shieldSavedCount == 1) {
                absorbed = true
                return@repeat
            }
            engineMiss.update(0.05f)
        }
        assertTrue("Expected shield to absorb first missed tile", absorbed)
        assertEquals(GamePhase.PLAYING, engineMiss.phase)
        assertEquals(0, engineMiss.shieldCharges)
        assertEquals(1, engineMiss.shieldSavedCount)
        assertEquals("Expected combo to stay unbroken after shield save", 1, engineMiss.combo)

        // Second miss must trigger normal Game Over
        repeat(120) {
            if (engineMiss.phase == GamePhase.GAME_OVER) return@repeat
            engineMiss.update(0.05f)
        }
        assertEquals(GamePhase.GAME_OVER, engineMiss.phase)
        assertEquals(GameOverReason.MISSED_TILE, engineMiss.gameOverReason)

        // Case B: wrong taps
        val wrongTrack = miniSynthTrack(count = 10)
        val engineWrong = GameEngine(
            track = wrongTrack,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            launchConfig = GameLaunchConfig(tracks = listOf(wrongTrack), modifiers = setOf(GameplayModifier.SHIELD)),
        )
        val start = engineWrong.tiles.first { it.isStartTile }
        tapStartTile(engineWrong, pointerId = 1L)
        val wrongLane = (start.lane + 1) % GameEngine.LANE_COUNT

        engineWrong.onPointerDown(2L, (wrongLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)
        assertEquals(GamePhase.PLAYING, engineWrong.phase)
        assertEquals(0, engineWrong.shieldCharges)
        assertEquals(1, engineWrong.shieldSavedCount)
        assertEquals(1, engineWrong.combo)

        engineWrong.onPointerDown(3L, (wrongLane + 0.5f) / GameEngine.LANE_COUNT, 0.85f)
        assertEquals(GamePhase.GAME_OVER, engineWrong.phase)
        assertEquals(GameOverReason.WRONG_TAP, engineWrong.gameOverReason)
    }

    @Test
    fun mirrorModifier_mirrorsGameplayLanesChordsAndHoldPaths() {
        val rawNotes = listOf(
            TimedBeatNote(timeSec = 0.50f, durationSec = 0f, lane = 0, isChord = true, chordLane = 2),
            TimedBeatNote(
                timeSec = 1.20f,
                durationSec = 0.80f,
                lane = 1,
                holdPath = listOf(HoldNode(0f, 1), HoldNode(0.5f, 2), HoldNode(1f, 3)),
            ),
        )
        val track = Track(
            id = "mirror_test",
            title = "Mirror",
            composer = "Test",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.7f,
            maxSpeed = 1.4f,
            speedStepPerLap = 0.1f,
            notes = emptyList(),
            audioFilePath = "/tmp/mirror_nonexistent.flac",
            durationSec = 3.0f,
            timedNotes = rawNotes,
        )

        val normal = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            audioPlayer = FakeAudioClock(durationSec = 3f),
        )
        val mirrored = GameEngine(
            track = track,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            audioPlayer = FakeAudioClock(durationSec = 3f),
            launchConfig = GameLaunchConfig(tracks = listOf(track), modifiers = setOf(GameplayModifier.MIRROR)),
        )

        val normTiles = normal.tiles.filter { !it.isStartTile }.sortedWith(compareBy({ it.beatTimeSec }, { it.lane }))
        val mirTiles = mirrored.tiles.filter { !it.isStartTile }.sortedWith(compareBy({ it.beatTimeSec }, { it.lane }))
        assertEquals(3, normTiles.size)
        assertEquals(3, mirTiles.size)

        // Check chord lanes mirrored: (0,2) -> (3,1)
        val normChordLanes = normTiles.filter { it.beatTimeSec == 0.50f }.map { it.lane }.toSet()
        val mirChordLanes = mirTiles.filter { it.beatTimeSec == 0.50f }.map { it.lane }.toSet()
        assertEquals(setOf(0, 2), normChordLanes)
        assertEquals(setOf(3, 1), mirChordLanes)

        // Check hold path mirrored: [1,2,3] -> [2,1,0]
        val mirHold = mirTiles.first { it.isLong }
        assertEquals(2, mirHold.lane)
        assertEquals(listOf(2, 1, 0), mirHold.holdPath.map { it.lane })
    }

    @Test
    fun fadeInAndSniperModifiers_scaleScoreAndTightenHitWindow() {
        val baseTrack = miniSynthTrack(count = 12)
        val mods = setOf(GameplayModifier.FADE_IN, GameplayModifier.SNIPER)
        val cfg = GameLaunchConfig(tracks = listOf(baseTrack), modifiers = mods)
        assertEquals(40, cfg.modifierScoreBonusPct)
        assertEquals(1.40f, cfg.modifierScoreScale, 1e-4f)

        // Score scaling verification across 5 exact-center hits
        val normalEngine = GameEngine(
            track = baseTrack,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )
        val modEngine = GameEngine(
            track = baseTrack,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            launchConfig = cfg,
        )
        assertTrue(modEngine.hasFadeInModifier)
        assertTrue(modEngine.hasSniperModifier)

        repeat(5) { idx ->
            val nTile = normalEngine.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            normalEngine.onPointerDown(idx + 1L, (nTile.lane + 0.5f) / GameEngine.LANE_COUNT, (nTile.topY + nTile.bottomY) * 0.5f)
            normalEngine.update(0.016f)

            val mTile = modEngine.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
            modEngine.onPointerDown(idx + 1L, (mTile.lane + 0.5f) / GameEngine.LANE_COUNT, (mTile.topY + mTile.bottomY) * 0.5f)
            modEngine.update(0.016f)
        }
        assertTrue(
            "Expected FADE_IN+SNIPER score (${modEngine.score}) > normal score (${normalEngine.score})",
            modEngine.score > normalEngine.score,
        )

        // Tighter SNIPER spatial window: SYNTH_HIT_PADDING = 0.055f accepts 0.045f above topY,
        // while SNIPER (0.055f * 0.65f = 0.03575f) rejects it with WRONG_TAP.
        val normWin = GameEngine(
            track = miniSynthTrack(count = 10, difficulty = Difficulty.EASY),
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )
        val sniperTrack = miniSynthTrack(count = 10, difficulty = Difficulty.EASY)
        val sniperWin = GameEngine(
            track = sniperTrack,
            synth = PianoSynth().apply { isMuted = true },
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
            launchConfig = GameLaunchConfig(tracks = listOf(sniperTrack), modifiers = setOf(GameplayModifier.SNIPER)),
        )
        tapStartTile(normWin, pointerId = 1L)
        tapStartTile(sniperWin, pointerId = 1L)
        repeat(15) {
            normWin.update(0.02f)
            sniperWin.update(0.02f)
        }
        val nextNorm = normWin.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }
        val nextSniper = sniperWin.tiles.filter { it.state == TileState.ACTIVE }.maxBy { it.bottomY }

        val probeY = (nextNorm.topY - 0.045f).coerceIn(0.02f, 0.98f)
        normWin.onPointerDown(2L, (nextNorm.lane + 0.5f) / GameEngine.LANE_COUNT, probeY)
        sniperWin.onPointerDown(2L, (nextSniper.lane + 0.5f) / GameEngine.LANE_COUNT, probeY)

        assertEquals("Normal window should accept tap 0.045 above tile topY", GamePhase.PLAYING, normWin.phase)
        assertEquals("SNIPER window should reject tap 0.045 above tile topY", GamePhase.GAME_OVER, sniperWin.phase)
        assertEquals(GameOverReason.WRONG_TAP, sniperWin.gameOverReason)
    }
}
