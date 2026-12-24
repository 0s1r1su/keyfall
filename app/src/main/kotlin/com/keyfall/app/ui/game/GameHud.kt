package com.keyfall.app.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GamePhase
import com.keyfall.app.ui.theme.KeyfallTheme
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun GameTopHud(
    engine: GameEngine,
    onPauseClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    val comboScale by animateFloatAsState(
        targetValue = if (engine.combo > 0) 1f else 0.85f,
        animationSpec = spring(stiffness = 700f, dampingRatio = 0.6f),
        label = "comboScale",
    )
    // Quantize continuous progress and speedRatio into discrete steps so HUD does not
    // recompose 60-120 times/sec.
    val progressPct by remember(engine) {
        derivedStateOf { (engine.melodyProgress * 100f).toInt().coerceIn(0, 100) }
    }
    val speedBadgeCentis by remember(engine) {
        derivedStateOf { (engine.speedRatio * 20f).roundToInt() * 5 }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // Melody progress bar — smoothly hides once melody completes & Endless Mode begins
        AnimatedVisibility(
            visible = !engine.isEndlessMode,
            exit = fadeOut(tween(420)) + shrinkVertically(tween(420)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(5.dp)
                        .background(colors.hairline.copy(alpha = 0.85f), RoundedCornerShape(999.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth((progressPct / 100f).coerceIn(0f, 1f))
                            .height(5.dp)
                            .background(
                                color = if (engine.multiplier >= 4) colors.gold else colors.accent,
                                shape = RoundedCornerShape(999.dp),
                            )
                    )
                }
                Text(
                    text = "$progressPct%",
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = colors.textMuted,
                    ),
                )
            }
        }

        if (engine.isPlaylistMode || engine.chillMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            ) {
                if (engine.isPlaylistMode) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.card.copy(alpha = 0.90f),
                        border = BorderStroke(1.dp, if (engine.isMarathonMode) colors.gold.copy(alpha = 0.5f) else colors.hairline),
                    ) {
                        val pillText = if (engine.isMarathonMode) {
                            "∞ МАРАФОН · ${engine.track.title}"
                        } else {
                            "${engine.playlistIndex + 1}/${engine.playlistTotal} · ${engine.track.title}"
                        }
                        Text(
                            text = pillText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                    }
                }
                if (engine.chillMode) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.okSoft.copy(alpha = 0.94f),
                        border = BorderStroke(1.dp, colors.ok.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "CHILL",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = colors.ok,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                onClick = onPauseClick,
                shape = CircleShape,
                color = colors.card.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.size(42.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = if (engine.phase == GamePhase.READY) "←" else "❚❚",
                        fontSize = if (engine.phase == GamePhase.READY) 18.sp else 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "${engine.score}",
                    style = TextStyle(
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Black,
                        fontFeatureSettings = "tnum",
                        color = colors.textPrimary,
                        letterSpacing = (-1).sp,
                    ),
                )
                if (engine.combo >= 2) {
                    val (bg, fg) = when {
                        engine.isFever -> colors.goldSoft to colors.gold
                        engine.multiplier >= 2 -> colors.accentSoft to colors.accent
                        else -> colors.surface to colors.textMuted
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = bg,
                        modifier = Modifier.scale(comboScale),
                    ) {
                        val comboLabel = if (engine.isFever) {
                            "FEVER · ${engine.combo}  ×${engine.multiplier}"
                        } else {
                            "${engine.combo} КОМБО  ·  ×${engine.multiplier}"
                        }
                        Text(
                            text = comboLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = fg,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                        )
                    }
                }
                if (engine.phase == GamePhase.PLAYING && (engine.feverBarProgress > 0.01f || engine.isFever)) {
                    Box(
                        modifier = Modifier
                            .padding(top = 5.dp)
                            .size(width = 76.dp, height = 3.dp)
                            .background(colors.hairline.copy(alpha = 0.65f), RoundedCornerShape(999.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(if (engine.isFever) 1f else engine.feverBarProgress.coerceIn(0f, 1f))
                                .height(3.dp)
                                .background(
                                    color = if (engine.isFever) colors.gold else colors.accent,
                                    shape = RoundedCornerShape(999.dp),
                                )
                        )
                    }
                }
            }

            Surface(
                onClick = { engine.cycleHighwaySpeedMultiplier() },
                shape = RoundedCornerShape(999.dp),
                color = if (engine.isEndlessMode) colors.accentSoft.copy(alpha = 0.95f) else colors.card.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, if (engine.isEndlessMode) colors.accent.copy(alpha = 0.4f) else colors.hairline),
            ) {
                val formattedSpeed = String.format(Locale.US, "%.2f×", speedBadgeCentis / 100f)
                Text(
                    text = if (engine.isEndlessMode) {
                        "∞ $formattedSpeed"
                    } else {
                        formattedSpeed
                    },
                    style = TextStyle(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = if (engine.isEndlessMode) colors.accent else colors.textMuted,
                    ),
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                )
            }
        }
    }
}

@Composable
fun GameSpeedBanner(
    engine: GameEngine,
    modifier: Modifier = Modifier,
) {
    val banner = engine.speedBannerText ?: return
    val colors = KeyfallTheme.colors
    Surface(
        modifier = modifier
            .statusBarsPadding()
            .padding(top = if (engine.isPlaylistMode) 158.dp else 132.dp)
            .graphicsLayer {
                val _tick = engine.frameTick
                alpha = engine.speedBannerAlpha
            },
        shape = RoundedCornerShape(999.dp),
        color = colors.buttonBg.copy(alpha = 0.94f),
    ) {
        Text(
            text = banner,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.6.sp,
            color = colors.buttonFg,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
        )
    }
}

@Composable
fun GameReadyHintPill(
    visible: Boolean,
    isPlaylistMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = KeyfallTheme.colors
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
            .statusBarsPadding()
            .padding(top = if (isPlaylistMode) 166.dp else 142.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = colors.card.copy(alpha = 0.94f),
            border = BorderStroke(1.dp, colors.hairline),
        ) {
            Text(
                text = "Нажми «СТАРТ» · Удерживай длинные плитки",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = colors.textMuted,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}
