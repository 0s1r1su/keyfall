package com.keyfall.app.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import kotlin.math.abs

/**
 * Smooth, jitter-free MediaPlayer wrapper for audio-clock synchronized rhythm gameplay.
 * Never touches playbackParams while paused (which on Android silently starts playback!),
 * and re-prepares cleanly on reset so position is guaranteed to be 0ms with zero async seekTo race.
 */
class AudioClockPlayer {
    private var mediaPlayer: MediaPlayer? = null
    private var currentFilePath: String? = null
    private var isPrepared = false
    private var playbackSpeed = 1.0f
    private var isMuted = false
    private var smoothTimeSec = 0f

    var isPlaying: Boolean = false
        private set

    var hasCompleted: Boolean = false
        private set

    fun prepare(filePath: String, muted: Boolean = false) {
        release()
        currentFilePath = filePath
        isMuted = muted
        prepareInternal(filePath, muted)
    }

    private fun prepareInternal(filePath: String, muted: Boolean) {
        hasCompleted = false
        isPlaying = false
        smoothTimeSec = 0f
        playbackSpeed = 1.0f

        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            setDataSource(filePath)
            setOnCompletionListener {
                this@AudioClockPlayer.isPlaying = false
                this@AudioClockPlayer.hasCompleted = true
            }
            prepare()
            val vol = if (muted) 0f else 1f
            setVolume(vol, vol)
        }
        mediaPlayer = mp
        isPrepared = true
    }

    fun start(speed: Float = 1.0f) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        hasCompleted = false
        smoothTimeSec = 0f
        playbackSpeed = speed.coerceIn(0.8f, 1.5f)
        try {
            mp.start()
            if (playbackSpeed != 1.0f) {
                mp.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
            }
            isPlaying = true
        } catch (_: IllegalStateException) {
        }
    }

    fun restartForEndlessLoop(speed: Float) {
        val path = currentFilePath ?: return
        release()
        prepareInternal(path, isMuted)
        start(speed)
    }

    fun pause() {
        val mp = mediaPlayer ?: return
        if (isPlaying) {
            try {
                mp.pause()
            } catch (_: IllegalStateException) {
            }
            isPlaying = false
        }
    }

    fun resume() {
        val mp = mediaPlayer ?: return
        if (isPrepared && !isPlaying && !hasCompleted) {
            try {
                mp.start()
                if (playbackSpeed != 1.0f) {
                    mp.playbackParams = PlaybackParams().setSpeed(playbackSpeed)
                }
                isPlaying = true
            } catch (_: IllegalStateException) {
            }
        }
    }

    /**
     * Re-prepares MediaPlayer from scratch so it is guaranteed paused at exactly 0ms
     * (avoiding Android's async seekTo race and playbackParams auto-start quirk).
     */
    fun stopAndReset() {
        val path = currentFilePath ?: return
        release()
        try {
            prepareInternal(path, isMuted)
        } catch (_: Exception) {
        }
    }

    fun pollSmoothTimeSec(dt: Float): Float {
        val mp = mediaPlayer ?: return smoothTimeSec
        if (!isPrepared || !isPlaying) return smoothTimeSec

        smoothTimeSec += dt * playbackSpeed
        val actualSec = try {
            mp.currentPosition / 1000f
        } catch (_: IllegalStateException) {
            smoothTimeSec
        }

        val drift = actualSec - smoothTimeSec
        if (abs(drift) > 0.12f) {
            smoothTimeSec = actualSec
        } else {
            smoothTimeSec += drift * 0.22f
        }
        return smoothTimeSec
    }

    fun release() {
        isPlaying = false
        isPrepared = false
        hasCompleted = false
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) mp.stop()
                mp.release()
            } catch (_: IllegalStateException) {
            }
        }
        mediaPlayer = null
    }
}
