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
import com.keyfall.app.data.CommonKfMirCodec
import com.keyfall.app.data.TrackRank
import com.keyfall.app.ui.AudioOffsetLimits
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.currentTimeMillis
import com.keyfall.app.util.format2f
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
    audioOffsetMs: Int = 0,
    var onHapticTick: ((strong: Boolean) -> Unit)? = null,
    var onGameFinished: ((score: Int, maxCombo: Int, rank: TrackRank) -> Boolean)? = null,
    private val audioPlayer: AudioClockController? = null,
    private val launchConfig: GameLaunchConfig? = null,
    var onTrackCompleted: ((String) -> Unit)? = null,
    var onHapticCue: ((HapticCue) -> Unit)? = null,
    hitSoundsEnabled: Boolean = true,
    reduceMotion: Boolean = false,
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
        private const val MAX_BOTTOM_GRACE = 0.22f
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

    private var random = Random(currentTimeMillis())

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

    val practiceConfig: PracticeConfig?
        get() = effectiveLaunchConfig.practiceConfig

    val isPracticeMode: Boolean
        get() = practiceConfig != null

    val isAutoPlay: Boolean
        get() = practiceConfig?.autoPlay == true

    val practiceTempoMultiplier: Float
        get() = practiceConfig?.audioTempoMultiplier ?: 1.0f

    private val practiceStartFrac: Float
        get() = practiceConfig?.startFrac ?: 0f

    private val practiceEndFrac: Float
        get() = practiceConfig?.endFrac ?: 1f

    private val isNoFailMode: Boolean
        get() = chillMode || isPracticeMode

    var practiceLoopCount by mutableIntStateOf(1)
        private set

    val activeModifiers: Set<GameplayModifier>
        get() = effectiveLaunchConfig.modifiers

    val hasFadeInModifier: Boolean
        get() = GameplayModifier.FADE_IN in activeModifiers

    val hasSniperModifier: Boolean
        get() = GameplayModifier.SNIPER in activeModifiers

    val hasMirrorModifier: Boolean
        get() = GameplayModifier.MIRROR in activeModifiers

    var shieldCharges by mutableIntStateOf(
        if (GameplayModifier.SHIELD in effectiveLaunchConfig.modifiers) 1 else 0
    )
        private set

    var shieldSavedCount by mutableIntStateOf(0)
        private set

    var isDropRush by mutableStateOf(false)
        private set

    var isDropBuildup by mutableStateOf(false)
        private set

    var dropZones by mutableStateOf<List<NormalizedDropZone>>(emptyList())
        private set

    val dropRushHits: Int
        get() = scoreKeeper.dropRushHits

    var canContinueEndless by mutableStateOf(false)
        private set

    private var _hitSoundsEnabled by mutableStateOf(hitSoundsEnabled)
    val hitSoundsEnabled: Boolean
        get() = _hitSoundsEnabled

    private var _reduceMotion by mutableStateOf(reduceMotion)
    val reduceMotion: Boolean
        get() = _reduceMotion

    var resumeCountdownSec by mutableFloatStateOf(0f)
        private set

    private var resumeCountdownDurationSec: Float = 1.8f

    val resumeCountdownStep: Int
        get() {
            if (resumeCountdownSec <= 0f) return 0
            val denom = resumeCountdownDurationSec.coerceAtLeast(0.01f)
            return kotlin.math.ceil((resumeCountdownSec / denom) * 3f).toInt().coerceIn(1, 3)
        }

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

    val greatHits: Int
        get() = scoreKeeper.greatHits

    val goodHits: Int
        get() = scoreKeeper.goodHits

    val totalHits: Int
        get() = scoreKeeper.totalHits

    val missCount: Int
        get() = scoreKeeper.missCount

    val feverBarProgress: Float
        get() = scoreKeeper.feverBarProgress

    val isEligibleForRecords: Boolean
        get() = !isPracticeMode && !isAutoPlay

    val isFullCombo: Boolean
        get() = isEligibleForRecords && missCount == 0 && scoreKeeper.isFullCombo

    val isAllPerfect: Boolean
        get() = isEligibleForRecords && missCount == 0 && scoreKeeper.isAllPerfect

    val hitOffsetsMs: List<Float>
        get() = scoreKeeper.hitOffsetsMs

    val averageHitOffsetMs: Float
        get() = scoreKeeper.averageHitOffsetMs

    private var chillMissedPrimaryCount: Int = 0
    private var practiceStartNoteIdx: Int = 0
    private var practiceEndNoteIdx: Int = 0
    private var practiceSynthBaseHits: Int = 0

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

    private val holdBackupPointers = HashMap<Long, LinkedHashMap<Long, Float>>()
    private val autoPlayPointerMap = HashMap<Long, Long>()
    private var nextAutoPlayPointerId = 900_000L

    // Audio-clock state for custom MP3/FLAC/WAV/OGG tracks
    private var audioOffsetMs: Int = audioOffsetMs.coerceIn(
        AudioOffsetLimits.MIN_AUDIO_OFFSET_MS,
        AudioOffsetLimits.MAX_AUDIO_OFFSET_MS,
    )
    private var audioClockSec = -1.45f
    private var audioStarted = false
    private var standbyRequested = false
    private var pendingStandbyActivation = false

    val currentAudioOffsetMs: Int
        get() = audioOffsetMs

    /**
     * Applies a live audio-output latency offset (e.g. switching Bluetooth/headphones mid-track)
     * without restarting playback.
     */
    fun updateAudioOffsetMs(offsetMs: Int) {
        val clamped = offsetMs.coerceIn(
            AudioOffsetLimits.MIN_AUDIO_OFFSET_MS,
            AudioOffsetLimits.MAX_AUDIO_OFFSET_MS,
        )
        if (audioOffsetMs == clamped) return
        audioOffsetMs = clamped
        frameTick++
    }

    // Real-time FFT & drop modifier state
    private val spectrumBandsScratch = FloatArray(3)
    private var activeSpectrumTimeline: AudioSpectrumTimeline? = null
    private var wasInDrop = false
    private var wasInBuildup = false
    private var wasInDropRush = false
    private var synthDropTimerSec = 0f
    private var synthDropCooldownSec = 0f

    val currentSongTimeSec: Float
        get() = currentEffectiveAudioClockSec()

    private fun currentEffectiveAudioClockSec(): Float = audioClockSec - (audioOffsetMs / 1000f)

    val multiplier: Int
        get() = scoreKeeper.effectiveMultiplier(isDropRush)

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
        effects.reduceMotion = reduceMotion
        audioPlayer?.setErrorListener { message ->
            audioError = message
        }
        reset()
    }

    fun setHitSoundsEnabled(enabled: Boolean) {
        _hitSoundsEnabled = enabled
    }

    fun setReduceMotion(enabled: Boolean) {
        _reduceMotion = enabled
        effects.reduceMotion = enabled
        if (enabled) {
            effects.clearMotionEffects()
        }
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
                        audioError = e.message ?: "Не удалось загрузить аудиофайл"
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
            holdBackupPointers.clear()
            autoPlayPointerMap.clear()
            effects.reset()
            effects.reduceMotion = reduceMotion
            scoreKeeper.reset()
            finishForkReportedScore = null
            playlistController.reset()
            val startTrack = playlistController.currentTrack

            track = startTrack
            synthFeeder.mirrorLanes = hasMirrorModifier
            audioFeeder.mirrorLanes = hasMirrorModifier
            synthFeeder.setTrack(startTrack)
            audioFeeder.setTrack(startTrack)

            resumeCountdownSec = 0f
            loopTransitionRemainingSec = 0f
            pendingStandbyActivation = false
            standbyRequested = false
            audioError = null

            phase = GamePhase.READY
            gameOverReason = null
            canContinueEndless = false
            chillMissedPrimaryCount = 0
            practiceLoopCount = 1
            practiceStartNoteIdx = 0
            practiceEndNoteIdx = 0
            practiceSynthBaseHits = 0
            shieldCharges = if (GameplayModifier.SHIELD in activeModifiers) 1 else 0
            shieldSavedCount = 0
            isDropRush = false
            isDropBuildup = false
            lap = 1
            isEndlessMode = if (isPracticeMode) {
                false
            } else {
                startTrack.isEndless || effectiveLaunchConfig.startInEndless
            }
            melodyProgress = if (isPracticeMode) practiceStartFrac else 0f
            isNewRecord = false
            achievedRank = TrackRank.NONE
            speedBannerText = null

            nextTileId = 1L
            audioStarted = false
            wasInDrop = false
            wasInBuildup = false
            wasInDropRush = false
            synthDropTimerSec = 0f
            synthDropCooldownSec = 0f
            userHighwaySpeedMultiplier = startSpeedMultiplier
            playbackRate = SpeedProgression.computeHighwaySpeedMultiplier(userHighwaySpeedMultiplier, lap = 1, lapProgress = 0f)

            if (startTrack.isCustomAudio) {
                activeSpectrumTimeline = loadSpectrumForTrack(startTrack)
                dropZones = computeDropZonesForTrack(startTrack, activeSpectrumTimeline, isEndlessMode)
                currentSpeed = startTrack.baseSpeed * playbackRate
                val startSec = if (isPracticeMode) practiceStartSec(startTrack) else 0f
                if (isPracticeMode) {
                    audioPlayer?.setPlaybackSpeed(practiceTempoMultiplier)
                    if (startSec > 0f) {
                        audioPlayer?.seekTo(startSec)
                    }
                }
                val firstBeatTimeSec = startTrack.timedNotes
                    .firstOrNull { it.timeSec >= startSec - 0.001f }?.timeSec ?: startSec
                audioClockSec = startSec + audioFeeder.computeAudioLeadInSec(
                    audioOffsetMs = audioOffsetMs,
                    firstBeatTimeSec = (firstBeatTimeSec - startSec).coerceAtLeast(0f),
                    highwaySpeed = currentSpeed,
                )

                val startLane = random.nextInt(1, 3)
                audioFeeder.spawnStartTile(startLane, tiles) { nextTileId++ }
                audioFeeder.spawnForClock(
                    effectiveClockSec = currentEffectiveAudioClockSec(),
                    highwaySpeed = currentSpeed,
                    tiles = tiles,
                ) { nextTileId++ }
                if (isPracticeMode) {
                    pruneAudioTilesOutsidePracticeWindow()
                }
            } else {
                activeSpectrumTimeline = null
                dropZones = computeDropZonesForTrack(startTrack, null, isEndlessMode)
                currentSpeed = computeTargetSynthSpeed(
                    targetTrack = startTrack,
                    lapValue = 1,
                    lapProgress = if (isPracticeMode) practiceStartFrac else 0f,
                )
                synthFeeder.reset()
                if (isPracticeMode) {
                    val totalNotes = startTrack.notes.size.coerceAtLeast(1)
                    practiceStartNoteIdx = (practiceStartFrac * totalNotes).toInt().coerceIn(0, (totalNotes - 1).coerceAtLeast(0))
                    practiceEndNoteIdx = kotlin.math.ceil(practiceEndFrac * totalNotes).toInt()
                        .coerceIn(practiceStartNoteIdx + 1, totalNotes)
                    skipSynthPrimaryEvents(practiceStartNoteIdx)
                }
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
            val dropBoost = if (isPracticeMode) 1f else 1f + effects.dropIntensity * 0.24f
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
            currentSpeed = computeTargetSynthSpeed(
                targetTrack = track,
                lapValue = lap,
                lapProgress = if (!isEndlessMode) melodyProgress else 0f,
            )
        }
        speedBannerText = "ПОЛОТНО ×${format2f(clamped)}"
        effects.speedBannerAlpha = 1f
        frameTick++
    }

    fun cycleHighwaySpeedMultiplier() {
        val presets = SpeedProgression.HIGHWAY_HUD_PRESETS
        val next = presets.firstOrNull { it > userHighwaySpeedMultiplier + 0.05f } ?: presets.first()
        setHighwaySpeedMultiplier(next)
    }

    private fun loadSpectrumForTrack(targetTrack: Track): AudioSpectrumTimeline {
        val mirTimeline = targetTrack.audioFilePath?.let { path ->
            CommonKfMirCodec.readPath(CommonKfMirCodec.sidecarPathFor(path))?.toAudioSpectrumTimeline()
        }
        if (mirTimeline != null) return mirTimeline
        val sidecar = targetTrack.audioFilePath?.let { path ->
            AudioSpectrumTimeline.readFromPath(AudioSpectrumTimeline.sidecarPathFor(path))
        }
        return sidecar ?: AudioSpectrumTimeline.fallbackFromTimedNotes(
            notes = targetTrack.timedNotes,
            durationSec = targetTrack.durationSec,
        )
    }

    private fun computeDropZonesForTrack(
        targetTrack: Track,
        spectrum: AudioSpectrumTimeline?,
        endless: Boolean,
    ): List<NormalizedDropZone> {
        if (!targetTrack.isCustomAudio) {
            return if (endless || targetTrack.isEndless) {
                emptyList()
            } else {
                listOf(NormalizedDropZone(0.55f, 0.80f))
            }
        }
        val duration = targetTrack.durationSec
        if (duration <= 0f || spectrum == null || spectrum.drops.isEmpty()) {
            return emptyList()
        }
        val raw = ArrayList<NormalizedDropZone>(spectrum.drops.size)
        for (i in spectrum.drops.indices) {
            val d = spectrum.drops[i]
            val start = (d.startSec / duration).coerceIn(0f, 1f)
            val end = (d.endSec / duration).coerceIn(0f, 1f)
            if (start.isFinite() && end.isFinite() && end > start) {
                raw.add(NormalizedDropZone(start, end))
            }
        }
        if (raw.size <= 1) return raw
        raw.sortBy { it.startFrac }
        val merged = ArrayList<NormalizedDropZone>(raw.size)
        var curStart = raw[0].startFrac
        var curEnd = raw[0].endFrac
        for (i in 1 until raw.size) {
            val next = raw[i]
            if (next.startFrac <= curEnd) {
                curEnd = maxOf(curEnd, next.endFrac)
            } else {
                merged.add(NormalizedDropZone(curStart, curEnd))
                curStart = next.startFrac
                curEnd = next.endFrac
            }
        }
        merged.add(NormalizedDropZone(curStart, curEnd))
        return merged
    }

    private fun consumeShieldSave(lane: Int, labelY: Float) {
        shieldCharges--
        shieldSavedCount++
        effects.flashLane(lane, alpha = 1f, isError = false)
        effects.spawnFloatingLabel(
            lane = lane,
            y = labelY.coerceIn(0.15f, 0.85f),
            text = "🛡 ЩИТ СПАС!",
            isAccent = false,
            isGold = true,
        )
        speedBannerText = "🛡 ЩИТ КОМБО СРАБОТАЛ"
        effects.speedBannerAlpha = 1f
        synth.playMilestoneChime()
        onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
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
                isDropRush = isDropRush,
                scoreScale = effectiveLaunchConfig.modifierScoreScale,
                allowCompletionBonus = false,
            )
            HoldTracker.resetAllPointers(tiles)
            holdBackupPointers.clear()
            autoPlayPointerMap.clear()
            stopAllSustainedVoices()
            audioPlayer?.pause()
            resumeCountdownSec = 0f
            phase = GamePhase.PAUSED
        }
    }

    fun resume() {
        if (isDisposed) return
        if (phase == GamePhase.PAUSED) {
            resumeCountdownSec = 0f
            if (track.isCustomAudio && audioStarted && loopTransitionRemainingSec <= 0f) {
                audioPlayer?.resume()
            }
            phase = GamePhase.PLAYING
        }
    }

    fun resumeWithCountdown(durationSec: Float = 1.8f) {
        if (isDisposed) return
        if (phase != GamePhase.PAUSED) return
        if (!durationSec.isFinite() || durationSec <= 0f) {
            resume()
            return
        }
        resumeCountdownDurationSec = durationSec
        resumeCountdownSec = durationSec
        phase = GamePhase.PLAYING
    }

    fun setAudioMuted(muted: Boolean) {
        audioPlayer?.setMuted(muted)
    }

    fun dispose() {
        if (isDisposed) return
        isDisposed = true
        autoPlayPointerMap.clear()
        stopAllSustainedVoices()
        audioPlayer?.setErrorListener(null)
        audioPlayer?.release()
    }

    fun update(dtSeconds: Float) {
        if (isDisposed) return
        val dt = dtSeconds.coerceIn(0f, 0.05f)

        effects.update(
            dt = dt,
            isFever = isFever,
            isPlaying = phase == GamePhase.PLAYING && resumeCountdownSec <= 0f,
            isGameOver = phase == GamePhase.GAME_OVER,
        )
        if (effects.speedBannerAlpha <= 0f && speedBannerText != null) {
            speedBannerText = null
        }

        if (phase != GamePhase.PLAYING) {
            effects.updateAudioReactivity(0f, 0f, 0f, 0f, dt, isPlaying = false)
            effects.buildupIntensity = (effects.buildupIntensity - dt * 8f).coerceAtLeast(0f)
            frameTick++
            return
        }

        if (resumeCountdownSec > 0f) {
            resumeCountdownSec = (resumeCountdownSec - dt).coerceAtLeast(0f)
            if (resumeCountdownSec <= 0f && track.isCustomAudio && audioStarted && loopTransitionRemainingSec <= 0f) {
                audioPlayer?.resume()
            }
            effects.updateAudioReactivity(0f, 0f, 0f, 0f, dt, isPlaying = false)
            frameTick++
            return
        }

        if (loopTransitionRemainingSec > 0f) {
            effects.buildupIntensity = (effects.buildupIntensity - dt * 8f).coerceAtLeast(0f)
            updateTransitionPause(dt)
            frameTick++
            return
        }

        if (isAutoPlay) {
            syncAutoPlayHolds()
        }

        if (track.isCustomAudio) {
            updateAudioSyncedFrame(dt)
        } else {
            updateSynthFrame(dt)
        }

        if (isAutoPlay && phase == GamePhase.PLAYING && loopTransitionRemainingSec <= 0f) {
            runAutoPlay()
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
            shieldCharges = if (GameplayModifier.SHIELD in activeModifiers) 1 else 0
            isDropRush = false
            isDropBuildup = false
            scoreKeeper.resetPrimaryHitCountForNextTrack()
            synthFeeder.mirrorLanes = hasMirrorModifier
            audioFeeder.mirrorLanes = hasMirrorModifier
            audioFeeder.setTrack(nextTrack)
            synthFeeder.setTrack(nextTrack)
            audioStarted = false
            standbyRequested = false
            pendingStandbyActivation = nextTrack.isCustomAudio
            wasInDrop = false
            wasInBuildup = false
            wasInDropRush = false
            synthDropTimerSec = 0f
            synthDropCooldownSec = 0f
            tiles.clear()

            if (nextTrack.isCustomAudio) {
                activeSpectrumTimeline = loadSpectrumForTrack(nextTrack)
                dropZones = computeDropZonesForTrack(nextTrack, activeSpectrumTimeline, isEndlessMode)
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
                dropZones = computeDropZonesForTrack(nextTrack, null, isEndlessMode)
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
        audioFeeder.mirrorLanes = hasMirrorModifier
        audioFeeder.reset()
        audioStarted = false
        standbyRequested = false
        pendingStandbyActivation = true
        wasInDrop = false
        wasInBuildup = false
        wasInDropRush = false
        isDropRush = false
        isDropBuildup = false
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
            val startSec = if (isPracticeMode) practiceStartSec(track) else 0f
            // Lead-in scales with practice tempo so tile velocity stays continuous at playback start.
            audioClockSec += dt * practiceTempoMultiplier
            if (audioClockSec >= startSec) {
                audioStarted = true
                audioClockSec = maxOf(startSec, audioClockSec)
                if (isPracticeMode) {
                    audioPlayer?.setPlaybackSpeed(practiceTempoMultiplier)
                    audioPlayer?.start(practiceTempoMultiplier)
                    if (startSec > 0f) {
                        audioPlayer?.seekTo(startSec)
                    }
                } else if (pendingStandbyActivation) {
                    pendingStandbyActivation = false
                    audioPlayer?.activateStandbyAndStart(1.0f)
                } else {
                    audioPlayer?.start(1.0f)
                }
            }
        } else {
            val polled = audioPlayer?.pollSmoothTimeSec(dt)
            val candidateClock = if (audioPlayer?.hasCompleted == true) {
                maxOf(polled ?: audioClockSec, audioClockSec + dt * practiceTempoMultiplier)
            } else {
                polled ?: (audioClockSec + dt * practiceTempoMultiplier)
            }
            // Ironclad monotonic guard: CurrentSongTime can NEVER step backward within a loop
            audioClockSec = maxOf(audioClockSec, candidateClock)
        }

        // Apply Bluetooth latency offset: positive offset delays visual tiles to match delayed audio
        val effectiveClockSec = currentEffectiveAudioClockSec()

        val effectiveDurationSec = if (track.durationSec > 0f) track.durationSec else effectiveAudioDurationSec(track)
        val rawProgress = if (effectiveDurationSec > 0f) {
            (effectiveClockSec / effectiveDurationSec).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (isPracticeMode) {
            melodyProgress = rawProgress.coerceIn(practiceStartFrac, practiceEndFrac)
        } else if (!track.isEndless && lap == 1 && track.durationSec > 0f) {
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
        val dropRushNow = audioStarted && rawDrop >= 0.35f
        var buildupNow = false
        var buildupTarget = 0f
        if (audioStarted && timeline != null && !dropRushNow) {
            val drops = timeline.drops
            for (i in drops.indices) {
                val until = drops[i].startSec - effectiveClockSec
                if (until > 0f && until <= 1.8f) {
                    buildupNow = true
                    val p = (1f - (until / 1.8f)).coerceIn(0f, 1f)
                    if (p > buildupTarget) buildupTarget = p
                }
            }
        }
        val buildupRate = if (buildupNow) 6.0f else 8.0f
        effects.buildupIntensity += (buildupTarget - effects.buildupIntensity) * (dt * buildupRate).coerceAtMost(1f)
        if (!buildupNow && effects.buildupIntensity < 0.005f) effects.buildupIntensity = 0f

        if (isDropBuildup != buildupNow) isDropBuildup = buildupNow
        if (isDropRush != dropRushNow) isDropRush = dropRushNow

        if (buildupNow && !wasInBuildup) {
            speedBannerText = "⚡ НАРАСТАНИЕ…"
            effects.speedBannerAlpha = 1f
        }
        wasInBuildup = buildupNow

        if (dropRushNow && !wasInDrop) {
            speedBannerText = "🔥 DROP RUSH · ×$multiplier"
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
        val dropBoost = if (isPracticeMode) 1f else 1f + effects.dropIntensity * 0.24f
        playbackRate = targetHighwayMult * dropBoost
        currentSpeed = track.baseSpeed * playbackRate

        // Single-shot asynchronous standby pre-preparation near track end (>= 80% or <= 5s left)
        if (!isPracticeMode && !standbyRequested && audioStarted && track.durationSec > 0f &&
            (rawProgress >= 0.80f || (track.durationSec - effectiveClockSec) <= 5.0f)
        ) {
            requestStandbyIfNeeded()
        }

        audioFeeder.spawnForClock(
            effectiveClockSec = effectiveClockSec,
            highwaySpeed = currentSpeed,
            tiles = tiles,
        ) { nextTileId++ }
        if (isPracticeMode) {
            pruneAudioTilesOutsidePracticeWindow()
        }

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
                    val finished = HoldTracker.updateHoldingTile(
                        tile = tile,
                        targetProgress = targetProgress,
                        dt = dt,
                        scoreKeeper = scoreKeeper,
                        effects = effects,
                        synth = synth,
                        random = random,
                        onHoldPulse = { onHapticCue?.invoke(HapticCue.HOLD_PULSE) },
                        isDropRush = isDropRush,
                        scoreScale = effectiveLaunchConfig.modifierScoreScale,
                    )
                    if (finished) holdBackupPointers.remove(tile.id)
                }
                TileState.HIT -> {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                TileState.ACTIVE -> {
                    if (tile.topY >= 1.0f) {
                        if (shieldCharges > 0 && !tile.isStartTile) {
                            tile.state = TileState.HIT
                            consumeShieldSave(tile.lane, labelY = 0.82f)
                        } else {
                            tile.state = TileState.MISSED
                            if (isNoFailMode) {
                                scoreKeeper.registerChillMiss()
                                effects.flashLane(tile.lane, alpha = 0.55f, isError = true)
                                effects.showJudgment(HitJudgment.MISS, offsetMs = null)
                                effects.spawnFloatingLabel(tile.lane, y = 0.84f, text = "МИМО")
                                onHapticCue?.invoke(HapticCue.ERROR)
                            } else {
                                missed = true
                            }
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

        if (isPracticeMode) {
            val endSec = practiceEndSec(track)
            val reachedPracticeEnd = audioStarted &&
                ((audioPlayer?.hasCompleted == true) || effectiveClockSec >= endSec)
            if (reachedPracticeEnd) {
                restartPracticeAudioLoop()
            }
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
            if (isEligibleForRecords) {
                playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)
            }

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
            HoldTracker.finishAllHoldingTiles(
                tiles = tiles,
                synth = synth,
                scoreKeeper = scoreKeeper,
                effects = effects,
                random = random,
                isDropRush = isDropRush,
                scoreScale = effectiveLaunchConfig.modifierScoreScale,
                allowCompletionBonus = false,
            )
            isDropRush = false
            isDropBuildup = false
            wasInBuildup = false
            wasInDrop = false
            wasInDropRush = false
            HoldTracker.resetAllPointers(tiles)
            holdBackupPointers.clear()
            autoPlayPointerMap.clear()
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
        wasInBuildup = false
        wasInDropRush = false
        isDropRush = false
        isDropBuildup = false
        playbackRate = SpeedProgression.computeHighwaySpeedMultiplier(userHighwaySpeedMultiplier, lap, 0f)
        currentSpeed = track.baseSpeed * playbackRate

        if (!standbyRequested && track.audioFilePath != null) {
            standbyRequested = true
            audioPlayer?.prepareStandbyAsync(track.audioFilePath!!, muted = synth.isMuted)
        }

        tiles.removeAll { it.state == TileState.HIT && it.hitAnim >= 1f }
        loopTransitionRemainingSec = LOOP_END_PAUSE_SEC
        pendingStandbyActivation = true

        val ratio = format2f(playbackRate)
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
        val buildupNow: Boolean
        val buildupTarget: Float
        val targetSynthDrop: Float
        if (!track.isEndless && !isEndlessMode) {
            buildupNow = melodyProgress in 0.48f..<0.55f
            val dropRushNow = melodyProgress in 0.55f..0.80f
            buildupTarget = if (buildupNow) ((melodyProgress - 0.48f) / 0.07f).coerceIn(0f, 1f) else 0f
            targetSynthDrop = if (dropRushNow) 0.90f else 0f
            if (isDropBuildup != buildupNow) isDropBuildup = buildupNow
            if (isDropRush != dropRushNow) isDropRush = dropRushNow
            if (buildupNow && !wasInBuildup) {
                speedBannerText = "⚡ НАРАСТАНИЕ…"
                effects.speedBannerAlpha = 1f
            }
            wasInBuildup = buildupNow
            if (dropRushNow && !wasInDropRush) {
                speedBannerText = "🔥 DROP RUSH · ×$multiplier"
                effects.speedBannerAlpha = 1f
                effects.triggerCameraShake(amplitudeDp = 3.2f, durationSec = 0.21f)
                onHapticCue?.invoke(HapticCue.MILESTONE_DOUBLE)
            }
            wasInDropRush = dropRushNow
        } else {
            buildupNow = false
            buildupTarget = 0f
            wasInBuildup = false
            wasInDropRush = false
            if (isDropBuildup) isDropBuildup = false
            if (isDropRush) isDropRush = false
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
            targetSynthDrop = if (synthDropTimerSec > 0f) 0.90f else 0f
        }
        val buildupRate = if (buildupNow) 6.0f else 8.0f
        effects.buildupIntensity += (buildupTarget - effects.buildupIntensity) * (dt * buildupRate).coerceAtMost(1f)
        if (!buildupNow && effects.buildupIntensity < 0.005f) effects.buildupIntensity = 0f
        effects.updateAudioReactivity(
            rawBass = spectrumBandsScratch[0],
            rawMid = spectrumBandsScratch[1],
            rawHigh = spectrumBandsScratch[2],
            targetDrop = targetSynthDrop,
            dt = dt,
            isPlaying = true,
        )

        val dropSpeedBoost = if (isPracticeMode) 1f else (1f + effects.dropIntensity * 0.20f)
        val dy = currentSpeed * dropSpeedBoost * dt
        val tileIter = tiles.iterator()
        var missed = false
        var deferredPrimaryAdvance = 0

        while (tileIter.hasNext()) {
            val tile = tileIter.next()
            tile.topY += dy

            when (tile.state) {
                TileState.HOLDING -> {
                    val progressDelta = dy / tile.height.coerceAtLeast(0.01f)
                    val visualProgress = ((tile.bottomY - HIT_ZONE_Y) / tile.height.coerceAtLeast(0.01f)).coerceIn(0f, 1f)
                    val targetProgress = maxOf(tile.holdProgress + progressDelta, visualProgress).coerceAtMost(1f)
                    val finished = HoldTracker.updateHoldingTile(
                        tile = tile,
                        targetProgress = targetProgress,
                        dt = dt,
                        scoreKeeper = scoreKeeper,
                        effects = effects,
                        synth = synth,
                        random = random,
                        onHoldPulse = { onHapticCue?.invoke(HapticCue.HOLD_PULSE) },
                        isDropRush = isDropRush,
                        scoreScale = effectiveLaunchConfig.modifierScoreScale,
                    )
                    if (finished) holdBackupPointers.remove(tile.id)
                }
                TileState.HIT -> {
                    tile.hitAnim = (tile.hitAnim + dt * 5.2f).coerceAtMost(1f)
                }
                TileState.ACTIVE -> {
                    if (tile.topY >= 1.0f) {
                        if (shieldCharges > 0 && !tile.isStartTile) {
                            tile.state = TileState.HIT
                            if (tile.countsTowardProgress) {
                                deferredPrimaryAdvance++
                            }
                            consumeShieldSave(tile.lane, labelY = 0.82f)
                        } else {
                            tile.state = TileState.MISSED
                            if (isNoFailMode) {
                                scoreKeeper.registerChillMiss()
                                if (tile.countsTowardProgress) {
                                    deferredPrimaryAdvance++
                                }
                                effects.flashLane(tile.lane, alpha = 0.55f, isError = true)
                                effects.showJudgment(HitJudgment.MISS, offsetMs = null)
                                effects.spawnFloatingLabel(tile.lane, y = 0.84f, text = "МИМО")
                                onHapticCue?.invoke(HapticCue.ERROR)
                            } else {
                                missed = true
                            }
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
        } else {
            if (deferredPrimaryAdvance > 0) {
                chillMissedPrimaryCount += deferredPrimaryAdvance
                updateSynthProgressAndPacing()
            }
            if (phase == GamePhase.PLAYING && loopTransitionRemainingSec <= 0f) {
                synthFeeder.spawnUpTo(horizon = -1.2f, tiles = tiles) { nextTileId++ }
            }
        }
    }

    fun onPointerDown(pointerId: Long, normalizedX: Float, normalizedY: Float) {
        if (isDisposed) return
        if (phase != GamePhase.READY && phase != GamePhase.PLAYING) return
        if (phase == GamePhase.PLAYING && (loopTransitionRemainingSec > 0f || resumeCountdownSec > 0f)) return

        val lane = (normalizedX * LANE_COUNT).toInt().coerceIn(0, LANE_COUNT - 1)
        val sniperActive = hasSniperModifier && phase == GamePhase.PLAYING
        val baseTopPadding = if (track.isCustomAudio) AUDIO_HIT_PADDING else SYNTH_HIT_PADDING
        val topPadding = if (sniperActive) baseTopPadding * 0.65f else baseTopPadding
        val baseGrace = if (track.isCustomAudio) AUDIO_BOTTOM_GRACE else SYNTH_BOTTOM_GRACE
        val rawBottomGrace = maxOf(baseGrace, (HIT_TIMING_WINDOW_SEC * currentSpeed).coerceAtMost(MAX_BOTTOM_GRACE))
        val bottomGrace = if (sniperActive) rawBottomGrace * 0.62f else rawBottomGrace
        val activeAudioClock = if (track.isCustomAudio && audioStarted) currentEffectiveAudioClockSec() else null
        val timingWindowSec = if (activeAudioClock != null) {
            if (sniperActive) 0.105f else AUDIO_TIMING_WINDOW_SEC
        } else {
            0f
        }

        val candidate = HitResolver.findHitCandidate(
            tiles = tiles,
            lane = lane,
            normalizedX = normalizedX,
            normalizedY = normalizedY,
            topPadding = topPadding,
            bottomGrace = bottomGrace,
            effectiveClockSec = activeAudioClock,
            timingWindowSec = timingWindowSec,
        )

        if (candidate != null) {
            if (phase == GamePhase.READY) {
                if (!candidate.isStartTile) return
                phase = GamePhase.PLAYING
            }

            effects.flashLane(lane, alpha = 0.85f, isError = false)

            val tileCenterY = (candidate.topY + candidate.bottomY) * 0.5f
            val hitOffsetMs: Float? = if (candidate.isStartTile) {
                null
            } else if (activeAudioClock != null && candidate.beatTimeSec >= 0f) {
                ((activeAudioClock - candidate.beatTimeSec) * 1000f).coerceIn(-165f, 165f)
            } else {
                val safeSpeed = currentSpeed.coerceAtLeast(0.25f)
                (((candidate.bottomY - HIT_ZONE_Y) / safeSpeed) * 1000f).coerceIn(-165f, 165f)
            }
            val synthCenterFallback = !track.isCustomAudio && !candidate.isLong &&
                abs(tileCenterY - HIT_ZONE_Y) < (if (sniperActive) 0.065f else 0.105f)
            val judgment = ScoreKeeper.classifyHit(
                hitOffsetMs = hitOffsetMs,
                sniperActive = sniperActive,
                isStartTile = candidate.isStartTile,
                synthCenterFallback = synthCenterFallback,
            )
            val isPerfect = judgment == HitJudgment.PERFECT

            val earned = scoreKeeper.registerTapHit(
                isPerfect = isPerfect,
                countsTowardProgress = candidate.countsTowardProgress,
                isGold = candidate.isGold && !candidate.isStartTile,
                hitOffsetMs = hitOffsetMs,
                isDropRush = isDropRush && !candidate.isStartTile,
                scoreScale = effectiveLaunchConfig.modifierScoreScale,
                judgment = judgment,
            )
            if (!candidate.isStartTile) {
                effects.showJudgment(
                    judgment = judgment,
                    offsetMs = if (synthCenterFallback) null else hitOffsetMs,
                )
            }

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

            val loopCountBeforeProgress = practiceLoopCount
            if (!track.isCustomAudio && candidate.countsTowardProgress) {
                updateSynthProgressAndPacing()
            }
            val practiceLoopWrapped = isPracticeMode && practiceLoopCount != loopCountBeforeProgress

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

            if (practiceLoopWrapped) {
                candidate.state = TileState.HIT
                if (!track.isCustomAudio) {
                    synth.playNote(candidate.midiNote, velocity = if (isPerfect) 1.05 else 0.9)
                }
            } else if (candidate.isLong) {
                candidate.state = TileState.HOLDING
                candidate.holdingPointerId = pointerId
                candidate.holdingPointerX = normalizedX
                candidate.offTrackSec = 0f
                candidate.holdProgress = ((candidate.bottomY - hitY) / candidate.height).coerceIn(0.08f, 0.45f)
                if (!track.isCustomAudio) {
                    candidate.voiceId = synth.startSustainedNote(candidate.midiNote)
                } else if (!candidate.isStartTile && hitSoundsEnabled) {
                    synth.playHitTick(accent = isPerfect || candidate.isGold)
                }
            } else {
                candidate.state = TileState.HIT
                if (!track.isCustomAudio) {
                    synth.playNote(candidate.midiNote, velocity = if (isPerfect) 1.05 else 0.9)
                } else if (!candidate.isStartTile && hitSoundsEnabled) {
                    synth.playHitTick(accent = isPerfect || candidate.isChord || candidate.isGold)
                }
            }
        } else if (phase == GamePhase.PLAYING) {
            val holdingHandoff = findHoldingTileAt(
                lane = lane,
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                topPadding = topPadding,
                bottomGrace = bottomGrace,
            )
            if (holdingHandoff != null) {
                if (holdingHandoff.holdingPointerId != pointerId) {
                    val backups = holdBackupPointers.getOrPut(holdingHandoff.id) { LinkedHashMap() }
                    backups[pointerId] = normalizedX.coerceIn(0f, 1f)
                }
                return
            }
            val alreadyHit = HitResolver.hasAlreadyHitAt(
                tiles = tiles,
                lane = lane,
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                topPadding = topPadding,
                bottomGrace = bottomGrace,
            )
            if (!alreadyHit) {
                if (shieldCharges > 0) {
                    effects.spawnRipple(lane = lane, centerY = normalizedY, isGold = true)
                    consumeShieldSave(lane, labelY = normalizedY)
                } else {
                    effects.flashLane(lane, alpha = 1f, isError = true)
                    effects.showWrongTapMarker(lane, normalizedY, BASE_TILE_HEIGHT)
                    effects.spawnRipple(lane = lane, centerY = normalizedY, isError = true)
                    if (isNoFailMode) {
                        scoreKeeper.registerChillMiss()
                        effects.showJudgment(HitJudgment.MISS, offsetMs = null)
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
    }

    private fun findHoldingTileAt(
        lane: Int,
        normalizedX: Float,
        normalizedY: Float,
        topPadding: Float,
        bottomGrace: Float,
    ): Tile? {
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HOLDING) continue
            if (normalizedY < tile.topY - topPadding || normalizedY > tile.bottomY + bottomGrace) continue
            val matchesLane = if (tile.hasSlant) {
                abs(tile.laneFAtY(normalizedY) - lane) <= 0.5f ||
                    abs(normalizedX - tile.centerXAtY(normalizedY)) <= SLANT_HIT_HALF_WIDTH
            } else {
                tile.lane == lane
            }
            if (matchesLane) return tile
        }
        return null
    }

    fun onPointerMove(pointerId: Long, normalizedX: Float, @Suppress("UNUSED_PARAMETER") normalizedY: Float) {
        if (isDisposed || phase != GamePhase.PLAYING || resumeCountdownSec > 0f) return
        val clampedX = normalizedX.coerceIn(0f, 1f)
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HOLDING) continue
            if (tile.holdingPointerId == pointerId) {
                tile.holdingPointerX = clampedX
                return
            }
            val backups = holdBackupPointers[tile.id]
            if (backups != null && backups.containsKey(pointerId)) {
                backups[pointerId] = clampedX
                return
            }
        }
    }

    fun onPointerUp(pointerId: Long) {
        if (isDisposed) return
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HOLDING) continue
            val backups = holdBackupPointers[tile.id]
            if (tile.holdingPointerId == pointerId) {
                if (backups != null && backups.isNotEmpty()) {
                    var nextPtrId = -1L
                    var nextPtrX = -1f
                    for ((k, v) in backups) {
                        nextPtrId = k
                        nextPtrX = v
                    }
                    backups.remove(nextPtrId)
                    if (backups.isEmpty()) holdBackupPointers.remove(tile.id)
                    tile.holdingPointerId = nextPtrId
                    tile.holdingPointerX = nextPtrX
                    tile.offTrackSec = 0f
                    return
                }
                holdBackupPointers.remove(tile.id)
                HoldTracker.finishHoldTile(
                    tile = tile,
                    fullBonus = tile.holdProgress >= 0.78f,
                    synth = synth,
                    scoreKeeper = scoreKeeper,
                    effects = effects,
                    random = random,
                    isDropRush = isDropRush,
                    scoreScale = effectiveLaunchConfig.modifierScoreScale,
                    showEarlyReleaseHint = tile.holdProgress < 0.72f,
                )
                return
            } else if (backups != null && backups.remove(pointerId) != null) {
                if (backups.isEmpty()) holdBackupPointers.remove(tile.id)
                return
            }
        }
    }

    private fun updateSynthProgressAndPacing() {
        val primaryHits = scoreKeeper.primaryHitCount + chillMissedPrimaryCount
        if (isPracticeMode) {
            val segmentTotal = (practiceEndNoteIdx - practiceStartNoteIdx).coerceAtLeast(1)
            val segmentHits = (primaryHits - practiceSynthBaseHits).coerceAtLeast(0)
            val segFrac = (segmentHits.toFloat() / segmentTotal).coerceIn(0f, 1f)
            melodyProgress = (practiceStartFrac + segFrac * (practiceEndFrac - practiceStartFrac))
                .coerceIn(practiceStartFrac, practiceEndFrac)
            if (segmentHits >= segmentTotal) {
                restartPracticeSynthLoop()
            } else {
                currentSpeed = computeTargetSynthSpeed(
                    targetTrack = track,
                    lapValue = 1,
                    lapProgress = melodyProgress,
                )
            }
            return
        }
        if (track.isEndless) {
            val lapProgress = (primaryHits % ENDLESS_NOTES_PER_LAP).toFloat() / ENDLESS_NOTES_PER_LAP
            melodyProgress = lapProgress
            if (primaryHits > 0 && primaryHits % ENDLESS_NOTES_PER_LAP == 0) {
                advanceSynthLap(banner = null)
                if (lap >= 2 && isEligibleForRecords) {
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
                if (isEligibleForRecords) {
                    playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)
                }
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
                if (isEligibleForRecords) {
                    playlistController.notifyTrackCompletedOnce(track.id, onTrackCompleted)
                }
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

    private var finishForkReportedScore: Int? = null

    private fun completeSingleTrackAtFinishFork() {
        if (phase == GamePhase.GAME_OVER) return
        HoldTracker.finishAllHoldingTiles(
            tiles = tiles,
            synth = synth,
            scoreKeeper = scoreKeeper,
            effects = effects,
            random = random,
            isDropRush = isDropRush,
            scoreScale = effectiveLaunchConfig.modifierScoreScale,
        )
        HoldTracker.resetAllPointers(tiles)
        holdBackupPointers.clear()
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
        finishForkReportedScore = score
        isNewRecord = if (!isEligibleForRecords) false else (onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false)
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
            isDropRush = false
            isDropBuildup = false
            wasInBuildup = false
            wasInDropRush = false
            if (track.isCustomAudio) {
                enterAudioEndlessLap(enteringEndless = true)
            } else {
                dropZones = emptyList()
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
        holdBackupPointers.clear()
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
        isNewRecord = if (!isEligibleForRecords) false else (onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false)
    }

    private fun triggerGameOver(reason: GameOverReason) {
        if (phase == GamePhase.GAME_OVER) return
        HoldTracker.resetAllPointers(tiles)
        holdBackupPointers.clear()
        stopAllSustainedVoices()
        audioPlayer?.pause()
        scoreKeeper.recordFatalMiss()
        canContinueEndless = false
        phase = GamePhase.GAME_OVER
        gameOverReason = reason
        effects.screenShake = if (reduceMotion) 0f else 1f
        synth.playErrorSound()
        onHapticCue?.invoke(HapticCue.ERROR)
        onHapticTick?.invoke(true)

        val finishedMelody = (!track.isEndless && (isEndlessMode || canContinueEndless)) || isPlaylistCompleted
        achievedRank = scoreKeeper.computeRank(finishedMelody = finishedMelody)
        val forkScore = finishForkReportedScore
        if (isEligibleForRecords && (forkScore == null || score > forkScore)) {
            isNewRecord = onGameFinished?.invoke(score, maxCombo, achievedRank) ?: false
        }
        finishForkReportedScore = null
    }

    private fun computeTargetSynthSpeed(
        targetTrack: Track,
        lapValue: Int,
        lapProgress: Float,
    ): Float = SpeedProgression.computeSynthSpeed(
        baseSpeed = targetTrack.baseSpeed,
        maxSpeed = targetTrack.maxSpeed,
        speedStepPerLap = targetTrack.speedStepPerLap,
        startMultiplier = userHighwaySpeedMultiplier,
        lap = lapValue,
        lapProgress = lapProgress,
    ) * practiceTempoMultiplier

    private fun effectiveAudioDurationSec(targetTrack: Track): Float {
        if (targetTrack.durationSec > 0f) return targetTrack.durationSec
        val lastNoteEnd = targetTrack.timedNotes.maxOfOrNull { it.timeSec + it.durationSec } ?: 0f
        return (lastNoteEnd + 0.25f).coerceAtLeast(0.5f)
    }

    private fun practiceStartSec(targetTrack: Track): Float =
        (effectiveAudioDurationSec(targetTrack) * practiceStartFrac).coerceAtLeast(0f)

    private fun practiceEndSec(targetTrack: Track): Float {
        val start = practiceStartSec(targetTrack)
        val rawEnd = effectiveAudioDurationSec(targetTrack) * practiceEndFrac
        return maxOf(rawEnd, start + 0.05f)
    }

    private fun pruneAudioTilesOutsidePracticeWindow() {
        val startSec = practiceStartSec(track)
        val endSec = practiceEndSec(track)
        tiles.removeAll { tile ->
            !tile.isStartTile && (tile.beatTimeSec < startSec - 0.001f || tile.beatTimeSec > endSec + 0.001f)
        }
    }

    private fun skipSynthPrimaryEvents(count: Int) {
        if (count <= 0) return
        val scratch = ArrayList<Tile>(4)
        var skipped = 0
        var iterations = 0
        val maxIterations = count * 4 + 16
        while (skipped < count && iterations < maxIterations) {
            scratch.clear()
            synthFeeder.spawnUpTo(
                horizon = 0f,
                tiles = scratch,
                startBottomY = 0.05f,
            ) { nextTileId++ }
            if (scratch.isEmpty()) break
            for (i in scratch.indices) {
                if (scratch[i].countsTowardProgress) skipped++
            }
            iterations++
        }
    }

    private fun restartPracticeAudioLoop() {
        val pc = practiceConfig ?: return
        val startSec = practiceStartSec(track)
        HoldTracker.finishAllHoldingTiles(
            tiles = tiles,
            synth = synth,
            scoreKeeper = scoreKeeper,
            effects = effects,
            random = random,
            isDropRush = isDropRush,
            scoreScale = effectiveLaunchConfig.modifierScoreScale,
            allowCompletionBonus = pc.autoPlay,
        )
        HoldTracker.resetAllPointers(tiles)
        holdBackupPointers.clear()
        autoPlayPointerMap.clear()
        stopAllSustainedVoices()
        tiles.clear()

        practiceLoopCount++
        wasInDrop = false
        wasInBuildup = false
        wasInDropRush = false
        isDropRush = false
        isDropBuildup = false
        melodyProgress = pc.startFrac
        speedBannerText = "ПЕТЛЯ A–B · #$practiceLoopCount"
        effects.speedBannerAlpha = 1f
        synth.playMilestoneChime()

        audioPlayer?.pause()
        audioPlayer?.seekTo(startSec)
        audioFeeder.mirrorLanes = hasMirrorModifier
        audioFeeder.reset()
        audioStarted = false
        standbyRequested = false
        pendingStandbyActivation = false

        val firstNoteInWindow = track.timedNotes
            .firstOrNull { it.timeSec >= startSec - 0.001f }?.timeSec ?: startSec
        audioClockSec = startSec + audioFeeder.computeAudioLeadInSec(
            audioOffsetMs = audioOffsetMs,
            firstBeatTimeSec = (firstNoteInWindow - startSec).coerceAtLeast(0f),
            highwaySpeed = currentSpeed,
        )
        audioFeeder.spawnForClock(
            effectiveClockSec = currentEffectiveAudioClockSec(),
            highwaySpeed = currentSpeed,
            tiles = tiles,
        ) { nextTileId++ }
        pruneAudioTilesOutsidePracticeWindow()
    }

    private fun restartPracticeSynthLoop() {
        val pc = practiceConfig ?: return
        HoldTracker.finishAllHoldingTiles(
            tiles = tiles,
            synth = synth,
            scoreKeeper = scoreKeeper,
            effects = effects,
            random = random,
            isDropRush = isDropRush,
            scoreScale = effectiveLaunchConfig.modifierScoreScale,
            allowCompletionBonus = pc.autoPlay,
        )
        HoldTracker.resetAllPointers(tiles)
        holdBackupPointers.clear()
        autoPlayPointerMap.clear()
        stopAllSustainedVoices()
        tiles.clear()

        practiceLoopCount++
        practiceSynthBaseHits = scoreKeeper.primaryHitCount + chillMissedPrimaryCount
        wasInDrop = false
        wasInBuildup = false
        wasInDropRush = false
        isDropRush = false
        isDropBuildup = false
        melodyProgress = pc.startFrac
        currentSpeed = computeTargetSynthSpeed(
            targetTrack = track,
            lapValue = 1,
            lapProgress = pc.startFrac,
        )
        speedBannerText = "ПЕТЛЯ A–B · #$practiceLoopCount"
        effects.speedBannerAlpha = 1f
        synth.playMilestoneChime()

        synthFeeder.mirrorLanes = hasMirrorModifier
        synthFeeder.reset()
        skipSynthPrimaryEvents(practiceStartNoteIdx)
        synthFeeder.spawnUpTo(
            horizon = -1.2f,
            tiles = tiles,
            startBottomY = 0.05f,
        ) { nextTileId++ }
    }

    private fun syncAutoPlayHolds() {
        if (autoPlayPointerMap.isEmpty()) return
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HOLDING) continue
            val ptrId = autoPlayPointerMap[tile.id] ?: continue
            if (tile.hasSlant) {
                onPointerMove(ptrId, tile.centerXAtProgress(tile.holdProgress), HIT_ZONE_Y)
            }
        }
    }

    private fun runAutoPlay() {
        // 1. Re-sync or complete active holds managed by autoplay
        val activeHoldIds = HashSet<Long>()
        val holdsToFinish = ArrayList<Long>()
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HOLDING) continue
            val ptrId = autoPlayPointerMap[tile.id] ?: continue
            activeHoldIds.add(tile.id)
            if (tile.hasSlant) {
                onPointerMove(ptrId, tile.centerXAtProgress(tile.holdProgress), HIT_ZONE_Y)
            }
            if (tile.holdProgress >= 0.92f || tile.topY >= HIT_ZONE_Y + 0.03f) {
                holdsToFinish.add(ptrId)
                activeHoldIds.remove(tile.id)
            }
        }
        if (autoPlayPointerMap.isNotEmpty()) {
            val iter = autoPlayPointerMap.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().key !in activeHoldIds) iter.remove()
            }
        }
        for (i in holdsToFinish.indices) {
            onPointerUp(holdsToFinish[i])
        }

        // 2. Snapshot due ACTIVE non-start tiles near HIT_ZONE_Y (safe if a tap wraps a synth A-B loop)
        val due = ArrayList<Tile>(4)
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.isStartTile || tile.state != TileState.ACTIVE) continue
            if (tile.bottomY >= HIT_ZONE_Y - 0.008f && tile.topY <= 1.0f) {
                due.add(tile)
            }
        }
        for (i in due.indices) {
            if (phase != GamePhase.PLAYING || loopTransitionRemainingSec > 0f) break
            val tile = due[i]
            if (tile.state != TileState.ACTIVE) continue
            val tapY = HIT_ZONE_Y.coerceIn(tile.topY, tile.bottomY)
            val tapX = if (tile.hasSlant) {
                tile.centerXAtY(tapY)
            } else {
                (tile.lane + 0.5f) / LANE_COUNT
            }
            val ptrId = nextAutoPlayPointerId++
            onPointerDown(ptrId, tapX, tapY)
            if (tile.isLong && tile.state == TileState.HOLDING) {
                autoPlayPointerMap[tile.id] = ptrId
                if (tile.hasSlant) {
                    onPointerMove(ptrId, tile.centerXAtProgress(tile.holdProgress), HIT_ZONE_Y)
                }
            } else if (tile.state == TileState.HOLDING) {
                onPointerUp(ptrId)
            }
        }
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
        val ratio = format2f(currentSpeed / track.baseSpeed.coerceAtLeast(0.01f))
        speedBannerText = banner ?: if (speedIncreased) "ТЕМП ×$ratio" else null
        if (speedBannerText != null) {
            effects.speedBannerAlpha = 1f
            synth.playMilestoneChime()
        }
    }
}
