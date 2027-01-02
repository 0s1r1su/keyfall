package com.keyfall.app.ui.game

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.keyfall.app.audio.AudioClockPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameLaunchConfig

/**
 * Holds the active [GameEngine] across configuration changes (dark theme, locale, font scale,
 * multi-window) for a given [GameLaunchConfig], while delegating host callbacks through mutable
 * references rebound on each composition so no stale Activity/View references are retained.
 */
class GameViewModel(application: Application) : AndroidViewModel(application) {

    private var engine: GameEngine? = null
    private var activeConfig: GameLaunchConfig? = null

    var onHapticTick: ((Boolean) -> Unit)? = null
    var onGameFinished: ((score: Int, maxCombo: Int, rank: TrackRank, engine: GameEngine) -> Boolean)? = null
    var onTrackCompleted: ((String) -> Unit)? = null

    fun getOrCreateEngine(
        launchConfig: GameLaunchConfig,
        synth: PianoSynth,
        audioOffsetMs: Int,
    ): GameEngine {
        val existing = engine
        if (existing != null && !existing.isDisposed && activeConfig == launchConfig) {
            return existing
        }
        existing?.dispose()

        var createdRef: GameEngine? = null
        val needsAudioClock = launchConfig.tracks.any { it.isCustomAudio }
        val audioPlayer = if (needsAudioClock) AudioClockPlayer(getApplication()) else null
        val created = GameEngine(
            track = launchConfig.primaryTrack,
            synth = synth,
            audioOffsetMs = audioOffsetMs,
            onHapticTick = { strong -> onHapticTick?.invoke(strong) },
            onGameFinished = { score, maxCombo, rank ->
                val eng = createdRef
                if (eng != null) {
                    onGameFinished?.invoke(score, maxCombo, rank, eng) ?: false
                } else {
                    false
                }
            },
            audioPlayer = audioPlayer,
            launchConfig = launchConfig,
            onTrackCompleted = { trackId -> onTrackCompleted?.invoke(trackId) },
        )
        createdRef = created
        engine = created
        activeConfig = launchConfig
        return created
    }

    fun setAudioMuted(muted: Boolean) {
        engine?.setAudioMuted(muted)
    }

    fun releaseEngine() {
        engine?.dispose()
        engine = null
        activeConfig = null
    }

    override fun onCleared() {
        releaseEngine()
        onHapticTick = null
        onGameFinished = null
        onTrackCompleted = null
        super.onCleared()
    }
}
