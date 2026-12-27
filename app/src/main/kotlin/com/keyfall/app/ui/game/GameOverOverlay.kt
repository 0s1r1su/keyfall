package com.keyfall.app.ui.game

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameOverReason
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.ui.theme.KeyfallTheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun GameOverOverlay(
    engine: GameEngine,
    bestScoreBefore: Int,
    onContinueEndless: (() -> Unit)? = null,
    onReplay: () -> Unit,
    onMenu: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    val bestNow = maxOf(bestScoreBefore, engine.score)
    val perfectPct = if (engine.totalHits > 0) {
        (engine.perfectHits * 100) / engine.totalHits
    } else {
        0
    }
    val reasonLabel = when {
        engine.canContinueEndless -> "МЕЛОДИЯ ПРОЙДЕНА ★"
        engine.isPlaylistCompleted -> "ПЛЕЙЛИСТ ПРОЙДЕН"
        engine.gameOverReason == GameOverReason.MISSED_TILE -> "Плитка ускользнула"
        engine.gameOverReason == GameOverReason.WRONG_TAP -> "Промах мимо плитки"
        else -> "Финиш"
    }
    val overlayTitle = if (engine.isPlaylistMode && !engine.playlistName.isNullOrBlank()) {
        engine.playlistName!!
    } else {
        engine.track.title
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            shape = RoundedCornerShape(28.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = 16.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (engine.isNewRecord && engine.score > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.goldSoft,
                    ) {
                        Text(
                            text = "★  НОВЫЙ РЕКОРД",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            color = colors.gold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                Text(
                    text = reasonLabel.uppercase(),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    color = if (engine.isPlaylistCompleted) colors.ok else colors.textLight,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = overlayTitle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                )
                if (engine.isPlaylistMode) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (engine.isPlaylistCompleted) {
                            "${engine.playlistTotal} из ${engine.playlistTotal} треков"
                        } else {
                            "Трек ${engine.playlistIndex + 1}/${engine.playlistTotal} · ${engine.track.title}"
                        },
                        fontSize = 12.sp,
                        color = colors.textMuted,
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        text = "${engine.score}",
                        style = TextStyle(
                            fontSize = 54.sp,
                            fontWeight = FontWeight.Black,
                            fontFeatureSettings = "tnum",
                            color = colors.textPrimary,
                        ),
                    )
                    if (engine.achievedRank != TrackRank.NONE) {
                        val (rankBg, rankFg) = when (engine.achievedRank) {
                            TrackRank.S -> colors.goldSoft to colors.gold
                            TrackRank.A -> colors.accentSoft to colors.accent
                            TrackRank.B -> colors.okSoft to colors.ok
                            TrackRank.C -> colors.surface to colors.textMuted
                            TrackRank.NONE -> colors.surface to colors.textMuted
                        }
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = rankBg,
                            border = BorderStroke(1.5.dp, rankFg.copy(alpha = 0.45f)),
                            modifier = Modifier.size(54.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = engine.achievedRank.label,
                                    fontSize = 28.sp,
                                    fontWeight = FontWeight.Black,
                                    color = rankFg,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface, RoundedCornerShape(16.dp))
                        .padding(vertical = 12.dp, horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    StatCell(label = "РЕКОРД", value = "$bestNow")
                    StatCell(label = "КОМБО", value = "×${engine.maxCombo}")
                    StatCell(label = "ТОЧНОСТЬ", value = "$perfectPct%")
                }

                // FC / AP badges + Chill miss counter
                if (engine.isAllPerfect || engine.isFullCombo || (engine.chillMode && engine.missCount > 0)) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (engine.isAllPerfect) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.goldSoft,
                                border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.55f)),
                            ) {
                                Text(
                                    text = "✦ ALL PERFECT (AP)",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Black,
                                    letterSpacing = 0.8.sp,
                                    color = colors.gold,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                                )
                            }
                        } else if (engine.isFullCombo) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.okSoft,
                                border = BorderStroke(1.dp, colors.ok.copy(alpha = 0.50f)),
                            ) {
                                Text(
                                    text = "✓ FULL COMBO (FC)",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.8.sp,
                                    color = colors.ok,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                                )
                            }
                        }
                        if (engine.chillMode && engine.missCount > 0) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = colors.surface,
                                border = BorderStroke(1.dp, colors.hairline),
                            ) {
                                Text(
                                    text = "CHILL · ПРОМАХОВ: ${engine.missCount}",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.textMuted,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }

                // Drop Rush / Shield / Active Modifiers badges
                val hasRunBadges = engine.dropRushHits > 0 || engine.shieldSavedCount > 0
                val activeMods = engine.activeModifiers
                if (hasRunBadges || activeMods.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    if (hasRunBadges) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (engine.dropRushHits > 0) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.goldSoft,
                                    border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.55f)),
                                ) {
                                    Text(
                                        text = "🔥 DROP RUSH: ${engine.dropRushHits}",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.5.sp,
                                        color = colors.gold,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                            if (engine.shieldSavedCount > 0) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.accentSoft,
                                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                                ) {
                                    Text(
                                        text = "🛡 ЩИТ СПАС",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.5.sp,
                                        color = colors.accent,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (activeMods.isNotEmpty()) {
                        if (hasRunBadges) Spacer(modifier = Modifier.height(6.dp))
                        val bonusPct = remember(activeMods) { activeMods.sumOf { it.scoreBonusPct } }
                        val modSummary = remember(activeMods) {
                            activeMods.joinToString(" · ") { modifierDisplayLabel(it) }
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = colors.surface,
                            border = BorderStroke(
                                1.dp,
                                if (bonusPct > 0) colors.gold.copy(alpha = 0.45f) else colors.hairline,
                            ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = modSummary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (bonusPct > 0) {
                                    Text(
                                        text = "+$bonusPct%",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Black,
                                        color = colors.gold,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }

                // Hit Error Bar (-150 ms .. 0 .. +150 ms)
                val offsets = engine.hitOffsetsMs
                if (offsets.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    HitErrorBarCard(
                        offsetsMs = offsets,
                        avgOffsetMs = engine.averageHitOffsetMs,
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                if (engine.canContinueEndless && onContinueEndless != null) {
                    Button(
                        onClick = onContinueEndless,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.buttonFg,
                        ),
                    ) {
                        Text(
                            text = "Продолжить (Бесконечный режим) ∞",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                Button(
                    onClick = onReplay,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text("Сыграть ещё раз", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onMenu,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Text("К списку мелодий", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun HitErrorBarCard(
    offsetsMs: List<Float>,
    avgOffsetMs: Float,
) {
    val colors = KeyfallTheme.colors
    val roundedAvg = avgOffsetMs.roundToInt()
    val avgLabel = when {
        abs(roundedAvg) <= 3 -> "Среднее: ${roundedAvg} мс (точно в центр)"
        roundedAvg < 0 -> "Среднее: ${roundedAvg} мс (рано)"
        else -> "Среднее: +${roundedAvg} мс (поздно)"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface, RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "РАНО −150мс",
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = colors.accent,
            )
            Text(
                text = "0 мс",
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = colors.ok,
            )
            Text(
                text = "+150мс ПОЗДНО",
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = colors.gold,
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp),
        ) {
            val w = size.width
            val h = size.height
            val centerX = w * 0.5f

            // Base scale bar
            drawRoundRect(
                color = colors.card,
                topLeft = Offset(0f, h * 0.25f),
                size = Size(w, h * 0.50f),
                cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
            )
            // Tight perfect zone band (+/- 40ms)
            val perfectHalfW = (40f / 150f) * (w * 0.5f)
            drawRect(
                color = colors.ok.copy(alpha = 0.20f),
                topLeft = Offset(centerX - perfectHalfW, h * 0.25f),
                size = Size(perfectHalfW * 2f, h * 0.50f),
            )
            // Center 0ms line
            drawLine(
                color = colors.ok,
                start = Offset(centerX, 1.dp.toPx()),
                end = Offset(centerX, h - 1.dp.toPx()),
                strokeWidth = 1.8.dp.toPx(),
            )
            // Hit ticks
            val tickStroke = 1.8.dp.toPx()
            for (i in offsetsMs.indices) {
                val ms = offsetsMs[i].coerceIn(-150f, 150f)
                val x = ((ms / 150f) * 0.5f + 0.5f) * w
                val dotColor = when {
                    abs(ms) <= 40f -> colors.ok
                    ms < 0f -> colors.accent
                    else -> colors.gold
                }
                drawLine(
                    color = dotColor.copy(alpha = 0.72f),
                    start = Offset(x, h * 0.22f),
                    end = Offset(x, h * 0.78f),
                    strokeWidth = tickStroke,
                )
            }
            // Average triangle/marker line
            val avgX = ((avgOffsetMs.coerceIn(-150f, 150f) / 150f) * 0.5f + 0.5f) * w
            drawCircle(
                color = colors.textPrimary,
                radius = 3.2.dp.toPx(),
                center = Offset(avgX, h * 0.5f),
            )
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = String.format(Locale.US, "%s · %d нот", avgLabel, offsetsMs.size),
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.textMuted,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    val colors = KeyfallTheme.colors
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = TextStyle(
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
                color = colors.textPrimary,
            ),
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = colors.textLight,
        )
    }
}

private fun modifierDisplayLabel(mod: GameplayModifier): String {
    val first = mod.shortLabel.firstOrNull()
    if (first != null && !first.isLetterOrDigit()) return mod.shortLabel
    val icon = when (mod) {
        GameplayModifier.SHIELD -> "🛡"
        GameplayModifier.FADE_IN -> "🌫"
        GameplayModifier.MIRROR -> "🪞"
        GameplayModifier.SNIPER -> "🎯"
    }
    return "$icon ${mod.shortLabel}"
}
