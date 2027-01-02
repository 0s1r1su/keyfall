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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GamePhase
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.ScoreKeeper
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.format2f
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
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.hairline.copy(alpha = 0.85f))
                        .drawBehind {
                            val zones = engine.dropZones
                            if (zones.isNotEmpty()) {
                                val w = size.width
                                val h = size.height
                                val glowColor = colors.gold.copy(alpha = 0.42f)
                                for (i in zones.indices) {
                                    val z = zones[i]
                                    val startX = z.startFrac.coerceIn(0f, 1f) * w
                                    val endX = z.endFrac.coerceIn(0f, 1f) * w
                                    val segW = (endX - startX).coerceAtLeast(0f)
                                    if (segW > 0.5f) {
                                        drawRect(
                                            color = glowColor,
                                            topLeft = Offset(startX, 0f),
                                            size = Size(segW, h),
                                        )
                                    }
                                }
                            }
                            val pc = engine.practiceConfig
                            if (pc != null) {
                                val w = size.width
                                val h = size.height
                                val aX = pc.startFrac.coerceIn(0f, 1f) * w
                                val bX = pc.endFrac.coerceIn(0f, 1f) * w
                                val segW = (bX - aX).coerceAtLeast(0f)
                                if (segW > 0.5f) {
                                    drawRect(
                                        color = colors.accent.copy(alpha = 0.34f),
                                        topLeft = Offset(aX, 0f),
                                        size = Size(segW, h),
                                    )
                                    val markerW = 2.dp.toPx()
                                    drawRect(
                                        color = colors.accent,
                                        topLeft = Offset((aX - markerW * 0.5f).coerceIn(0f, (w - markerW).coerceAtLeast(0f)), 0f),
                                        size = Size(markerW, h),
                                    )
                                    drawRect(
                                        color = colors.accent,
                                        topLeft = Offset((bX - markerW * 0.5f).coerceIn(0f, (w - markerW).coerceAtLeast(0f)), 0f),
                                        size = Size(markerW, h),
                                    )
                                }
                            }
                        }
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth((progressPct / 100f).coerceIn(0f, 1f))
                            .height(5.dp)
                            .background(
                                color = if (engine.isDropRush || engine.multiplier >= 4) colors.gold else colors.accent,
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

        val activeMods = engine.activeModifiers
        val modIcons = remember(activeMods) {
            buildString {
                if (GameplayModifier.FADE_IN in activeMods) append("🌫")
                if (GameplayModifier.MIRROR in activeMods) {
                    if (isNotEmpty()) append(' ')
                    append("🪞")
                }
                if (GameplayModifier.SNIPER in activeMods) {
                    if (isNotEmpty()) append(' ')
                    append("🎯")
                }
            }
        }
        val showStatusRow = engine.isPlaylistMode ||
            engine.chillMode ||
            engine.isPracticeMode ||
            engine.shieldCharges > 0 ||
            modIcons.isNotEmpty()
        AnimatedVisibility(
            visible = showStatusRow,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (engine.isPlaylistMode) {
                    Surface(
                        modifier = Modifier.weight(1f, fill = false),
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
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
                if (engine.isPracticeMode) {
                    val pc = engine.practiceConfig
                    val tempoTag = if (pc != null && kotlin.math.abs(pc.audioTempoMultiplier - 1.0f) > 0.01f) {
                        " · ${format2f(pc.audioTempoMultiplier).trimEnd('0').trimEnd('.')}×"
                    } else {
                        ""
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentSoft.copy(alpha = 0.94f),
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "🎯 A–B · #${engine.practiceLoopCount}$tempoTag",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                            color = colors.accent,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                    if (engine.isAutoPlay) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = colors.goldSoft.copy(alpha = 0.94f),
                            border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.55f)),
                        ) {
                            Text(
                                text = "👁 АВТО",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.6.sp,
                                color = colors.gold,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
                if (engine.shieldCharges > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentSoft.copy(alpha = 0.94f),
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "🛡 ЩИТ",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp,
                            color = colors.accent,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
                if (modIcons.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.card.copy(alpha = 0.92f),
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Text(
                            text = modIcons,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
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
                if (engine.combo >= 2 || engine.isDropRush) {
                    val (bg, fg) = when {
                        engine.isDropRush -> colors.goldSoft to colors.gold
                        engine.isFever -> colors.goldSoft to colors.gold
                        engine.multiplier >= 2 -> colors.accentSoft to colors.accent
                        else -> colors.surface to colors.textMuted
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = bg,
                        border = if (engine.isDropRush) {
                            BorderStroke(1.dp, colors.gold.copy(alpha = 0.65f))
                        } else {
                            null
                        },
                        shadowElevation = if (engine.isDropRush) 4.dp else 0.dp,
                        modifier = Modifier.scale(if (engine.isDropRush && engine.combo < 2) 1f else comboScale),
                    ) {
                        val comboLabel = when {
                            engine.isDropRush -> "🔥 DROP RUSH · ${engine.combo}  ×${engine.multiplier}"
                            engine.isFever -> "FEVER · ${engine.combo}  ×${engine.multiplier}"
                            else -> "${engine.combo} КОМБО  ·  ×${engine.multiplier}"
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
                    val feverBarFrac = when {
                        engine.multiplier >= 4 -> 1f
                        engine.isFever -> ((engine.combo - ScoreKeeper.FEVER_THRESHOLD).coerceAtLeast(0) /
                            ScoreKeeper.FEVER_THRESHOLD.toFloat()).coerceIn(0f, 1f)
                        else -> engine.feverBarProgress.coerceIn(0f, 1f)
                    }
                    Box(
                        modifier = Modifier
                            .padding(top = 5.dp)
                            .size(width = 76.dp, height = 3.dp)
                            .background(colors.hairline.copy(alpha = 0.65f), RoundedCornerShape(999.dp))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(feverBarFrac)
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
                val formattedSpeed = "${format2f(speedBadgeCentis / 100f)}×"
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
    val hasStatusRow = engine.isPlaylistMode ||
        engine.chillMode ||
        engine.isPracticeMode ||
        engine.shieldCharges > 0 ||
        engine.isDropRush ||
        engine.activeModifiers.any { it != GameplayModifier.SHIELD }
    Surface(
        modifier = modifier
            .statusBarsPadding()
            .padding(top = if (hasStatusRow) 158.dp else 132.dp)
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
    hasExtraStatusRow: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colors = KeyfallTheme.colors
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
            .statusBarsPadding()
            .padding(top = if (isPlaylistMode || hasExtraStatusRow) 174.dp else 146.dp),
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
