package com.keyfall.app.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.GamePhase
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.theme.KeyfallTheme

@Composable
fun GameScreen(
    launchConfig: GameLaunchConfig,
    gameViewModel: GameViewModel,
    synth: PianoSynth,
    hapticsEnabled: Boolean,
    audioOffsetMs: Int,
    bestScoreBefore: Int,
    onTrackCompleted: (String) -> Unit = {},
    onSaveScore: (
        score: Int,
        maxCombo: Int,
        rank: TrackRank,
        engine: GameEngine,
    ) -> Boolean,
    onExitToMenu: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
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
        gameViewModel.onHapticTick = { strong ->
            if (currentHapticsEnabled) {
                haptic.performHapticFeedback(
                    if (strong) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove
                )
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

    LaunchedEffect(engine) {
        var lastNanos = withFrameNanos { it }
        while (!engine.isDisposed) {
            val now = withFrameNanos { it }
            val dt = (now - lastNanos) / 1_000_000_000f
            lastNanos = now
            if (engine.isDisposed) break
            engine.update(dt)
        }
    }

    GameScreenContent(
        engine = engine,
        bestScoreBefore = bestScoreBefore,
        onExitToMenu = onExitToMenu,
    )
}

@Composable
fun GameScreenContent(
    engine: GameEngine,
    bestScoreBefore: Int,
    onExitToMenu: () -> Unit,
) {
    val colors = KeyfallTheme.colors

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
    ) {
        GameCanvas(engine = engine)

        GameTopHud(
            engine = engine,
            onPauseClick = {
                if (engine.phase == GamePhase.PLAYING) engine.pause()
                else if (engine.phase == GamePhase.READY) onExitToMenu()
            },
        )

        GameSpeedBanner(
            engine = engine,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        GameReadyHintPill(
            visible = engine.phase == GamePhase.READY,
            isPlaylistMode = engine.isPlaylistMode,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        // Non-intrusive dismissible audio playback error banner (visual tiles keep falling cleanly)
        AnimatedVisibility(
            visible = engine.audioError != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = if (engine.isPlaylistMode) 118.dp else 94.dp, start = 20.dp, end = 20.dp),
        ) {
            val errorMsg = engine.audioError ?: return@AnimatedVisibility
            Surface(
                onClick = { engine.dismissAudioError() },
                shape = RoundedCornerShape(14.dp),
                color = colors.errorSoft.copy(alpha = 0.96f),
                border = BorderStroke(1.dp, colors.error.copy(alpha = 0.45f)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = errorMsg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.error,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "✕",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.error,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }
            }
        }

        // Pause Overlay
        AnimatedVisibility(
            visible = engine.phase == GamePhase.PAUSED,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            PauseOverlay(
                trackTitle = engine.track.title,
                score = engine.score,
                onResume = { engine.resume() },
                onRestart = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }

        // Game Over Overlay
        AnimatedVisibility(
            visible = engine.phase == GamePhase.GAME_OVER,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = fadeOut(tween(120)),
        ) {
            GameOverOverlay(
                engine = engine,
                bestScoreBefore = bestScoreBefore,
                onReplay = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }
    }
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
