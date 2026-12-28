@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.keyfall.app.audio

import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformLock
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVAudioPlayerDelegateProtocol
import platform.Foundation.NSError
import platform.Foundation.NSURL
import platform.darwin.NSObject
import kotlin.concurrent.Volatile

/**
 * Dual-player iOS [AudioClockController] locked at `1.0x` playback rate using `AVAudioPlayer`
 * fused through the shared 2-state [KalmanAudioClock] for zero-jitter, strictly monotonic timestamps.
 */
class IosAudioClockPlayer : AudioClockController {
    private companion object {
        const val TAG = "IosAudioClockPlayer"
        const val HARD_SNAP_STALL_SEC = 0.25f
    }

    private class PlayerHandle(
        val filePath: String,
        val player: AVAudioPlayer,
        val onFinished: () -> Unit,
    ) {
        val delegate: AVAudioPlayerDelegateProtocol = object : NSObject(), AVAudioPlayerDelegateProtocol {
            override fun audioPlayerDidFinishPlaying(player: AVAudioPlayer, successfully: Boolean) {
                onFinished()
            }
        }

        init {
            player.delegate = delegate
        }
    }

    private val lock = PlatformLock()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeHandle: PlayerHandle? = null
    private var standbyHandle: PlayerHandle? = null
    private var standbyPath: String? = null
    private var standbyGeneration: Long = 0L
    private var errorListener: ((String) -> Unit)? = null

    private var clock = KalmanAudioClock(0f)
    private var stallDurationSec: Float = 0f
    private var lastRawPosSec: Double = 0.0
    private var currentMuted: Boolean = false

    @Volatile
    private var completedFlag: Boolean = false

    @Volatile
    private var playingFlag: Boolean = false

    override val isPlaying: Boolean
        get() = playingFlag

    override val hasCompleted: Boolean
        get() = completedFlag

    override fun prepare(filePath: String, muted: Boolean) {
        releaseActive()
        currentMuted = muted
        completedFlag = false
        playingFlag = false
        clock = KalmanAudioClock(0f)
        stallDurationSec = 0f
        lastRawPosSec = 0.0

        val created = createPreparedPlayer(filePath, muted) {
            completedFlag = true
            playingFlag = false
        }
        if (created == null) {
            errorListener?.invoke("Не удалось открыть аудиофайл")
            return
        }
        lock.withLock {
            activeHandle = created
        }
    }

    override fun start(speed: Float) {
        val handle = lock.withLock { activeHandle } ?: return
        completedFlag = false
        clock = KalmanAudioClock(0f)
        stallDurationSec = 0f
        lastRawPosSec = 0.0
        handle.player.currentTime = 0.0
        handle.player.volume = if (currentMuted) 0f else 1f
        val ok = handle.player.play()
        playingFlag = ok
        if (!ok) {
            AppLog.w(TAG, "AVAudioPlayer.play() returned false for ${handle.filePath}")
            errorListener?.invoke("Не удалось запустить аудио")
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        // Audio stays strictly locked at 1.0x pitch-preserved playback; highway scrolls independently.
    }

    override fun pause() {
        val handle = lock.withLock { activeHandle } ?: return
        handle.player.pause()
        playingFlag = false
    }

    override fun resume() {
        val handle = lock.withLock { activeHandle } ?: return
        if (completedFlag) return
        val ok = handle.player.play()
        playingFlag = ok
    }

    override fun stopAndReset() {
        val handle = lock.withLock { activeHandle }
        handle?.player?.stop()
        handle?.player?.currentTime = 0.0
        handle?.player?.prepareToPlay()
        playingFlag = false
        completedFlag = false
        clock = KalmanAudioClock(0f)
        stallDurationSec = 0f
        lastRawPosSec = 0.0
    }

    override fun pollSmoothTimeSec(dt: Float): Float {
        val handle = lock.withLock { activeHandle } ?: return clock.predict(dt)
        if (!playingFlag) {
            return clock.currentTimeSec
        }
        val predicted = clock.predict(dt)
        val rawPos = handle.player.currentTime
        if (rawPos >= 0.0 && rawPos.isFinite()) {
            val moved = rawPos > lastRawPosSec + 1e-4
            if (moved) {
                stallDurationSec = 0f
                lastRawPosSec = rawPos
            } else {
                stallDurationSec += dt.coerceAtLeast(0f)
            }
            val forceSnap = stallDurationSec >= HARD_SNAP_STALL_SEC
            clock.update(rawPos.toFloat(), forceSnapIfFar = forceSnap)
        }
        if (!handle.player.playing && !completedFlag) {
            val dur = handle.player.duration
            if (dur > 0.0 && handle.player.currentTime >= dur - 0.12) {
                completedFlag = true
                playingFlag = false
            }
        }
        return maxOf(predicted, clock.currentTimeSec)
    }

    override fun prepareStandbyAsync(filePath: String, muted: Boolean) {
        val gen = lock.withLock {
            standbyGeneration++
            if (standbyPath == filePath && standbyHandle != null) {
                standbyHandle?.player?.volume = if (muted) 0f else 1f
                return
            }
            standbyHandle?.player?.stop()
            standbyHandle = null
            standbyPath = filePath
            standbyGeneration
        }
        ioScope.launch {
            val prepared = createPreparedPlayer(filePath, muted) {
                // Rebound when promoted to active.
            }
            lock.withLock {
                if (standbyGeneration == gen && standbyPath == filePath) {
                    standbyHandle = prepared
                } else {
                    prepared?.player?.stop()
                }
            }
        }
    }

    override fun activateStandbyAndStart(speed: Float) {
        var promoted: PlayerHandle? = null
        var fallbackPath: String? = null
        lock.withLock {
            activeHandle?.player?.stop()
            activeHandle = null
            if (standbyHandle != null) {
                promoted = standbyHandle
                standbyHandle = null
                standbyPath = null
            } else {
                fallbackPath = standbyPath
                standbyPath = null
            }
        }

        val nextPromoted = promoted
        val nextFallbackPath = fallbackPath
        if (nextPromoted != null) {
            val handle = PlayerHandle(
                filePath = nextPromoted.filePath,
                player = nextPromoted.player,
                onFinished = {
                    completedFlag = true
                    playingFlag = false
                },
            )
            lock.withLock { activeHandle = handle }
            start(speed)
        } else if (nextFallbackPath != null) {
            prepare(nextFallbackPath, muted = currentMuted)
            start(speed)
        }
    }

    override fun setErrorListener(listener: ((String) -> Unit)?) {
        errorListener = listener
    }

    override fun release() {
        ioScope.cancel()
        lock.withLock {
            standbyGeneration++
            activeHandle?.player?.stop()
            activeHandle = null
            standbyHandle?.player?.stop()
            standbyHandle = null
            standbyPath = null
        }
        playingFlag = false
        completedFlag = false
    }

    private fun releaseActive() {
        lock.withLock {
            activeHandle?.player?.stop()
            activeHandle = null
        }
    }

    private fun createPreparedPlayer(
        filePath: String,
        muted: Boolean,
        onFinished: () -> Unit,
    ): PlayerHandle? = memScoped {
        val errPtr = alloc<ObjCObjectVar<NSError?>>()
        val url = NSURL.fileURLWithPath(filePath)
        val player = AVAudioPlayer(contentsOfURL = url, error = errPtr.ptr)
        val err = errPtr.value
        if (err != null) {
            AppLog.w(TAG, "Failed to init AVAudioPlayer for $filePath: ${err.localizedDescription}")
            return@memScoped null
        }
        player.enableRate = false
        player.volume = if (muted) 0f else 1f
        player.prepareToPlay()
        PlayerHandle(filePath, player, onFinished)
    }
}
