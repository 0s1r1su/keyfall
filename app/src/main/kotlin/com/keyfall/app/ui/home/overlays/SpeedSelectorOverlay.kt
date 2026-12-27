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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.ui.theme.KeyfallTheme
import java.util.Locale
import kotlin.math.abs

@Composable
fun SpeedSelectorOverlay(
    title: String,
    subtitle: String,
    isPlaylist: Boolean = false,
    isCompleted: Boolean = true,
    isEndlessTrack: Boolean = false,
    isCustomAudio: Boolean = false,
    initialDifficulty: Difficulty = Difficulty.MEDIUM,
    initialSpeed: Float,
    initialPlayOrder: PlaylistPlayOrder = PlaylistPlayOrder.IN_ORDER,
    onDismiss: () -> Unit,
    onStart: (
        speed: Float,
        startInEndless: Boolean,
        chillMode: Boolean,
        playOrder: PlaylistPlayOrder,
    ) -> Unit,
    onStartWithDifficulty: ((
        speed: Float,
        startInEndless: Boolean,
        chillMode: Boolean,
        playOrder: PlaylistPlayOrder,
        difficulty: Difficulty,
    ) -> Unit)? = null,
    initialModifiers: Set<GameplayModifier> = emptySet(),
    onModifiersChanged: ((Set<GameplayModifier>) -> Unit)? = null,
    onStartWithModifiers: ((
        speed: Float,
        startInEndless: Boolean,
        chillMode: Boolean,
        playOrder: PlaylistPlayOrder,
        difficulty: Difficulty,
        modifiers: Set<GameplayModifier>,
    ) -> Unit)? = null,
) {
    val colors = KeyfallTheme.colors
    val unlockedSpeed = isCompleted || isEndlessTrack
    var selectedSpeed by remember(initialSpeed, unlockedSpeed) {
        mutableFloatStateOf(
            if (unlockedSpeed) {
                SpeedProgression.START_PRESETS.minByOrNull { abs(it - initialSpeed) } ?: 1.0f
            } else {
                1.0f
            }
        )
    }
    var selectedDifficulty by remember(initialDifficulty) { mutableStateOf(initialDifficulty) }
    var chillMode by remember { mutableStateOf(false) }
    var startInEndless by remember(isEndlessTrack) { mutableStateOf(isEndlessTrack) }
    var playOrder by remember(initialPlayOrder) { mutableStateOf(initialPlayOrder) }
    var selectedModifiers by remember(initialModifiers) { mutableStateOf(initialModifiers) }
    val customDifficulties = remember {
        listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD)
    }
    val modifierRows = remember { GameplayModifier.entries.chunked(2) }
    val bonusPct = remember(selectedModifiers) { selectedModifiers.sumOf { it.scoreBonusPct } }
    val topRow = remember { SpeedProgression.START_PRESETS.take(3) }
    val bottomRow = remember { SpeedProgression.START_PRESETS.drop(3) }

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
                .padding(horizontal = 24.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(26.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = 14.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(24.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = "НАСТРОЙКА СТАРТА",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.8.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = title,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    color = colors.textMuted,
                    lineHeight = 18.sp,
                )

                Spacer(modifier = Modifier.height(16.dp))

                // Chill Zone toggle (available on every track and playlist)
                ModeOptionRow(
                    title = "Chill Zone (без проигрыша)",
                    subtitle = "Промах сбрасывает комбо, но трек продолжается",
                    active = chillMode,
                    enabled = true,
                    badgeText = if (chillMode) "Вкл" else "Выкл",
                    onClick = { chillMode = !chillMode },
                )

                if (isPlaylist) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "ПОРЯДОК В ПЛЕЙЛИСТЕ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp,
                        color = colors.textLight,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PlaylistPlayOrder.entries.forEach { order ->
                            val active = playOrder == order
                            Surface(
                                onClick = { playOrder = order },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                color = if (active) colors.accentSoft else colors.surface,
                                border = BorderStroke(
                                    width = if (active) 1.5.dp else 1.dp,
                                    color = if (active) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = order.label,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (active) colors.accent else colors.textPrimary,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "По окончании треков запускается бесконечный марафон ∞",
                        fontSize = 11.sp,
                        color = colors.textMuted,
                    )
                } else if (!isEndlessTrack) {
                    Spacer(modifier = Modifier.height(8.dp))
                    ModeOptionRow(
                        title = "Старт в бесконечном режиме ∞",
                        subtitle = if (isCompleted) {
                            "Сразу круговой режим с ускорением после финиша"
                        } else {
                            "Откроется после первого прохождения трека"
                        },
                        active = startInEndless && isCompleted,
                        enabled = isCompleted,
                        badgeText = when {
                            !isCompleted -> "Закрыто"
                            startInEndless -> "∞ Вкл"
                            else -> "Выкл"
                        },
                        onClick = { if (isCompleted) startInEndless = !startInEndless },
                    )
                }

                if (!isPlaylist && isCustomAudio) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "СЛОЖНОСТЬ КАРТЫ",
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
                        customDifficulties.forEach { diff ->
                            val active = selectedDifficulty == diff
                            Surface(
                                onClick = { selectedDifficulty = diff },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                color = if (active) colors.accentSoft else colors.surface,
                                border = BorderStroke(
                                    width = if (active) 1.5.dp else 1.dp,
                                    color = if (active) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 9.dp, horizontal = 4.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = diff.label,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (active) colors.accent else colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "МОДИФИКАТОРЫ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp,
                        color = colors.textLight,
                    )
                    if (bonusPct > 0) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = colors.goldSoft,
                            border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.45f)),
                        ) {
                            Text(
                                text = "+$bonusPct% очков",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.gold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                modifierRows.forEachIndexed { rowIdx, rowMods ->
                    if (rowIdx > 0) Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowMods.forEach { mod ->
                            val active = mod in selectedModifiers
                            val isBonusMod = mod.scoreBonusPct > 0
                            val chipBg = when {
                                active && isBonusMod -> colors.goldSoft
                                active -> colors.accentSoft
                                else -> colors.surface
                            }
                            val chipBorder = when {
                                active && isBonusMod -> colors.gold
                                active -> colors.accent
                                else -> colors.hairline
                            }
                            val chipFg = when {
                                active && isBonusMod -> colors.gold
                                active -> colors.accent
                                else -> colors.textPrimary
                            }
                            Surface(
                                onClick = {
                                    val next = if (active) {
                                        selectedModifiers - mod
                                    } else {
                                        selectedModifiers + mod
                                    }
                                    selectedModifiers = next
                                    onModifiersChanged?.invoke(next)
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                color = chipBg,
                                border = BorderStroke(if (active) 1.5.dp else 1.dp, chipBorder),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 9.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = mod.shortLabel,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = chipFg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (isBonusMod) {
                                        Text(
                                            text = "+${mod.scoreBonusPct}%",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Black,
                                            color = if (active) colors.gold else colors.textLight,
                                            maxLines = 1,
                                            modifier = Modifier.padding(start = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (selectedModifiers.isEmpty()) {
                        "Без модификаторов — стандартные правила"
                    } else {
                        selectedModifiers.joinToString(" · ") { it.subtitle }
                    },
                    fontSize = 11.sp,
                    color = colors.textMuted,
                    lineHeight = 15.sp,
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = if (unlockedSpeed) "НАЧАЛЬНАЯ СКОРОСТЬ" else "НАЧАЛЬНАЯ СКОРОСТЬ (ПРОЙДИТЕ ТРЕК)",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.3.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(10.dp))

                listOf(topRow, bottomRow).forEachIndexed { rowIdx, rowPresets ->
                    if (rowIdx > 0) Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowPresets.forEach { preset ->
                            val isSelected = abs(selectedSpeed - preset) < 0.02f
                            val canSelect = unlockedSpeed || abs(preset - 1.0f) < 0.02f
                            Surface(
                                onClick = { if (unlockedSpeed) selectedSpeed = preset },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                color = when {
                                    isSelected -> colors.accentSoft
                                    canSelect -> colors.surface
                                    else -> colors.surface.copy(alpha = 0.50f)
                                },
                                border = BorderStroke(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = if (isSelected) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 10.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%.1f×", preset),
                                        style = TextStyle(
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                            color = when {
                                                isSelected -> colors.accent
                                                canSelect -> colors.textPrimary
                                                else -> colors.textLight
                                            },
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = {
                        val modCb = onStartWithModifiers
                        val diffCb = onStartWithDifficulty
                        when {
                            modCb != null -> modCb(
                                selectedSpeed,
                                startInEndless,
                                chillMode,
                                playOrder,
                                selectedDifficulty,
                                selectedModifiers,
                            )
                            diffCb != null -> diffCb(
                                selectedSpeed,
                                startInEndless,
                                chillMode,
                                playOrder,
                                selectedDifficulty,
                            )
                            else -> onStart(selectedSpeed, startInEndless, chillMode, playOrder)
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    val modeSuffix = buildString {
                        if (chillMode) append(" · Chill")
                        if (startInEndless && !isPlaylist && !isEndlessTrack) append(" · ∞")
                        if (bonusPct > 0) append(" · +$bonusPct%")
                    }
                    Text(
                        text = String.format(Locale.US, "Старт · %.1f×%s", selectedSpeed, modeSuffix),
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Text("Отмена", color = colors.textMuted, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ModeOptionRow(
    title: String,
    subtitle: String,
    active: Boolean,
    enabled: Boolean,
    badgeText: String,
    onClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        onClick = { if (enabled) onClick() },
        shape = RoundedCornerShape(14.dp),
        color = if (enabled) colors.surface else colors.surface.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, if (active && enabled) colors.accent else colors.hairline),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (enabled) colors.textPrimary else colors.textLight,
                )
                Text(
                    text = subtitle,
                    fontSize = 11.sp,
                    color = colors.textMuted,
                    lineHeight = 14.sp,
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = when {
                    !enabled -> colors.card
                    active -> colors.accentSoft
                    else -> colors.card
                },
                border = BorderStroke(
                    1.dp,
                    if (active && enabled) colors.accent.copy(alpha = 0.5f) else colors.hairline,
                ),
            ) {
                Text(
                    text = badgeText,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = when {
                        !enabled -> colors.textLight
                        active -> colors.accent
                        else -> colors.textMuted
                    },
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                )
            }
        }
    }
}
