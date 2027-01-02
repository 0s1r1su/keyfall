package com.keyfall.app.ui.home.overlays

import androidx.compose.animation.AnimatedVisibility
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
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.PracticeConfig
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.game.Track
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.format1f
import com.keyfall.app.util.format2f
import kotlin.math.abs
import kotlin.math.roundToInt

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
    track: Track? = null,
    onStartPractice: ((
        practiceConfig: PracticeConfig,
        speed: Float,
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
    var practiceExpanded by remember { mutableStateOf(false) }
    var practiceStartFrac by remember { mutableFloatStateOf(0f) }
    var practiceEndFrac by remember { mutableFloatStateOf(1f) }
    var practiceTempo by remember { mutableFloatStateOf(1.0f) }
    var practiceAutoPlay by remember { mutableStateOf(false) }
    val customDifficultyRows = remember {
        listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD, Difficulty.EXPERT).chunked(2)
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
                .widthIn(max = 460.dp)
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

                val densityPreview = remember(track, selectedDifficulty, selectedSpeed, isEndlessTrack, isPlaylist) {
                    if (isPlaylist || track == null) {
                        null
                    } else {
                        computeChartDensityPreview(
                            track = track,
                            selectedDifficulty = selectedDifficulty,
                            selectedSpeed = selectedSpeed,
                            isEndlessTrack = isEndlessTrack,
                        )
                    }
                }
                if (densityPreview != null && track != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    ChartDensityPreviewCard(
                        preview = densityPreview,
                        baseDifficultyLabel = track.difficulty.label,
                        selectedDifficultyLabel = selectedDifficulty.label,
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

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

                if (!isPlaylist && !isEndlessTrack) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = "СЛОЖНОСТЬ КАРТЫ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp,
                        color = colors.textLight,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    customDifficultyRows.forEachIndexed { rowIdx, rowDiffs ->
                        if (rowIdx > 0) Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            rowDiffs.forEach { diff ->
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
                                        modifier = Modifier.padding(vertical = 9.dp, horizontal = 6.dp),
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

                if (!isPlaylist && !isEndlessTrack) {
                    val dropPresetStart = remember(densityPreview) {
                        if (densityPreview != null) {
                            (((densityPreview.peakBinIndex.toFloat() / DENSITY_BINS) - 0.12f)
                                .coerceIn(0f, 0.70f) * 20f).roundToInt() / 20f
                        } else {
                            0.55f
                        }
                    }
                    val dropPresetEnd = remember(dropPresetStart) {
                        (dropPresetStart + 0.25f).coerceIn(dropPresetStart + 0.10f, 1.0f)
                    }
                    PracticeModeExpandableSection(
                        expanded = practiceExpanded,
                        onToggleExpand = { practiceExpanded = !practiceExpanded },
                        startFrac = practiceStartFrac,
                        endFrac = practiceEndFrac,
                        tempoMultiplier = practiceTempo,
                        autoPlay = practiceAutoPlay,
                        dropPresetStart = dropPresetStart,
                        dropPresetEnd = dropPresetEnd,
                        onSetRange = { a, b ->
                            val safeA = (a.coerceIn(0f, 0.90f) * 100f).roundToInt() / 100f
                            val safeB = (b.coerceIn((safeA + 0.10f).coerceAtMost(1f), 1f) * 100f).roundToInt() / 100f
                            practiceStartFrac = safeA
                            practiceEndFrac = safeB
                        },
                        onSelectTempo = { practiceTempo = it },
                        onToggleAutoPlay = { practiceAutoPlay = !practiceAutoPlay },
                        onLaunchPractice = if (onStartPractice != null) {
                            {
                                onStartPractice(
                                    PracticeConfig(
                                        startFrac = practiceStartFrac,
                                        endFrac = practiceEndFrac,
                                        audioTempoMultiplier = practiceTempo,
                                        autoPlay = practiceAutoPlay,
                                    ),
                                    selectedSpeed,
                                    selectedDifficulty,
                                    selectedModifiers,
                                )
                            }
                        } else {
                            null
                        },
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                }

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
                                        text = "${format1f(preset)}×",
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
                        text = "Старт · ${format1f(selectedSpeed)}×$modeSuffix",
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

private const val DENSITY_BINS = 28

private data class ChartDensityPreview(
    val bins: FloatArray,
    val avgNps: Float,
    val peakNps: Float,
    val durationSec: Float,
    val isEstimatedFromDifficulty: Boolean,
    val isEndless: Boolean,
    val peakBinIndex: Int,
)

private fun computeChartDensityPreview(
    track: Track,
    selectedDifficulty: Difficulty,
    selectedSpeed: Float,
    isEndlessTrack: Boolean,
): ChartDensityPreview? {
    val hitCounts = FloatArray(DENSITY_BINS)
    val intensity = FloatArray(DENSITY_BINS)
    var totalHits = 0f
    val rawDuration: Float
    val isEstimated: Boolean

    if (track.isCustomAudio && track.timedNotes.isNotEmpty()) {
        val notes = track.timedNotes
        val maxNoteEnd = notes.maxOf { it.timeSec + it.durationSec }
        rawDuration = maxOf(track.durationSec, maxNoteEnd, 1f)
        for (i in notes.indices) {
            val n = notes[i]
            val hits = if (n.isChord && n.chordLane >= 0) 2f else 1f
            totalHits += hits
            val startBin = ((n.timeSec / rawDuration) * DENSITY_BINS).toInt().coerceIn(0, DENSITY_BINS - 1)
            hitCounts[startBin] += hits
            intensity[startBin] += hits
            if (n.isLong && n.durationSec >= 0.38f) {
                val endBin = (((n.timeSec + n.durationSec) / rawDuration) * DENSITY_BINS)
                    .toInt()
                    .coerceIn(startBin, DENSITY_BINS - 1)
                for (b in (startBin + 1)..endBin) {
                    intensity[b] += 0.45f
                }
            }
        }
        isEstimated = selectedDifficulty != track.difficulty
    } else if (track.notes.isNotEmpty()) {
        val previewTrack = if (!isEndlessTrack && selectedDifficulty != track.difficulty) {
            track.copy(difficulty = selectedDifficulty)
        } else {
            track
        }
        val events = ChartGenerator.generateSynthChart(
            track = previewTrack,
            seed = track.id.hashCode().toLong(),
        )
        if (events.isEmpty()) return null

        var totalSpanY = 0f
        for (i in events.indices) {
            totalSpanY += (events[i].height + events[i].preGapY).coerceAtLeast(0.01f)
        }
        totalSpanY = totalSpanY.coerceAtLeast(1f)

        val eventTimes = FloatArray(events.size)
        val eventDurations = FloatArray(events.size)
        val eventSpeeds = FloatArray(events.size)
        var t = 0f
        var spanSoFar = 0f
        for (i in events.indices) {
            val ev = events[i]
            val lapProgress = (spanSoFar / totalSpanY).coerceIn(0f, 1f)
            val speed = SpeedProgression.computeSynthSpeed(
                baseSpeed = track.baseSpeed,
                maxSpeed = track.maxSpeed,
                speedStepPerLap = track.speedStepPerLap,
                startMultiplier = selectedSpeed,
                lap = 1,
                lapProgress = lapProgress,
            ).coerceAtLeast(0.15f)
            val span = (ev.height + ev.preGapY).coerceAtLeast(0.01f)
            val dt = span / speed
            eventTimes[i] = t
            eventDurations[i] = dt
            eventSpeeds[i] = speed
            t += dt
            spanSoFar += span
        }
        rawDuration = t.coerceAtLeast(1f)

        for (i in events.indices) {
            val ev = events[i]
            val startTime = eventTimes[i] + (ev.preGapY / eventSpeeds[i])
            val hits = if (ev.isChord) 2f else 1f
            totalHits += hits
            val startBin = ((startTime / rawDuration) * DENSITY_BINS).toInt().coerceIn(0, DENSITY_BINS - 1)
            hitCounts[startBin] += hits
            intensity[startBin] += hits

            if (ev.isLong) {
                val holdEndSec = (eventTimes[i] + eventDurations[i]).coerceAtMost(rawDuration)
                val endBin = ((holdEndSec / rawDuration) * DENSITY_BINS)
                    .toInt()
                    .coerceIn(startBin, DENSITY_BINS - 1)
                for (b in (startBin + 1)..endBin) {
                    intensity[b] += 0.45f
                }
            }
            for (acc in ev.accompanimentTaps) {
                val accTime = startTime + (ev.height * acc.offsetFractionFromBottom) / eventSpeeds[i]
                val accBin = ((accTime / rawDuration) * DENSITY_BINS).toInt().coerceIn(0, DENSITY_BINS - 1)
                hitCounts[accBin] += 1f
                intensity[accBin] += 1f
                totalHits += 1f
            }
        }
        isEstimated = false
    } else {
        return null
    }

    val binSec = (rawDuration / DENSITY_BINS).coerceAtLeast(0.1f)
    val avgNps = totalHits / rawDuration
    var peakNps = 0f
    if (binSec >= 1.5f || DENSITY_BINS < 2) {
        for (i in 0 until DENSITY_BINS) {
            val nps = hitCounts[i] / binSec
            if (nps > peakNps) peakNps = nps
        }
    } else {
        for (i in 0 until DENSITY_BINS - 1) {
            val nps = (hitCounts[i] + hitCounts[i + 1]) / (binSec * 2f)
            if (nps > peakNps) peakNps = nps
        }
    }

    val smoothed = FloatArray(DENSITY_BINS)
    var maxVal = 0f
    var peakIdx = 0
    for (i in 0 until DENSITY_BINS) {
        val left = if (i > 0) intensity[i - 1] else intensity[i] * 0.7f
        val right = if (i < DENSITY_BINS - 1) intensity[i + 1] else intensity[i] * 0.7f
        val v = left * 0.18f + intensity[i] * 0.64f + right * 0.18f
        smoothed[i] = v
        if (v > maxVal) {
            maxVal = v
            peakIdx = i
        }
    }
    if (maxVal > 0f) {
        for (i in 0 until DENSITY_BINS) {
            smoothed[i] = (smoothed[i] / maxVal).coerceIn(0f, 1f)
        }
    }

    return ChartDensityPreview(
        bins = smoothed,
        avgNps = avgNps,
        peakNps = maxOf(peakNps, avgNps),
        durationSec = rawDuration,
        isEstimatedFromDifficulty = isEstimated,
        isEndless = isEndlessTrack,
        peakBinIndex = peakIdx,
    )
}

@Composable
private fun ChartDensityPreviewCard(
    preview: ChartDensityPreview,
    baseDifficultyLabel: String,
    selectedDifficultyLabel: String,
) {
    val colors = KeyfallTheme.colors
    val curvePath = remember { Path() }
    val fillPath = remember { Path() }
    val durationLabel = if (preview.isEndless) {
        "∞ · ~${formatDurationSec(preview.durationSec)}"
    } else {
        formatDurationSec(preview.durationSec)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, colors.hairline),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "ПЛОТНОСТЬ ЧАРТА",
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp,
                    color = colors.textLight,
                )
                Text(
                    text = "${format1f(preview.avgNps)} / ${format1f(preview.peakNps)} NPS · $durationLabel",
                    style = TextStyle(
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = colors.textPrimary,
                    ),
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp),
            ) {
                val w = size.width
                val h = size.height
                val topPad = 4.dp.toPx()
                val bottomPad = 2.dp.toPx()
                val baselineY = h - bottomPad
                val usableH = (baselineY - topPad).coerceAtLeast(6f)
                val n = preview.bins.size
                val slotW = w / n

                // Guide lines
                drawLine(
                    color = colors.hairline.copy(alpha = 0.7f),
                    start = Offset(0f, baselineY),
                    end = Offset(w, baselineY),
                    strokeWidth = 1.dp.toPx(),
                )
                drawLine(
                    color = colors.hairline.copy(alpha = 0.45f),
                    start = Offset(0f, topPad + usableH * 0.5f),
                    end = Offset(w, topPad + usableH * 0.5f),
                    strokeWidth = 0.75.dp.toPx(),
                )

                // Density bars
                val barW = (slotW * 0.58f).coerceAtLeast(2f)
                val barOffset = (slotW - barW) * 0.5f
                val cr = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                for (i in 0 until n) {
                    val v = preview.bins[i]
                    val bh = (v * usableH).coerceAtLeast(1.5.dp.toPx())
                    val barColor = if (v >= 0.80f) colors.gold else colors.accent
                    drawRoundRect(
                        color = barColor.copy(alpha = 0.18f + v * 0.30f),
                        topLeft = Offset(i * slotW + barOffset, baselineY - bh),
                        size = Size(barW, bh),
                        cornerRadius = cr,
                    )
                }

                // Smooth sparkline curve + gradient fill
                curvePath.rewind()
                fillPath.rewind()
                val x0 = slotW * 0.5f
                val y0 = baselineY - preview.bins[0] * usableH
                curvePath.moveTo(x0, y0)
                fillPath.moveTo(x0, baselineY)
                fillPath.lineTo(x0, y0)
                for (i in 1 until n) {
                    val px = (i - 0.5f) * slotW
                    val py = baselineY - preview.bins[i - 1] * usableH
                    val cx = (i + 0.5f) * slotW
                    val cy = baselineY - preview.bins[i] * usableH
                    val midX = (px + cx) * 0.5f
                    curvePath.cubicTo(midX, py, midX, cy, cx, cy)
                    fillPath.cubicTo(midX, py, midX, cy, cx, cy)
                }
                fillPath.lineTo((n - 0.5f) * slotW, baselineY)
                fillPath.close()
                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            colors.accent.copy(alpha = 0.24f),
                            colors.accent.copy(alpha = 0.02f),
                        ),
                        startY = topPad,
                        endY = baselineY,
                    ),
                )
                drawPath(
                    path = curvePath,
                    color = colors.accent,
                    style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )

                // Peak marker dot
                val peakX = (preview.peakBinIndex + 0.5f) * slotW
                val peakY = baselineY - preview.bins[preview.peakBinIndex] * usableH
                drawCircle(
                    color = colors.surface,
                    radius = 4.2.dp.toPx(),
                    center = Offset(peakX, peakY),
                )
                drawCircle(
                    color = colors.gold,
                    radius = 2.7.dp.toPx(),
                    center = Offset(peakX, peakY),
                )
            }
            if (preview.isEstimatedFromDifficulty) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Показана база «$baseDifficultyLabel»; пересчёт для «$selectedDifficultyLabel» при старте",
                    fontSize = 10.sp,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun formatDurationSec(seconds: Float): String {
    val totalSec = seconds.roundToInt().coerceAtLeast(1)
    val min = totalSec / 60
    val sec = totalSec % 60
    val secStr = if (sec < 10) "0$sec" else "$sec"
    return "$min:$secStr"
}

@Composable
private fun PracticeModeExpandableSection(
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    startFrac: Float,
    endFrac: Float,
    tempoMultiplier: Float,
    autoPlay: Boolean,
    dropPresetStart: Float,
    dropPresetEnd: Float,
    onSetRange: (Float, Float) -> Unit,
    onSelectTempo: (Float) -> Unit,
    onToggleAutoPlay: () -> Unit,
    onLaunchPractice: (() -> Unit)?,
) {
    val colors = KeyfallTheme.colors
    val startPct = (startFrac * 100f).roundToInt()
    val endPct = (endFrac * 100f).roundToInt()
    val presets = remember(dropPresetStart, dropPresetEnd) {
        listOf(
            Triple("Весь", 0f, 1f),
            Triple("1-я пол.", 0f, 0.5f),
            Triple("Дроп/Пик", dropPresetStart, dropPresetEnd),
            Triple("Финал", 0.7f, 1f),
        )
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, if (expanded) colors.accent.copy(alpha = 0.55f) else colors.hairline),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "🎯 ТРЕНИРОВКА (A–B ПЕТЛЯ / ТЕМП / АВТО)",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.9.sp,
                    color = if (expanded) colors.accent else colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (expanded) "▴" else "▾",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (expanded) colors.accent else colors.textMuted,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                ) {
                    // Segment preview bar highlighting [A..B]
                    Canvas(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp),
                    ) {
                        val w = size.width
                        val h = size.height
                        val cr = CornerRadius(h * 0.5f, h * 0.5f)
                        drawRoundRect(
                            color = colors.hairline.copy(alpha = 0.85f),
                            size = Size(w, h),
                            cornerRadius = cr,
                        )
                        val aX = startFrac.coerceIn(0f, 1f) * w
                        val bX = endFrac.coerceIn(0f, 1f) * w
                        val segW = (bX - aX).coerceAtLeast(4f)
                        drawRoundRect(
                            color = colors.accent,
                            topLeft = Offset(aX, 0f),
                            size = Size(segW.coerceAtMost(w - aX), h),
                            cornerRadius = cr,
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Range presets
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        presets.forEach { (label, pStart, pEnd) ->
                            val isSelected = abs(startFrac - pStart) < 0.02f && abs(endFrac - pEnd) < 0.02f
                            Surface(
                                onClick = { onSetRange(pStart, pEnd) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) colors.accentSoft else colors.card,
                                border = BorderStroke(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = if (isSelected) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 7.dp, horizontal = 3.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = label,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) colors.accent else colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Fine-tuning +/-10% buttons for A and B
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PracticeBoundaryStepper(
                            label = "A · $startPct%",
                            canDecrement = startFrac > 0.001f,
                            canIncrement = startFrac + 0.10f <= endFrac - 0.099f,
                            onDecrement = { onSetRange((startFrac - 0.10f).coerceAtLeast(0f), endFrac) },
                            onIncrement = {
                                val nextA = (startFrac + 0.10f).coerceAtMost((endFrac - 0.10f).coerceAtLeast(0f))
                                onSetRange(nextA, endFrac)
                            },
                            modifier = Modifier.weight(1f),
                        )
                        PracticeBoundaryStepper(
                            label = "B · $endPct%",
                            canDecrement = endFrac - 0.10f >= startFrac + 0.099f,
                            canIncrement = endFrac < 0.999f,
                            onDecrement = {
                                val nextB = (endFrac - 0.10f).coerceAtLeast((startFrac + 0.10f).coerceAtMost(1f))
                                onSetRange(startFrac, nextB)
                            },
                            onIncrement = { onSetRange(startFrac, (endFrac + 0.10f).coerceAtMost(1f)) },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Audio tempo presets
                    Text(
                        text = "ТЕМП ТРЕНИРОВКИ",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.1.sp,
                        color = colors.textLight,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PracticeConfig.TEMPO_PRESETS.forEach { tempo ->
                            val isSelected = abs(tempoMultiplier - tempo) < 0.02f
                            val label = "${format2f(tempo).trimEnd('0').trimEnd('.')}×"
                            Surface(
                                onClick = { onSelectTempo(tempo) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                color = if (isSelected) colors.accentSoft else colors.card,
                                border = BorderStroke(
                                    width = if (isSelected) 1.5.dp else 1.dp,
                                    color = if (isSelected) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 7.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = label,
                                        style = TextStyle(
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                            color = if (isSelected) colors.accent else colors.textPrimary,
                                        ),
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Autoplay toggle
                    ModeOptionRow(
                        title = "👁 Автоплей",
                        subtitle = "Автоматически нажимает плитки и ведёт слайды",
                        active = autoPlay,
                        enabled = true,
                        badgeText = if (autoPlay) "Вкл" else "Выкл",
                        onClick = onToggleAutoPlay,
                    )

                    if (onLaunchPractice != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = onLaunchPractice,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = if (colors.accent.luminance() > 0.45f) Color(0xFF0A0F1A) else Color.White,
                            ),
                        ) {
                            val tempoLabel = "${format2f(tempoMultiplier).trimEnd('0').trimEnd('.')}×"
                            val autoSuffix = if (autoPlay) " · Авто" else ""
                            Text(
                                text = "Тренировка $startPct–$endPct% · $tempoLabel$autoSuffix",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PracticeBoundaryStepper(
    label: String,
    canDecrement: Boolean,
    canIncrement: Boolean,
    onDecrement: () -> Unit,
    onIncrement: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = KeyfallTheme.colors
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.hairline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = label,
                style = TextStyle(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                    color = colors.textPrimary,
                ),
                maxLines = 1,
            )
            Spacer(modifier = Modifier.height(5.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    onClick = { if (canDecrement) onDecrement() },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    color = if (canDecrement) colors.surface else colors.surface.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "−10%",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (canDecrement) colors.textPrimary else colors.textLight,
                            maxLines = 1,
                        )
                    }
                }
                Surface(
                    onClick = { if (canIncrement) onIncrement() },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(8.dp),
                    color = if (canIncrement) colors.surface else colors.surface.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Box(
                        modifier = Modifier.padding(vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "+10%",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (canIncrement) colors.textPrimary else colors.textLight,
                            maxLines = 1,
                        )
                    }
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
