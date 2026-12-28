package com.keyfall.app.ui.home.overlays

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.KEYFALL_VERSION_NAME

@Composable
fun SettingsOverlay(
    darkTheme: Boolean,
    gameTheme: GameTheme,
    soundEnabled: Boolean,
    hapticsEnabled: Boolean,
    audioOffsetMs: Int,
    onToggleDarkTheme: () -> Unit,
    onSelectGameTheme: (GameTheme) -> Unit,
    onToggleSound: () -> Unit,
    onToggleHaptics: () -> Unit,
    onOpenBluetoothCalibration: () -> Unit,
    onDismiss: () -> Unit,
    proMlEnabled: Boolean = true,
    activeOutputProfileLabel: String? = null,
    onToggleProMl: () -> Unit = {},
) {
    val colors = KeyfallTheme.colors

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(26.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = 16.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text(
                            text = "НАСТРОЙКИ",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.8.sp,
                            color = colors.textLight,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Оформление и отклик",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.textPrimary,
                        )
                    }
                    Text(
                        text = "v$KEYFALL_VERSION_NAME",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.textMuted,
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "ВИЗУАЛЬНАЯ ТЕМА",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.3.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GameTheme.entries.forEach { theme ->
                        val active = theme == gameTheme
                        Surface(
                            onClick = { onSelectGameTheme(theme) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) colors.accentSoft else colors.surface,
                            border = BorderStroke(
                                width = if (active) 1.5.dp else 1.dp,
                                color = if (active) colors.accent else colors.hairline,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = theme.shortLabel,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (active) colors.accent else colors.textPrimary,
                                )
                            }
                        }
                    }
                }
                if (gameTheme == GameTheme.ALBUM_ADAPTIVE) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Мягкое атмосферное свечение и акценты в цветах обложки без растягивания фона.",
                        fontSize = 11.sp,
                        color = colors.textMuted,
                        lineHeight = 15.sp,
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                SettingsSwitchRow(
                    title = if (darkTheme) "Тёмный режим (Ночь)" else "Светлый режим (День)",
                    subtitle = "Контраст интерфейса и клавиш",
                    active = darkTheme,
                    stateLabel = if (darkTheme) "Ночь" else "День",
                    onClick = onToggleDarkTheme,
                )
                Spacer(modifier = Modifier.height(8.dp))

                SettingsSwitchRow(
                    title = "Звук синтезатора",
                    subtitle = "Клавиши, перезвон и предпрослушивание",
                    active = soundEnabled,
                    stateLabel = if (soundEnabled) "Вкл" else "Тихо",
                    onClick = onToggleSound,
                )
                Spacer(modifier = Modifier.height(8.dp))

                SettingsSwitchRow(
                    title = "Тактильный отклик",
                    subtitle = "Вибрация на PERFECT, удержании и FEVER",
                    active = hapticsEnabled,
                    stateLabel = if (hapticsEnabled) "Вкл" else "Выкл",
                    onClick = onToggleHaptics,
                )
                Spacer(modifier = Modifier.height(8.dp))

                SettingsSwitchRow(
                    title = "Pro-анализ (нейросеть)",
                    subtitle = "Умное распознавание живого ритма и сложных треков",
                    active = proMlEnabled,
                    stateLabel = if (proMlEnabled) "Вкл" else "Выкл",
                    onClick = onToggleProMl,
                )
                Spacer(modifier = Modifier.height(8.dp))

                val btLabel = when {
                    audioOffsetMs > 0 -> "+${audioOffsetMs} мс"
                    audioOffsetMs < 0 -> "${audioOffsetMs} мс"
                    else -> "0 мс"
                }
                val btSubtitle = if (!activeOutputProfileLabel.isNullOrBlank()) {
                    "$activeOutputProfileLabel · Калибровка аудиосинхронизации"
                } else {
                    "Калибровка аудиосинхронизации"
                }
                SettingsSwitchRow(
                    title = "Задержка Bluetooth",
                    subtitle = btSubtitle,
                    active = audioOffsetMs != 0,
                    stateLabel = btLabel,
                    onClick = onOpenBluetoothCalibration,
                )

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text("Готово", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    active: Boolean,
    stateLabel: String,
    onClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = colors.textMuted,
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (active) colors.accentSoft else colors.card,
                border = BorderStroke(1.dp, if (active) colors.accent.copy(alpha = 0.45f) else colors.hairline),
            ) {
                Text(
                    text = stateLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (active) colors.accent else colors.textMuted,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }
    }
}
