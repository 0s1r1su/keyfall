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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.format1f
import kotlin.math.roundToInt

@Composable
fun PauseOverlay(
    trackTitle: String,
    score: Int,
    highwaySpeedMultiplier: Float = 1.0f,
    gameTheme: GameTheme = GameTheme.NEON,
    onChangeGameTheme: (GameTheme) -> Unit = {},
    onChangeHighwaySpeed: (Float) -> Unit = {},
    onResume: () -> Unit,
    onRestart: () -> Unit,
    onMenu: () -> Unit,
) {
    val colors = KeyfallTheme.colors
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
                .padding(horizontal = 28.dp),
            shape = RoundedCornerShape(26.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "ПАУЗА",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = trackTitle,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Счёт: $score",
                    fontSize = 14.sp,
                    color = colors.textMuted,
                )
                Spacer(modifier = Modifier.height(16.dp))

                // Dynamic Highway Speed control (music remains at 1.0x pitch/tempo)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "СКОРОСТЬ ПОЛОТНА",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.1.sp,
                            color = colors.textLight,
                        )
                        Text(
                            text = "Музыка всегда 1.0×",
                            fontSize = 11.sp,
                            color = colors.textMuted,
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = {
                                val next = ((highwaySpeedMultiplier - 0.1f) * 10f).roundToInt() / 10f
                                onChangeHighwaySpeed(next.coerceAtLeast(SpeedProgression.MIN_HIGHWAY_MULTIPLIER))
                            },
                            enabled = highwaySpeedMultiplier > SpeedProgression.MIN_HIGHWAY_MULTIPLIER + 0.02f,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, colors.hairline),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Text("−", fontWeight = FontWeight.Bold, color = colors.textPrimary)
                        }
                        Text(
                            text = "${format1f(highwaySpeedMultiplier)}×",
                            style = TextStyle(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                                color = colors.accent,
                            ),
                        )
                        OutlinedButton(
                            onClick = {
                                val next = ((highwaySpeedMultiplier + 0.1f) * 10f).roundToInt() / 10f
                                onChangeHighwaySpeed(next.coerceAtMost(SpeedProgression.MAX_HIGHWAY_MULTIPLIER))
                            },
                            enabled = highwaySpeedMultiplier < SpeedProgression.MAX_HIGHWAY_MULTIPLIER - 0.02f,
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, colors.hairline),
                            modifier = Modifier.height(34.dp),
                        ) {
                            Text("+", fontWeight = FontWeight.Bold, color = colors.textPrimary)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Quick theme switcher directly in Pause Menu
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GameTheme.entries.forEach { theme ->
                        val active = theme == gameTheme
                        Surface(
                            onClick = { onChangeGameTheme(theme) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) colors.accentSoft else colors.surface,
                            border = BorderStroke(
                                width = if (active) 1.5.dp else 1.dp,
                                color = if (active) colors.accent else colors.hairline,
                            ),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = theme.shortLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (active) colors.accent else colors.textMuted,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Button(
                    onClick = onResume,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text("Продолжить", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = onRestart,
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Text("Заново", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onMenu,
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Text("Меню", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
