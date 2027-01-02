package com.keyfall.app.ui.game

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.CommonScoreStore
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GamePhase
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme

fun keyLabelFromKey(key: Key): String? = when (key) {
    Key.A -> "A"
    Key.B -> "B"
    Key.C -> "C"
    Key.D -> "D"
    Key.E -> "E"
    Key.F -> "F"
    Key.G -> "G"
    Key.H -> "H"
    Key.I -> "I"
    Key.J -> "J"
    Key.K -> "K"
    Key.L -> "L"
    Key.M -> "M"
    Key.N -> "N"
    Key.O -> "O"
    Key.P -> "P"
    Key.Q -> "Q"
    Key.R -> "R"
    Key.S -> "S"
    Key.T -> "T"
    Key.U -> "U"
    Key.V -> "V"
    Key.W -> "W"
    Key.X -> "X"
    Key.Y -> "Y"
    Key.Z -> "Z"
    Key.Zero -> "0"
    Key.One -> "1"
    Key.Two -> "2"
    Key.Three -> "3"
    Key.Four -> "4"
    Key.Five -> "5"
    Key.Six -> "6"
    Key.Seven -> "7"
    Key.Eight -> "8"
    Key.Nine -> "9"
    Key.Comma -> ","
    Key.Period -> "."
    Key.Slash -> "/"
    Key.Semicolon -> ";"
    Key.Apostrophe -> "'"
    Key.LeftBracket -> "["
    Key.RightBracket -> "]"
    Key.Minus -> "-"
    Key.Equals -> "="
    Key.Grave -> "`"
    Key.Backslash -> "\\"
    Key.DirectionLeft -> "←"
    Key.DirectionDown -> "↓"
    Key.DirectionUp -> "↑"
    Key.DirectionRight -> "→"
    else -> null
}

fun keyFromLabel(label: String): Key? = when (label.trim().uppercase()) {
    "A" -> Key.A
    "B" -> Key.B
    "C" -> Key.C
    "D" -> Key.D
    "E" -> Key.E
    "F" -> Key.F
    "G" -> Key.G
    "H" -> Key.H
    "I" -> Key.I
    "J" -> Key.J
    "K" -> Key.K
    "L" -> Key.L
    "M" -> Key.M
    "N" -> Key.N
    "O" -> Key.O
    "P" -> Key.P
    "Q" -> Key.Q
    "R" -> Key.R
    "S" -> Key.S
    "T" -> Key.T
    "U" -> Key.U
    "V" -> Key.V
    "W" -> Key.W
    "X" -> Key.X
    "Y" -> Key.Y
    "Z" -> Key.Z
    "0" -> Key.Zero
    "1" -> Key.One
    "2" -> Key.Two
    "3" -> Key.Three
    "4" -> Key.Four
    "5" -> Key.Five
    "6" -> Key.Six
    "7" -> Key.Seven
    "8" -> Key.Eight
    "9" -> Key.Nine
    "," -> Key.Comma
    "." -> Key.Period
    "/" -> Key.Slash
    ";" -> Key.Semicolon
    "'" -> Key.Apostrophe
    "[" -> Key.LeftBracket
    "]" -> Key.RightBracket
    "-" -> Key.Minus
    "=" -> Key.Equals
    "`" -> Key.Grave
    "\\" -> Key.Backslash
    "←" -> Key.DirectionLeft
    "↓" -> Key.DirectionDown
    "↑" -> Key.DirectionUp
    "→" -> Key.DirectionRight
    else -> null
}

private val FALLBACK_LANE_KEYS = arrayOf(Key.One, Key.Two, Key.Three, Key.Four)

@Composable
fun GameScreenContent(
    engine: GameEngine,
    bestScoreBefore: Int,
    gameTheme: GameTheme = KeyfallTheme.gameTheme,
    perspective25D: Boolean = false,
    laneKeys: List<String> = CommonScoreStore.DEFAULT_LANE_KEYS,
    onChangeGameTheme: (GameTheme) -> Unit = {},
    onExitToMenu: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    val focusRequester = remember { FocusRequester() }
    val activeKeys = remember(engine) { mutableStateMapOf<Key, Long>() }
    val normalizedLaneKeys = remember(laneKeys) { CommonScoreStore.normalizeLaneKeys(laneKeys) }
    val keyToLane = remember(normalizedLaneKeys) {
        buildMap {
            normalizedLaneKeys.forEachIndexed { lane, label ->
                keyFromLabel(label)?.let { put(it, lane) }
            }
            FALLBACK_LANE_KEYS.forEachIndexed { lane, fallbackKey ->
                if (!containsKey(fallbackKey)) put(fallbackKey, lane)
            }
        }
    }

    LaunchedEffect(engine) {
        runCatching { focusRequester.requestFocus() }
    }

    val hasExtraStatusRow = engine.chillMode || engine.shieldCharges > 0 ||
        GameplayModifier.FADE_IN in engine.activeModifiers ||
        GameplayModifier.MIRROR in engine.activeModifiers ||
        GameplayModifier.SNIPER in engine.activeModifiers

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { ev ->
                val key = ev.key
                val lane = keyToLane[key]
                if (lane != null) {
                    val vPtr = 10_000L + lane
                    val laneX = (lane + 0.5f) / GameEngine.LANE_COUNT
                    when (ev.type) {
                        KeyEventType.KeyDown -> {
                            if (key !in activeKeys) {
                                activeKeys[key] = vPtr
                                if (engine.phase == GamePhase.READY) {
                                    val startTile = engine.tiles.firstOrNull { it.isStartTile }
                                    if (startTile != null) {
                                        val startX = (startTile.lane + 0.5f) / GameEngine.LANE_COUNT
                                        engine.onPointerDown(vPtr, startX, (startTile.topY + startTile.bottomY) * 0.5f)
                                    } else {
                                        engine.onPointerDown(vPtr, laneX, GameEngine.HIT_ZONE_Y)
                                    }
                                } else {
                                    engine.onPointerDown(vPtr, laneX, GameEngine.HIT_ZONE_Y)
                                }
                            }
                            true
                        }
                        KeyEventType.KeyUp -> {
                            val ptr = activeKeys.remove(key) ?: vPtr
                            engine.onPointerUp(ptr)
                            true
                        }
                        else -> false
                    }
                } else if (ev.type == KeyEventType.KeyDown) {
                    when (key) {
                        Key.Escape, Key.P -> {
                            when (engine.phase) {
                                GamePhase.PLAYING -> engine.pause()
                                GamePhase.PAUSED -> engine.resumeWithCountdown()
                                GamePhase.READY -> onExitToMenu()
                                GamePhase.GAME_OVER -> onExitToMenu()
                            }
                            true
                        }
                        Key.R -> {
                            if (engine.phase == GamePhase.PAUSED || engine.phase == GamePhase.GAME_OVER) {
                                engine.reset()
                                true
                            } else false
                        }
                        Key.Spacebar -> {
                            when (engine.phase) {
                                GamePhase.READY -> {
                                    val startTile = engine.tiles.firstOrNull { it.isStartTile }
                                    if (startTile != null) {
                                        engine.onPointerDown(
                                            10_099L,
                                            (startTile.lane + 0.5f) / GameEngine.LANE_COUNT,
                                            (startTile.topY + startTile.bottomY) * 0.5f,
                                        )
                                        engine.onPointerUp(10_099L)
                                        true
                                    } else false
                                }
                                GamePhase.PLAYING -> {
                                    engine.pause()
                                    true
                                }
                                GamePhase.PAUSED -> {
                                    engine.resumeWithCountdown()
                                    true
                                }
                                else -> false
                            }
                        }
                        else -> false
                    }
                } else {
                    false
                }
            },
        contentAlignment = Alignment.TopCenter,
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = 560.dp)
                .fillMaxWidth(),
        ) {
            GameCanvas(
                engine = engine,
                perspective25D = perspective25D,
                laneKeys = normalizedLaneKeys,
            )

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
                hasExtraStatusRow = hasExtraStatusRow,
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
                visible = engine.phase == GamePhase.PLAYING && engine.resumeCountdownSec > 0f,
                enter = fadeIn() + scaleIn(initialScale = if (engine.reduceMotion) 1f else 0.88f),
                exit = fadeOut(),
                modifier = Modifier.align(Alignment.Center),
            ) {
                val step = engine.resumeCountdownStep.coerceIn(1, 3)
                Surface(
                    shape = CircleShape,
                    color = colors.card.copy(alpha = 0.90f),
                    border = BorderStroke(2.dp, colors.accent.copy(alpha = 0.65f)),
                    shadowElevation = 14.dp,
                    modifier = Modifier.size(136.dp),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Text(
                            text = "ПРИГОТОВЬТЕСЬ",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            color = colors.textLight,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        if (engine.reduceMotion) {
                            Text(
                                text = step.toString(),
                                fontSize = 62.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = colors.accent,
                            )
                        } else {
                            AnimatedContent(
                                targetState = step,
                                transitionSpec = {
                                    (fadeIn() + scaleIn(initialScale = 1.35f)) togetherWith fadeOut()
                                },
                                label = "resumeCountdown",
                            ) { count ->
                                Text(
                                    text = count.toString(),
                                    fontSize = 62.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = colors.accent,
                                )
                            }
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = engine.phase == GamePhase.PAUSED,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            PauseOverlay(
                trackTitle = engine.track.title,
                score = engine.score,
                highwaySpeedMultiplier = engine.userHighwaySpeedMultiplier,
                gameTheme = gameTheme,
                onChangeGameTheme = onChangeGameTheme,
                onChangeHighwaySpeed = { engine.setHighwaySpeedMultiplier(it) },
                onResume = { engine.resumeWithCountdown() },
                onRestart = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }

        AnimatedVisibility(
            visible = engine.phase == GamePhase.GAME_OVER,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = fadeOut(),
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
