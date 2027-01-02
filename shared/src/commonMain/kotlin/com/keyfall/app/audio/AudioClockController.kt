package com.keyfall.app.audio

/**
 * Abstraction for audio clock playback used by [com.keyfall.app.game.GameEngine].
 * Enables both real [AudioClockPlayer] playback and pure-JVM test doubles.
 */
interface AudioClockController {
    val isPlaying: Boolean
    val hasCompleted: Boolean

    fun prepare(filePath: String, muted: Boolean = false)
    fun start(speed: Float = 1.0f)
    fun setPlaybackSpeed(speed: Float)
    fun seekTo(positionSec: Float) {}
    fun pause()
    fun resume()
    fun stopAndReset()
    fun pollSmoothTimeSec(dt: Float): Float

    /**
     * Asynchronously pre-prepares a standby player on a background thread
     * for either the same track (looping) or the next track in a playlist.
     */
    fun prepareStandbyAsync(filePath: String, muted: Boolean = false)

    /**
     * O(1) main-thread swap: promotes the pre-prepared standby player (or prepares non-blockingly)
     * without synchronous MediaPlayer.prepare() blocking the UI thread.
     */
    fun activateStandbyAndStart(speed: Float)

    fun setErrorListener(listener: ((String) -> Unit)?) {}

    fun setMuted(muted: Boolean) {}

    fun release()
}
