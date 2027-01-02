@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.keyfall.app.audio

import com.keyfall.app.util.WebHost

private fun jsStartTrackAt(offsetSec: Double): Boolean =
    js("!!window.KeyfallHost.startTrack(offsetSec)")

private fun jsSeekTrackIfSupported(posSec: Double): Unit =
    js("{ if (window.KeyfallHost && typeof window.KeyfallHost.seekTrack === 'function') { window.KeyfallHost.seekTrack(posSec); } }")

private fun jsSetTrackRateIfSupported(rate: Double): Unit =
    js("{ if (window.KeyfallHost && typeof window.KeyfallHost.setTrackRate === 'function') { window.KeyfallHost.setTrackRate(rate); } }")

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
    private var playbackRate = 1.0f
    private var pendingSeekSec: Float? = null

    override val isPlaying: Boolean
        get() = WebHost.isTrackPlaying()

    override val hasCompleted: Boolean
        get() = WebHost.isTrackCompleted()

    override fun prepare(filePath: String, muted: Boolean) {
        prepared = false
        pendingStart = false
        lastRawPosSec = 0f
        stallSec = 0f
        playbackRate = 1.0f
        pendingSeekSec = null
        clock = KalmanAudioClock(0f)

        WebHost.prepareTrack(filePath, muted) { ok, err ->
            if (ok) {
                prepared = true
                if (pendingStart) {
                    pendingStart = false
                    val off = pendingSeekSec ?: 0f
                    if (off > 0f) {
                        jsStartTrackAt(off.toDouble())
                    } else {
                        WebHost.startTrack()
                    }
                    if (playbackRate != 1.0f) {
                        jsSetTrackRateIfSupported(playbackRate.toDouble())
                    }
                }
            } else {
                prepared = false
                pendingStart = false
                errorListener?.invoke(err.ifBlank { "Не удалось открыть аудиофайл" })
            }
        }
    }

    override fun start(speed: Float) {
        val startSec = pendingSeekSec ?: 0f
        clock = KalmanAudioClock(startSec)
        lastRawPosSec = startSec
        stallSec = 0f
        if (prepared) {
            if (pendingSeekSec != null) {
                jsStartTrackAt(startSec.toDouble())
            } else {
                WebHost.startTrack()
            }
            if (playbackRate != 1.0f) {
                jsSetTrackRateIfSupported(playbackRate.toDouble())
            }
        } else {
            pendingStart = true
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = if (speed.isFinite()) speed.coerceIn(0.5f, 1.5f) else 1.0f
        playbackRate = clamped
        jsSetTrackRateIfSupported(clamped.toDouble())
    }

    override fun seekTo(positionSec: Float) {
        val safeSec = if (positionSec.isFinite()) positionSec.coerceAtLeast(0f) else 0f
        pendingSeekSec = safeSec
        lastRawPosSec = safeSec
        stallSec = 0f
        clock = KalmanAudioClock(safeSec)
        if (prepared) {
            jsSeekTrackIfSupported(safeSec.toDouble())
        }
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
        playbackRate = 1.0f
        pendingSeekSec = null
        WebHost.stopTrack()
        clock = KalmanAudioClock(0f)
        lastRawPosSec = 0f
        stallSec = 0f
    }

    override fun pollSmoothTimeSec(dt: Float): Float {
        if (!isPlaying) return clock.currentTimeSec
        val predicted = clock.predict(dt * playbackRate)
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
        return clock.currentTimeSec
    }

    override fun prepareStandbyAsync(filePath: String, muted: Boolean) {
        WebHost.prepareStandby(filePath, muted)
    }

    override fun activateStandbyAndStart(speed: Float) {
        clock = KalmanAudioClock(0f)
        lastRawPosSec = 0f
        stallSec = 0f
        playbackRate = 1.0f
        pendingSeekSec = null
        prepared = true
        pendingStart = false
        WebHost.activateStandby()
    }

    override fun setErrorListener(listener: ((String) -> Unit)?) {
        errorListener = listener
    }

    override fun setMuted(muted: Boolean) {
        WebHost.setTrackMuted(muted)
    }

    override fun release() {
        prepared = false
        pendingStart = false
        playbackRate = 1.0f
        pendingSeekSec = null
        lastRawPosSec = 0f
        stallSec = 0f
        clock = KalmanAudioClock(0f)
        WebHost.stopTrack()
    }
}
