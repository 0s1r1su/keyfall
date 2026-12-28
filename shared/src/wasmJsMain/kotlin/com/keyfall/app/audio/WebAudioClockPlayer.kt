package com.keyfall.app.audio

import com.keyfall.app.util.WebHost

/**
 * Sample-accurate WebAudio `AudioBufferSourceNode` dual-deck clock player fused through
 * [KalmanAudioClock] and sharing the exact same hardware `AudioContext` clock as [PianoSynth].
 */
class WebAudioClockPlayer : AudioClockController {
    private var clock = KalmanAudioClock(0f)
    private var errorListener: ((String) -> Unit)? = null
    private var prepared = false
    private var pendingStart = false
    private var lastRawPosSec = 0f
    private var stallSec = 0f

    override val isPlaying: Boolean
        get() = WebHost.isTrackPlaying()

    override val hasCompleted: Boolean
        get() = WebHost.isTrackCompleted()

    override fun prepare(filePath: String, muted: Boolean) {
        prepared = false
        pendingStart = false
        lastRawPosSec = 0f
        stallSec = 0f
        clock = KalmanAudioClock(0f)

        WebHost.prepareTrack(filePath, muted) { ok, err ->
            if (ok) {
                prepared = true
                if (pendingStart) {
                    pendingStart = false
                    WebHost.startTrack()
                }
            } else {
                prepared = false
                pendingStart = false
                errorListener?.invoke(err.ifBlank { "Не удалось открыть аудиофайл" })
            }
        }
    }

    override fun start(speed: Float) {
        clock = KalmanAudioClock(0f)
        lastRawPosSec = 0f
        stallSec = 0f
        if (prepared) {
            WebHost.startTrack()
        } else {
            pendingStart = true
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        // Audio stays strictly locked at 1.0x pitch-preserved playback; highway scrolls independently.
    }

    override fun pause() {
        pendingStart = false
        WebHost.pauseTrack()
    }

    override fun resume() {
        if (!hasCompleted) {
            WebHost.resumeTrack()
        }
    }

    override fun stopAndReset() {
        pendingStart = false
        WebHost.stopTrack()
        clock = KalmanAudioClock(0f)
        lastRawPosSec = 0f
        stallSec = 0f
    }

    override fun pollSmoothTimeSec(dt: Float): Float {
        if (!isPlaying) return clock.currentTimeSec
        val predicted = clock.predict(dt)
        val raw = WebHost.getTrackTimeSec()
        if (raw >= 0f && raw.isFinite()) {
            if (raw > lastRawPosSec + 1e-4f) {
                stallSec = 0f
                lastRawPosSec = raw
            } else {
                stallSec += dt.coerceAtLeast(0f)
            }
            clock.update(raw, forceSnapIfFar = stallSec >= 0.25f)
        }
        return maxOf(predicted, clock.currentTimeSec)
    }

    override fun prepareStandbyAsync(filePath: String, muted: Boolean) {
        WebHost.prepareStandby(filePath, muted)
    }

    override fun activateStandbyAndStart(speed: Float) {
        clock = KalmanAudioClock(0f)
        lastRawPosSec = 0f
        stallSec = 0f
        prepared = true
        pendingStart = false
        WebHost.activateStandby()
    }

    override fun setErrorListener(listener: ((String) -> Unit)?) {
        errorListener = listener
    }

    override fun release() {
        pendingStart = false
        WebHost.stopTrack()
    }
}
