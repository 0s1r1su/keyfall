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
 * - Master timer uses monotonic `System.nanoTime()` with soft PLL drift correction toward
 *   `exoPlayer.currentPosition` and a strict no-rollback guarantee.
 * - Emits zero-allocation `KeyfallClock` timing telemetry under `BuildConfig.DEBUG`.
 */
class AudioClockPlayer(context: Context) : AudioClockController {

    companion object {
        private const val TAG = "AudioClockPlayer"
        private const val CLOCK_TAG = "KeyfallClock"
        private const val FIXED_AUDIO_SPEED = 1.0f
        private const val MAX_DRIFT_CORRECTION_PER_FRAME_SEC = 0.015f
        private const val HARD_SNAP_THRESHOLD_SEC = 1.2f
        private const val TELEMETRY_INTERVAL_MS = 500L
        private const val MAIN_SYNC_TIMEOUT_MS = 2500L
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicLong(0L)

    private var primaryPlayer: ExoPlayer? = null
    private var currentFilePath: String? = null
    private var isPrepared = false
    private var isMuted = false
    private var smoothTimeSec = 0f
    private var lastPollNanos = 0L

    private var pendingStartAfterPrepare = false
    private var stalePosDurationSec = 0f

    private var standbyPlayer: ExoPlayer? = null
    private var standbyFilePath: String? = null
    private var standbyPrepared = false
    private var standbyRequestId = 0L

    // Clock & debug telemetry state (zero hot-loop allocations)
    private var backwardEventsCount = 0
    private var lastRawAudioPosMs = -1L
    private var lastTelemetryLogMs = 0L
    private val telemetrySb = StringBuilder(128)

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

    override fun prepare(filePath: String, muted: Boolean) {
        val gen = generation.incrementAndGet()
        runOnMainSync {
            releasePlayerSafe(primaryPlayer)
            releasePlayerSafe(standbyPlayer)
            primaryPlayer = null
            standbyPlayer = null
            standbyFilePath = null
            standbyPrepared = false
            standbyRequestId++

            currentFilePath = filePath
            isMuted = muted
            isPrepared = false
            isPlaying = false
            hasCompleted = false
            smoothTimeSec = 0f
            lastPollNanos = 0L
            pendingStartAfterPrepare = false
            stalePosDurationSec = 0f
            backwardEventsCount = 0
            lastRawAudioPosMs = -1L
            lastTelemetryLogMs = 0L

            preparePrimaryOnMain(filePath, muted, gen)
        }
    }

    private fun preparePrimaryOnMain(filePath: String, muted: Boolean, expectedGen: Long) {
        if (generation.get() != expectedGen) return
        try {
            val player = buildExoPlayer()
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
            isPrepared = false
            errorListener?.invoke("Не удалось загрузить аудиофайл")
        }
    }

    private fun attachSlotListener(player: ExoPlayer, expectedGen: Long) {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (generation.get() != expectedGen) return
                when {
                    primaryPlayer === player -> {
                        when (playbackState) {
                            Player.STATE_READY -> {
                                isPrepared = true
                                if (pendingStartAfterPrepare) {
                                    pendingStartAfterPrepare = false
                                    startExoPlayerOnMain(player)
                                }
                            }
                            Player.STATE_ENDED -> {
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
        })
    }

    override fun start(speed: Float) {
        runOnMainSync {
            val player = primaryPlayer ?: return@runOnMainSync
            if (!isPrepared) {
                pendingStartAfterPrepare = true
                hasCompleted = false
                smoothTimeSec = 0f
                lastPollNanos = 0L
                return@runOnMainSync
            }
            pendingStartAfterPrepare = false
            hasCompleted = false
            smoothTimeSec = 0f
            lastPollNanos = 0L
            startExoPlayerOnMain(player)
        }
    }

    private fun startExoPlayerOnMain(player: ExoPlayer) {
        try {
            // Music ALWAYS plays at native 1.0x pitch & tempo; visual speed is decoupled as Highway Speed.
            player.playbackParameters = PlaybackParameters.DEFAULT
            player.seekTo(0L)
            player.play()
            lastPollNanos = System.nanoTime()
            isPlaying = true
            hasCompleted = false
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to start ExoPlayer", e)
            isPlaying = false
            errorListener?.invoke("Не удалось запустить воспроизведение аудио")
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        // Intentionally a no-op: audio playback is locked to 1.0x to preserve original pitch/tempo.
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

            try {
                val player = buildExoPlayer()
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
                standbyPrepared = false
            }
        }
    }

    override fun activateStandbyAndStart(speed: Float) {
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
                smoothTimeSec = 0f
                lastPollNanos = 0L
                stalePosDurationSec = 0f
                lastRawAudioPosMs = -1L
                pendingStartAfterPrepare = !wasReady

                releasePlayerSafe(oldPrimary)

                if (wasReady) {
                    startExoPlayerOnMain(readyStandby)
                }
                return@runOnMainSync
            }

            if (fallbackPath != null) {
                prepare(fallbackPath, muted)
                start(FIXED_AUDIO_SPEED)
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
                player.playbackParameters = PlaybackParameters.DEFAULT
                player.play()
                val posMs = player.currentPosition
                lastPollNanos = System.nanoTime()
                if (posMs >= 0L) {
                    smoothTimeSec = maxOf(smoothTimeSec, posMs / 1000f)
                }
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
            smoothTimeSec = maxOf(prev, prev + elapsedSec * FIXED_AUDIO_SPEED)
            return smoothTimeSec
        }

        val player = primaryPlayer
        if (player == null || !isPrepared || !isPlaying) return smoothTimeSec

        val baseSmooth = smoothTimeSec
        val rawPosMs: Long? = try {
            val pos = player.currentPosition
            if (pos >= 0L) pos else null
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to poll ExoPlayer.currentPosition", e)
            null
        }

        // Ignore brief AudioHAL step plateaus (e.g. ~200-250ms Android AudioTrack timestamp intervals)
        // so System.nanoTime() glides smoothly at 1.0x instead of braking against a stale reading.
        val isStaleSample = rawPosMs != null && rawPosMs == lastRawAudioPosMs
        if (isStaleSample) {
            stalePosDurationSec += elapsedSec
        } else {
            stalePosDurationSec = 0f
        }

        val actualPosSec: Float? = when {
            rawPosMs == null -> null
            isStaleSample && stalePosDurationSec <= 0.35f -> null
            else -> {
                val posSec = rawPosMs / 1000f
                val predicted = baseSmooth + elapsedSec * FIXED_AUDIO_SPEED
                // 18ms deadband prevents micro-oscillation from 20ms AudioTrack granularity
                if (abs(posSec - predicted) <= 0.018f) null else posSec
            }
        }

        val computed = computeNextSmoothAudioTimeSec(
            currentSmoothSec = baseSmooth,
            dt = elapsedSec,
            appliedSpeed = FIXED_AUDIO_SPEED,
            actualPosSec = actualPosSec,
            maxCorrectionPerFrameSec = MAX_DRIFT_CORRECTION_PER_FRAME_SEC,
            hardSnapThresholdSec = HARD_SNAP_THRESHOLD_SEC,
        )

        var nextSmooth = computed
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
                .append(" backwardEventsCount=").append(backwardEventsCount)
            if (rawJump) {
                telemetrySb.append(" rawJumpMs=").append(rawPosMs - lastRawAudioPosMs)
            }
            Log.d(CLOCK_TAG, telemetrySb.toString())
        }
    }

    override fun release() {
        generation.incrementAndGet()
        runOnMainSync {
            releasePlayerSafe(primaryPlayer)
            releasePlayerSafe(standbyPlayer)
            primaryPlayer = null
            standbyPlayer = null
            standbyFilePath = null
            standbyPrepared = false
            standbyRequestId++
            isPlaying = false
            isPrepared = false
            hasCompleted = false
            pendingStartAfterPrepare = false
            smoothTimeSec = 0f
            lastPollNanos = 0L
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
            .setAudioAttributes(attrs, false)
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
        try {
            player.stop()
        } catch (e: Exception) {
            AppLog.w(TAG, "ExoPlayer stop failed during release", e)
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
