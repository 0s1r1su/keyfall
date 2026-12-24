package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import com.keyfall.app.audio.AudioClockController
import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import com.keyfall.app.util.AppLog
import java.util.Locale
import kotlin.math.abs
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

enum class HapticCue {
    LIGHT_TAP,
    PERFECT,
    HOLD_PULSE,
    MILESTONE_DOUBLE,
    ERROR,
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
    var height: Float,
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
    val isGold: Boolean = false,
) {
    val sortedHoldPath: List<HoldNode> = sortHoldPathOnce(holdPath)

    val hasSlant: Boolean = computeHasSlant(sortedHoldPath)

    val bottomY: Float get() = topY + height

    fun laneFAtProgress(progress: Float): Float {
        if (sortedHoldPath.size < 2) return lane.toFloat()
        val p = progress.coerceIn(0f, 1f)
        if (p <= sortedHoldPath.first().progress) return sortedHoldPath.first().lane.toFloat()
        if (p >= sortedHoldPath.last().progress) return sortedHoldPath.last().lane.toFloat()
        for (i in 0 until sortedHoldPath.lastIndex) {
            val a = sortedHoldPath[i]
            val b = sortedHoldPath[i + 1]
            if (p <= b.progress) {
                val span = b.progress - a.progress
                if (span <= 1e-5f) return b.lane.toFloat()
                val t = ((p - a.progress) / span).coerceIn(0f, 1f)
                return a.lane + (b.lane - a.lane) * t
            }
        }
        return sortedHoldPath.last().lane.toFloat()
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

    companion object {
        private fun sortHoldPathOnce(path: List<HoldNode>): List<HoldNode> {
            if (path.size < 2) return path
            for (i in 0 until path.lastIndex) {
                if (path[i].progress > path[i + 1].progress) {
                    return path.sortedBy { it.progress }
                }
            }
            return path
        }

        private fun computeHasSlant(sorted: List<HoldNode>): Boolean {
            if (sorted.size < 2) return false
            val firstLane = sorted[0].lane
            for (i in 1 until sorted.size) {
                if (sorted[i].lane != firstLane) return true
            }
            return false
        }
    }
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
    var x: Float = 0f,
    var y: Float = 0f,
    var vx: Float = 0f,
    var vy: Float = 0f,
    var radiusDp: Float = 0f,
    var life: Float = 0f,
    var isAccent: Boolean = false,
    var isGold: Boolean = false,
    var colorKind: Int = 0,
    var active: Boolean = false,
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
    var onHapticTick: ((strong: Boolean) -> Unit)? = null,
    var onGameFinished: ((score: Int, maxCombo: Int, rank: TrackRank) -> Boolean)? = null,
    private val audioPlayer: AudioClockController? = null,
    private val launchConfig: GameLaunchConfig? = null,
    var onTrackCompleted: ((String) -> Unit)? = null,
    var onHapticCue: ((HapticCue) -> Unit)? = null,
) {
    companion object {
        private const val TAG = "GameEngine"
        const val LANE_COUNT = 4
        const val BASE_TILE_HEIGHT = 0.215f
        const val HIT_ZONE_Y = 0.78f
        const val SLANT_HIT_HALF_WIDTH = 0.18f
        const val SLANT_TRACK_TOLERANCE = 0.21f
        const val SLANT_OFF_TRACK_GRACE_SEC = 0.14f
        const val LOOP_END_PAUSE_SEC = 1.15f
        const val PLAYLIST_TRANSITION_PAUSE_SEC = 0.90f
        private const val SYNTH_HIT_PADDING = 0.055f
        private const val AUDIO_HIT_PADDING = 0.075f
        private const val SYNTH_BOTTOM_GRACE = 0.115f
        private const val AUDIO_BOTTOM_GRACE = 0.130f
        private const val MAX_BOTTOM_GRACE = 0.145f
        private const val HIT_TIMING_WINDOW_SEC = 0.145f
        private const val AUDIO_TIMING_WINDOW_SEC = 0.165f
        internal const val AUDIO_LOOKAHEAD_SEC = 2.8f
        internal const val ENDLESS_NOTES_PER_LAP = 32
    }

    private val effectiveLaunchConfig: GameLaunchConfig =
        launchConfig ?: GameLaunchConfig(tracks = listOf(track))

    private val startSpeedMultiplier: Float =
        effectiveLaunchConfig.startSpeedMultiplier.coerceIn(
            SpeedProgression.MIN_START_MULTIPLIER,
            SpeedProgression.MAX_START_MULTIPLIER,
        )

    private var random = Random(System.currentTimeMillis())

    val effects = EffectsSystem()
    private val scoreKeeper = ScoreKeeper()
    private val playlistController = PlaylistController(effectiveLaunchConfig)
    private val synthFeeder = SynthChartFeeder(playlistController.currentTrack, random)
    private val audioFeeder = AudioChartFeeder(playlistController.currentTrack)

    var track by mutableStateOf(playlistController.currentTrack)
        private set

    val isPlaylistMode: Boolean
        get() = playlistController.isPlaylistMode

    val playlistName: String?
        get() = playlistController.playlistName

    val playlistIndex: Int
        get() = playlistController.playlistIndex

    val playlistTotal: Int
        get() = playlistController.playlistTotal

    val isPlaylistCompleted: Boolean
        get() = playlistController.isPlaylistCompleted

    val isMarathonMode: Boolean
        get() = playlistController.isMarathonMode

    val marathonLap: Int
        get() = playlistController.marathonLap

    val chillMode: Boolean
        get() = effectiveLaunchConfig.chillMode

    val startInEndless: Boolean
        get() = effectiveLaunchConfig.startInEndless

    var canContinueEndless by mutableStateOf(false)
        private set

    var loopTransitionRemainingSec by mutableFloatStateOf(0f)
        private set

    var phase by mutableStateOf(GamePhase.READY)
        private set

    var gameOverReason by mutableStateOf<GameOverReason?>(null)
        private set

    val score: Int
        get() = scoreKeeper.score

    val combo: Int
        get() = scoreKeeper.combo

    val maxCombo: Int
        get() = scoreKeeper.maxCombo

    val perfectHits: Int
        get() = scoreKeeper.perfectHits

    val totalHits: Int
        get() = scoreKeeper.totalHits

    val missCount: Int
        get() = scoreKeeper.missCount

    val feverBarProgress: Float
        get() = scoreKeeper.feverBarProgress

    val isFullCombo: Boolean
        get() = scoreKeeper.isFullCombo

    val isAllPerfect: Boolean
        get() = scoreKeeper.isAllPerfect

    val hitOffsetsMs: List<Float>
        get() = scoreKeeper.hitOffsetsMs

    val averageHitOffsetMs: Float
        get() = scoreKeeper.averageHitOffsetMs

    private var chillMissedPrimaryCount: Int = 0

    var lap by mutableIntStateOf(1)
        private set

    var isEndlessMode by mutableStateOf(
        playlistController.currentTrack.isEndless || effectiveLaunchConfig.startInEndless
    )
        private set

    var melodyProgress by mutableFloatStateOf(0f)
        private set

    var currentSpeed by mutableFloatStateOf(playlistController.currentTrack.baseSpeed * startSpeedMultiplier)
        private set

    var userHighwaySpeedMultiplier by mutableFloatStateOf(startSpeedMultiplier)
        private set

    private var playbackRate by mutableFloatStateOf(startSpeedMultiplier)

    var isNewRecord by mutableStateOf(false)
        private set

    var achievedRank by mutableStateOf(TrackRank.NONE)
        private set

    var speedBannerText by mutableStateOf<String?>(null)
        private set

    // Plain Float values delegated to EffectsSystem (read only in graphicsLayer / Canvas draw phase)
    val speedBannerAlpha: Float
        get() = effects.speedBannerAlpha

    val feverPulse: Float
        get() = effects.feverPulse

    val feverIntensity: Float
        get() = effects.feverIntensity

    val screenShake: Float
        get() = effects.screenShake

    val cameraShakeOffsetXDp: Float
        get() = effects.cameraShakeOffsetXDp

    val cameraShakeOffsetYDp: Float
        get() = effects.cameraShakeOffsetYDp

    var frameTick by mutableLongStateOf(0L)
        private set

    var audioError by mutableStateOf<String?>(null)
        private set

    var isDisposed: Boolean = false
        private set

    val tiles = mutableListOf<Tile>()

    val particlePool: Array<Particle>
        get() = effects.particlePool

    val particles: List<Particle>
        get() = effects.activeParticlesSnapshot()

    val ripples: List<RippleEffect>
        get() = effects.ripples

    val floatingLabels: List<FloatingLabel>
        get() = effects.floatingLabels

    val laneFlashAlpha: FloatArray
        get() = effects.laneFlashAlpha

    val laneFlashError: BooleanArray
        get() = effects.laneFlashError

    val wrongTapMarker: WrongTapMarker?
        get() = effects.wrongTapMarker

    private var nextTileId = 1L

    // Audio-clock state for custom MP3/FLAC/WAV/OGG tracks
    private var audioClockSec = -1.45f
    private var audioStarted = false
    private var standbyRequested = false
    private var pendingStandbyActivation = false

    // Real-time FFT & drop modifier state
    private val spectrumBandsScratch = FloatArray(3)
    private var activeSpectrumTimeline: AudioSpectrumTimeline? = null
    private var wasInDrop = false
    private var synthDropTimerSec = 0f
    private var synthDropCooldownSec = 0f

    val currentSongTimeSec: Float
        get() = currentEffectiveAudioClockSec()

    private fun currentEffectiveAudioClockSec(): Float = audioClockSec - (audioOffsetMs / 1000f)

    val multiplier: Int
        get() = scoreKeeper.multiplier

    val isFever: Boolean
        get() = scoreKeeper.isFever

    val speedRatio: Float
        get() = if (track.isCustomAudio) {
            playbackRate
        } else {
            currentSpeed / track.baseSpeed.coerceAtLeast(0.01f)
        }

    val accuracyPct: Int
        get() = scoreKeeper.accuracyPct

    init {
        audioPlayer?.setErrorListener { message ->
            audioError = message
        }
        reset()
    }

    fun dismissAudioError() {
        audioError = null
    }

    fun reset() {
        if (isDisposed) return
        stopAllSustainedVoices()

        playlistController.reset()
        val initialTrack = playlistController.currentTrack
        if (initialTrack.isCustomAudio) {
            val filePath = initialTrack.audioFilePath
            if (filePath != null) {
                try {
                    audioPlayer?.prepare(filePath, muted = synth.isMuted)
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to prepare custom audio track: $filePath", e)
                    Snapshot.withMutableSnapshot {
                        audioError = e.localizedMessage ?: "Не удалось загрузить аудиофайл"
                    }
                }
            } else {
                audioPlayer?.stopAndReset()
            }
        } else {
            audioPlayer?.stopAndReset()
        }

        Snapshot.withMutableSnapshot {
            tiles.clear()
            effects.reset()
            scoreKeeper.reset()
            playlistController.reset()
            val startTrack = playlistController.currentTrack

            track = startTrack
            synthFeeder.setTrack(startTrack)
            audioFeeder.setTrack(startTrack)

            loopTransitionRemainingSec = 0f
            pendingStandbyActivation = false
            standbyRequested = false
            audioError = null

            phase = GamePhase.READY
            gameOverReason = null
            canContinueEndless = false
            chillMissedPrimaryCount = 0
            lap = 1
            isEndlessMode = startTrack.isEndless || effectiveLaunchConfig.startInEndless
            melodyProgress = 0f
            isNewRecord = false
            achievedRank = TrackRank.NONE
            speedBannerText = null

            nextTileId = 1L
            audioStarted = false
            wasInDrop = false
            synthDropTimerSec = 0f
            synthDropCooldownSec = 0f
            userHighwaySpeedMultiplier = startSpeedMultiplier
            playbackRate = SpeedProgression.computeHighwaySpeedMultiplier(userHighwaySpeedMultiplier, lap = 1, lapProgress = 0f)

            if (startTrack.isCustomAudio) {
                activeSpectrumTimeline = loadSpectrumForTrack(startTrack)
                currentSpeed = startTrack.baseSpeed * playbackRate
                val firstBeatTimeSec = startTrack.timedNotes.firstOrNull()?.timeSec ?: 0f
                audioClockSec = audioFeeder.computeAudioLeadInSec(
                    audioOffsetMs = audioOffsetMs,
                    firstBeatTimeSec = firstBeatTimeSec,
                    highwaySpeed = currentSpeed,
                )

                val startLane = random.nextInt(1, 3)
                audioFeeder.spawnStartTile(startLane, tiles) { nextTileId++ }
                audioFeeder.spawnForClock(
                    effectiveClockSec = currentEffectiveAudioClockSec(),
                    highwaySpeed = currentSpeed,
                    tiles = tiles,
                ) { nextTileId++ }
            } else {
                activeSpectrumTimeline = null
                currentSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = startTrack.baseSpeed,
                    maxSpeed = startTrack.maxSpeed,
                    speedStepPerLap = startTrack.speedStepPerLap,
                    startMultiplier = userHighwaySpeedMultiplier,
                    lap = 1,
                    lapProgress = 0f,
                )
                synthFeeder.reset()
                synthFeeder.spawnStartTile(bottomY = 0.88f, tiles = tiles) { nextTileId++ }
                synthFeeder.spawnUpTo(horizon = -1.2f, tiles = tiles) { nextTileId++ }
            }
            frameTick++
        }
    }

    /**
     * Dynamically changes Highway Speed without touching audio playback speed (which stays at 1.0x).
     */
    fun setHighwaySpeedMultiplier(multiplier: Float) {
        if (isDisposed) return
        val clamped = multiplier.coerceIn(
            SpeedProgression.MIN_HIGHWAY_MULTIPLIER,
            SpeedProgression.MAX_HIGHWAY_MULTIPLIER,
        )
        userHighwaySpeedMultiplier = clamped
        if (track.isCustomAudio) {
            val rawProgress = if (!isEndlessMode) melodyProgress else 0f
            val baseMult = SpeedProgression.computeHighwaySpeedMultiplier(clamped, lap, rawProgress)
            val dropBoost = 1f + effects.dropIntensity * 0.24f
            playbackRate = baseMult * dropBoost
            currentSpeed = track.baseSpeed * playbackRate
            if (phase == GamePhase.READY) {
                val effectiveClock = currentEffectiveAudioClockSec()
                for (i in tiles.indices) {
                    val t = tiles[i]
                    if (t.isStartTile) continue
                    if (t.isLong && t.beatDurationSec > 0f) {
                        t.height = (t.beatDurationSec * currentSpeed).coerceIn(
                            BASE_TILE_HEIGHT * 1.35f,
                            BASE_TILE_HEIGHT * 5.0f,
                        )
                    }
                    val bottomY = HIT_ZONE_Y - (t.beatTimeSec - effectiveClock) * currentSpeed
                    t.topY = bottomY - t.height
                }
            }
        } else {
            val target = SpeedProgression.computeSynthSpeed(
                baseSpeed = track.baseSpeed,
                maxSpeed = track.maxSpeed,
                speedStepPerLap = track.speedStepPerLap,
                startMultiplier = clamped,
                lap = lap,
                lapProgress = if (!isEndlessMode) melodyProgress else 0f,
            )
            currentSpeed = target
        }
        speedBannerText = "ПОЛОТНО ×${String.format(Locale.US, "%.2f", clamped)}"
        effects.speedBannerAlpha = 1f
        frameTick++
    }

    fun cycleHighwaySpeedMultiplier() {
        val presets = SpeedProgression.HIGHWAY_HUD_PRESETS
        val next = presets.firstOrNull { it > userHighwaySpeedMultiplier + 0.05f } ?: presets.first()
        setHighwaySpeedMultiplier(next)
    }

    private fun loadSpectrumForTrack(targetTrack: Track): AudioSpectrumTimeline {
        val sidecar = targetTrack.audioFilePath?.let { path ->
            AudioSpectrumTimeline.readFromFile(AudioSpectrumTimeline.sidecarFileFor(path))
        }
        return sidecar ?: AudioSpectrumTimeline.fallbackFromTimedNotes(
            notes = targetTrack.timedNotes,
            durationSec = targetTrack.durationSec,
        )
    }

    /** Called when host lifecycle hits ON_PAUSE. Leaves READY and GAME_OVER untouched. */
    fun onHostPaused() {
        if (isDisposed) return
        if (phase == GamePhase.PLAYING) {
            pause()
        }
    }

    fun pause() {
        if (isDisposed) return
        if (phase == GamePhase.PLAYING) {
            HoldTracker.finishAllHoldingTiles(
                tiles = tiles,
                synth = synth,
                scoreKeeper = scoreKeeper,
                effects = effects,
                random = random,
            )
            HoldTracker.resetAllPointers(tiles)
            stopAllSustainedVoices()
            audioPlayer?.pause()
            phase = GamePhase.PAUSED
        }
    }

    fun resume() {
        if (isDisposed) return
        if (phase == GamePhase.PAUSED) {
            if (track.isCustomAudio && audioStarted && loopTransitionRemainingSec <= 0f) {
                audioPlayer?.resume()
            }
            phase = GamePhase.PLAYING
        }
    }

    fun dispose() {
        if (isDisposed) return
        isDisposed = true
        stopAllSustainedVoices()
        audioPlayer?.setErrorListener(null)
        audioPlayer?.release()
    }

    fun update(dtSeconds: Float) {
        if (isDisposed) return
        val dt = dtSeconds.coerceIn(0f, 0.05f)

        effects.update(dt = dt, isFever = isFever, isPlaying = phase == GamePhase.PLAYING)
        if (effects.speedBannerAlpha <= 0f && speedBannerText != null) {
            speedBannerText = null
        }

        if (phase != GamePhase.PLAYING) {
            effects.updateAudioReactivity(0f, 0f, 0f, 0f, dt, isPlaying = false)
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

        val nextTrack = playlistController.commitStagedTrack()
        if (nextTrack != null) {
            track = nextTrack
            lap = 1
            isEndlessMode = nextTrack.isEndless
            melodyProgress = 0f
            chillMissedPrimaryCount = 0
            scoreKeeper.resetPrimaryHitCountForNextTrack()
            audioFeeder.setTrack(nextTrack)
            synthFeeder.setTrack(nextTrack)
            audioStarted = false
            standbyRequested = false
            pendingStandbyActivation = nextTrack.isCustomAudio
            wasInDrop = false
            synthDropTimerSec = 0f
            synthDropCooldownSec = 0f
            tiles.clear()

            if (nextTrack.isCustomAudio) {
                activeSpectrumTimeline = loadSpectrumForTrack(nextTrack)
                playbackRate = SpeedProgression.computeHighwaySpeedMultiplier(userHighwaySpeedMultiplier, lap = 1, lapProgress = 0f)
                currentSpeed = nextTrack.baseSpeed * playbackRate
                val firstBeatTimeSec = nextTrack.timedNotes.firstOrNull()?.timeSec ?: 0f
                audioClockSec = audioFeeder.computeAudioLeadInSec(
                    audioOffsetMs = audioOffsetMs,
                    firstBeatTimeSec = firstBeatTimeSec,
                    highwaySpeed = currentSpeed,
                )
                audioFeeder.spawnForClock(
                    effectiveClockSec = currentEffectiveAudioClockSec(),
                    highwaySpeed = currentSpeed,
                    tiles = tiles,
                ) { nextTileId++ }
            } else {
                activeSpectrumTimeline = null
                playbackRate = userHighwaySpeedMultiplier
                currentSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = nextTrack.baseSpeed,
                    maxSpeed = nextTrack.maxSpeed,
                    speedStepPerLap = nextTrack.speedStepPerLap,
                    startMultiplier = userHighwaySpeedMultiplier,
                    lap = 1,
                    lapProgress = 0f,
                )
                synthFeeder.reset()
                synthFeeder.spawnUpTo(horizon = -1.2f, tiles = tiles) { nextTileId++ }
            }
            phase = GamePhase.PLAYING
            return
        }

        // Standalone custom audio endless loop restart
        audioFeeder.reset()
        audioStarted = false
        standbyRequested = false
        pendingStandbyActivation = true
        wasInDrop = false
        playbackRate = SpeedProgression.computeHighwaySpeedMultiplier(userHighwaySpeedMultiplier, lap, 0f)
        currentSpeed = track.baseSpeed * playbackRate
        val firstBeatTimeSec = track.timedNotes.firstOrNull()?.timeSec ?: 0f
        audioClockSec = audioFeeder.computeAudioLeadInSec(
            audioOffsetMs = audioOffsetMs,
            firstBeatTimeSec = firstBeatTimeSec,
            highwaySpeed = currentSpeed,
        )
        audioFeeder.spawnForClock(
            effectiveClockSec = currentEffectiveAudioClockSec(),
            highwaySpeed = currentSpeed,
            tiles = tiles,
        ) { nextTileId++ }
    }

    private fun updateAudioSyncedFrame(dt: Float) {
        if (!audioStarted) {
            // Lead-in advances strictly at 1.0x song time, decoupled from Highway Speed
            audioClockSec += dt
            if (audioClockSec >= 0f) {
                audioStarted = true
                audioClockSec = maxOf(0f, audioClockSec)
                if (pendingStandbyActivation) {
                    pendingStandbyActivation = false
                    audioPlayer?.activateStandbyAndStart(1.0f)
                } else {
                    audioPlayer?.start(1.0f)
                }
            }
        } else {
            val polled = audioPlayer?.pollSmoothTimeSec(dt)
            val candidateClock = if (audioPlayer?.hasCompleted == true) {
                maxOf(polled ?: audioClockSec, audioClockSec + dt)
            } else {
                polled ?: (audioClockSec + dt)
            }
            // Ironclad monotonic guard: CurrentSongTime can NEVER step backward
            audioClockSec = maxOf(audioClockSec, candidateClock)
        }

        // Apply Bluetooth latency offset: positive offset delays visual tiles to match delayed audio
        val effectiveClockSec = currentEffectiveAudioClockSec()

        val rawProgress = if (track.durationSec > 0f) {
            (effectiveClockSec / track.durationSec).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (!track.isEndless && lap == 1 && track.durationSec > 0f) {
            melodyProgress = rawProgress
        }

        // Real-time FFT spectral sampling + peak drop trigger (100% synced to CurrentSongTime)
        val timeline = activeSpectrumTimeline
        val rawDrop = if (timeline != null && audioStarted) {
            timeline.sampleAt(effectiveClockSec, spectrumBandsScratch)
            timeline.dropIntensityAt(effectiveClockSec)
        } else {
            spectrumBandsScratch[0] = 0f
            spectrumBandsScratch[1] = 0f
            spectrumBandsScratch[2] = 0f
            0f
        }
        if (rawDrop >= 0.45f && !wasInDrop) {
            speedBannerText = "⚡ ДРОП · НАКЛОН ПОЛОТНА"
            effects.speedBannerAlpha = 1f
            effects.triggerCameraShake(amplitudeDp = 3.2f, durationSec = 0.21f)
            onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
        }
        wasInDrop = rawDrop >= 0.20f

        effects.updateAudioReactivity(
            rawBass = spectrumBandsScratch[0],
            rawMid = spectrumBandsScratch[1],
            rawHigh = spectrumBandsScratch[2],
            targetDrop = rawDrop,
            dt = dt,
            isPlaying = true,
        )

        // Decoupled Highway Speed: scales visual scroll velocity & density while audio stays at 1.0x
        val targetHighwayMult = SpeedProgression.computeHighwaySpeedMultiplier(
            baseHighwayMultiplier = userHighwaySpeedMultiplier,
            lap = lap,
            lapProgress = rawProgress,
        )
        val dropBoost = 1f + effects.dropIntensity * 0.24f
        playbackRate = targetHighwayMult * dropBoost
        currentSpeed = track.baseSpeed * playbackRate

        // Single-shot asynchronous standby pre-preparation near track end (>= 80% or <= 5s left)
        if (!standbyRequested && audioStarted && track.durationSec > 0f &&
            (rawProgress >= 0.80f || (track.durationSec - effectiveClockSec) <= 5.0f)
        ) {
            requestStandbyIfNeeded()
        }

        audioFeeder.spawnForClock(
            effectiveClockSec = effectiveClockSec,
            highwaySpeed = currentSpeed,
            tiles = tiles,
        ) { nextTileId++ }

        // Dynamic Y interpolation:
        // Y = HIT_ZONE_Y - (NoteTime - CurrentSongTime) * HighwaySpeed
        // Notes always reach HIT_ZONE_Y at exact NoteTime regardless of dynamic HighwaySpeed changes.
        val highwaySpeed = currentSpeed.coerceAtLeast(0.4f)
        val tileIter = tiles.iterator()
        var missed = false

        while (tileIter.hasNext()) {
            val tile = tileIter.next()
            if (tile.isStartTile) {
                tile.topY += highwaySpeed * dt
                if (tile.state == TileState.HIT) {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                if (tile.topY > 1.35f) tileIter.remove()
                continue
            }

            if (tile.isLong && tile.beatDurationSec > 0f) {
                tile.height = (tile.beatDurationSec * highwaySpeed).coerceIn(
                    BASE_TILE_HEIGHT * 1.35f,
                    BASE_TILE_HEIGHT * 5.0f,
                )
            }
            val bottomY = HIT_ZONE_Y - (tile.beatTimeSec - effectiveClockSec) * highwaySpeed
            tile.topY = bottomY - tile.height

            when (tile.state) {
                TileState.HOLDING -> {
                    val dur = tile.beatDurationSec.coerceAtLeast(0.35f)
                    val computedProgress = ((effectiveClockSec - tile.beatTimeSec) / dur).coerceIn(0f, 1f)
                    val visualProgress = ((tile.bottomY - HIT_ZONE_Y) / tile.height.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    val targetProgress = maxOf(computedProgress, visualProgress)
                    HoldTracker.updateHoldingTile(
                        tile = tile,
                        targetProgress = targetProgress,
                        dt = dt,
                        scoreKeeper = scoreKeeper,
                        effects = effects,
                        synth = synth,
                        random = random,
                        onHoldPulse = { onHapticCue?.invoke(HapticCue.HOLD_PULSE) },
                    )
                }
                TileState.HIT -> {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                TileState.ACTIVE -> {
                    if (tile.topY >= 1.0f) {
                        tile.state = TileState.MISSED
                        if (chillMode) {
                            scoreKeeper.registerChillMiss()
                            effects.flashLane(tile.lane, alpha = 0.55f, isError = true)
                            effects.spawnFloatingLabel(tile.lane, y = 0.84f, text = "МИМО")
                            onHapticCue?.invoke(HapticCue.ERROR)
                        } else {
                            missed = true
                        }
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
        var hasRemainingActive = false
        for (i in tiles.indices) {
            val t = tiles[i]
            if (!t.isStartTile && (t.state == TileState.ACTIVE || t.state == TileState.HOLDING)) {
                hasRemainingActive = true
                break
            }
        }

        if (songEnded && !hasRemainingActive) {
            playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)

            if (isPlaylistMode) {
                stageNextPlaylistTrackAndBanner()
            } else if (!isEndlessMode) {
                completeSingleTrackAtFinishFork()
            } else {
                enterAudioEndlessLap(enteringEndless = false)
            }
        }
    }

    private fun stageNextPlaylistTrackAndBanner() {
        val enteringMarathon = !playlistController.isMarathonMode &&
            (playlistController.playlistIndex + 1) >= playlistController.playlistTotal
        if (enteringMarathon) {
            playlistController.markCompleted()
        }
        val nextTrack = playlistController.stageNextTrack(random)
        if (nextTrack != null) {
            if (!standbyRequested && nextTrack.isCustomAudio && nextTrack.audioFilePath != null) {
                standbyRequested = true
                audioPlayer?.prepareStandbyAsync(nextTrack.audioFilePath, muted = synth.isMuted)
            }
            melodyProgress = 1f
            HoldTracker.finishAllHoldingTiles(tiles, synth, scoreKeeper, effects, random)
            HoldTracker.resetAllPointers(tiles)
            stopAllSustainedVoices()
            audioPlayer?.pause()
            tiles.removeAll { it.state == TileState.HIT && it.hitAnim >= 1f }
            loopTransitionRemainingSec = PLAYLIST_TRANSITION_PAUSE_SEC
            pendingStandbyActivation = nextTrack.isCustomAudio
            speedBannerText = if (enteringMarathon || playlistController.isMarathonMode) {
                "МАРАФОН ∞ · ${nextTrack.title}"
            } else {
                "СЛЕДУЮЩИЙ: ${nextTrack.title}"
            }
            effects.speedBannerAlpha = 1f
            synth.playMilestoneChime()
        } else {
            melodyProgress = 1f
            completePlaylistSuccessfully()
        }
    }

    private fun enterAudioEndlessLap(enteringEndless: Boolean) {
        isEndlessMode = true
        melodyProgress = 1f
        lap++
        wasInDrop = false
        playbackRate = SpeedProgression.computeHighwaySpeedMultiplier(userHighwaySpeedMultiplier, lap, 0f)
        currentSpeed = track.baseSpeed * playbackRate

        if (!standbyRequested && track.audioFilePath != null) {
            standbyRequested = true
            audioPlayer?.prepareStandbyAsync(track.audioFilePath!!, muted = synth.isMuted)
        }

        tiles.removeAll { it.state == TileState.HIT && it.hitAnim >= 1f }
        loopTransitionRemainingSec = LOOP_END_PAUSE_SEC
        pendingStandbyActivation = true

        val ratio = String.format(Locale.US, "%.2f", playbackRate)
        speedBannerText = if (enteringEndless) {
            "БЕСКОНЕЧНЫЙ РЕЖИМ ∞"
        } else {
            "КРУГ $lap · ТЕМП ×$ratio"
        }
        effects.speedBannerAlpha = 1f
        synth.playMilestoneChime()
    }

    private fun requestStandbyIfNeeded() {
        val targetPath: String? = if (isPlaylistMode) {
            playlistController.peekNextTrack()?.audioFilePath
        } else {
            track.audioFilePath
        }
        if (targetPath != null) {
            standbyRequested = true
            audioPlayer?.prepareStandbyAsync(targetPath, muted = synth.isMuted)
        }
    }

    private fun updateSynthFrame(dt: Float) {
        synth.pollSpectrum(spectrumBandsScratch)
        if (synthDropCooldownSec > 0f) {
            synthDropCooldownSec = (synthDropCooldownSec - dt).coerceAtLeast(0f)
        }
        if (synthDropTimerSec > 0f) {
            synthDropTimerSec = (synthDropTimerSec - dt).coerceAtLeast(0f)
        } else if (synthDropCooldownSec <= 0f && isFever && combo >= 25 && (combo % 35 == 0 || melodyProgress in 0.58f..0.72f)) {
            synthDropTimerSec = 4.8f
            synthDropCooldownSec = 15.0f
            speedBannerText = "⚡ ДРОП · НАКЛОН ПОЛОТНА"
            effects.speedBannerAlpha = 1f
            effects.triggerCameraShake(amplitudeDp = 3.0f, durationSec = 0.20f)
            onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
        }
        val targetSynthDrop = if (synthDropTimerSec > 0f) 0.90f else 0f
        effects.updateAudioReactivity(
            rawBass = spectrumBandsScratch[0],
            rawMid = spectrumBandsScratch[1],
            rawHigh = spectrumBandsScratch[2],
            targetDrop = targetSynthDrop,
            dt = dt,
            isPlaying = true,
        )

        val dy = currentSpeed * (1f + effects.dropIntensity * 0.20f) * dt
        val tileIter = tiles.iterator()
        var missed = false

        while (tileIter.hasNext()) {
            val tile = tileIter.next()
            tile.topY += dy

            when (tile.state) {
                TileState.HOLDING -> {
                    val progressDelta = dy / tile.height.coerceAtLeast(0.01f)
                    val visualProgress = ((tile.bottomY - HIT_ZONE_Y) / tile.height.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    val targetProgress = maxOf(tile.holdProgress + progressDelta, visualProgress).coerceAtMost(1f)
                    HoldTracker.updateHoldingTile(
                        tile = tile,
                        targetProgress = targetProgress,
                        dt = dt,
                        scoreKeeper = scoreKeeper,
                        effects = effects,
                        synth = synth,
                        random = random,
                        onHoldPulse = { onHapticCue?.invoke(HapticCue.HOLD_PULSE) },
                    )
                }
                TileState.HIT -> {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                TileState.ACTIVE -> {
                    if (tile.topY >= 1.0f) {
                        tile.state = TileState.MISSED
                        if (chillMode) {
                            scoreKeeper.registerChillMiss()
                            if (tile.countsTowardProgress) {
                                chillMissedPrimaryCount++
                                updateSynthProgressAndPacing()
                            }
                            effects.flashLane(tile.lane, alpha = 0.55f, isError = true)
                            effects.spawnFloatingLabel(tile.lane, y = 0.84f, text = "МИМО")
                            onHapticCue?.invoke(HapticCue.ERROR)
                        } else {
                            missed = true
                        }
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
        } else if (phase == GamePhase.PLAYING && loopTransitionRemainingSec <= 0f) {
            synthFeeder.spawnUpTo(horizon = -1.2f, tiles = tiles) { nextTileId++ }
        }
    }

    fun onPointerDown(pointerId: Long, normalizedX: Float, normalizedY: Float) {
        if (isDisposed) return
        if (phase != GamePhase.READY && phase != GamePhase.PLAYING) return
        if (phase == GamePhase.PLAYING && loopTransitionRemainingSec > 0f) return

        val lane = (normalizedX * LANE_COUNT).toInt().coerceIn(0, LANE_COUNT - 1)
        val topPadding = if (track.isCustomAudio) AUDIO_HIT_PADDING else SYNTH_HIT_PADDING
        val baseGrace = if (track.isCustomAudio) AUDIO_BOTTOM_GRACE else SYNTH_BOTTOM_GRACE
        val bottomGrace = maxOf(baseGrace, (HIT_TIMING_WINDOW_SEC * currentSpeed).coerceAtMost(MAX_BOTTOM_GRACE))
        val activeAudioClock = if (track.isCustomAudio && audioStarted) currentEffectiveAudioClockSec() else null

        val candidate = HitResolver.findHitCandidate(
            tiles = tiles,
            lane = lane,
            normalizedX = normalizedX,
            normalizedY = normalizedY,
            topPadding = topPadding,
            bottomGrace = bottomGrace,
            effectiveClockSec = activeAudioClock,
            timingWindowSec = if (activeAudioClock != null) AUDIO_TIMING_WINDOW_SEC else 0f,
        )

        if (candidate != null) {
            if (phase == GamePhase.READY) {
                if (!candidate.isStartTile) return
                phase = GamePhase.PLAYING
            }

            effects.flashLane(lane, alpha = 0.85f, isError = false)

            val tileCenterY = (candidate.topY + candidate.bottomY) * 0.5f
            val isPerfect = if (candidate.isStartTile) {
                true
            } else {
                abs(tileCenterY - HIT_ZONE_Y) < 0.14f
            }
            val hitOffsetMs: Float? = if (candidate.isStartTile) {
                null
            } else if (activeAudioClock != null && candidate.beatTimeSec > 0f) {
                ((activeAudioClock - candidate.beatTimeSec) * 1000f).coerceIn(-150f, 150f)
            } else {
                val safeSpeed = currentSpeed.coerceAtLeast(0.25f)
                (((tileCenterY - HIT_ZONE_Y) / safeSpeed) * 1000f).coerceIn(-150f, 150f)
            }

            val earned = scoreKeeper.registerTapHit(
                isPerfect = isPerfect,
                countsTowardProgress = candidate.countsTowardProgress,
                isGold = candidate.isGold && !candidate.isStartTile,
                hitOffsetMs = hitOffsetMs,
            )

            val hitMilestone = combo > 0 && combo % 50 == 0
            if (isFever) {
                effects.feverPulse = 1f
                if (scoreKeeper.lastTapEnteredFever) {
                    speedBannerText = "FEVER ×$multiplier"
                    effects.speedBannerAlpha = 1f
                    effects.triggerCameraShake(amplitudeDp = 3.4f, durationSec = 0.22f)
                    synth.playMilestoneChime()
                    onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
                }
            }
            if (hitMilestone && !scoreKeeper.lastTapEnteredFever) {
                onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
                synth.playMilestoneChime()
            }

            if (!track.isCustomAudio && candidate.countsTowardProgress) {
                updateSynthProgressAndPacing()
            }

            onHapticTick?.invoke(isPerfect || candidate.isLong || candidate.isChord || candidate.isGold)
            if (!scoreKeeper.lastTapEnteredFever && !hitMilestone) {
                onHapticCue?.invoke(if (isPerfect) HapticCue.PERFECT else HapticCue.LIGHT_TAP)
            }

            val hitY = normalizedY.coerceIn(candidate.topY, candidate.bottomY)
            val goldEffect = (candidate.isGold && !candidate.isStartTile) || isFever
            effects.spawnRipple(
                lane = lane,
                centerY = hitY,
                isAccent = !goldEffect && (isPerfect || candidate.isLong || candidate.isChord),
                isGold = goldEffect,
            )
            effects.spawnParticles(
                lane = lane,
                centerY = hitY,
                count = when {
                    candidate.isGold -> 16
                    isFever -> 14
                    isPerfect -> 12
                    else -> 6
                },
                accent = !goldEffect && (isPerfect || multiplier >= 2),
                gold = goldEffect,
                colorKind = if (isPerfect && !goldEffect) 2 else 0,
                random = random,
            )

            val labelText = when {
                candidate.isStartTile -> "GO"
                combo > 0 && combo % 50 == 0 -> "🎉 COMBO ×$combo!"
                combo > 0 && combo % 25 == 0 -> "COMBO ×$combo"
                candidate.isGold -> "GOLD +$earned"
                else -> "+$earned"
            }
            effects.spawnFloatingLabel(
                lane = lane,
                y = (candidate.topY + 0.04f).coerceIn(0.15f, 0.85f),
                text = labelText,
                isAccent = !goldEffect && (isPerfect || combo % 25 == 0),
                isGold = goldEffect,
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
            val alreadyHit = HitResolver.hasAlreadyHitAt(
                tiles = tiles,
                lane = lane,
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                topPadding = topPadding,
                bottomGrace = bottomGrace,
            )
            if (!alreadyHit) {
                effects.flashLane(lane, alpha = 1f, isError = true)
                effects.showWrongTapMarker(lane, normalizedY, BASE_TILE_HEIGHT)
                effects.spawnRipple(lane = lane, centerY = normalizedY, isError = true)
                if (chillMode) {
                    scoreKeeper.registerChillMiss()
                    effects.spawnFloatingLabel(
                        lane = lane,
                        y = normalizedY.coerceIn(0.15f, 0.85f),
                        text = "СБРОС КОМБО",
                    )
                    synth.playErrorSound()
                    onHapticCue?.invoke(HapticCue.ERROR)
                } else {
                    triggerGameOver(GameOverReason.WRONG_TAP)
                }
            }
        }
    }

    fun onPointerMove(pointerId: Long, normalizedX: Float, @Suppress("UNUSED_PARAMETER") normalizedY: Float) {
        if (isDisposed || phase != GamePhase.PLAYING) return
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state == TileState.HOLDING && tile.holdingPointerId == pointerId) {
                tile.holdingPointerX = normalizedX.coerceIn(0f, 1f)
                return
            }
        }
    }

    fun onPointerUp(pointerId: Long) {
        if (isDisposed) return
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state == TileState.HOLDING && tile.holdingPointerId == pointerId) {
                HoldTracker.finishHoldTile(
                    tile = tile,
                    fullBonus = tile.holdProgress >= 0.78f,
                    synth = synth,
                    scoreKeeper = scoreKeeper,
                    effects = effects,
                    random = random,
                )
                return
            }
        }
    }

    private fun updateSynthProgressAndPacing() {
        val primaryHits = scoreKeeper.primaryHitCount + chillMissedPrimaryCount
        if (track.isEndless) {
            val lapProgress = (primaryHits % ENDLESS_NOTES_PER_LAP).toFloat() / ENDLESS_NOTES_PER_LAP
            melodyProgress = lapProgress
            if (primaryHits > 0 && primaryHits % ENDLESS_NOTES_PER_LAP == 0) {
                advanceSynthLap(banner = null)
                if (lap >= 2) {
                    playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)
                }
            } else {
                val nextSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = track.baseSpeed,
                    maxSpeed = track.maxSpeed,
                    speedStepPerLap = track.speedStepPerLap,
                    startMultiplier = userHighwaySpeedMultiplier,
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
            melodyProgress = (primaryHits.toFloat() / totalNotes).coerceIn(0f, 1f)
            if (primaryHits >= totalNotes) {
                playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)
                if (isPlaylistMode) {
                    stageNextPlaylistTrackAndBanner()
                } else {
                    completeSingleTrackAtFinishFork()
                }
            } else {
                val nextSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = track.baseSpeed,
                    maxSpeed = track.maxSpeed,
                    speedStepPerLap = track.speedStepPerLap,
                    startMultiplier = userHighwaySpeedMultiplier,
                    lap = lap,
                    lapProgress = melodyProgress,
                )
                if (nextSpeed > currentSpeed) {
                    currentSpeed = nextSpeed
                }
            }
        } else {
            val endlessProgress = (primaryHits % totalNotes).toFloat() / totalNotes
            if (lap == 1) {
                melodyProgress = (primaryHits.toFloat() / totalNotes).coerceIn(0f, 1f)
            }
            if (primaryHits > 0 && primaryHits % totalNotes == 0) {
                playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)
                advanceSynthLap(banner = null)
            } else {
                val nextSpeed = SpeedProgression.computeSynthSpeed(
                    baseSpeed = track.baseSpeed,
                    maxSpeed = track.maxSpeed,
                    speedStepPerLap = track.speedStepPerLap,
                    startMultiplier = userHighwaySpeedMultiplier,
                    lap = lap,
                    lapProgress = endlessProgress,
                )
                if (nextSpeed > currentSpeed) {
                    currentSpeed = nextSpeed
                }
            }
        }
    }

    private fun completeSingleTrackAtFinishFork() {
        if (phase == GamePhase.GAME_OVER) return
        HoldTracker.finishAllHoldingTiles(tiles, synth, scoreKeeper, effects, random)
        HoldTracker.resetAllPointers(tiles)
        stopAllSustainedVoices()
        audioPlayer?.pause()
        melodyProgress = 1f
        canContinueEndless = true
        phase = GamePhase.GAME_OVER
        gameOverReason = null
        effects.screenShake = 0f
        synth.playMilestoneChime()
        onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
        onHapticTick?.invoke(true)

        achievedRank = scoreKeeper.computeRank(finishedMelody = true)
        isNewRecord = onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false
    }

    /**
     * Triggered from the post-finish fork ("Продолжить (Бесконечный режим)") without returning to menu.
     * Preserves score, combo, stats, and hit history cleanly.
     */
    fun continueInEndlessMode() {
        if (isDisposed || phase != GamePhase.GAME_OVER || !canContinueEndless) return
        Snapshot.withMutableSnapshot {
            canContinueEndless = false
            gameOverReason = null
            isEndlessMode = true
            melodyProgress = 1f
            chillMissedPrimaryCount = 0
            if (track.isCustomAudio) {
                enterAudioEndlessLap(enteringEndless = true)
            } else {
                tiles.removeAll { it.state == TileState.HIT || it.state == TileState.MISSED }
                advanceSynthLap(banner = "БЕСКОНЕЧНЫЙ РЕЖИМ ∞")
                synthFeeder.spawnUpTo(
                    horizon = -1.2f,
                    tiles = tiles,
                    startBottomY = 0.42f,
                ) { nextTileId++ }
            }
            phase = GamePhase.PLAYING
            frameTick++
        }
    }

    private fun completePlaylistSuccessfully() {
        if (phase == GamePhase.GAME_OVER) return
        HoldTracker.resetAllPointers(tiles)
        stopAllSustainedVoices()
        audioPlayer?.pause()
        playlistController.markCompleted()
        canContinueEndless = false
        phase = GamePhase.GAME_OVER
        gameOverReason = null
        effects.screenShake = 0f
        synth.playMilestoneChime()
        onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
        onHapticTick?.invoke(true)

        achievedRank = scoreKeeper.computeRank(finishedMelody = true)
        isNewRecord = onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false
    }

    private fun triggerGameOver(reason: GameOverReason) {
        if (phase == GamePhase.GAME_OVER) return
        HoldTracker.resetAllPointers(tiles)
        stopAllSustainedVoices()
        audioPlayer?.pause()
        scoreKeeper.recordFatalMiss()
        canContinueEndless = false
        phase = GamePhase.GAME_OVER
        gameOverReason = reason
        effects.screenShake = 1f
        synth.playErrorSound()
        onHapticCue?.invoke(HapticCue.ERROR)
        onHapticTick?.invoke(true)

        val finishedMelody = (!track.isEndless && (isEndlessMode || canContinueEndless)) || isPlaylistCompleted
        achievedRank = scoreKeeper.computeRank(finishedMelody = finishedMelody)
        isNewRecord = onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false
    }

    private fun stopAllSustainedVoices() {
        for (i in tiles.indices) {
            val t = tiles[i]
            if (t.voiceId > 0) {
                synth.stopSustainedNote(t.voiceId)
                t.voiceId = -1
            }
        }
    }

    private fun advanceSynthLap(banner: String?) {
        lap++
        val prevSpeed = currentSpeed
        val nextSpeed = SpeedProgression.computeSynthSpeed(
            baseSpeed = track.baseSpeed,
            maxSpeed = track.maxSpeed,
            speedStepPerLap = track.speedStepPerLap,
            startMultiplier = userHighwaySpeedMultiplier,
            lap = lap,
            lapProgress = 0f,
        )
        currentSpeed = maxOf(prevSpeed, nextSpeed)
        val speedIncreased = currentSpeed > prevSpeed + 0.005f
        val ratio = String.format(Locale.US, "%.2f", currentSpeed / track.baseSpeed.coerceAtLeast(0.01f))
        speedBannerText = banner ?: if (speedIncreased) "ТЕМП ×$ratio" else null
        if (speedBannerText != null) {
            effects.speedBannerAlpha = 1f
            synth.playMilestoneChime()
        }
    }
}
