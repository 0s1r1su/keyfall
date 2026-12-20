package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.audio.AudioClockPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

enum class GamePhase {
    READY,
    PLAYING,
    PAUSED,
    GAME_OVER,
}

enum class GameOverReason {
    MISSED_TILE,
    WRONG_TAP,
}

enum class TileState {
    ACTIVE,
    HOLDING,
    HIT,
    MISSED,
}

data class Tile(
    val id: Long,
    val lane: Int,
    var topY: Float,
    val height: Float,
    val midiNote: Int,
    val isLong: Boolean,
    val isStartTile: Boolean = false,
    val isChord: Boolean = false,
    val beatTimeSec: Float = 0f,
    val beatDurationSec: Float = 0f,
    var state: TileState = TileState.ACTIVE,
    var holdProgress: Float = 0f,
    var hitAnim: Float = 0f,
    var voiceId: Int = -1,
    var holdingPointerId: Long = -1L,
    var holdTickAccum: Float = 0f,
) {
    val bottomY: Float get() = topY + height
}

data class RippleEffect(
    val lane: Int,
    val centerY: Float,
    var progress: Float = 0f,
    val isAccent: Boolean = false,
    val isGold: Boolean = false,
    val isError: Boolean = false,
)

data class Particle(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    val radiusDp: Float,
    var life: Float = 1f,
    val isAccent: Boolean = false,
    val isGold: Boolean = false,
)

data class FloatingLabel(
    val lane: Int,
    var y: Float,
    val text: String,
    val isAccent: Boolean = false,
    val isGold: Boolean = false,
    var progress: Float = 0f,
)

data class WrongTapMarker(
    val lane: Int,
    val topY: Float,
    val height: Float,
    var alpha: Float = 1f,
)

/**
 * Core real-time rhythm/reaction game engine for Keyfall.
 * Supports built-in PianoSynth melodies, Audio-Clock synced custom MP3/FLAC/WAV/OGG tracks,
 * double-tile chords, Fever mode (x3/x4 combo), Rank calculation, and Bluetooth audio offset.
 */
class GameEngine(
    val track: Track,
    private val synth: PianoSynth,
    private val audioOffsetMs: Int = 0,
    private val onHapticTick: (strong: Boolean) -> Unit,
    private val onGameFinished: (score: Int, maxCombo: Int, rank: TrackRank) -> Boolean,
    private val audioPlayer: AudioClockPlayer? = if (track.isCustomAudio) AudioClockPlayer() else null,
) {
    companion object {
        const val LANE_COUNT = 4
        const val BASE_TILE_HEIGHT = 0.215f
        const val HIT_ZONE_Y = 0.78f
        private const val SYNTH_HIT_PADDING = 0.052f
        private const val AUDIO_HIT_PADDING = 0.075f
        private const val AUDIO_LOOKAHEAD_SEC = 2.8f
    }

    var phase by mutableStateOf(GamePhase.READY)
        private set

    var gameOverReason by mutableStateOf<GameOverReason?>(null)
        private set

    var score by mutableIntStateOf(0)
        private set

    var combo by mutableIntStateOf(0)
        private set

    var maxCombo by mutableIntStateOf(0)
        private set

    var perfectHits by mutableIntStateOf(0)
        private set

    var totalHits by mutableIntStateOf(0)
        private set

    var lap by mutableIntStateOf(1)
        private set

    var isEndlessMode by mutableStateOf(track.isEndless)
        private set

    var melodyProgress by mutableFloatStateOf(0f)
        private set

    var currentSpeed by mutableFloatStateOf(track.baseSpeed)
        private set

    var isNewRecord by mutableStateOf(false)
        private set

    var achievedRank by mutableStateOf(TrackRank.NONE)
        private set

    var speedBannerText by mutableStateOf<String?>(null)
        private set

    var speedBannerAlpha by mutableFloatStateOf(0f)
        private set

    var feverPulse by mutableFloatStateOf(0f)
        private set

    var feverIntensity by mutableFloatStateOf(0f)
        private set

    var screenShake by mutableFloatStateOf(0f)
        private set

    var frameTick by mutableLongStateOf(0L)
        private set

    val tiles = mutableListOf<Tile>()
    val ripples = mutableListOf<RippleEffect>()
    val particles = mutableListOf<Particle>()
    val floatingLabels = mutableListOf<FloatingLabel>()
    val laneFlashAlpha = FloatArray(LANE_COUNT)
    val laneFlashError = BooleanArray(LANE_COUNT)
    var wrongTapMarker: WrongTapMarker? = null
        private set

    private var nextTileId = 1L
    private var noteCursor = 0
    private var lastLane = -1
    private var chordCooldown = 5
    private var random = Random(System.currentTimeMillis())

    // Audio-clock state for custom MP3/FLAC/WAV/OGG tracks
    private var audioClockSec = -1.45f
    private var audioStarted = false
    private var playbackRate = 1.0f
    private var nextTimedBeatIndex = 0

    private fun computeAudioLeadInSec(): Float {
        return -((HIT_ZONE_Y / currentSpeed.coerceAtLeast(0.4f)) + 0.25f)
    }

    val multiplier: Int
        get() = when {
            combo >= 50 -> 4
            combo >= 25 -> 3
            combo >= 10 -> 2
            else -> 1
        }

    val isFever: Boolean
        get() = multiplier >= 3

    val speedRatio: Float
        get() = if (track.isCustomAudio) playbackRate else currentSpeed / track.baseSpeed

    val accuracyPct: Int
        get() = if (totalHits > 0) (perfectHits * 100) / totalHits else 0

    init {
        if (track.isCustomAudio && track.audioFilePath != null) {
            try {
                audioPlayer?.prepare(track.audioFilePath, muted = synth.isMuted)
            } catch (_: Exception) {
            }
        }
        reset()
    }

    fun reset() {
        stopAllSustainedVoices()
        audioPlayer?.stopAndReset()
        tiles.clear()
        ripples.clear()
        particles.clear()
        floatingLabels.clear()
        laneFlashAlpha.fill(0f)
        laneFlashError.fill(false)
        wrongTapMarker = null

        phase = GamePhase.READY
        score = 0
        combo = 0
        maxCombo = 0
        perfectHits = 0
        totalHits = 0
        lap = 1
        isEndlessMode = track.isEndless
        melodyProgress = 0f
        currentSpeed = track.baseSpeed
        isNewRecord = false
        achievedRank = TrackRank.NONE
        speedBannerText = null
        speedBannerAlpha = 0f
        feverPulse = 0f
        feverIntensity = 0f
        screenShake = 0f

        nextTileId = 1L
        noteCursor = 0
        lastLane = -1
        chordCooldown = 5
        audioClockSec = computeAudioLeadInSec()
        audioStarted = false
        playbackRate = 1.0f
        nextTimedBeatIndex = 0

        if (track.isCustomAudio) {
            val startLane = random.nextInt(1, 3)
            tiles.add(
                Tile(
                    id = nextTileId++,
                    lane = startLane,
                    topY = 0.88f - BASE_TILE_HEIGHT,
                    height = BASE_TILE_HEIGHT,
                    midiNote = 60,
                    isLong = false,
                    isStartTile = true,
                )
            )
            spawnAudioBeatTiles()
        } else {
            spawnNextSynthTile(bottomY = 0.88f, isStartTile = true)
            fillSynthBufferTiles()
        }
        frameTick++
    }

    fun pause() {
        if (phase == GamePhase.PLAYING) {
            stopAllSustainedVoices()
            audioPlayer?.pause()
            phase = GamePhase.PAUSED
        }
    }

    fun resume() {
        if (phase == GamePhase.PAUSED) {
            if (track.isCustomAudio && audioStarted) {
                audioPlayer?.resume()
            }
            phase = GamePhase.PLAYING
        }
    }

    fun dispose() {
        stopAllSustainedVoices()
        audioPlayer?.release()
    }

    fun update(dtSeconds: Float) {
        val dt = dtSeconds.coerceIn(0f, 0.05f)

        for (i in 0 until LANE_COUNT) {
            if (laneFlashAlpha[i] > 0f) {
                laneFlashAlpha[i] = (laneFlashAlpha[i] - dt * 3.8f).coerceAtLeast(0f)
            }
        }
        if (screenShake > 0f) {
            screenShake = (screenShake - dt * 4.5f).coerceAtLeast(0f)
        }
        if (feverPulse > 0f) {
            feverPulse = (feverPulse - dt * 3.2f).coerceAtLeast(0f)
        }
        val targetFever = if (isFever && phase == GamePhase.PLAYING) 1f else 0f
        feverIntensity += (targetFever - feverIntensity) * (dt * 4.5f).coerceAtMost(1f)

        if (speedBannerAlpha > 0f) {
            speedBannerAlpha = (speedBannerAlpha - dt * 0.52f).coerceAtLeast(0f)
            if (speedBannerAlpha <= 0f) speedBannerText = null
        }
        wrongTapMarker?.let { marker ->
            marker.alpha = (marker.alpha - dt * 1.1f).coerceAtLeast(0.35f)
        }

        val rippleIter = ripples.iterator()
        while (rippleIter.hasNext()) {
            val r = rippleIter.next()
            r.progress += dt * 2.7f
            if (r.progress >= 1f) rippleIter.remove()
        }

        val particleIter = particles.iterator()
        while (particleIter.hasNext()) {
            val p = particleIter.next()
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.vy += 0.9f * dt
            p.life -= dt * 2.1f
            if (p.life <= 0f) particleIter.remove()
        }

        val labelIter = floatingLabels.iterator()
        while (labelIter.hasNext()) {
            val l = labelIter.next()
            l.y -= dt * 0.14f
            l.progress += dt * 1.75f
            if (l.progress >= 1f) labelIter.remove()
        }

        if (phase != GamePhase.PLAYING) {
            frameTick++
            return
        }

        if (track.isCustomAudio) {
            updateAudioSyncedFrame(dt)
        } else {
            updateSynthFrame(dt)
        }

        frameTick++
    }

    private fun updateAudioSyncedFrame(dt: Float) {
        if (!audioStarted) {
            audioClockSec += dt * playbackRate
            if (audioClockSec >= 0f) {
                audioStarted = true
                audioClockSec = 0f
                audioPlayer?.start(playbackRate)
            }
        } else {
            audioClockSec = audioPlayer?.pollSmoothTimeSec(dt) ?: (audioClockSec + dt * playbackRate)
        }

        // Apply Bluetooth latency offset: positive offset delays visual tiles to match delayed audio
        val effectiveClockSec = audioClockSec - (audioOffsetMs / 1000f)

        if (!isEndlessMode && track.durationSec > 0f) {
            melodyProgress = (effectiveClockSec / track.durationSec).coerceIn(0f, 1f)
        }

        spawnAudioBeatTiles(effectiveClockSec)

        val tileIter = tiles.iterator()
        var missed = false

        while (tileIter.hasNext()) {
            val tile = tileIter.next()
            if (tile.isStartTile) {
                tile.topY += currentSpeed * dt
                if (tile.state == TileState.HIT) {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                if (tile.topY > 1.35f) tileIter.remove()
                continue
            }

            val bottomY = HIT_ZONE_Y - (tile.beatTimeSec - effectiveClockSec) * currentSpeed
            tile.topY = bottomY - tile.height

            when (tile.state) {
                TileState.HOLDING -> {
                    val dur = tile.beatDurationSec.coerceAtLeast(0.35f)
                    val newProgress = ((effectiveClockSec - tile.beatTimeSec) / dur).coerceIn(0f, 1f)
                    val delta = (newProgress - tile.holdProgress).coerceAtLeast(0f)
                    tile.holdProgress = newProgress
                    tile.holdTickAccum += delta
                    if (tile.holdTickAccum >= 0.25f) {
                        tile.holdTickAccum -= 0.25f
                        score += multiplier
                        spawnParticles(
                            tile.lane,
                            (tile.bottomY - tile.height * tile.holdProgress).coerceIn(0.1f, 0.95f),
                            3,
                            accent = !isFever,
                            gold = isFever,
                        )
                    }
                    if (tile.holdProgress >= 0.94f) {
                        finishHoldTile(tile, fullBonus = true)
                    }
                }
                TileState.HIT -> {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                TileState.ACTIVE -> {
                    if (tile.topY >= 1.0f) {
                        tile.state = TileState.MISSED
                        missed = true
                    }
                }
                TileState.MISSED -> Unit
            }

            if (tile.topY > 1.35f) {
                tileIter.remove()
            }
        }

        if (missed) {
            triggerGameOver(GameOverReason.MISSED_TILE)
            return
        }

        val songEnded = audioStarted &&
            ((audioPlayer?.hasCompleted == true) || audioClockSec >= track.durationSec + 0.25f)
        val hasRemainingActive = tiles.any { !it.isStartTile && it.state == TileState.ACTIVE }

        if (songEnded && !hasRemainingActive) {
            val enteringEndless = !isEndlessMode
            isEndlessMode = true
            melodyProgress = 1f
            lap++
            playbackRate = (1.0f + (lap - 1) * 0.10f).coerceAtMost(1.35f)
            currentSpeed = (track.baseSpeed * playbackRate).coerceAtMost(track.maxSpeed)

            tiles.removeAll { it.state == TileState.HIT }
            nextTimedBeatIndex = 0
            audioClockSec = 0f
            audioPlayer?.restartForEndlessLoop(playbackRate)

            speedBannerText = if (enteringEndless) {
                "БЕСКОНЕЧНЫЙ РЕЖИМ ∞"
            } else {
                "ТЕМП ×" + String.format("%.1f", playbackRate)
            }
            speedBannerAlpha = 1f
            synth.playMilestoneChime()
        }
    }

    private fun updateSynthFrame(dt: Float) {
        val dy = currentSpeed * dt
        val tileIter = tiles.iterator()
        var missed = false

        while (tileIter.hasNext()) {
            val tile = tileIter.next()
            tile.topY += dy

            when (tile.state) {
                TileState.HOLDING -> {
                    val progressDelta = dy / tile.height
                    tile.holdProgress = (tile.holdProgress + progressDelta).coerceAtMost(1f)
                    tile.holdTickAccum += progressDelta
                    if (tile.holdTickAccum >= 0.25f) {
                        tile.holdTickAccum -= 0.25f
                        score += multiplier
                        spawnParticles(
                            tile.lane,
                            (tile.bottomY - tile.height * tile.holdProgress).coerceIn(0.1f, 0.95f),
                            3,
                            accent = !isFever,
                            gold = isFever,
                        )
                    }
                    if (tile.holdProgress >= 0.96f) {
                        finishHoldTile(tile, fullBonus = true)
                    }
                }
                TileState.HIT -> {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                TileState.ACTIVE -> {
                    if (tile.topY >= 1.0f) {
                        tile.state = TileState.MISSED
                        missed = true
                    }
                }
                TileState.MISSED -> Unit
            }

            if (tile.topY > 1.35f) {
                if (tile.voiceId > 0) synth.stopSustainedNote(tile.voiceId)
                tileIter.remove()
            }
        }

        if (missed) {
            triggerGameOver(GameOverReason.MISSED_TILE)
        } else {
            fillSynthBufferTiles()
        }
    }

    fun onPointerDown(pointerId: Long, normalizedX: Float, normalizedY: Float) {
        if (phase != GamePhase.READY && phase != GamePhase.PLAYING) return

        val lane = (normalizedX * LANE_COUNT).toInt().coerceIn(0, LANE_COUNT - 1)
        val hitPadding = if (track.isCustomAudio) AUDIO_HIT_PADDING else SYNTH_HIT_PADDING

        val candidate = tiles
            .filter { it.lane == lane && it.state == TileState.ACTIVE }
            .filter { normalizedY >= it.topY - hitPadding && normalizedY <= it.bottomY + hitPadding }
            .maxByOrNull { it.bottomY }

        if (candidate != null) {
            if (phase == GamePhase.READY) {
                if (!candidate.isStartTile) return
                phase = GamePhase.PLAYING
            }

            laneFlashAlpha[lane] = 0.85f
            laneFlashError[lane] = false

            val tileCenterY = (candidate.topY + candidate.bottomY) * 0.5f
            val isPerfect = !candidate.isStartTile && abs(tileCenterY - HIT_ZONE_Y) < 0.14f

            val wasFever = isFever
            combo++
            totalHits++
            if (combo > maxCombo) maxCombo = combo
            if (isPerfect) perfectHits++

            if (isFever) {
                feverPulse = 1f
                if (!wasFever) {
                    speedBannerText = "FEVER ×$multiplier"
                    speedBannerAlpha = 1f
                    synth.playMilestoneChime()
                }
            }

            val basePoints = if (isPerfect) 2 else 1
            val earned = basePoints * multiplier
            score += earned

            if (!track.isCustomAudio) {
                updateSynthProgressAndPacing()
            }

            onHapticTick(isPerfect || candidate.isLong || candidate.isChord)

            val hitY = normalizedY.coerceIn(candidate.topY, candidate.bottomY)
            val goldEffect = isFever
            ripples.add(
                RippleEffect(
                    lane = lane,
                    centerY = hitY,
                    isAccent = !goldEffect && (isPerfect || candidate.isLong || candidate.isChord),
                    isGold = goldEffect,
                )
            )
            spawnParticles(
                lane = lane,
                centerY = hitY,
                count = if (isFever) 12 else if (isPerfect) 10 else 6,
                accent = !goldEffect && (isPerfect || multiplier >= 2),
                gold = goldEffect,
            )

            val labelText = when {
                candidate.isStartTile -> "GO"
                combo > 0 && combo % 25 == 0 -> "COMBO ×$combo"
                else -> "+$earned"
            }
            floatingLabels.add(
                FloatingLabel(
                    lane = lane,
                    y = (candidate.topY + 0.04f).coerceIn(0.15f, 0.85f),
                    text = labelText,
                    isAccent = !goldEffect && (isPerfect || combo % 25 == 0),
                    isGold = goldEffect,
                )
            )

            if (candidate.isLong) {
                candidate.state = TileState.HOLDING
                candidate.holdingPointerId = pointerId
                candidate.holdProgress = ((candidate.bottomY - hitY) / candidate.height).coerceIn(0.08f, 0.45f)
                if (!track.isCustomAudio) {
                    candidate.voiceId = synth.startSustainedNote(candidate.midiNote)
                }
            } else {
                candidate.state = TileState.HIT
                if (!track.isCustomAudio) {
                    synth.playNote(candidate.midiNote, velocity = if (isPerfect) 1.05 else 0.9)
                }
            }
        } else if (phase == GamePhase.PLAYING) {
            val alreadyHit = tiles.any {
                it.lane == lane &&
                    (it.state == TileState.HIT || it.state == TileState.HOLDING) &&
                    normalizedY >= it.topY - hitPadding &&
                    normalizedY <= it.bottomY + hitPadding
            }
            if (!alreadyHit) {
                laneFlashAlpha[lane] = 1f
                laneFlashError[lane] = true
                wrongTapMarker = WrongTapMarker(
                    lane = lane,
                    topY = (normalizedY - BASE_TILE_HEIGHT * 0.5f).coerceIn(0f, 1f - BASE_TILE_HEIGHT),
                    height = BASE_TILE_HEIGHT,
                )
                ripples.add(RippleEffect(lane = lane, centerY = normalizedY, isError = true))
                triggerGameOver(GameOverReason.WRONG_TAP)
            }
        }
    }

    private fun updateSynthProgressAndPacing() {
        if (track.isEndless) {
            if (totalHits > 0 && totalHits % 32 == 0) {
                advanceSynthLap(banner = null)
            }
            return
        }

        val totalNotes = track.notes.size.coerceAtLeast(1)
        if (!isEndlessMode) {
            melodyProgress = (totalHits.toFloat() / totalNotes).coerceIn(0f, 1f)
            if (totalHits >= totalNotes) {
                isEndlessMode = true
                advanceSynthLap(banner = "БЕСКОНЕЧНЫЙ РЕЖИМ ∞")
            }
        } else if (totalHits % totalNotes == 0) {
            advanceSynthLap(banner = null)
        }
    }

    fun onPointerUp(pointerId: Long) {
        val heldTile = tiles.firstOrNull { it.state == TileState.HOLDING && it.holdingPointerId == pointerId }
        if (heldTile != null) {
            finishHoldTile(heldTile, fullBonus = heldTile.holdProgress >= 0.78f)
        }
    }

    private fun finishHoldTile(tile: Tile, fullBonus: Boolean) {
        if (tile.voiceId > 0) {
            synth.stopSustainedNote(tile.voiceId)
            tile.voiceId = -1
        }
        tile.holdingPointerId = -1L
        tile.state = TileState.HIT
        if (fullBonus) {
            val bonus = 2 * multiplier
            score += bonus
            floatingLabels.add(
                FloatingLabel(
                    lane = tile.lane,
                    y = tile.topY.coerceIn(0.14f, 0.85f),
                    text = "PERFECT +$bonus",
                    isAccent = !isFever,
                    isGold = isFever,
                )
            )
            spawnParticles(
                lane = tile.lane,
                centerY = tile.topY.coerceIn(0.1f, 0.9f),
                count = 12,
                accent = !isFever,
                gold = isFever,
            )
        }
    }

    private fun triggerGameOver(reason: GameOverReason) {
        if (phase == GamePhase.GAME_OVER) return
        stopAllSustainedVoices()
        audioPlayer?.pause()
        phase = GamePhase.GAME_OVER
        gameOverReason = reason
        screenShake = 1f
        synth.playErrorSound()
        onHapticTick(true)

        val finishedMelody = !track.isEndless && isEndlessMode
        achievedRank = TrackRank.compute(
            score = score,
            accuracyPct = accuracyPct,
            finishedMelody = finishedMelody,
        )
        isNewRecord = onGameFinished(score, maxCombo, achievedRank)
    }

    private fun stopAllSustainedVoices() {
        for (t in tiles) {
            if (t.voiceId > 0) {
                synth.stopSustainedNote(t.voiceId)
                t.voiceId = -1
            }
        }
    }

    private fun pickSplitThumbLane(primaryLane: Int): Int {
        // Pair left thumb (0..1) with right thumb (2..3) for comfortable ergonomic double-taps
        return if (primaryLane < 2) {
            if (random.nextBoolean()) 2 else 3
        } else {
            if (random.nextBoolean()) 0 else 1
        }
    }

    private fun spawnAudioBeatTiles(effectiveClockSec: Float = audioClockSec) {
        val beats = track.timedNotes
        val horizon = effectiveClockSec + AUDIO_LOOKAHEAD_SEC
        while (nextTimedBeatIndex < beats.size && beats[nextTimedBeatIndex].timeSec <= horizon) {
            val note = beats[nextTimedBeatIndex]
            val prevGap = if (nextTimedBeatIndex > 0) note.timeSec - beats[nextTimedBeatIndex - 1].timeSec else 1f
            nextTimedBeatIndex++

            val height = if (note.isLong) {
                (note.durationSec * currentSpeed).coerceIn(BASE_TILE_HEIGHT * 1.45f, BASE_TILE_HEIGHT * 2.5f)
            } else {
                BASE_TILE_HEIGHT
            }
            val bottomY = HIT_ZONE_Y - (note.timeSec - effectiveClockSec) * currentSpeed
            val primaryLane = note.lane.coerceIn(0, LANE_COUNT - 1)

            val allowChord = (track.difficulty == Difficulty.HARD || isEndlessMode) &&
                !note.isLong &&
                prevGap >= 0.25f &&
                chordCooldown <= 0 &&
                random.nextFloat() < 0.17f

            if (allowChord) {
                val secondLane = pickSplitThumbLane(primaryLane)
                tiles.add(
                    Tile(
                        id = nextTileId++,
                        lane = primaryLane,
                        topY = bottomY - height,
                        height = height,
                        midiNote = 60,
                        isLong = false,
                        isChord = true,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = 0f,
                    )
                )
                tiles.add(
                    Tile(
                        id = nextTileId++,
                        lane = secondLane,
                        topY = bottomY - height,
                        height = height,
                        midiNote = 67,
                        isLong = false,
                        isChord = true,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = 0f,
                    )
                )
                chordCooldown = 5
            } else {
                if (chordCooldown > 0) chordCooldown--
                tiles.add(
                    Tile(
                        id = nextTileId++,
                        lane = primaryLane,
                        topY = bottomY - height,
                        height = height,
                        midiNote = 60,
                        isLong = note.isLong,
                        isStartTile = false,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = note.durationSec,
                    )
                )
            }
        }
    }

    private fun fillSynthBufferTiles() {
        var highestTopY = tiles.minOfOrNull { it.topY } ?: 0.88f
        while (highestTopY > -1.2f) {
            val spawned = spawnNextSynthTile(bottomY = highestTopY, isStartTile = false)
            highestTopY = spawned.topY
        }
    }

    private fun spawnNextSynthTile(bottomY: Float, isStartTile: Boolean): Tile {
        val melodyNote = nextSynthNote(isStartTile)
        val isLong = !isStartTile && melodyNote.isLong
        val height = if (isStartTile) {
            BASE_TILE_HEIGHT
        } else if (isLong) {
            BASE_TILE_HEIGHT * melodyNote.beats.coerceIn(1.75f, 2.5f)
        } else {
            BASE_TILE_HEIGHT
        }

        val lane = if (isStartTile) {
            random.nextInt(1, 3)
        } else {
            val candidates = (0 until LANE_COUNT).filter { it != lastLane }
            candidates[random.nextInt(candidates.size)]
        }
        lastLane = lane

        val allowChord = !isStartTile &&
            !isLong &&
            (track.difficulty == Difficulty.HARD || isEndlessMode) &&
            chordCooldown <= 0 &&
            random.nextFloat() < (if (isEndlessMode) 0.18f else 0.14f)

        val tile = Tile(
            id = nextTileId++,
            lane = lane,
            topY = bottomY - height,
            height = height,
            midiNote = melodyNote.midiNote,
            isLong = isLong,
            isStartTile = isStartTile,
            isChord = allowChord,
        )
        tiles.add(tile)

        if (allowChord) {
            val secondLane = pickSplitThumbLane(lane)
            // Harmonic fifth or octave below for rich acoustic piano chord!
            val harmonyMidi = if (melodyNote.midiNote >= 67) melodyNote.midiNote - 5 else melodyNote.midiNote + 7
            tiles.add(
                Tile(
                    id = nextTileId++,
                    lane = secondLane,
                    topY = bottomY - height,
                    height = height,
                    midiNote = harmonyMidi,
                    isLong = false,
                    isStartTile = false,
                    isChord = true,
                )
            )
            chordCooldown = 5
        } else if (!isStartTile && chordCooldown > 0) {
            chordCooldown--
        }

        return tile
    }

    private fun nextSynthNote(isStartTile: Boolean): MelodyNote {
        if (track.isEndless) {
            val scale = track.notes
            val idx = random.nextInt(scale.size)
            val isLong = !isStartTile && random.nextFloat() < 0.18f
            return MelodyNote(
                midiNote = scale[idx].midiNote,
                beats = if (isLong) 1.9f else 1.0f,
            )
        }

        val note = track.notes[noteCursor]
        noteCursor = (noteCursor + 1) % track.notes.size
        return note
    }

    private fun advanceSynthLap(banner: String?) {
        lap++
        val nextSpeed = (track.baseSpeed + (lap - 1) * track.speedStepPerLap)
            .coerceAtMost(track.maxSpeed)
        val speedIncreased = nextSpeed > currentSpeed + 0.005f
        if (speedIncreased) {
            currentSpeed = nextSpeed
        }
        val ratio = String.format("%.1f", currentSpeed / track.baseSpeed)
        speedBannerText = banner ?: if (speedIncreased) "ТЕМП ×$ratio" else null
        if (speedBannerText != null) {
            speedBannerAlpha = 1f
            synth.playMilestoneChime()
        }
    }

    private fun spawnParticles(
        lane: Int,
        centerY: Float,
        count: Int,
        accent: Boolean,
        gold: Boolean = false,
    ) {
        val centerX = (lane + 0.5f) / LANE_COUNT
        repeat(count) {
            val angle = random.nextFloat() * (2f * Math.PI.toFloat())
            val speed = 0.14f + random.nextFloat() * 0.28f
            particles.add(
                Particle(
                    x = centerX + (random.nextFloat() - 0.5f) * 0.10f,
                    y = centerY + (random.nextFloat() - 0.5f) * 0.03f,
                    vx = cos(angle) * speed,
                    vy = sin(angle) * speed - 0.18f,
                    radiusDp = 2.2f + random.nextFloat() * 2.8f,
                    isAccent = accent && !gold && random.nextFloat() < 0.65f,
                    isGold = gold && random.nextFloat() < 0.80f,
                )
            )
        }
    }
}
