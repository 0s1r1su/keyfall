package com.keyfall.app.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock
import com.keyfall.app.util.AppLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-JVM drift correction helper for audio-clock synchronization.
 * Within [hardSnapThresholdSec], applies bounded slew toward [actualPosSec];
 * beyond [hardSnapThresholdSec], hard-snaps directly to [actualPosSec] to recover from
 * decoder stalls or background jumps.
 */
internal fun computeNextSmoothAudioTimeSec(
    currentSmoothSec: Float,
    dt: Float,
    appliedSpeed: Float,
    actualPosSec: Float?,
    maxCorrectionPerFrameSec: Float = 0.015f,
    hardSnapThresholdSec: Float = 1.2f,
): Float {
    val nextSmooth = currentSmoothSec + dt * appliedSpeed
    if (actualPosSec == null || actualPosSec < 0f) return nextSmooth
    val drift = actualPosSec - nextSmooth
    return if (abs(drift) <= hardSnapThresholdSec) {
        nextSmooth + (drift * 0.18f).coerceIn(-maxCorrectionPerFrameSec, maxCorrectionPerFrameSec)
    } else {
        actualPosSec
    }
}

/**
 * Smooth, jitter-free MediaPlayer wrapper for audio-clock synchronized rhythm gameplay.
 * - Uses non-blocking prepareAsync() and background-threaded standby preparation so UI frames never freeze.
 * - Guards async callbacks with a monotonic generation counter so stale MediaPlayers are discarded safely.
 * - Throttles playbackParams updates and keeps smoothTimeSec matched to applied audio speed.
 */
class AudioClockPlayer : AudioClockController {

    companion object {
        private const val TAG = "AudioClockPlayer"
        private const val MIN_SPEED = 0.8f
        private const val MAX_SPEED = 1.85f
        private const val SPEED_UPDATE_MIN_DELTA = 0.05f
        private const val SPEED_UPDATE_MIN_INTERVAL_MS = 4000L
        private const val SPEED_CHANGE_GUARD_MS = 450L
        private const val MAX_DRIFT_CORRECTION_PER_FRAME_SEC = 0.015f
        private const val HARD_SNAP_THRESHOLD_SEC = 1.2f
    }

    private val stateLock = Any()
    private val executorLock = Any()
    private val generation = AtomicLong(0L)
    private var bgExecutor: ExecutorService? = null

    private var mediaPlayer: MediaPlayer? = null
    private var currentFilePath: String? = null
    private var isPrepared = false
    private var isMuted = false
    private var smoothTimeSec = 0f

    private var playbackSpeed = 1.0f
    private var appliedAudioSpeed = 1.0f
    private var lastSpeedUpdateMs = -SPEED_UPDATE_MIN_INTERVAL_MS
    private var speedChangeGuardUntilMs = 0L

    private var pendingStartAfterPrepare = false
    private var pendingStartSpeed = 1.0f

    private var standbyPlayer: MediaPlayer? = null
    private var standbyFilePath: String? = null
    private var standbyPrepared = false
    private var standbyRequestId = 0L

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
        val oldPrimary: MediaPlayer?
        val oldStandby: MediaPlayer?

        synchronized(stateLock) {
            oldPrimary = mediaPlayer
            oldStandby = standbyPlayer
            mediaPlayer = null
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
            playbackSpeed = 1.0f
            appliedAudioSpeed = 1.0f
            lastSpeedUpdateMs = -SPEED_UPDATE_MIN_INTERVAL_MS
            speedChangeGuardUntilMs = 0L
            pendingStartAfterPrepare = false
            pendingStartSpeed = 1.0f
        }

        releasePlayerAsync(oldPrimary)
        releasePlayerAsync(oldStandby)
        preparePrimaryAsync(filePath, muted, gen)
    }

    private fun preparePrimaryAsync(filePath: String, muted: Boolean, expectedGen: Long) {
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(buildAudioAttributes())
            mp.setDataSource(filePath)
            mp.setOnCompletionListener { completedMp ->
                synchronized(stateLock) {
                    if (generation.get() == expectedGen && mediaPlayer === completedMp) {
                        isPlaying = false
                        hasCompleted = true
                    }
                }
            }
            mp.setOnErrorListener { erroredMp, what, extra ->
                var notifyError = false
                synchronized(stateLock) {
                    if (mediaPlayer === erroredMp) {
                        isPlaying = false
                        isPrepared = false
                        notifyError = true
                    }
                }
                AppLog.w(TAG, "Primary MediaPlayer error: what=$what, extra=$extra")
                if (notifyError) {
                    errorListener?.invoke("Ошибка воспроизведения аудио ($what/$extra)")
                }
                true
            }
            mp.setOnPreparedListener { preparedMp ->
                var shouldStart = false
                var startSpeed = 1.0f
                synchronized(stateLock) {
                    if (generation.get() != expectedGen || mediaPlayer !== preparedMp) {
                        releasePlayerAsync(preparedMp)
                        return@setOnPreparedListener
                    }
                    val vol = if (muted) 0f else 1f
                    try {
                        preparedMp.setVolume(vol, vol)
                    } catch (e: Exception) {
                        AppLog.w(TAG, "Failed to set volume on prepared MediaPlayer", e)
                    }
                    isPrepared = true
                    if (pendingStartAfterPrepare) {
                        pendingStartAfterPrepare = false
                        shouldStart = true
                        startSpeed = pendingStartSpeed
                    }
                }
                if (shouldStart) {
                    start(startSpeed)
                }
            }

            synchronized(stateLock) {
                if (generation.get() != expectedGen) {
                    releasePlayerAsync(mp)
                    return
                }
                mediaPlayer = mp
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to prepare primary MediaPlayer for $filePath", e)
            synchronized(stateLock) {
                if (mediaPlayer === mp) {
                    mediaPlayer = null
                    isPrepared = false
                }
            }
            releasePlayerAsync(mp)
            errorListener?.invoke("Не удалось загрузить аудиофайл")
        }
    }

    override fun start(speed: Float) {
        val clamped = clampSpeed(speed)
        val mp: MediaPlayer?
        val ready: Boolean

        synchronized(stateLock) {
            mp = mediaPlayer
            ready = isPrepared
            if (mp == null) return
            if (!ready) {
                pendingStartAfterPrepare = true
                pendingStartSpeed = clamped
                hasCompleted = false
                smoothTimeSec = 0f
                playbackSpeed = clamped
                appliedAudioSpeed = clamped
                return
            }
            pendingStartAfterPrepare = false
            hasCompleted = false
            smoothTimeSec = 0f
        }

        if (mp != null && ready) {
            startMediaPlayer(mp, clamped)
        }
    }

    private fun startMediaPlayer(mp: MediaPlayer, clampedSpeed: Float) {
        try {
            mp.start()
            var effectiveSpeed = 1.0f
            if (abs(clampedSpeed - 1.0f) >= 0.005f) {
                try {
                    mp.playbackParams = PlaybackParams().setSpeed(clampedSpeed)
                    effectiveSpeed = clampedSpeed
                } catch (e: Exception) {
                    AppLog.w(TAG, "Device rejected playback speed $clampedSpeed on start", e)
                    effectiveSpeed = 1.0f
                }
            }
            val nowMs = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                playbackSpeed = effectiveSpeed
                appliedAudioSpeed = effectiveSpeed
                lastSpeedUpdateMs = nowMs
                isPlaying = true
                hasCompleted = false
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to start MediaPlayer", e)
            synchronized(stateLock) {
                isPlaying = false
            }
            errorListener?.invoke("Не удалось запустить воспроизведение аудио")
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = clampSpeed(speed)
        val quantized = (clamped * 100f).roundToInt() / 100f
        val nowMs = SystemClock.elapsedRealtime()
        val mp: MediaPlayer?

        synchronized(stateLock) {
            mp = mediaPlayer
            if (mp == null || !isPrepared || !isPlaying) return
            if (abs(quantized - appliedAudioSpeed) < SPEED_UPDATE_MIN_DELTA) return
            if (nowMs - lastSpeedUpdateMs < SPEED_UPDATE_MIN_INTERVAL_MS) return
        }

        try {
            mp!!.playbackParams = PlaybackParams().setSpeed(quantized)
            synchronized(stateLock) {
                if (mediaPlayer === mp && isPlaying) {
                    appliedAudioSpeed = quantized
                    playbackSpeed = quantized
                    lastSpeedUpdateMs = nowMs
                    speedChangeGuardUntilMs = nowMs + SPEED_CHANGE_GUARD_MS
                }
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to update playback speed to $quantized", e)
        }
    }

    override fun prepareStandbyAsync(filePath: String, muted: Boolean) {
        val expectedGen = generation.get()
        val reqId: Long
        val staleStandby: MediaPlayer?

        synchronized(stateLock) {
            if (standbyPrepared && standbyFilePath == filePath) {
                return
            }
            staleStandby = standbyPlayer
            standbyPlayer = null
            standbyPrepared = false
            standbyFilePath = filePath
            reqId = ++standbyRequestId
        }

        releasePlayerAsync(staleStandby)

        try {
            getOrCreateExecutor().execute {
                if (generation.get() != expectedGen) return@execute
                synchronized(stateLock) {
                    if (standbyRequestId != reqId) return@execute
                }

                val mp = MediaPlayer()
                try {
                    mp.setAudioAttributes(buildAudioAttributes())
                    mp.setDataSource(filePath)
                    mp.setOnCompletionListener { completedMp ->
                        synchronized(stateLock) {
                            if (generation.get() == expectedGen && mediaPlayer === completedMp) {
                                isPlaying = false
                                hasCompleted = true
                            }
                        }
                    }
                    mp.setOnErrorListener { erroredMp, what, extra ->
                        var notifyError = false
                        synchronized(stateLock) {
                            if (mediaPlayer === erroredMp) {
                                isPlaying = false
                                isPrepared = false
                                notifyError = true
                            }
                        }
                        AppLog.w(TAG, "Standby/promoted MediaPlayer error: what=$what, extra=$extra")
                        if (notifyError) {
                            errorListener?.invoke("Ошибка воспроизведения аудио ($what/$extra)")
                        }
                        true
                    }
                    mp.prepare()
                    val vol = if (muted) 0f else 1f
                    mp.setVolume(vol, vol)

                    val accepted: Boolean
                    synchronized(stateLock) {
                        accepted = generation.get() == expectedGen && standbyRequestId == reqId
                        if (accepted) {
                            standbyPlayer = mp
                            standbyFilePath = filePath
                            standbyPrepared = true
                        }
                    }
                    if (!accepted) {
                        safeStopAndRelease(mp)
                    }
                } catch (e: Exception) {
                    AppLog.w(TAG, "Standby MediaPlayer preparation failed for $filePath", e)
                    safeStopAndRelease(mp)
                }
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Standby prepare scheduling skipped (executor shut down)", e)
        }
    }

    override fun activateStandbyAndStart(speed: Float) {
        val clamped = clampSpeed(speed)
        val readyStandby: MediaPlayer?
        val oldPrimary: MediaPlayer?
        val fallbackPath: String?
        val muted: Boolean

        synchronized(stateLock) {
            oldPrimary = mediaPlayer
            readyStandby = if (standbyPrepared) standbyPlayer else null
            fallbackPath = standbyFilePath ?: currentFilePath
            muted = isMuted

            if (readyStandby != null) {
                standbyPlayer = null
                standbyPrepared = false
                currentFilePath = standbyFilePath ?: currentFilePath
                standbyFilePath = null
                standbyRequestId++

                mediaPlayer = readyStandby
                isPrepared = true
                isPlaying = false
                hasCompleted = false
                smoothTimeSec = 0f
                pendingStartAfterPrepare = false
            }
        }

        if (readyStandby != null) {
            releasePlayerAsync(oldPrimary)
            startMediaPlayer(readyStandby, clamped)
            return
        }

        // Fallback if standby isn't ready yet: non-blocking prepareAsync + queued start
        if (fallbackPath != null) {
            prepare(fallbackPath, muted)
            start(clamped)
        } else {
            releasePlayerAsync(oldPrimary)
        }
    }

    fun restartForEndlessLoop(speed: Float) {
        activateStandbyAndStart(speed)
    }

    override fun pause() {
        val mp: MediaPlayer?
        synchronized(stateLock) {
            mp = mediaPlayer
            pendingStartAfterPrepare = false
            if (!isPlaying || mp == null) return
            isPlaying = false
        }
        try {
            mp?.pause()
        } catch (e: IllegalStateException) {
            AppLog.w(TAG, "MediaPlayer pause failed", e)
        }
    }

    override fun resume() {
        val mp: MediaPlayer?
        val speedToApply: Float
        synchronized(stateLock) {
            mp = mediaPlayer
            if (mp == null || isPlaying || hasCompleted) return
            if (!isPrepared) {
                pendingStartAfterPrepare = true
                pendingStartSpeed = playbackSpeed
                return
            }
            speedToApply = playbackSpeed
        }
        try {
            mp!!.start()
            var effectiveSpeed = 1.0f
            if (abs(speedToApply - 1.0f) >= 0.005f) {
                try {
                    mp.playbackParams = PlaybackParams().setSpeed(speedToApply)
                    effectiveSpeed = speedToApply
                } catch (e: Exception) {
                    AppLog.w(TAG, "Device rejected playback speed $speedToApply on resume", e)
                    effectiveSpeed = 1.0f
                }
            }
            val posMs = try {
                mp.currentPosition
            } catch (e: IllegalStateException) {
                AppLog.w(TAG, "Failed to read MediaPlayer position on resume", e)
                -1
            }
            val nowMs = SystemClock.elapsedRealtime()
            synchronized(stateLock) {
                playbackSpeed = effectiveSpeed
                appliedAudioSpeed = effectiveSpeed
                lastSpeedUpdateMs = nowMs
                if (posMs >= 0) {
                    smoothTimeSec = posMs / 1000f
                }
                isPlaying = true
            }
        } catch (e: IllegalStateException) {
            AppLog.w(TAG, "MediaPlayer resume failed", e)
            errorListener?.invoke("Не удалось возобновить воспроизведение аудио")
        }
    }

    /**
     * Re-prepares MediaPlayer from scratch asynchronously so position is guaranteed to be 0ms
     * without blocking the UI thread.
     */
    override fun stopAndReset() {
        val path: String?
        val muted: Boolean
        synchronized(stateLock) {
            path = currentFilePath
            muted = isMuted
        }
        if (path != null) {
            prepare(path, muted)
        } else {
            release()
        }
    }

    override fun pollSmoothTimeSec(dt: Float): Float {
        val mp: MediaPlayer?
        val baseSmooth: Float
        val speed: Float
        val guardUntilMs: Long
        synchronized(stateLock) {
            if (hasCompleted) {
                smoothTimeSec += dt * appliedAudioSpeed
                return smoothTimeSec
            }
            mp = mediaPlayer
            if (mp == null || !isPrepared || !isPlaying) return smoothTimeSec
            baseSmooth = smoothTimeSec
            speed = appliedAudioSpeed
            guardUntilMs = speedChangeGuardUntilMs
        }

        val nowMs = SystemClock.elapsedRealtime()
        val actualPosSec: Float? = if (nowMs >= guardUntilMs) {
            try {
                mp!!.currentPosition / 1000f
            } catch (e: IllegalStateException) {
                AppLog.w(TAG, "Failed to poll MediaPlayer.currentPosition", e)
                null
            }
        } else {
            null
        }
        val nextSmooth = computeNextSmoothAudioTimeSec(
            currentSmoothSec = baseSmooth,
            dt = dt,
            appliedSpeed = speed,
            actualPosSec = actualPosSec,
            maxCorrectionPerFrameSec = MAX_DRIFT_CORRECTION_PER_FRAME_SEC,
            hardSnapThresholdSec = HARD_SNAP_THRESHOLD_SEC,
        )
        synchronized(stateLock) {
            if (!hasCompleted && isPlaying) {
                smoothTimeSec = nextSmooth
            }
        }
        return nextSmooth
    }

    override fun release() {
        generation.incrementAndGet()
        val oldPrimary: MediaPlayer?
        val oldStandby: MediaPlayer?
        synchronized(stateLock) {
            oldPrimary = mediaPlayer
            oldStandby = standbyPlayer
            mediaPlayer = null
            standbyPlayer = null
            standbyFilePath = null
            standbyPrepared = false
            standbyRequestId++
            isPlaying = false
            isPrepared = false
            hasCompleted = false
            pendingStartAfterPrepare = false
            smoothTimeSec = 0f
        }
        synchronized(executorLock) {
            val exec = bgExecutor
            if (oldPrimary != null || oldStandby != null) {
                val targetExec = if (exec != null && !exec.isShutdown) exec else createExecutorLocked()
                if (oldPrimary != null) {
                    try {
                        targetExec.execute { safeStopAndRelease(oldPrimary) }
                    } catch (e: Exception) {
                        AppLog.w(TAG, "Primary MediaPlayer async release rejected, releasing inline", e)
                        safeStopAndRelease(oldPrimary)
                    }
                }
                if (oldStandby != null) {
                    try {
                        targetExec.execute { safeStopAndRelease(oldStandby) }
                    } catch (e: Exception) {
                        AppLog.w(TAG, "Standby MediaPlayer async release rejected, releasing inline", e)
                        safeStopAndRelease(oldStandby)
                    }
                }
                targetExec.shutdown()
                bgExecutor = null
            } else if (exec != null) {
                exec.shutdown()
                bgExecutor = null
            }
        }
    }

    private fun getOrCreateExecutor(): ExecutorService {
        synchronized(executorLock) {
            val existing = bgExecutor
            if (existing != null && !existing.isShutdown) {
                return existing
            }
            return createExecutorLocked()
        }
    }

    private fun createExecutorLocked(): ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "KeyfallAudioClockBg").apply { isDaemon = true }
        }.also { bgExecutor = it }

    private fun clampSpeed(speed: Float): Float = speed.coerceIn(MIN_SPEED, MAX_SPEED)

    private fun buildAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    private fun releasePlayerAsync(mp: MediaPlayer?) {
        if (mp == null) return
        try {
            getOrCreateExecutor().execute {
                safeStopAndRelease(mp)
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Async MediaPlayer release fallback to inline", e)
            safeStopAndRelease(mp)
        }
    }

    private fun safeStopAndRelease(mp: MediaPlayer) {
        try {
            if (mp.isPlaying) mp.stop()
        } catch (e: Exception) {
            AppLog.w(TAG, "MediaPlayer stop failed during release", e)
        }
        try {
            mp.release()
        } catch (e: Exception) {
            AppLog.w(TAG, "MediaPlayer release failed", e)
        }
    }
}
