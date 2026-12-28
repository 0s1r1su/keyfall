package com.keyfall.app.ui.game

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.keyfall.app.BuildConfig
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.GamePhase
import com.keyfall.app.game.HapticCue
import com.keyfall.app.game.TileState
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme

@Composable
fun GameScreen(
    launchConfig: GameLaunchConfig,
    gameViewModel: GameViewModel,
    synth: PianoSynth,
    hapticsEnabled: Boolean,
    audioOffsetMs: Int,
    bestScoreBefore: Int,
    darkTheme: Boolean = false,
    gameTheme: GameTheme = GameTheme.NEON,
    onSetGameTheme: (GameTheme) -> Unit = {},
    debugAutoPlay: Boolean = false,
    onTrackCompleted: (String) -> Unit = {},
    onSaveScore: (
        score: Int,
        maxCombo: Int,
        rank: TrackRank,
        engine: GameEngine,
    ) -> Boolean,
    onExitToMenu: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val vibrator = remember(context) { resolveVibrator(context) }
    val cueEffects = remember {
        mapOf(
            HapticCue.LIGHT_TAP to VibrationEffect.createOneShot(10L, 48),
            HapticCue.PERFECT to VibrationEffect.createOneShot(16L, 95),
            HapticCue.HOLD_PULSE to VibrationEffect.createOneShot(8L, 38),
            HapticCue.MILESTONE_DOUBLE to VibrationEffect.createWaveform(
                longArrayOf(0L, 22L, 42L, 28L),
                intArrayOf(0, 145, 0, 195),
                -1,
            ),
            HapticCue.ERROR to VibrationEffect.createOneShot(42L, 155),
        )
    }

    val currentHapticsEnabled by rememberUpdatedState(hapticsEnabled)
    val currentOnTrackCompleted by rememberUpdatedState(onTrackCompleted)
    val currentOnSaveScore by rememberUpdatedState(onSaveScore)

    val engine = remember(launchConfig) {
        gameViewModel.getOrCreateEngine(
            launchConfig = launchConfig,
            synth = synth,
            audioOffsetMs = audioOffsetMs,
        )
    }

    SideEffect {
        gameViewModel.onHapticTick = null
        engine.onHapticCue = { cue ->
            if (currentHapticsEnabled && isSystemHapticAllowed(context)) {
                val effect = cueEffects[cue]
                if (vibrator != null && vibrator.hasVibrator() && effect != null) {
                    try {
                        vibrator.vibrate(effect)
                    } catch (_: SecurityException) {
                        haptic.performHapticFeedback(
                            if (cue == HapticCue.LIGHT_TAP) HapticFeedbackType.TextHandleMove else HapticFeedbackType.LongPress
                        )
                    }
                } else {
                    haptic.performHapticFeedback(
                        if (cue == HapticCue.LIGHT_TAP) HapticFeedbackType.TextHandleMove else HapticFeedbackType.LongPress
                    )
                }
            }
        }
        gameViewModel.onTrackCompleted = { trackId ->
            currentOnTrackCompleted(trackId)
        }
        gameViewModel.onGameFinished = { score, maxCombo, rank, eng ->
            currentOnSaveScore(score, maxCombo, rank, eng)
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(engine, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                engine.onHostPaused()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(engine, debugAutoPlay) {
        var lastNanos = withFrameNanos { it }
        var debugPtrId = 100L
        val debugHeldTimers = HashMap<Long, Float>()
        var readyDelayFrames = 0
        while (!engine.isDisposed) {
            val now = withFrameNanos { it }
            val dt = ((now - lastNanos) / 1_000_000_000f).coerceAtLeast(0f)
            lastNanos = now
            if (engine.isDisposed) break
            engine.update(dt)

            if (BuildConfig.DEBUG && debugAutoPlay) {
                if (engine.phase == GamePhase.READY) {
                    readyDelayFrames++
                    if (readyDelayFrames >= 25) {
                        val startTile = engine.tiles.firstOrNull { it.isStartTile && it.state == TileState.ACTIVE }
                        if (startTile != null) {
                            val ptr = debugPtrId++
                            engine.onPointerDown(
                                ptr,
                                (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
                                (startTile.topY + startTile.bottomY) * 0.5f,
                            )
                            engine.onPointerUp(ptr)
                        }
                    }
                } else if (engine.phase == GamePhase.PLAYING && engine.loopTransitionRemainingSec <= 0f) {
                    for (i in engine.tiles.indices) {
                        val tile = engine.tiles[i]
                        if (!tile.isStartTile && tile.state == TileState.ACTIVE && tile.bottomY >= GameEngine.HIT_ZONE_Y) {
                            val ptr = debugPtrId++
                            val x = if (tile.hasSlant) tile.centerXAtProgress(0f) else (tile.lane + 0.5f) / GameEngine.LANE_COUNT
                            engine.onPointerDown(ptr, x, GameEngine.HIT_ZONE_Y)
                            if (tile.isLong) {
                                debugHeldTimers[ptr] = 0f
                            } else {
                                engine.onPointerUp(ptr)
                            }
                        } else if (tile.state == TileState.HOLDING && tile.holdingPointerId in debugHeldTimers) {
                            val heldX = tile.centerXAtProgress(tile.holdProgress)
                            engine.onPointerMove(tile.holdingPointerId, heldX, GameEngine.HIT_ZONE_Y)
                        }
                    }
                }
            }
        }
    }

    KeyfallTheme(
        darkTheme = darkTheme,
        gameTheme = gameTheme,
        albumPalette = engine.track.albumPalette,
    ) {
        GameScreenContent(
            engine = engine,
            bestScoreBefore = bestScoreBefore,
            gameTheme = gameTheme,
            onChangeGameTheme = onSetGameTheme,
            onExitToMenu = onExitToMenu,
        )
    }
}

private fun resolveVibrator(context: Context): Vibrator? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        mgr?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }
}

private fun isSystemHapticAllowed(context: Context): Boolean =
    try {
        @Suppress("DEPRECATION")
        Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
    } catch (_: Exception) {
        true
    }

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
fun GameScreenPreview() {
    val synth = remember { PianoSynth() }
    val engine = remember {
        GameEngine(
            track = TrackLibrary.tracks.first(),
            synth = synth,
            audioOffsetMs = 0,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )
    }
    KeyfallTheme(darkTheme = true) {
        GameScreenContent(
            engine = engine,
            bestScoreBefore = 120,
            onExitToMenu = {},
        )
    }
}
