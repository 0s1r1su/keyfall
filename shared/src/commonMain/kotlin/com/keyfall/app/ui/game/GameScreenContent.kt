package com.keyfall.app.ui.game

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GamePhase
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme

@Composable
fun GameScreenContent(
    engine: GameEngine,
    bestScoreBefore: Int,
    gameTheme: GameTheme = KeyfallTheme.gameTheme,
    onChangeGameTheme: (GameTheme) -> Unit = {},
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

        AnimatedVisibility(
            visible = engine.phase == GamePhase.PAUSED,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = ExitTransition.None,
        ) {
            PauseOverlay(
                trackTitle = engine.track.title,
                score = engine.score,
                highwaySpeedMultiplier = engine.userHighwaySpeedMultiplier,
                gameTheme = gameTheme,
                onChangeGameTheme = onChangeGameTheme,
                onChangeHighwaySpeed = { engine.setHighwaySpeedMultiplier(it) },
                onResume = { engine.resume() },
                onRestart = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }

        AnimatedVisibility(
            visible = engine.phase == GamePhase.GAME_OVER,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = ExitTransition.None,
        ) {
            GameOverOverlay(
                engine = engine,
                bestScoreBefore = bestScoreBefore,
                onContinueEndless = { engine.continueInEndlessMode() },
                onReplay = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }
    }
}
