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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameOverReason
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.ScoreKeeper
import com.keyfall.app.ui.theme.KeyfallTheme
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
                .widthIn(max = 460.dp)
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
                        border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.55f)),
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

                // Comparison with previous best record
                if (!engine.isNewRecord && bestScoreBefore > engine.score) {
                    Spacer(modifier = Modifier.height(8.dp))
                    val gapToRecord = bestScoreBefore - engine.score
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Text(
                            text = "До рекорда: $gapToRecord",
                            style = TextStyle(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                                color = colors.textMuted,
                            ),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                    }
                } else if (engine.isNewRecord && bestScoreBefore > 0 && engine.score > bestScoreBefore) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "+${engine.score - bestScoreBefore} к рекорду",
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            color = colors.gold,
                        ),
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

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

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface, RoundedCornerShape(14.dp))
                        .padding(vertical = 8.dp, horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    JudgmentCountCell(label = "PERFECT", value = engine.perfectHits, valueColor = colors.ok)
                    JudgmentCountCell(label = "GREAT", value = engine.greatHits, valueColor = colors.accent)
                    JudgmentCountCell(label = "GOOD", value = engine.goodHits, valueColor = colors.gold)
                    JudgmentCountCell(label = "MISS", value = engine.missCount, valueColor = colors.error)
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
                                color = Color.Transparent,
                                border = BorderStroke(1.5.dp, Color(0xFFFEF08A).copy(alpha = 0.85f)),
                                shadowElevation = 6.dp,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .background(
                                            Brush.horizontalGradient(
                                                colors = listOf(Color(0xFFF59E0B), Color(0xFFFCD34D)),
                                            )
                                        )
                                        .padding(horizontal = 15.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = "✦  ALL PERFECT",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Black,
                                        letterSpacing = 1.2.sp,
                                        color = Color(0xFF1A1405),
                                    )
                                }
                            }
                        } else if (engine.isFullCombo) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = Color.Transparent,
                                border = BorderStroke(1.5.dp, Color(0xFF6EE7B7).copy(alpha = 0.80f)),
                                shadowElevation = 5.dp,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .background(
                                            Brush.horizontalGradient(
                                                colors = listOf(Color(0xFF047857), Color(0xFF0F9F6E)),
                                            )
                                        )
                                        .padding(horizontal = 15.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = "✓  FULL COMBO",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Black,
                                        letterSpacing = 1.2.sp,
                                        color = Color.White,
                                    )
                                }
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
                        isSniper = engine.hasSniperModifier,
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
                            contentColor = if (colors.accent.luminance() > 0.45f) Color(0xFF0A0F1A) else Color.White,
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

private const val HIST_BINS = 31 // -150..+150 ms in 10 ms bins centered on 0 ms

@Composable
private fun HitErrorBarCard(
    offsetsMs: List<Float>,
    avgOffsetMs: Float,
    isSniper: Boolean = false,
) {
    val colors = KeyfallTheme.colors
    val roundedAvg = avgOffsetMs.roundToInt()
    val avgLabel = when {
        abs(roundedAvg) <= 3 -> "Среднее: ${roundedAvg} мс (точно в центр)"
        roundedAvg < 0 -> "Среднее: ${roundedAvg} мс (рано)"
        else -> "Среднее: +${roundedAvg} мс (поздно)"
    }
    val perfectMs = if (isSniper) ScoreKeeper.PERFECT_THRESHOLD_MS_SNIPER else ScoreKeeper.PERFECT_THRESHOLD_MS
    val greatMs = if (isSniper) ScoreKeeper.GREAT_THRESHOLD_MS_SNIPER else ScoreKeeper.GREAT_THRESHOLD_MS
    val smoothedBins = remember(offsetsMs) {
        val raw = FloatArray(HIST_BINS)
        val halfSpan = HIST_BINS / 2
        for (i in offsetsMs.indices) {
            val ms = offsetsMs[i].coerceIn(-150f, 150f)
            val idx = ((ms / 10f) + halfSpan).roundToInt().coerceIn(0, HIST_BINS - 1)
            raw[idx] += 1f
        }
        val smooth = FloatArray(HIST_BINS)
        var maxVal = 0f
        for (i in 0 until HIST_BINS) {
            val left = if (i > 0) raw[i - 1] else raw[i] * 0.5f
            val right = if (i < HIST_BINS - 1) raw[i + 1] else raw[i] * 0.5f
            val v = left * 0.22f + raw[i] * 0.56f + right * 0.22f
            smooth[i] = v
            if (v > maxVal) maxVal = v
        }
        if (maxVal > 0f) {
            for (i in 0 until HIST_BINS) {
                smooth[i] /= maxVal
            }
        }
        smooth
    }
    val curvePath = remember { Path() }
    val fillPath = remember { Path() }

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
                .height(48.dp),
        ) {
            val w = size.width
            val h = size.height
            val centerX = w * 0.5f
            val baselineY = h - 4.dp.toPx()
            val maxBarH = (baselineY - 4.dp.toPx()).coerceAtLeast(8f)
            val cornerR = CornerRadius(6.dp.toPx(), 6.dp.toPx())

            // Base scale frame
            drawRoundRect(
                color = colors.card,
                topLeft = Offset.Zero,
                size = Size(w, h),
                cornerRadius = cornerR,
            )
            // GREAT band
            val greatHalfW = (greatMs / 150f) * (w * 0.5f)
            drawRect(
                color = colors.accent.copy(alpha = 0.08f),
                topLeft = Offset(centerX - greatHalfW, 0f),
                size = Size(greatHalfW * 2f, h),
            )
            // PERFECT band
            val perfectHalfW = (perfectMs / 150f) * (w * 0.5f)
            drawRect(
                color = colors.ok.copy(alpha = 0.16f),
                topLeft = Offset(centerX - perfectHalfW, 0f),
                size = Size(perfectHalfW * 2f, h),
            )
            // Baseline
            drawLine(
                color = colors.hairline,
                start = Offset(0f, baselineY),
                end = Offset(w, baselineY),
                strokeWidth = 1.dp.toPx(),
            )

            // Smoothed histogram bars
            val slotW = w / HIST_BINS
            val barW = (slotW * 0.72f).coerceAtLeast(2f)
            val barGap = (slotW - barW) * 0.5f
            val barCr = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            val halfSpan = HIST_BINS / 2
            for (i in 0 until HIST_BINS) {
                val frac = smoothedBins[i]
                if (frac <= 0.01f) continue
                val binCenterMs = (i - halfSpan) * 10f
                val barColor = when {
                    abs(binCenterMs) <= perfectMs -> colors.ok
                    binCenterMs < 0f -> colors.accent
                    else -> colors.gold
                }
                val bh = (frac * maxBarH).coerceAtLeast(2.dp.toPx())
                drawRoundRect(
                    color = barColor.copy(alpha = 0.50f),
                    topLeft = Offset(i * slotW + barGap, baselineY - bh),
                    size = Size(barW, bh),
                    cornerRadius = barCr,
                )
            }

            // Smooth density envelope curve
            curvePath.rewind()
            fillPath.rewind()
            val firstX = slotW * 0.5f
            val firstY = baselineY - smoothedBins[0] * maxBarH
            curvePath.moveTo(firstX, firstY)
            fillPath.moveTo(firstX, baselineY)
            fillPath.lineTo(firstX, firstY)
            for (i in 1 until HIST_BINS) {
                val px = (i - 0.5f) * slotW
                val py = baselineY - smoothedBins[i - 1] * maxBarH
                val cx = (i + 0.5f) * slotW
                val cy = baselineY - smoothedBins[i] * maxBarH
                val midX = (px + cx) * 0.5f
                curvePath.cubicTo(midX, py, midX, cy, cx, cy)
                fillPath.cubicTo(midX, py, midX, cy, cx, cy)
            }
            fillPath.lineTo((HIST_BINS - 0.5f) * slotW, baselineY)
            fillPath.close()
            drawPath(
                path = fillPath,
                color = colors.ok.copy(alpha = 0.14f),
            )
            drawPath(
                path = curvePath,
                color = colors.textPrimary.copy(alpha = 0.65f),
                style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            )

            // Center 0ms line
            drawLine(
                color = colors.ok.copy(alpha = 0.85f),
                start = Offset(centerX, 2.dp.toPx()),
                end = Offset(centerX, baselineY),
                strokeWidth = 1.5.dp.toPx(),
            )
            // Average marker line + ringed dot
            val avgX = ((avgOffsetMs.coerceIn(-150f, 150f) / 150f) * 0.5f + 0.5f) * w
            drawLine(
                color = colors.textPrimary.copy(alpha = 0.85f),
                start = Offset(avgX, 2.dp.toPx()),
                end = Offset(avgX, baselineY),
                strokeWidth = 1.6.dp.toPx(),
            )
            drawCircle(
                color = colors.card,
                radius = 4.6.dp.toPx(),
                center = Offset(avgX, baselineY - maxBarH * 0.5f),
            )
            drawCircle(
                color = colors.textPrimary,
                radius = 3.0.dp.toPx(),
                center = Offset(avgX, baselineY - maxBarH * 0.5f),
            )
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = "$avgLabel · ${offsetsMs.size} нот",
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = colors.textMuted,
            modifier = Modifier.align(Alignment.CenterHorizontally),
        )
    }
}

@Composable
private fun JudgmentCountCell(
    label: String,
    value: Int,
    valueColor: androidx.compose.ui.graphics.Color,
) {
    val colors = KeyfallTheme.colors
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = "$value",
            style = TextStyle(
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
                color = valueColor,
            ),
        )
        Spacer(modifier = Modifier.height(1.dp))
        Text(
            text = label,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.7.sp,
            color = colors.textLight,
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
