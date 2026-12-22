package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.AudioClockPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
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
    val holdPath: List<HoldNode> = emptyList(),
    val countsTowardProgress: Boolean = true,
    var holdingPointerX: Float = -1f,
    var offTrackSec: Float = 0f,
) {
    val bottomY: Float get() = topY + height

    val hasSlant: Boolean
        get() = holdPath.size >= 2 && holdPath.any { it.lane != holdPath.first().lane }

    fun laneFAtProgress(progress: Float): Float {
        if (holdPath.size < 2) return lane.toFloat()
        val p = progress.coerceIn(0f, 1f)
        val sorted = if (isHoldPathSorted()) holdPath else holdPath.sortedBy { it.progress }
        if (p <= sorted.first().progress) return sorted.first().lane.toFloat()
        if (p >= sorted.last().progress) return sorted.last().lane.toFloat()
        for (i in 0 until sorted.lastIndex) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (p <= b.progress) {
                val span = b.progress - a.progress
                if (span <= 1e-5f) return b.lane.toFloat()
                val t = ((p - a.progress) / span).coerceIn(0f, 1f)
                return a.lane + (b.lane - a.lane) * t
            }
        }
        return sorted.last().lane.toFloat()
    }

    private fun isHoldPathSorted(): Boolean {
        for (i in 0 until holdPath.lastIndex) {
            if (holdPath[i].progress > holdPath[i + 1].progress) return false
        }
        return true
    }

    fun laneFAtY(normalizedY: Float): Float {
        if (!hasSlant || height <= 1e-5f) return lane.toFloat()
        val p = ((bottomY - normalizedY) / height).coerceIn(0f, 1f)
        return laneFAtProgress(p)
    }

    fun centerXAtProgress(progress: Float): Float =
        (laneFAtProgress(progress) + 0.5f) / GameEngine.LANE_COUNT

    fun centerXAtY(normalizedY: Float): Float =
        (laneFAtY(normalizedY) + 0.5f) / GameEngine.LANE_COUNT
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
 * slanted/bent hold paths with multi-touch accompaniment taps, sequential playlists,
 * pre-launch speed selection with smooth intra-track acceleration, and freeze-free looping.
 */
class GameEngine(
    track: Track,
    private val synth: PianoSynth,
    private val audioOffsetMs: Int = 0,
    private val onHapticTick: ((strong: Boolean) -> Unit)? = null,
    private val onGameFinished: ((score: Int, maxCombo: Int, rank: TrackRank) -> Boolean)? = null,
    private val audioPlayer: AudioClockController? = if (track.isCustomAudio) AudioClockPlayer() else null,
    private val launchConfig: GameLaunchConfig? = null,
    private val onTrackCompleted: ((String) -> Unit)? = null,
) {
    companion object {
        const val LANE_COUNT = 4
        const val BASE_TILE_HEIGHT = 0.215f
        const val HIT_ZONE_Y = 0.78f
        const val SLANT_HIT_HALF_WIDTH = 0.18f
        const val SLANT_TRACK_TOLERANCE = 0.21f
        const val SLANT_OFF_TRACK_GRACE_SEC = 0.14f
        const val LOOP_END_PAUSE_SEC = 1.15f
        const val PLAYLIST_TRANSITION_PAUSE_SEC = 0.90f
        private const val SYNTH_HIT_PADDING = 0.052f
        private const val AUDIO_HIT_PADDING = 0.075f
        private const val AUDIO_LOOKAHEAD_SEC = 2.8f
        private const val ENDLESS_NOTES_PER_LAP = 32
    }

    private val effectiveLaunchConfig: GameLaunchConfig =
        launchConfig ?: GameLaunchConfig(tracks = listOf(track))

    private val startSpeedMultiplier: Float =
        effectiveLaunchConfig.startSpeedMultiplier.coerceIn(
            SpeedProgression.MIN_START_MULTIPLIER,
            SpeedProgression.MAX_START_MULTIPLIER,
        )

    var track by mutableStateOf(effectiveLaunchConfig.primaryTrack)
        private set

    val isPlaylistMode: Boolean
        get() = effectiveLaunchConfig.isPlaylist || effectiveLaunchConfig.tracks.size > 1

    val playlistName: String?
        get() = effectiveLaunchConfig.playlistName

    var playlistIndex by mutableIntStateOf(0)
        private set

    val playlistTotal: Int
        get() = effectiveLaunchConfig.tracks.size

    var isPlaylistCompleted by mutableStateOf(false)
        private set

    var loopTransitionRemainingSec by mutableFloatStateOf(0f)
        private set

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

    var isEndlessMode by mutableStateOf(effectiveLaunchConfig.primaryTrack.isEndless)
        private set

    var melodyProgress by mutableFloatStateOf(0f)
        private set

    var currentSpeed by mutableFloatStateOf(effectiveLaunchConfig.primaryTrack.baseSpeed * startSpeedMultiplier)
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
    private var primaryHitCount = 0
    private var random = Random(System.currentTimeMillis())

    // Deterministic chart state for built-in synth tracks (finite & endless)
    private var synthEvents: List<SynthChartEvent> = emptyList()
    private var synthEventCursor = 0
    private var endlessLaneBalancer = ChartGenerator.LaneBalancer()

    // Audio-clock state for custom MP3/FLAC/WAV/OGG tracks
    private var audioClockSec = -1.45f
    private var audioStarted = false
    private var playbackRate = startSpeedMultiplier
    private var nextTimedBeatIndex = 0
    private var standbyRequested = false
    private var pendingStandbyActivation = false
    private var pendingNextPlaylistIndex = -1
    private var trackCompletionNotified = false

    private fun currentEffectiveAudioClockSec(): Float = audioClockSec - (audioOffsetMs / 1000f)

    private fun computeAudioLeadInSec(firstBeatTimeSec: Float = 0f): Float {
        val visualSpeed = track.baseSpeed.coerceAtLeast(0.4f)
        val offsetSec = audioOffsetMs / 1000f
        val standardLead = -((HIT_ZONE_Y / visualSpeed) + 0.25f)
        val topEntryForFirstBeat = firstBeatTimeSec + offsetSec - ((HIT_ZONE_Y + 0.08f) / visualSpeed)
        return minOf(standardLead, topEntryForFirstBeat)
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
        get() = if (track.isCustomAudio) {
            playbackRate
        } else {
            currentSpeed / track.baseSpeed.coerceAtLeast(0.01f)
        }

    val accuracyPct: Int
        get() = if (totalHits > 0) (perfectHits * 100) / totalHits else 0

    init {
        reset()
    }

    fun reset() {
        stopAllSustainedVoices()
        tiles.clear()
        ripples.clear()
        particles.clear()
        floatingLabels.clear()
        laneFlashAlpha.fill(0f)
        laneFlashError.fill(false)
        wrongTapMarker = null

        track = effectiveLaunchConfig.primaryTrack
        playlistIndex = 0
        isPlaylistCompleted = false
        loopTransitionRemainingSec = 0f
        pendingNextPlaylistIndex = -1
        pendingStandbyActivation = false
        standbyRequested = false
        trackCompletionNotified = false

        phase = GamePhase.READY
        gameOverReason = null
        score = 0
        combo = 0
        maxCombo = 0
        perfectHits = 0
        totalHits = 0
        primaryHitCount = 0
        lap = 1
        isEndlessMode = track.isEndless
        melodyProgress = 0f
        isNewRecord = false
        achievedRank = TrackRank.NONE
        speedBannerText = null
        speedBannerAlpha = 0f
        feverPulse = 0f
        feverIntensity = 0f
        screenShake = 0f

        nextTileId = 1L
        synthEventCursor = 0
        endlessLaneBalancer = ChartGenerator.LaneBalancer()
        nextTimedBeatIndex = 0
        audioStarted = false
        playbackRate = SpeedProgression.computeAudioPlaybackRate(startSpeedMultiplier, lap = 1, lapProgress = 0f)

        if (track.isCustomAudio) {
            val filePath = track.audioFilePath
            if (filePath != null) {
                try {
                    audioPlayer?.prepare(filePath, muted = synth.isMuted)
                } catch (_: Exception) {
                }
            } else {
                audioPlayer?.stopAndReset()
            }

            currentSpeed = track.baseSpeed * playbackRate
            val firstBeatTimeSec = track.timedNotes.firstOrNull()?.timeSec ?: 0f
            audioClockSec = computeAudioLeadInSec(firstBeatTimeSec)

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
                    countsTowardProgress = false,
                )
            )
            spawnAudioBeatTiles(currentEffectiveAudioClockSec())
        } else {
            audioPlayer?.stopAndReset()
            currentSpeed = SpeedProgression.computeSynthSpeed(
                baseSpeed = track.baseSpeed,
                maxSpeed = track.maxSpeed,
                speedStepPerLap = track.speedStepPerLap,
                startMultiplier = startSpeedMultiplier,
                lap = 1,
                lapProgress = 0f,
            )
            initSynthChartForCurrentTrack()
            spawnNextSynthTile(bottomY = 0.88f, isStartTile = true)
            fillSynthBufferTiles()
        }
        frameTick++
    }

    fun pause() {
        if (phase == GamePhase.PLAYING) {
            for (tile in tiles) {
                if (tile.state == TileState.HOLDING) {
                    finishHoldTile(tile, fullBonus = tile.holdProgress >= 0.78f)
                }
            }
            stopAllSustainedVoices()
            audioPlayer?.pause()
            phase = GamePhase.PAUSED
        }
    }

    fun resume() {
        if (phase == GamePhase.PAUSED) {
            if (track.isCustomAudio && audioStarted && loopTransitionRemainingSec <= 0f) {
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

        if (loopTransitionRemainingSec > 0f) {
            updateTransitionPause(dt)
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

    private fun updateTransitionPause(dt: Float) {
        val iter = tiles.iterator()
        while (iter.hasNext()) {
            val tile = iter.next()
            if (tile.state == TileState.HIT) {
                tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                if (tile.hitAnim >= 1f) {
                    iter.remove()
                }
            } else if (tile.topY > 1.35f) {
                iter.remove()
            }
        }

        loopTransitionRemainingSec = (loopTransitionRemainingSec - dt).coerceAtLeast(0f)
        if (loopTransitionRemainingSec <= 0f) {
            finishTransitionPause()
        }
    }

    private fun finishTransitionPause() {
        tiles.removeAll { it.state == TileState.HIT }

        if (pendingNextPlaylistIndex >= 0) {
            val nextIdx = pendingNextPlaylistIndex
            pendingNextPlaylistIndex = -1
            playlistIndex = nextIdx
            val nextTrack = effectiveLaunchConfig.tracks[nextIdx]
            track = nextTrack
            trackCompletionNotified = false
            lap = 1
            isEndlessMode = nextTrack.isEndless
            melodyProgress = 0f
            primaryHitCount = 0
            nextTimedBeatIndex = 0
            audioStarted = false
            standbyRequested = false
            pendingStandbyActivation = true
            tiles.clear()

            if (nextTrack.isCustomAudio) {
                playbackRate = SpeedProgression.computeAudioPlaybackRate(startSpeedMultiplier, lap = 1, lapProgress = 0f)
                currentSpeed = nextTrack.baseSpeed * playbackRate
                val firstBeatTimeSec = nextTrack.timedNotes.firstOrNull()?.timeSec ?: 0f
                audioClockSec = computeAudioLeadInSec(firstBeatTimeSec)
                spawnAudioBeatTiles(currentEffectiveAudioClockSec())
            } else {
                playbackRate = startSpeedMultiplier
                currentSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = nextTrack.baseSpeed,
                    maxSpeed = nextTrack.maxSpeed,
                    speedStepPerLap = nextTrack.speedStepPerLap,
                    startMultiplier = startSpeedMultiplier,
                    lap = 1,
                    lapProgress = 0f,
                )
                initSynthChartForCurrentTrack()
                fillSynthBufferTiles()
            }
            phase = GamePhase.PLAYING
            return
        }

        // Standalone custom audio endless loop restart
        nextTimedBeatIndex = 0
        audioStarted = false
        standbyRequested = false
        pendingStandbyActivation = true
        playbackRate = SpeedProgression.computeAudioPlaybackRate(startSpeedMultiplier, lap, 0f)
        currentSpeed = track.baseSpeed * playbackRate
        val firstBeatTimeSec = track.timedNotes.firstOrNull()?.timeSec ?: 0f
        audioClockSec = computeAudioLeadInSec(firstBeatTimeSec)
        spawnAudioBeatTiles(currentEffectiveAudioClockSec())
    }

    private fun updateAudioSyncedFrame(dt: Float) {
        if (!audioStarted) {
            audioClockSec += dt * playbackRate
            if (audioClockSec >= 0f) {
                audioStarted = true
                audioClockSec = 0f
                if (pendingStandbyActivation) {
                    pendingStandbyActivation = false
                    audioPlayer?.activateStandbyAndStart(playbackRate)
                } else {
                    audioPlayer?.start(playbackRate)
                }
            }
        } else {
            val polled = audioPlayer?.pollSmoothTimeSec(dt)
            audioClockSec = if (audioPlayer?.hasCompleted == true) {
                maxOf(polled ?: audioClockSec, audioClockSec + dt * playbackRate)
            } else {
                polled ?: (audioClockSec + dt * playbackRate)
            }
        }

        // Apply Bluetooth latency offset: positive offset delays visual tiles to match delayed audio
        val effectiveClockSec = currentEffectiveAudioClockSec()

        val rawProgress = if (track.durationSec > 0f) {
            (effectiveClockSec / track.durationSec).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (!isEndlessMode && track.durationSec > 0f) {
            melodyProgress = rawProgress
        }

        // Monotonic intra-track speed ramp (0 < progress < 1) and continuous endless lap progression
        val targetRate = SpeedProgression.computeAudioPlaybackRate(
            startMultiplier = startSpeedMultiplier,
            lap = lap,
            lapProgress = rawProgress,
        )
        if (targetRate > playbackRate) {
            playbackRate = targetRate
        }
        currentSpeed = track.baseSpeed * playbackRate
        if (audioStarted) {
            audioPlayer?.setPlaybackSpeed(playbackRate)
        }

        // Single-shot asynchronous standby pre-preparation near track end (>= 80% or <= 5s left)
        if (!standbyRequested && audioStarted && track.durationSec > 0f &&
            (rawProgress >= 0.80f || (track.durationSec - effectiveClockSec) <= 5.0f)
        ) {
            requestStandbyIfNeeded()
        }

        spawnAudioBeatTiles(effectiveClockSec)

        // Visual positions in audio-time coordinates use constant visualSpeedPerAudioSec = track.baseSpeed
        // because effectiveClockSec already advances at playbackRate audio-seconds per wall-second.
        val visualSpeedPerAudioSec = track.baseSpeed.coerceAtLeast(0.4f)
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

            val bottomY = HIT_ZONE_Y - (tile.beatTimeSec - effectiveClockSec) * visualSpeedPerAudioSec
            tile.topY = bottomY - tile.height

            when (tile.state) {
                TileState.HOLDING -> {
                    val dur = tile.beatDurationSec.coerceAtLeast(0.35f)
                    val computedProgress = ((effectiveClockSec - tile.beatTimeSec) / dur).coerceIn(0f, 1f)
                    val visualProgress = ((tile.bottomY - HIT_ZONE_Y) / tile.height.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    val newProgress = maxOf(tile.holdProgress, computedProgress, visualProgress)
                    val delta = (newProgress - tile.holdProgress).coerceAtLeast(0f)
                    tile.holdProgress = newProgress
                    tile.holdTickAccum += delta

                    if (checkSlantOffTrackBreak(tile, dt)) {
                        finishHoldTile(tile, fullBonus = tile.holdProgress >= 0.82f)
                    } else {
                        if (tile.holdTickAccum >= 0.25f) {
                            tile.holdTickAccum -= 0.25f
                            score += multiplier
                            val sparkLane = tile.laneFAtProgress(tile.holdProgress)
                                .roundToInt()
                                .coerceIn(0, LANE_COUNT - 1)
                            spawnParticles(
                                lane = sparkLane,
                                centerY = (tile.bottomY - tile.height * tile.holdProgress).coerceIn(0.1f, 0.95f),
                                count = 3,
                                accent = !isFever,
                                gold = isFever,
                                centerXOverride = tile.centerXAtProgress(tile.holdProgress),
                            )
                        }
                        if (tile.holdProgress >= 0.92f || tile.topY >= HIT_ZONE_Y + 0.04f) {
                            tile.holdProgress = 1f
                            finishHoldTile(tile, fullBonus = true)
                        }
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
            ((audioPlayer?.hasCompleted == true) ||
                (track.durationSec > 0f && audioClockSec >= track.durationSec + 0.25f))
        val hasRemainingActive = tiles.any {
            !it.isStartTile && (it.state == TileState.ACTIVE || it.state == TileState.HOLDING)
        }

        if (songEnded && !hasRemainingActive) {
            notifyTrackCompletedOnce()

            if (isPlaylistMode) {
                val nextIdx = playlistIndex + 1
                if (nextIdx < effectiveLaunchConfig.tracks.size) {
                    val nextTrack = effectiveLaunchConfig.tracks[nextIdx]
                    if (!standbyRequested && nextTrack.isCustomAudio && nextTrack.audioFilePath != null) {
                        standbyRequested = true
                        audioPlayer?.prepareStandbyAsync(nextTrack.audioFilePath, muted = synth.isMuted)
                    }
                    melodyProgress = 1f
                    tiles.removeAll { it.state == TileState.HIT && it.hitAnim >= 1f }
                    pendingNextPlaylistIndex = nextIdx
                    loopTransitionRemainingSec = PLAYLIST_TRANSITION_PAUSE_SEC
                    pendingStandbyActivation = true
                    speedBannerText = "СЛЕДУЮЩИЙ: ${nextTrack.title}"
                    speedBannerAlpha = 1f
                    synth.playMilestoneChime()
                } else {
                    melodyProgress = 1f
                    completePlaylistSuccessfully()
                }
            } else {
                val enteringEndless = !isEndlessMode
                isEndlessMode = true
                melodyProgress = 1f
                lap++
                playbackRate = SpeedProgression.computeAudioPlaybackRate(startSpeedMultiplier, lap, 0f)
                currentSpeed = track.baseSpeed * playbackRate

                if (!standbyRequested && track.audioFilePath != null) {
                    standbyRequested = true
                    audioPlayer?.prepareStandbyAsync(track.audioFilePath!!, muted = synth.isMuted)
                }

                tiles.removeAll { it.state == TileState.HIT && it.hitAnim >= 1f }
                pendingNextPlaylistIndex = -1
                loopTransitionRemainingSec = LOOP_END_PAUSE_SEC
                pendingStandbyActivation = true

                val ratio = String.format(Locale.US, "%.2f", playbackRate)
                speedBannerText = if (enteringEndless) {
                    "БЕСКОНЕЧНЫЙ РЕЖИМ ∞"
                } else {
                    "КРУГ $lap · ТЕМП ×$ratio"
                }
                speedBannerAlpha = 1f
                synth.playMilestoneChime()
            }
        }
    }

    private fun requestStandbyIfNeeded() {
        val targetPath: String? = if (isPlaylistMode) {
            val nextIdx = playlistIndex + 1
            if (nextIdx < effectiveLaunchConfig.tracks.size) {
                effectiveLaunchConfig.tracks[nextIdx].audioFilePath
            } else {
                null
            }
        } else {
            track.audioFilePath
        }
        if (targetPath != null) {
            standbyRequested = true
            audioPlayer?.prepareStandbyAsync(targetPath, muted = synth.isMuted)
        }
    }

    private fun checkSlantOffTrackBreak(tile: Tile, dt: Float): Boolean {
        if (!tile.hasSlant || tile.holdingPointerX < 0f) return false
        val expectedX = tile.centerXAtProgress(tile.holdProgress)
        return if (abs(tile.holdingPointerX - expectedX) > SLANT_TRACK_TOLERANCE) {
            tile.offTrackSec += dt
            tile.offTrackSec > SLANT_OFF_TRACK_GRACE_SEC
        } else {
            tile.offTrackSec = 0f
            false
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
                    val progressDelta = dy / tile.height.coerceAtLeast(0.01f)
                    val visualProgress = ((tile.bottomY - HIT_ZONE_Y) / tile.height.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    val nextProgress = maxOf(tile.holdProgress + progressDelta, visualProgress).coerceAtMost(1f)
                    val appliedDelta = (nextProgress - tile.holdProgress).coerceAtLeast(0f)
                    tile.holdProgress = nextProgress
                    tile.holdTickAccum += appliedDelta

                    if (checkSlantOffTrackBreak(tile, dt)) {
                        finishHoldTile(tile, fullBonus = tile.holdProgress >= 0.82f)
                    } else {
                        if (tile.holdTickAccum >= 0.25f) {
                            tile.holdTickAccum -= 0.25f
                            score += multiplier
                            val sparkLane = tile.laneFAtProgress(tile.holdProgress)
                                .roundToInt()
                                .coerceIn(0, LANE_COUNT - 1)
                            spawnParticles(
                                lane = sparkLane,
                                centerY = (tile.bottomY - tile.height * tile.holdProgress).coerceIn(0.1f, 0.95f),
                                count = 3,
                                accent = !isFever,
                                gold = isFever,
                                centerXOverride = tile.centerXAtProgress(tile.holdProgress),
                            )
                        }
                        if (tile.holdProgress >= 0.92f || tile.topY >= HIT_ZONE_Y + 0.04f) {
                            tile.holdProgress = 1f
                            finishHoldTile(tile, fullBonus = true)
                        }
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
        if (phase == GamePhase.PLAYING && loopTransitionRemainingSec > 0f) return

        val lane = (normalizedX * LANE_COUNT).toInt().coerceIn(0, LANE_COUNT - 1)
        val hitPadding = if (track.isCustomAudio) AUDIO_HIT_PADDING else SYNTH_HIT_PADDING

        // 1. Prioritize exact-lane match (including interpolated lane for slanted holds)
        val exactLaneCandidate = tiles
            .filter { it.state == TileState.ACTIVE }
            .filter { normalizedY >= it.topY - hitPadding && normalizedY <= it.bottomY + hitPadding }
            .filter { tile ->
                if (tile.hasSlant) {
                    tile.laneFAtY(normalizedY).roundToInt().coerceIn(0, LANE_COUNT - 1) == lane
                } else {
                    tile.lane == lane
                }
            }
            .maxByOrNull { it.bottomY }

        // 2. Fallback to slanted hold corridor if no exact-lane match exists
        val candidate = exactLaneCandidate ?: tiles
            .filter { it.state == TileState.ACTIVE && it.hasSlant }
            .filter { normalizedY >= it.topY - hitPadding && normalizedY <= it.bottomY + hitPadding }
            .filter { abs(normalizedX - it.centerXAtY(normalizedY)) <= SLANT_HIT_HALF_WIDTH }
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
            if (candidate.countsTowardProgress) {
                primaryHitCount++
            }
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

            if (!track.isCustomAudio && candidate.countsTowardProgress) {
                updateSynthProgressAndPacing()
            }

            onHapticTick?.invoke(isPerfect || candidate.isLong || candidate.isChord)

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
                candidate.holdingPointerX = normalizedX
                candidate.offTrackSec = 0f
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
                (it.state == TileState.HIT || it.state == TileState.HOLDING) &&
                    normalizedY >= it.topY - hitPadding &&
                    normalizedY <= it.bottomY + hitPadding &&
                    (it.lane == lane ||
                        (it.hasSlant && abs(normalizedX - it.centerXAtY(normalizedY)) <= SLANT_HIT_HALF_WIDTH))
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

    fun onPointerMove(pointerId: Long, normalizedX: Float, @Suppress("UNUSED_PARAMETER") normalizedY: Float) {
        if (phase != GamePhase.PLAYING) return
        val heldTile = tiles.firstOrNull {
            it.state == TileState.HOLDING && it.holdingPointerId == pointerId
        } ?: return
        heldTile.holdingPointerX = normalizedX.coerceIn(0f, 1f)
    }

    fun onPointerUp(pointerId: Long) {
        val heldTile = tiles.firstOrNull { it.state == TileState.HOLDING && it.holdingPointerId == pointerId }
        if (heldTile != null) {
            finishHoldTile(heldTile, fullBonus = heldTile.holdProgress >= 0.78f)
        }
    }

    private fun updateSynthProgressAndPacing() {
        if (track.isEndless) {
            val lapProgress = (primaryHitCount % ENDLESS_NOTES_PER_LAP).toFloat() / ENDLESS_NOTES_PER_LAP
            if (primaryHitCount > 0 && primaryHitCount % ENDLESS_NOTES_PER_LAP == 0) {
                advanceSynthLap(banner = null)
                if (lap >= 2) {
                    notifyTrackCompletedOnce()
                }
            } else {
                val nextSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = track.baseSpeed,
                    maxSpeed = track.maxSpeed,
                    speedStepPerLap = track.speedStepPerLap,
                    startMultiplier = startSpeedMultiplier,
                    lap = lap,
                    lapProgress = lapProgress,
                )
                if (nextSpeed > currentSpeed) {
                    currentSpeed = nextSpeed
                }
            }
            return
        }

        val totalNotes = track.notes.size.coerceAtLeast(1)
        if (!isEndlessMode) {
            melodyProgress = (primaryHitCount.toFloat() / totalNotes).coerceIn(0f, 1f)
            if (primaryHitCount >= totalNotes) {
                isEndlessMode = true
                notifyTrackCompletedOnce()
                advanceSynthLap(banner = "БЕСКОНЕЧНЫЙ РЕЖИМ ∞")
            } else {
                val nextSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = track.baseSpeed,
                    maxSpeed = track.maxSpeed,
                    speedStepPerLap = track.speedStepPerLap,
                    startMultiplier = startSpeedMultiplier,
                    lap = lap,
                    lapProgress = melodyProgress,
                )
                if (nextSpeed > currentSpeed) {
                    currentSpeed = nextSpeed
                }
            }
        } else {
            val endlessProgress = (primaryHitCount % totalNotes).toFloat() / totalNotes
            if (primaryHitCount % totalNotes == 0) {
                advanceSynthLap(banner = null)
            } else {
                val nextSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = track.baseSpeed,
                    maxSpeed = track.maxSpeed,
                    speedStepPerLap = track.speedStepPerLap,
                    startMultiplier = startSpeedMultiplier,
                    lap = lap,
                    lapProgress = endlessProgress,
                )
                if (nextSpeed > currentSpeed) {
                    currentSpeed = nextSpeed
                }
            }
        }
    }

    private fun finishHoldTile(tile: Tile, fullBonus: Boolean) {
        if (tile.voiceId > 0) {
            synth.stopSustainedNote(tile.voiceId)
            tile.voiceId = -1
        }
        tile.holdingPointerId = -1L
        tile.holdingPointerX = -1f
        tile.offTrackSec = 0f
        tile.state = TileState.HIT
        if (fullBonus) {
            val bonus = 2 * multiplier
            score += bonus
            val endLane = tile.laneFAtProgress(tile.holdProgress)
                .roundToInt()
                .coerceIn(0, LANE_COUNT - 1)
            floatingLabels.add(
                FloatingLabel(
                    lane = endLane,
                    y = tile.topY.coerceIn(0.14f, 0.85f),
                    text = "PERFECT +$bonus",
                    isAccent = !isFever,
                    isGold = isFever,
                )
            )
            spawnParticles(
                lane = endLane,
                centerY = tile.topY.coerceIn(0.1f, 0.9f),
                count = 12,
                accent = !isFever,
                gold = isFever,
                centerXOverride = tile.centerXAtProgress(tile.holdProgress),
            )
        }
    }

    private fun notifyTrackCompletedOnce() {
        if (!trackCompletionNotified) {
            trackCompletionNotified = true
            onTrackCompleted?.invoke(track.id)
        }
    }

    private fun completePlaylistSuccessfully() {
        if (phase == GamePhase.GAME_OVER) return
        stopAllSustainedVoices()
        audioPlayer?.pause()
        isPlaylistCompleted = true
        phase = GamePhase.GAME_OVER
        gameOverReason = null
        screenShake = 0f
        synth.playMilestoneChime()
        onHapticTick?.invoke(true)

        achievedRank = TrackRank.compute(
            score = score,
            accuracyPct = accuracyPct,
            finishedMelody = true,
        )
        isNewRecord = onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false
    }

    private fun triggerGameOver(reason: GameOverReason) {
        if (phase == GamePhase.GAME_OVER) return
        for (tile in tiles) {
            tile.holdingPointerId = -1L
            tile.holdingPointerX = -1f
            tile.offTrackSec = 0f
        }
        stopAllSustainedVoices()
        audioPlayer?.pause()
        phase = GamePhase.GAME_OVER
        gameOverReason = reason
        screenShake = 1f
        synth.playErrorSound()
        onHapticTick?.invoke(true)

        val finishedMelody = (!track.isEndless && isEndlessMode) || isPlaylistCompleted
        achievedRank = TrackRank.compute(
            score = score,
            accuracyPct = accuracyPct,
            finishedMelody = finishedMelody,
        )
        isNewRecord = onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false
    }

    private fun stopAllSustainedVoices() {
        for (t in tiles) {
            if (t.voiceId > 0) {
                synth.stopSustainedNote(t.voiceId)
                t.voiceId = -1
            }
        }
    }

    private fun spawnAudioBeatTiles(effectiveClockSec: Float = currentEffectiveAudioClockSec()) {
        val beats = track.timedNotes
        val visualSpeed = track.baseSpeed.coerceAtLeast(0.4f)
        val horizon = effectiveClockSec + AUDIO_LOOKAHEAD_SEC

        while (nextTimedBeatIndex < beats.size && beats[nextTimedBeatIndex].timeSec <= horizon) {
            val note = beats[nextTimedBeatIndex++]
            val height = if (note.isLong) {
                (note.durationSec * visualSpeed).coerceIn(BASE_TILE_HEIGHT * 1.45f, BASE_TILE_HEIGHT * 2.5f)
            } else {
                BASE_TILE_HEIGHT
            }
            val bottomY = HIT_ZONE_Y - (note.timeSec - effectiveClockSec) * visualSpeed
            val primaryLane = note.lane.coerceIn(0, LANE_COUNT - 1)
            val countsPrimary = !note.isAccompaniment

            if (note.isChord && !note.isLong && note.chordLane in 0 until LANE_COUNT) {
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
                        countsTowardProgress = countsPrimary,
                    )
                )
                tiles.add(
                    Tile(
                        id = nextTileId++,
                        lane = note.chordLane.coerceIn(0, LANE_COUNT - 1),
                        topY = bottomY - height,
                        height = height,
                        midiNote = 67,
                        isLong = false,
                        isChord = true,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = 0f,
                        countsTowardProgress = false,
                    )
                )
            } else {
                tiles.add(
                    Tile(
                        id = nextTileId++,
                        lane = primaryLane,
                        topY = bottomY - height,
                        height = height,
                        midiNote = 60,
                        isLong = note.isLong,
                        isStartTile = false,
                        isChord = false,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = if (note.isLong) note.durationSec else 0f,
                        holdPath = if (note.isLong) note.holdPath else emptyList(),
                        countsTowardProgress = countsPrimary,
                    )
                )
            }
        }
    }

    private fun initSynthChartForCurrentTrack() {
        synthEvents = if (track.isEndless) {
            generateBalancedEndlessBatch(count = ENDLESS_NOTES_PER_LAP)
        } else {
            ChartGenerator.generateSynthChart(track, seed = random.nextLong())
        }
        synthEventCursor = 0
    }

    private fun generateBalancedEndlessBatch(count: Int): List<SynthChartEvent> {
        val baseEvents = ChartGenerator.generateSynthChart(track, seed = random.nextLong())
        if (baseEvents.isEmpty()) return emptyList()
        // Re-align lanes using persistent endlessLaneBalancer so long endless runs stay balanced across laps
        var prevChordLanes: Set<Int> = emptySet()
        return baseEvents.take(count).map { ev ->
            val forbidden = prevChordLanes
            val preGapY = if (prevChordLanes.isNotEmpty()) {
                maxOf(ev.preGapY, BASE_TILE_HEIGHT * 0.65f)
            } else {
                ev.preGapY
            }
            if (ev.isLong && ev.accompanimentTaps.isNotEmpty()) {
                val tapsOnLeft = endlessLaneBalancer.preferLeftHalfFor(ev.accompanimentTaps.size)
                val holdHalf = if (tapsOnLeft) setOf(2, 3) else setOf(0, 1)
                val tapHalf = if (tapsOnLeft) setOf(0, 1) else setOf(2, 3)
                val holdLane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.lane,
                    forbiddenLanes = ((0 until LANE_COUNT).toSet() - holdHalf) + forbidden,
                )
                val remappedPath = if (ev.holdPath.size >= 2) {
                    ev.holdPath.mapIndexed { idx, node ->
                        val l = if (idx == 0) {
                            holdLane
                        } else {
                            val minL = if (holdLane < 2) 0 else 2
                            val maxL = if (holdLane < 2) 1 else 3
                            node.lane.coerceIn(minL, maxL)
                        }
                        HoldNode(node.progress, l)
                    }
                } else {
                    emptyList()
                }
                val remappedTaps = ev.accompanimentTaps.map { tap ->
                    val tapLane = endlessLaneBalancer.pickLane(
                        preferredLane = tap.lane,
                        forbiddenLanes = holdHalf,
                    )
                    tap.copy(lane = tapLane)
                }
                prevChordLanes = emptySet()
                ev.copy(
                    lane = holdLane,
                    holdPath = remappedPath,
                    preGapY = preGapY,
                    accompanimentTaps = remappedTaps,
                )
            } else if (ev.isChord && ev.chordLane in 0 until LANE_COUNT) {
                val primaryLane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.lane,
                    forbiddenLanes = forbidden,
                )
                val sameHalf = if (primaryLane < 2) setOf(0, 1) else setOf(2, 3)
                val secondLane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.chordLane,
                    forbiddenLanes = sameHalf,
                    allowRepeat = true,
                )
                prevChordLanes = setOf(primaryLane, secondLane)
                ev.copy(
                    lane = primaryLane,
                    chordLane = secondLane,
                    preGapY = preGapY,
                )
            } else {
                val lane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.lane,
                    forbiddenLanes = forbidden,
                )
                val remappedPath = if (ev.isLong && ev.holdPath.size >= 2) {
                    ev.holdPath.mapIndexed { idx, node ->
                        HoldNode(node.progress, if (idx == 0) lane else node.lane)
                    }
                } else {
                    ev.holdPath
                }
                prevChordLanes = emptySet()
                ev.copy(
                    lane = lane,
                    holdPath = remappedPath,
                    preGapY = preGapY,
                )
            }
        }
    }

    private fun nextSynthEvent(): SynthChartEvent {
        if (synthEvents.isEmpty() || synthEventCursor >= synthEvents.size) {
            synthEvents = if (track.isEndless) {
                generateBalancedEndlessBatch(count = ENDLESS_NOTES_PER_LAP)
            } else {
                ChartGenerator.generateSynthChart(track, seed = random.nextLong())
            }
            synthEventCursor = 0
        }
        return if (synthEvents.isNotEmpty()) {
            synthEvents[synthEventCursor++]
        } else {
            SynthChartEvent(
                index = 0,
                midiNote = 60,
                lane = random.nextInt(LANE_COUNT),
                height = BASE_TILE_HEIGHT,
                isLong = false,
            )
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
        val event = nextSynthEvent()

        if (isStartTile) {
            val startLane = if (event.lane in 1..2) event.lane else random.nextInt(1, 3)
            val startTile = Tile(
                id = nextTileId++,
                lane = startLane,
                topY = bottomY - BASE_TILE_HEIGHT,
                height = BASE_TILE_HEIGHT,
                midiNote = event.midiNote,
                isLong = false,
                isStartTile = true,
                isChord = false,
                countsTowardProgress = true,
            )
            tiles.add(startTile)
            return startTile
        }

        val actualBottomY = bottomY - event.preGapY
        val tile = Tile(
            id = nextTileId++,
            lane = event.lane.coerceIn(0, LANE_COUNT - 1),
            topY = actualBottomY - event.height,
            height = event.height,
            midiNote = event.midiNote,
            isLong = event.isLong,
            isStartTile = false,
            isChord = event.isChord,
            holdPath = if (event.isLong) event.holdPath else emptyList(),
            countsTowardProgress = event.countsTowardMelodyProgress,
        )
        tiles.add(tile)

        if (event.isChord && !event.isLong && event.chordLane in 0 until LANE_COUNT) {
            tiles.add(
                Tile(
                    id = nextTileId++,
                    lane = event.chordLane.coerceIn(0, LANE_COUNT - 1),
                    topY = actualBottomY - event.height,
                    height = event.height,
                    midiNote = event.chordMidiNote,
                    isLong = false,
                    isStartTile = false,
                    isChord = true,
                    countsTowardProgress = false,
                )
            )
        }

        if (event.isLong && event.accompanimentTaps.isNotEmpty()) {
            for (acc in event.accompanimentTaps) {
                val accCenterY = actualBottomY - acc.offsetFractionFromBottom * event.height
                val accTopY = (accCenterY - acc.height * 0.5f)
                    .coerceIn(actualBottomY - event.height, actualBottomY - acc.height)
                tiles.add(
                    Tile(
                        id = nextTileId++,
                        lane = acc.lane.coerceIn(0, LANE_COUNT - 1),
                        topY = accTopY,
                        height = acc.height,
                        midiNote = acc.midiNote,
                        isLong = false,
                        isStartTile = false,
                        isChord = false,
                        countsTowardProgress = false,
                    )
                )
            }
        }

        return tile
    }

    private fun advanceSynthLap(banner: String?) {
        lap++
        val prevSpeed = currentSpeed
        val nextSpeed = SpeedProgression.computeSynthSpeed(
            baseSpeed = track.baseSpeed,
            maxSpeed = track.maxSpeed,
            speedStepPerLap = track.speedStepPerLap,
            startMultiplier = startSpeedMultiplier,
            lap = lap,
            lapProgress = 0f,
        )
        currentSpeed = maxOf(prevSpeed, nextSpeed)
        val speedIncreased = currentSpeed > prevSpeed + 0.005f
        val ratio = String.format(Locale.US, "%.2f", currentSpeed / track.baseSpeed.coerceAtLeast(0.01f))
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
        centerXOverride: Float? = null,
    ) {
        val centerX = centerXOverride ?: ((lane + 0.5f) / LANE_COUNT)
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
