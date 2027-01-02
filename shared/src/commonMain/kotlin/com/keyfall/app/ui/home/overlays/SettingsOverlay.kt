package com.keyfall.app.ui.home.overlays

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.CommonScoreStore
import com.keyfall.app.ui.game.keyLabelFromKey
import com.keyfall.app.ui.theme.CyberCyan
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.NightCobalt
import com.keyfall.app.ui.theme.WinterNightAccent
import com.keyfall.app.util.KEYFALL_VERSION_NAME

private val LANE_KEY_PRESETS: List<Pair<String, List<String>>> = listOf(
    "D F J K" to listOf("D", "F", "J", "K"),
    "A S K L" to listOf("A", "S", "K", "L"),
    "Z X . /" to listOf("Z", "X", ".", "/"),
    "1 2 3 4" to listOf("1", "2", "3", "4"),
)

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
    hitSoundsEnabled: Boolean = true,
    reduceMotion: Boolean = false,
    onToggleHitSounds: () -> Unit = {},
    onToggleReduceMotion: () -> Unit = {},
    perspective25D: Boolean = false,
    onTogglePerspective25D: () -> Unit = {},
    selectedTimbreIndex: Int = 0,
    timbreLabels: List<String> = listOf("Рояль", "Rhodes EP", "Шкатулка", "Неон-синт"),
    onSelectTimbreIndex: (Int) -> Unit = {},
    laneKeys: List<String> = CommonScoreStore.DEFAULT_LANE_KEYS,
    onChangeLaneKeys: (List<String>) -> Unit = {},
    onExportBackup: () -> Unit = {},
    onImportBackup: () -> Unit = {},
) {
    val colors = KeyfallTheme.colors
    val normalizedLaneKeys = remember(laneKeys) { CommonScoreStore.normalizeLaneKeys(laneKeys) }
    var listeningLane by remember { mutableStateOf<Int?>(null) }
    val keyCaptureFocusRequester = remember { FocusRequester() }

    LaunchedEffect(listeningLane) {
        if (listeningLane != null) {
            runCatching { keyCaptureFocusRequester.requestFocus() }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim)
            .focusRequester(keyCaptureFocusRequester)
            .onFocusChanged { if (!it.hasFocus) listeningLane = null }
            .focusable()
            .onPreviewKeyEvent { ev ->
                val lane = listeningLane ?: return@onPreviewKeyEvent false
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent true
                if (ev.key == Key.Escape) {
                    listeningLane = null
                    return@onPreviewKeyEvent true
                }
                val label = keyLabelFromKey(ev.key) ?: return@onPreviewKeyEvent true
                val updated = CommonScoreStore.rebindLaneKey(normalizedLaneKeys, lane, label)
                onChangeLaneKeys(updated)
                listeningLane = null
                true
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    listeningLane = null
                    onDismiss()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        val isWide = maxWidth >= 560.dp
        var keyboardSectionExpanded by remember(isWide) { mutableStateOf(isWide) }
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 460.dp)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp)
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

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GameTheme.entries.chunked(2).forEach { rowThemes ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowThemes.forEach { theme ->
                                val active = theme == gameTheme
                                val themeDisplayLabel = when (theme) {
                                    GameTheme.NEON -> "Классика+"
                                    GameTheme.WINTER_HOLIDAY -> "Зимняя сказка"
                                    GameTheme.ALBUM_ADAPTIVE -> "Обложка трека"
                                    GameTheme.CYBER_NEON -> "Неон Cyber"
                                }
                                val swatchColor = when (theme) {
                                    GameTheme.NEON -> NightCobalt
                                    GameTheme.WINTER_HOLIDAY -> WinterNightAccent
                                    GameTheme.ALBUM_ADAPTIVE -> colors.gold
                                    GameTheme.CYBER_NEON -> CyberCyan
                                }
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
                                    Row(
                                        modifier = Modifier.padding(vertical = 10.dp, horizontal = 10.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(swatchColor),
                                        )
                                        Spacer(modifier = Modifier.size(6.dp))
                                        Text(
                                            text = themeDisplayLabel,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (active) colors.accent else colors.textPrimary,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            if (rowThemes.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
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
                } else if (gameTheme == GameTheme.CYBER_NEON) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Глубокая киберсцена, светящиеся контуры плиток и фоновый эквалайзер.",
                        fontSize = 11.sp,
                        color = colors.textMuted,
                        lineHeight = 15.sp,
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "ТЕМБР КЛАВИШ",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.3.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(8.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    timbreLabels.withIndex().toList().chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowItems.forEach { (idx, label) ->
                                val active = idx == selectedTimbreIndex
                                Surface(
                                    onClick = { onSelectTimbreIndex(idx) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (active) colors.accentSoft else colors.surface,
                                    border = BorderStroke(
                                        width = if (active) 1.5.dp else 1.dp,
                                        color = if (active) colors.accent else colors.hairline,
                                    ),
                                ) {
                                    Box(
                                        modifier = Modifier.padding(vertical = 9.dp, horizontal = 8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text = label,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (active) colors.accent else colors.textPrimary,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            if (rowItems.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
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
                    title = "Хитсаунды",
                    subtitle = "Щелчок попадания на пользовательских треках",
                    active = hitSoundsEnabled,
                    stateLabel = if (hitSoundsEnabled) "Вкл" else "Выкл",
                    onClick = onToggleHitSounds,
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
                    title = "Меньше движения",
                    subtitle = "Без наклона полотна и тряски камеры",
                    active = reduceMotion,
                    stateLabel = if (reduceMotion) "Вкл" else "Выкл",
                    onClick = onToggleReduceMotion,
                )
                Spacer(modifier = Modifier.height(8.dp))

                SettingsSwitchRow(
                    title = "2.5D Перспектива",
                    subtitle = if (reduceMotion) "Отключено режимом «Меньше движения»" else "Мягкий наклон сцены с глубиной горизонта",
                    active = perspective25D && !reduceMotion,
                    stateLabel = if (perspective25D) "Вкл" else "Выкл",
                    onClick = onTogglePerspective25D,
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

                Spacer(modifier = Modifier.height(14.dp))

                SettingsSwitchRow(
                    title = "Клавиатура 4K",
                    subtitle = "Переназначение клавиш для ПК и планшетов",
                    active = keyboardSectionExpanded,
                    stateLabel = "${normalizedLaneKeys.joinToString(" ")} ${if (keyboardSectionExpanded) "▴" else "▾"}",
                    onClick = {
                        listeningLane = null
                        keyboardSectionExpanded = !keyboardSectionExpanded
                    },
                )
                if (keyboardSectionExpanded) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        normalizedLaneKeys.forEachIndexed { laneIdx, keyLabel ->
                            val isListening = listeningLane == laneIdx
                            Surface(
                                onClick = {
                                    listeningLane = if (isListening) null else laneIdx
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                color = if (isListening) colors.accentSoft else colors.surface,
                                border = BorderStroke(
                                    width = if (isListening) 1.5.dp else 1.dp,
                                    color = if (isListening) colors.accent else colors.hairline,
                                ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = "Д${laneIdx + 1}",
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isListening) colors.accent else colors.textLight,
                                    )
                                    Text(
                                        text = if (isListening) "..." else keyLabel,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Black,
                                        color = if (isListening) colors.accent else colors.textPrimary,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (listeningLane != null) {
                            "Нажмите клавишу на физ. клавиатуре · повторный тап — отмена"
                        } else {
                            "Нажмите на слот и выберите клавишу. Повтор поменяет дорожки местами."
                        },
                        fontSize = 11.sp,
                        color = if (listeningLane != null) colors.accent else colors.textMuted,
                        lineHeight = 15.sp,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        LANE_KEY_PRESETS.forEach { (presetLabel, presetKeys) ->
                            val active = normalizedLaneKeys == presetKeys
                            Surface(
                                onClick = {
                                    listeningLane = null
                                    onChangeLaneKeys(presetKeys)
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(999.dp),
                                color = if (active) colors.accentSoft else colors.surface,
                                border = BorderStroke(
                                    width = 1.dp,
                                    color = if (active) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = presetLabel,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (active) colors.accent else colors.textMuted,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "РЕЗЕРВНАЯ КОПИЯ",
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
                    Surface(
                        onClick = onExportBackup,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 11.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Экспорт (.json)",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                                maxLines = 1,
                            )
                        }
                    }
                    Surface(
                        onClick = onImportBackup,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(14.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Box(
                            modifier = Modifier.padding(vertical = 11.dp, horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "Импорт",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.accent,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = "Сохранение и безопасное объединение рекордов, рангов и настроек.",
                    fontSize = 11.sp,
                    color = colors.textMuted,
                    lineHeight = 15.sp,
                )

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = {
                        listeningLane = null
                        onDismiss()
                    },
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
