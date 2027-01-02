package com.keyfall.app.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.keyfall.app.BuildConfig
import com.keyfall.app.util.AppLog
import java.io.File
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Pure-JVM monotonic PLL drift correction helper for audio-clock synchronization.
 * - Strictly monotonic: NEVER returns a timestamp less than [currentSmoothSec].
 * - Forward drift > [hardSnapThresholdSec] snaps forward to [actualPosSec] (e.g. post-stall recovery).
 * - Small/moderate drift within +/- [hardSnapThresholdSec] applies bounded PLL slew; negative drift
 *   (e.g. audio slightly behind monotonic clock) gently slows forward progression without rolling back.
 * - Large negative jumps (< -[hardSnapThresholdSec], common on VBR MP3 headers) are ignored so time
 *   never steps or snaps backward.
 */
internal fun computeNextSmoothAudioTimeSec(
    currentSmoothSec: Float,
    dt: Float,
    appliedSpeed: Float = 1.0f,
    actualPosSec: Float?,
    maxCorrectionPerFrameSec: Float = 0.015f,
    hardSnapThresholdSec: Float = 1.2f,
): Float {
    val safeDt = dt.coerceAtLeast(0f)
    val safeSpeed = appliedSpeed.coerceAtLeast(0f)
    val predicted = currentSmoothSec + safeDt * safeSpeed
    if (actualPosSec == null || actualPosSec < 0f || !actualPosSec.isFinite()) {
        return maxOf(currentSmoothSec, predicted)
    }
    val drift = actualPosSec - predicted
    val candidate = when {
        drift > hardSnapThresholdSec -> actualPosSec
        drift >= 0f -> predicted + (drift * 0.18f).coerceAtMost(maxCorrectionPerFrameSec)
        drift >= -hardSnapThresholdSec -> predicted + (drift * 0.18f).coerceAtLeast(-maxCorrectionPerFrameSec)
        else -> predicted // Ignore large backward position jumps (e.g. VBR MP3 frame estimation glitches)
    }
    return maxOf(currentSmoothSec, candidate)
}

/**
 * Smooth, jitter-free Media3 [ExoPlayer] clock wrapper for rhythm gameplay.
 * - Uses non-blocking async ExoPlayer preparation & standby pre-buffering on the Main Looper.
 * - Audio playback is strictly locked to 1.0x (`PlaybackParameters.DEFAULT`) so original pitch
 *   and tempo are preserved while visual Highway Speed scales independently.
 * - Master timer uses monotonic `System.nanoTime()` with a 2-state [KalmanAudioClock]
 *   fusing `exoPlayer.currentPosition` measurements and a strict no-rollback guarantee.
 * - Emits zero-allocation `KeyfallClock` timing telemetry under `BuildConfig.DEBUG`.
 */
class AudioClockPlayer(context: Context) : AudioClockController {

    companion object {
        private const val TAG = "AudioClockPlayer"
        private const val CLOCK_TAG = "KeyfallClock"
        private const val FIXED_AUDIO_SPEED = 1.0f
        private const val MIN_AUDIO_SPEED = 0.5f
        private const val MAX_AUDIO_SPEED = 1.5f
        private const val HARD_SNAP_THRESHOLD_SEC = KalmanAudioClock.HARD_SNAP_THRESHOLD_SEC
        private const val KALMAN_UPDATE_INTERVAL_SEC = 0.060f
        private const val WARMUP_ZERO_GRACE_SEC = 1.5f
        private const val STALL_SNAP_MIN_DURATION_SEC = 0.5f
        private const val FAR_FORWARD_SNAP_DURATION_SEC = 0.35f
        private const val TELEMETRY_INTERVAL_MS = 500L
        private const val MAIN_SYNC_TIMEOUT_MS = 2500L
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)
    private val kalmanClock = KalmanAudioClock(0f)

    private var primaryPlayer: ExoPlayer? = null
    private var currentFilePath: String? = null
    private var isPrepared = false
    private var isBuffering = false
    private var isMuted = false
    private var playbackSpeed = FIXED_AUDIO_SPEED
    private var pendingSeekSec: Float? = null
    private var awaitingSeekTargetMs: Long? = null
    private var awaitingSeekFrames = 0
    private var smoothTimeSec = 0f
    private var lastPollNanos = 0L

    private var pendingStartAfterPrepare = false
    private var stalePosDurationSec = 0f
    private var timeSinceLastKalmanUpdateSec = 0f
    private var elapsedSinceStartSec = 0f
    private var farForwardDurationSec = 0f
    private var hasReceivedNonZeroPos = false
    private var lastKalmanRawPosMs = -1L

    private var standbyPlayer: ExoPlayer? = null
    private var standbyFilePath: String? = null
    private var standbyPrepared = false
    private var standbyRequestId = 0L
    private val slotListeners = IdentityHashMap<ExoPlayer, Player.Listener>()

    // Clock & debug telemetry state (zero hot-loop allocations)
    private var backwardEventsCount = 0
    private var lastRawAudioPosMs = -1L
    private var lastTelemetryLogMs = 0L
    private val telemetrySb = StringBuilder(160)

    @Volatile
    private var errorListener: ((String) -> Unit)? = null

    @Volatile
    override var isPlaying: Boolean = false
        private set

    @Volatile
    override var hasCompleted: Boolean = false
        private set

    override fun setErrorListener(listener: ((String) -> Unit)?) {
        errorListener = listener
    }

    override fun setMuted(muted: Boolean) {
        isMuted = muted
        runOnMainSync {
            val vol = if (muted) 0f else 1f
            primaryPlayer?.volume = vol
            standbyPlayer?.volume = vol
        }
    }

    override fun prepare(filePath: String, muted: Boolean) {
        val gen = generation.incrementAndGet()
        runOnMainSync {
            releasePlayerSafe(primaryPlayer)
            releasePlayerSafe(standbyPlayer)
            slotListeners.clear()
            primaryPlayer = null
            standbyPlayer = null
            standbyFilePath = null
            standbyPrepared = false
            standbyRequestId++

            currentFilePath = filePath
            isMuted = muted
            playbackSpeed = FIXED_AUDIO_SPEED
            pendingSeekSec = null
            isPrepared = false
            isBuffering = false
            isPlaying = false
            hasCompleted = false
            pendingStartAfterPrepare = false
            resetClockState(0f)
            backwardEventsCount = 0
            lastTelemetryLogMs = 0L

            preparePrimaryOnMain(filePath, muted, gen)
        }
    }

    private fun preparePrimaryOnMain(filePath: String, muted: Boolean, expectedGen: Long) {
        if (generation.get() != expectedGen) return
        var created: ExoPlayer? = null
        try {
            val player = buildExoPlayer()
            created = player
            primaryPlayer = player
            attachSlotListener(player, expectedGen)
            val vol = if (muted) 0f else 1f
            player.volume = vol
            player.playbackParameters = PlaybackParameters.DEFAULT
            player.playWhenReady = false
            player.setMediaItem(MediaItem.fromUri(toMediaUri(filePath)))
            player.prepare()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to prepare ExoPlayer for $filePath", e)
            primaryPlayer = null
            releasePlayerSafe(created)
            isPrepared = false
            errorListener?.invoke("Не удалось загрузить аудиофайл")
        }
    }

    private fun attachSlotListener(player: ExoPlayer, expectedGen: Long) {
        slotListeners.remove(player)?.let { oldListener ->
            try {
                player.removeListener(oldListener)
            } catch (e: Exception) {
                AppLog.w(TAG, "ExoPlayer removeListener failed before reattach", e)
            }
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (generation.get() != expectedGen) return
                when {
                    primaryPlayer === player -> {
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                isBuffering = true
                            }
                            Player.STATE_READY -> {
                                isBuffering = false
                                isPrepared = true
                                if (pendingStartAfterPrepare) {
                                    pendingStartAfterPrepare = false
                                    startExoPlayerOnMain(player)
                                }
                            }
                            Player.STATE_ENDED -> {
                                isBuffering = false
                                isPlaying = false
                                hasCompleted = true
                            }
                        }
                    }
                    standbyPlayer === player -> {
                        if (playbackState == Player.STATE_READY) {
                            standbyPrepared = true
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (generation.get() != expectedGen) return
                when {
                    primaryPlayer === player -> {
                        isPlaying = false
                        isPrepared = false
                        AppLog.w(TAG, "Primary ExoPlayer error: ${error.errorCodeName}", error)
                        errorListener?.invoke("Ошибка воспроизведения аудио (${error.errorCodeName})")
                    }
                    standbyPlayer === player -> {
                        AppLog.w(TAG, "Standby ExoPlayer error: ${error.errorCodeName}", error)
                        standbyPrepared = false
                        standbyPlayer = null
                        releasePlayerSafe(player)
                    }
                }
            }
        }
        slotListeners[player] = listener
        player.addListener(listener)
    }

    override fun start(speed: Float) {
        runOnMainSync {
            val player = primaryPlayer ?: return@runOnMainSync
            val targetSec = pendingSeekSec ?: 0f
            if (!isPrepared) {
                pendingStartAfterPrepare = true
                hasCompleted = false
                resetClockState(targetSec)
                return@runOnMainSync
            }
            pendingStartAfterPrepare = false
            hasCompleted = false
            resetClockState(targetSec)
            startExoPlayerOnMain(player)
        }
    }

    private fun startExoPlayerOnMain(player: ExoPlayer) {
        try {
            val targetSec = pendingSeekSec ?: 0f
            pendingSeekSec = null
            player.playbackParameters = playbackParametersFor(playbackSpeed)
            player.seekTo((targetSec * 1000f).toLong())
            player.play()
            resetClockState(targetSec)
            lastPollNanos = System.nanoTime()
            isPlaying = true
            hasCompleted = false
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to start ExoPlayer", e)
            isPlaying = false
            errorListener?.invoke("Не удалось запустить воспроизведение аудио")
        }
    }

    private fun playbackParametersFor(speed: Float): PlaybackParameters =
        if (abs(speed - FIXED_AUDIO_SPEED) < 0.001f) {
            PlaybackParameters.DEFAULT
        } else {
            PlaybackParameters(speed.coerceIn(MIN_AUDIO_SPEED, MAX_AUDIO_SPEED), 1.0f)
        }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = if (speed.isFinite()) speed.coerceIn(MIN_AUDIO_SPEED, MAX_AUDIO_SPEED) else FIXED_AUDIO_SPEED
        playbackSpeed = clamped
        runOnMainSync {
            val player = primaryPlayer ?: return@runOnMainSync
            try {
                player.playbackParameters = playbackParametersFor(clamped)
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to apply ExoPlayer playbackParameters ($clamped)", e)
            }
        }
    }

    override fun seekTo(positionSec: Float) {
        val safeSec = if (positionSec.isFinite()) positionSec.coerceAtLeast(0f) else 0f
        val targetMs = (safeSec * 1000f).toLong()
        runOnMainSync {
            val player = primaryPlayer
            hasCompleted = false
            resetClockState(safeSec)
            if (player != null && isPrepared) {
                val shouldSkipRedundant = isPlaying && abs(player.currentPosition - targetMs) <= 20L
                pendingSeekSec = null
                if (!shouldSkipRedundant) {
                    awaitingSeekTargetMs = targetMs
                    awaitingSeekFrames = 0
                    try {
                        player.seekTo(targetMs)
                    } catch (e: Exception) {
                        awaitingSeekTargetMs = null
                        AppLog.w(TAG, "ExoPlayer seekTo($safeSec) failed", e)
                    }
                } else {
                    awaitingSeekTargetMs = null
                }
            } else {
                awaitingSeekTargetMs = null
                pendingSeekSec = safeSec
            }
        }
    }

    override fun prepareStandbyAsync(filePath: String, muted: Boolean) {
        val expectedGen = generation.get()
        runOnMainSync {
            if (generation.get() != expectedGen) return@runOnMainSync
            if (standbyPlayer != null && standbyFilePath == filePath) {
                return@runOnMainSync
            }
            releasePlayerSafe(standbyPlayer)
            standbyPlayer = null
            standbyPrepared = false
            standbyFilePath = filePath
            standbyRequestId++

            var createdStandby: ExoPlayer? = null
            try {
                val player = buildExoPlayer()
                createdStandby = player
                standbyPlayer = player
                attachSlotListener(player, expectedGen)
                val vol = if (muted) 0f else 1f
                player.volume = vol
                player.playbackParameters = PlaybackParameters.DEFAULT
                player.playWhenReady = false
                player.setMediaItem(MediaItem.fromUri(toMediaUri(filePath)))
                player.prepare()
            } catch (e: Exception) {
                AppLog.w(TAG, "Standby ExoPlayer preparation failed for $filePath", e)
                standbyPlayer = null
                releasePlayerSafe(createdStandby)
                standbyPrepared = false
            }
        }
    }

    override fun activateStandbyAndStart(speed: Float) {
        val clampedSpeed = if (speed.isFinite()) speed.coerceIn(MIN_AUDIO_SPEED, MAX_AUDIO_SPEED) else FIXED_AUDIO_SPEED
        playbackSpeed = clampedSpeed
        runOnMainSync {
            val oldPrimary = primaryPlayer
            val readyStandby = standbyPlayer
            val fallbackPath = standbyFilePath ?: currentFilePath
            val muted = isMuted

            if (readyStandby != null) {
                val wasReady = standbyPrepared || readyStandby.playbackState == Player.STATE_READY
                standbyPlayer = null
                standbyPrepared = false
                currentFilePath = standbyFilePath ?: currentFilePath
                standbyFilePath = null
                standbyRequestId++

                primaryPlayer = readyStandby
                isPrepared = wasReady
                isPlaying = false
                hasCompleted = false
                awaitingSeekTargetMs = null
                resetClockState(0f)
                pendingStartAfterPrepare = !wasReady

                releasePlayerSafe(oldPrimary)

                if (wasReady) {
                    startExoPlayerOnMain(readyStandby)
                }
                return@runOnMainSync
            }

            if (fallbackPath != null) {
                prepare(fallbackPath, muted)
                start(clampedSpeed)
            } else {
                primaryPlayer = null
                releasePlayerSafe(oldPrimary)
            }
        }
    }

    override fun pause() {
        runOnMainSync {
            pendingStartAfterPrepare = false
            val player = primaryPlayer
            if (!isPlaying || player == null) return@runOnMainSync
            isPlaying = false
            lastPollNanos = 0L
            try {
                player.pause()
            } catch (e: Exception) {
                AppLog.w(TAG, "ExoPlayer pause failed", e)
            }
        }
    }

    override fun resume() {
        runOnMainSync {
            val player = primaryPlayer
            if (player == null || isPlaying || hasCompleted) return@runOnMainSync
            if (!isPrepared) {
                pendingStartAfterPrepare = true
                return@runOnMainSync
            }
            try {
                player.playbackParameters = playbackParametersFor(playbackSpeed)
                player.play()
                val posMs = player.currentPosition
                lastPollNanos = System.nanoTime()
                if (posMs >= 0L) {
                    smoothTimeSec = maxOf(smoothTimeSec, posMs / 1000f)
                }
                kalmanClock.reset(smoothTimeSec)
                timeSinceLastKalmanUpdateSec = 0f
                stalePosDurationSec = 0f
                farForwardDurationSec = 0f
                lastKalmanRawPosMs = if (posMs >= 0L) posMs else -1L
                lastRawAudioPosMs = lastKalmanRawPosMs
                isPlaying = true
            } catch (e: Exception) {
                AppLog.w(TAG, "ExoPlayer resume failed", e)
                errorListener?.invoke("Не удалось возобновить воспроизведение аудио")
            }
        }
    }

    override fun stopAndReset() {
        val path = currentFilePath
        val muted = isMuted
        if (path != null) {
            prepare(path, muted)
        } else {
            release()
        }
    }

    override fun pollSmoothTimeSec(dt: Float): Float {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return pollSmoothTimeSecOnMain(dt)
        }
        var result = smoothTimeSec
        runOnMainSync {
            result = pollSmoothTimeSecOnMain(dt)
        }
        return result
    }

    private fun pollSmoothTimeSecOnMain(dt: Float): Float {
        val nowNanos = System.nanoTime()
        val elapsedSec = if (lastPollNanos > 0L) {
            ((nowNanos - lastPollNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.25f)
        } else {
            dt.coerceIn(0f, 0.05f)
        }
        lastPollNanos = nowNanos

        if (hasCompleted) {
            val prev = smoothTimeSec
            smoothTimeSec = maxOf(prev, prev + elapsedSec * playbackSpeed)
            return smoothTimeSec
        }

        val player = primaryPlayer
        if (player == null || !isPrepared || !isPlaying || isBuffering) return smoothTimeSec

        val baseSmooth = smoothTimeSec
        val effectiveElapsedSec = elapsedSec * playbackSpeed
        timeSinceLastKalmanUpdateSec += elapsedSec
        elapsedSinceStartSec += elapsedSec

        val rawPosMs: Long? = try {
            val pos = player.currentPosition
            if (pos >= 0L) pos else null
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to poll ExoPlayer.currentPosition", e)
            null
        }

        // During initial AudioTrack priming on real hardware, ExoPlayer reports 0 ms while
        // audio has not yet begun outputting. Hold the Kalman clock at baseSmooth instead of
        // letting nanoTime run ~160 ms ahead of actual audio playback.
        val isWarmupZero = !hasReceivedNonZeroPos &&
            rawPosMs == 0L &&
            elapsedSinceStartSec < WARMUP_ZERO_GRACE_SEC
        val predicted = if (isWarmupZero) {
            kalmanClock.reset(baseSmooth)
            baseSmooth
        } else {
            kalmanClock.predict(effectiveElapsedSec)
        }

        // Track AudioHAL step plateaus so stale readings never pull the Kalman estimate back.
        val prevStaleDurationSec = stalePosDurationSec
        val isStaleSample = rawPosMs != null && rawPosMs == lastRawAudioPosMs
        if (isStaleSample) {
            stalePosDurationSec += elapsedSec
        } else {
            stalePosDurationSec = 0f
        }

        val pendingTargetMs = awaitingSeekTargetMs
        val effectiveRawPosMs: Long? = if (pendingTargetMs != null && rawPosMs != null) {
            awaitingSeekFrames++
            if (abs(rawPosMs - pendingTargetMs) <= 250L || awaitingSeekFrames >= 30) {
                awaitingSeekTargetMs = null
                awaitingSeekFrames = 0
                rawPosMs
            } else {
                null
            }
        } else {
            rawPosMs
        }

        val hasNewForKalman = effectiveRawPosMs != null && effectiveRawPosMs != lastKalmanRawPosMs
        if (effectiveRawPosMs != null && !isWarmupZero && hasNewForKalman &&
            (timeSinceLastKalmanUpdateSec >= KALMAN_UPDATE_INTERVAL_SEC ||
                (!hasReceivedNonZeroPos && effectiveRawPosMs > 0L))
        ) {
            val posSec = effectiveRawPosMs / 1000f
            val innovation = posSec - predicted
            if (innovation > HARD_SNAP_THRESHOLD_SEC) {
                farForwardDurationSec += timeSinceLastKalmanUpdateSec
            } else {
                farForwardDurationSec = 0f
            }
            val sustainedStallSnap = innovation > HARD_SNAP_THRESHOLD_SEC &&
                (prevStaleDurationSec > STALL_SNAP_MIN_DURATION_SEC ||
                    farForwardDurationSec >= FAR_FORWARD_SNAP_DURATION_SEC)

            if (!hasReceivedNonZeroPos && effectiveRawPosMs > 0L) {
                hasReceivedNonZeroPos = true
                if (elapsedSinceStartSec < WARMUP_ZERO_GRACE_SEC && abs(innovation) > KalmanAudioClock.OUTLIER_THRESHOLD_SEC) {
                    kalmanClock.reset(maxOf(baseSmooth, posSec))
                } else {
                    kalmanClock.update(posSec, forceSnapIfFar = sustainedStallSnap)
                }
            } else {
                kalmanClock.update(posSec, forceSnapIfFar = sustainedStallSnap)
            }
            if (sustainedStallSnap) {
                farForwardDurationSec = 0f
            }
            lastKalmanRawPosMs = effectiveRawPosMs
            timeSinceLastKalmanUpdateSec = 0f
        }

        val kalmanTime = kalmanClock.currentTimeSec
        var nextSmooth = kalmanTime
        if (nextSmooth < baseSmooth) {
            backwardEventsCount++
            nextSmooth = baseSmooth
        }
        smoothTimeSec = nextSmooth

        if (BuildConfig.DEBUG) {
            logClockTelemetry(rawPosMs, nextSmooth)
        }
        if (rawPosMs != null) {
            lastRawAudioPosMs = rawPosMs
        }

        return nextSmooth
    }

    private fun resetClockState(startTimeSec: Float) {
        smoothTimeSec = startTimeSec
        lastPollNanos = 0L
        stalePosDurationSec = 0f
        timeSinceLastKalmanUpdateSec = 0f
        elapsedSinceStartSec = 0f
        farForwardDurationSec = 0f
        hasReceivedNonZeroPos = false
        lastKalmanRawPosMs = -1L
        lastRawAudioPosMs = -1L
        kalmanClock.reset(startTimeSec)
    }

    private fun logClockTelemetry(rawPosMs: Long?, songTimeSec: Float) {
        val nowMs = SystemClock.elapsedRealtime()
        val songTimeMs = (songTimeSec * 1000f).toLong()
        val audioPosMs = rawPosMs ?: -1L
        val driftMs = if (rawPosMs != null) rawPosMs - songTimeMs else 0L
        val rawJump = rawPosMs != null && lastRawAudioPosMs >= 0L && rawPosMs < lastRawAudioPosMs
        val largeDrift = rawPosMs != null && abs(driftMs) > 120L && rawPosMs != lastRawAudioPosMs
        if (rawJump || largeDrift || nowMs - lastTelemetryLogMs >= TELEMETRY_INTERVAL_MS) {
            lastTelemetryLogMs = nowMs
            telemetrySb.setLength(0)
            telemetrySb.append("audioPosMs=").append(audioPosMs)
                .append(" songTimeMs=").append(songTimeMs)
                .append(" driftMs=").append(driftMs)
                .append(" kalmanR=")
            appendFixed6(telemetrySb, kalmanClock.estimatedDriftRate)
            telemetrySb.append(" outliers=").append(kalmanClock.rejectedOutliersCount)
                .append(" backwardEventsCount=").append(backwardEventsCount)
            if (rawJump) {
                telemetrySb.append(" rawJumpMs=").append(rawPosMs - lastRawAudioPosMs)
            }
            Log.d(CLOCK_TAG, telemetrySb.toString())
        }
    }

    private fun appendFixed6(sb: StringBuilder, value: Float) {
        val scaled = (value * 1_000_000f).toLong()
        val whole = scaled / 1_000_000L
        val frac = abs(scaled % 1_000_000L)
        sb.append(whole).append('.')
        var div = 100_000L
        while (div > 0L) {
            sb.append((frac / div) % 10L)
            div /= 10L
        }
    }

    override fun release() {
        generation.incrementAndGet()
        runOnMainSync {
            releasePlayerSafe(primaryPlayer)
            releasePlayerSafe(standbyPlayer)
            slotListeners.clear()
            primaryPlayer = null
            standbyPlayer = null
            standbyFilePath = null
            standbyPrepared = false
            standbyRequestId++
            isPlaying = false
            isPrepared = false
            isBuffering = false
            hasCompleted = false
            pendingStartAfterPrepare = false
            playbackSpeed = FIXED_AUDIO_SPEED
            pendingSeekSec = null
            resetClockState(0f)
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildExoPlayer(): ExoPlayer {
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_GAME)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        return ExoPlayer.Builder(appContext)
            .setLooper(Looper.getMainLooper())
            .setAudioAttributes(attrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    private fun toMediaUri(filePath: String): Uri =
        if (filePath.startsWith("content://") || filePath.startsWith("file://")) {
            Uri.parse(filePath)
        } else {
            Uri.fromFile(File(filePath))
        }

    private fun releasePlayerSafe(player: ExoPlayer?) {
        if (player == null) return
        val listener = slotListeners.remove(player)
        if (listener != null) {
            try {
                player.removeListener(listener)
            } catch (e: Exception) {
                AppLog.w(TAG, "ExoPlayer removeListener failed during release", e)
            }
        }
        try {
            player.volume = 0f
        } catch (e: Exception) {
            AppLog.w(TAG, "ExoPlayer volume mute failed during release", e)
        }
        try {
            player.pause()
        } catch (e: Exception) {
            AppLog.w(TAG, "ExoPlayer pause failed during release", e)
        }
        try {
            player.stop()
        } catch (e: Exception) {
            AppLog.w(TAG, "ExoPlayer stop failed during release", e)
        }
        try {
            player.clearMediaItems()
        } catch (e: Exception) {
            AppLog.w(TAG, "ExoPlayer clearMediaItems failed during release", e)
        }
        try {
            player.release()
        } catch (e: Exception) {
            AppLog.w(TAG, "ExoPlayer release failed", e)
        }
    }

    private inline fun runOnMainSync(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await(MAIN_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
