package com.keyfall.app.ui.game

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameOverReason
import com.keyfall.app.ui.theme.KeyfallTheme

@Composable
fun GameOverOverlay(
    engine: GameEngine,
    bestScoreBefore: Int,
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
                modifier = Modifier.padding(24.dp),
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

                Spacer(modifier = Modifier.height(22.dp))

                Button(
                    onClick = onReplay,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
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
