package com.keyfall.app.ui.home.overlays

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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.audio.AudioOutputProfile
import com.keyfall.app.audio.CalibrationAnalyzer
import com.keyfall.app.audio.CalibrationResult
import com.keyfall.app.ui.AudioOffsetLimits
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.nanoTime
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private enum class CalibrationPhase {
    IDLE,
    FLASH,
    READY_CLICK,
    CLICK,
    DONE,
}

private const val CALIBRATION_PERIOD_SEC = 0.60f
private const val CALIBRATION_PERIOD_NS = 600_000_000L
private const val CALIBRATION_TAPS_PER_PHASE = 8

private fun contrastingOnColor(bg: androidx.compose.ui.graphics.Color): androidx.compose.ui.graphics.Color {
    val lum = 0.2126f * bg.red + 0.7152f * bg.green + 0.0722f * bg.blue
    return if (lum > 0.52f) androidx.compose.ui.graphics.Color(0xFF141418) else androidx.compose.ui.graphics.Color.White
}

@Composable
fun AudioOffsetOverlay(
    currentOffsetMs: Int,
    onChangeOffset: (Int) -> Unit,
    onPlayTick: () -> Unit,
    onDismiss: () -> Unit,
    activeOutputProfile: AudioOutputProfile = AudioOutputProfile.SPEAKER,
) {
    val colors = KeyfallTheme.colors
    var testActive by remember { mutableStateOf(false) }
    var beatPhase by remember { mutableFloatStateOf(0f) }
    var wizardPhase by remember { mutableStateOf(CalibrationPhase.IDLE) }
    var wizardBeatFlash by remember { mutableFloatStateOf(0f) }
    var wizardPhaseStartNs by remember { mutableLongStateOf(0L) }
    var wizardTapCount by remember { mutableIntStateOf(0) }
    val flashErrors = remember { FloatArray(CALIBRATION_TAPS_PER_PHASE) }
    val clickErrors = remember { FloatArray(CALIBRATION_TAPS_PER_PHASE) }
    var calibrationResult by remember { mutableStateOf<CalibrationResult?>(null) }

    val latestOffsetMs by rememberUpdatedState(currentOffsetMs)
    val latestOnPlayTick by rememberUpdatedState(onPlayTick)
    val latestOnChangeOffset by rememberUpdatedState(onChangeOffset)

    val presets = remember {
        listOf(
            0 to "Динамик (0)",
            30 to "LE Audio (+30)",
            120 to "BT A2DP (+120)",
        )
    }

    // 100 BPM calibration metronome (600 ms period): audio ticks at phase == 0,
    // visual dot crosses center line shifted by currentOffsetMs.
    LaunchedEffect(testActive) {
        if (!testActive) {
            beatPhase = 0f
            return@LaunchedEffect
        }
        var elapsed = 0f
        var lastBeatIndex = -1
        var lastNanos = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastNanos = now
            elapsed += dt

            val beatIndex = (elapsed / CALIBRATION_PERIOD_SEC).toInt()
            if (beatIndex != lastBeatIndex) {
                lastBeatIndex = beatIndex
                latestOnPlayTick()
            }
            val visualElapsed = elapsed - (latestOffsetMs / 1000f)
            val mod = ((visualElapsed % CALIBRATION_PERIOD_SEC) + CALIBRATION_PERIOD_SEC) % CALIBRATION_PERIOD_SEC
            beatPhase = mod / CALIBRATION_PERIOD_SEC
        }
    }

    // Paired calibration wizard clock (visual-only flash phase -> short pause -> audio-only click phase).
    LaunchedEffect(wizardPhase) {
        if (wizardPhase == CalibrationPhase.READY_CLICK) {
            wizardBeatFlash = 0f
            kotlinx.coroutines.delay(1400L)
            wizardTapCount = 0
            wizardPhase = CalibrationPhase.CLICK
            return@LaunchedEffect
        }
        if (wizardPhase != CalibrationPhase.FLASH && wizardPhase != CalibrationPhase.CLICK) {
            wizardBeatFlash = 0f
            return@LaunchedEffect
        }
        val startNs = nanoTime()
        wizardPhaseStartNs = startNs
        var lastBeatIdx = -1
        while (true) {
            withFrameNanos { }
            val elapsedNs = (nanoTime() - startNs).coerceAtLeast(0L)
            val beatIdx = (elapsedNs / CALIBRATION_PERIOD_NS).toInt()
            val posInBeat = (elapsedNs % CALIBRATION_PERIOD_NS).toFloat() / CALIBRATION_PERIOD_NS.toFloat()

            if (beatIdx != lastBeatIdx) {
                lastBeatIdx = beatIdx
                if (wizardPhase == CalibrationPhase.CLICK) {
                    latestOnPlayTick()
                }
            }

            // Sharp decay flash strictly during the visual phase so audio phase has zero visual clue.
            wizardBeatFlash = if (wizardPhase == CalibrationPhase.FLASH) {
                (1f - posInBeat / 0.24f).coerceIn(0f, 1f)
            } else {
                0f
            }
        }
    }

    val recordWizardTap = {
        val phase = wizardPhase
        if ((phase == CalibrationPhase.FLASH || phase == CalibrationPhase.CLICK) && wizardPhaseStartNs > 0L) {
            val elapsedNs = nanoTime() - wizardPhaseStartNs
            if (elapsedNs >= (CALIBRATION_PERIOD_NS * 0.45).toLong()) {
                val nearestBeat = (elapsedNs.toDouble() / CALIBRATION_PERIOD_NS.toDouble()).roundToLong()
                val errMs = ((elapsedNs - nearestBeat * CALIBRATION_PERIOD_NS) / 1_000_000.0)
                    .toFloat()
                    .coerceIn(-300f, 300f)
                val idx = wizardTapCount
                if (idx < CALIBRATION_TAPS_PER_PHASE) {
                    if (phase == CalibrationPhase.FLASH) {
                        flashErrors[idx] = errMs
                        val nextCount = idx + 1
                        if (nextCount >= CALIBRATION_TAPS_PER_PHASE) {
                            wizardTapCount = 0
                            wizardPhase = CalibrationPhase.READY_CLICK
                        } else {
                            wizardTapCount = nextCount
                        }
                    } else {
                        clickErrors[idx] = errMs
                        val nextCount = idx + 1
                        if (nextCount >= CALIBRATION_TAPS_PER_PHASE) {
                            val result = CalibrationAnalyzer.analyze(
                                flashTapErrorsMs = flashErrors.copyOf(),
                                clickTapErrorsMs = clickErrors.copyOf(),
                            )
                            val clamped = result.audioOffsetMs.coerceIn(
                                AudioOffsetLimits.MIN_AUDIO_OFFSET_MS,
                                AudioOffsetLimits.MAX_AUDIO_OFFSET_MS,
                            )
                            calibrationResult = result.copy(audioOffsetMs = clamped)
                            latestOnChangeOffset(clamped)
                            wizardTapCount = 0
                            wizardPhase = CalibrationPhase.DONE
                        } else {
                            wizardTapCount = nextCount
                        }
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    testActive = false
                    wizardPhase = CalibrationPhase.IDLE
                    onDismiss()
                },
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "КАЛИБРОВКА ЗВУКА",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.8.sp,
                        color = colors.textLight,
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentSoft,
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.4f)),
                    ) {
                        Text(
                            text = activeOutputProfile.label,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.accent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Задержка Bluetooth",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                    )
                    Text(
                        text = if (currentOffsetMs > 0) "+${currentOffsetMs} мс" else "${currentOffsetMs} мс",
                        style = TextStyle(
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Black,
                            fontFeatureSettings = "tnum",
                            color = colors.accent,
                        ),
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Увеличь значение (+), если звук в наушниках немного отстаёт от плиток. Профиль сохраняется отдельно для каждого устройства.",
                    fontSize = 12.sp,
                    color = colors.textMuted,
                    lineHeight = 17.sp,
                )

                Spacer(modifier = Modifier.height(12.dp))

                Slider(
                    value = currentOffsetMs.toFloat().coerceIn(
                        AudioOffsetLimits.MIN_AUDIO_OFFSET_MS.toFloat(),
                        AudioOffsetLimits.MAX_AUDIO_OFFSET_MS.toFloat(),
                    ),
                    onValueChange = { raw ->
                        val snapped = (raw / 5f).roundToInt() * 5
                        onChangeOffset(
                            snapped.coerceIn(
                                AudioOffsetLimits.MIN_AUDIO_OFFSET_MS,
                                AudioOffsetLimits.MAX_AUDIO_OFFSET_MS,
                            )
                        )
                    },
                    valueRange = AudioOffsetLimits.MIN_AUDIO_OFFSET_MS.toFloat()..AudioOffsetLimits.MAX_AUDIO_OFFSET_MS.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = colors.accent,
                        activeTrackColor = colors.accent,
                        inactiveTrackColor = colors.hairline,
                    ),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    presets.forEach { (preset, label) ->
                        val active = currentOffsetMs == preset
                        Surface(
                            onClick = { onChangeOffset(preset) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) colors.accentSoft else colors.surface,
                            border = BorderStroke(1.dp, if (active) colors.accent else colors.hairline),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 3.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (active) colors.accent else colors.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Visual beat sync strip
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.surface,
                    border = BorderStroke(1.dp, colors.hairline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val cy = size.height * 0.5f
                        val cx = size.width * 0.5f
                        drawLine(
                            color = colors.hairline,
                            start = Offset(18.dp.toPx(), cy),
                            end = Offset(size.width - 18.dp.toPx(), cy),
                            strokeWidth = 2.dp.toPx(),
                        )
                        drawLine(
                            color = colors.accent,
                            start = Offset(cx, 8.dp.toPx()),
                            end = Offset(cx, size.height - 8.dp.toPx()),
                            strokeWidth = 2.5.dp.toPx(),
                        )
                        if (wizardPhase == CalibrationPhase.FLASH && wizardBeatFlash > 0.02f) {
                            drawCircle(
                                color = colors.gold.copy(alpha = wizardBeatFlash * 0.35f),
                                radius = (12.dp.toPx() + wizardBeatFlash * 16.dp.toPx()),
                                center = Offset(cx, cy),
                            )
                            drawCircle(
                                color = colors.gold.copy(alpha = wizardBeatFlash.coerceIn(0.25f, 1f)),
                                radius = 10.dp.toPx(),
                                center = Offset(cx, cy),
                            )
                        } else if (testActive) {
                            val signed = if (beatPhase <= 0.5f) beatPhase else beatPhase - 1f
                            val dotX = cx + signed * (size.width * 0.85f)
                            val nearCenter = abs(signed) < 0.08f
                            drawCircle(
                                color = if (nearCenter) colors.gold else colors.textPrimary,
                                radius = if (nearCenter) 9.dp.toPx() else 6.dp.toPx(),
                                center = Offset(dotX, cy),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Compact paired calibration wizard (6 visual flash taps -> 6 audio click taps)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.surface,
                    border = BorderStroke(
                        1.dp,
                        if (wizardPhase == CalibrationPhase.FLASH || wizardPhase == CalibrationPhase.CLICK) {
                            colors.accent.copy(alpha = 0.5f)
                        } else {
                            colors.hairline
                        },
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "ПАРНЫЙ МАСТЕР КАЛИБРОВКИ",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.2.sp,
                                color = colors.textLight,
                            )
                            if (wizardPhase == CalibrationPhase.FLASH || wizardPhase == CalibrationPhase.CLICK) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (dot in 0 until CALIBRATION_TAPS_PER_PHASE) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (dot < wizardTapCount) colors.accent else colors.hairline
                                                )
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        when (wizardPhase) {
                            CalibrationPhase.IDLE -> {
                                Text(
                                    text = "Точный замер: 8 тапов под вспышку, пауза, затем 8 тапов под звук.",
                                    fontSize = 11.sp,
                                    color = colors.textMuted,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = {
                                        testActive = false
                                        calibrationResult = null
                                        wizardTapCount = 0
                                        wizardPhase = CalibrationPhase.FLASH
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(40.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                                ) {
                                    Text(
                                        text = "Запустить мастер калибровки",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.accent,
                                    )
                                }
                            }
                            CalibrationPhase.FLASH -> {
                                Text(
                                    text = "Шаг 1/2 · Тап под вспышку ($wizardTapCount/$CALIBRATION_TAPS_PER_PHASE)",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.textPrimary,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = recordWizardTap,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.gold,
                                        contentColor = contrastingOnColor(colors.gold),
                                    ),
                                ) {
                                    Text("ТАП", fontWeight = FontWeight.Black, fontSize = 15.sp, letterSpacing = 1.5.sp)
                                }
                            }
                            CalibrationPhase.READY_CLICK -> {
                                Text(
                                    text = "Приготовьтесь: сейчас начнётся звук…",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.accent,
                                    modifier = Modifier.padding(vertical = 12.dp),
                                )
                            }
                            CalibrationPhase.CLICK -> {
                                Text(
                                    text = "Шаг 2/2 · Тап под звук ($wizardTapCount/$CALIBRATION_TAPS_PER_PHASE)",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.textPrimary,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Button(
                                    onClick = recordWizardTap,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = colors.accent,
                                        contentColor = contrastingOnColor(colors.accent),
                                    ),
                                ) {
                                    Text("ТАП", fontWeight = FontWeight.Black, fontSize = 15.sp, letterSpacing = 1.5.sp)
                                }
                            }
                            CalibrationPhase.DONE -> {
                                val res = calibrationResult
                                val resText = if (res != null) {
                                    val sign = if (res.audioOffsetMs > 0) "+" else ""
                                    "Применено: ${sign}${res.audioOffsetMs} мс · разброс ±${res.spreadMs.roundToInt()} мс"
                                } else {
                                    "Калибровка завершена"
                                }
                                Text(
                                    text = resText,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.ok,
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = {
                                        testActive = false
                                        calibrationResult = null
                                        wizardTapCount = 0
                                        wizardPhase = CalibrationPhase.FLASH
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(38.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, colors.hairline),
                                ) {
                                    Text(
                                        text = "Повторить замер",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.textPrimary,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            if (!testActive) {
                                wizardPhase = CalibrationPhase.IDLE
                            }
                            testActive = !testActive
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, if (testActive) colors.accent else colors.hairline),
                    ) {
                        Text(
                            text = if (testActive) "■ Стоп тест" else "♪ Тест бита",
                            color = if (testActive) colors.accent else colors.textPrimary,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    Button(
                        onClick = {
                            testActive = false
                            wizardPhase = CalibrationPhase.IDLE
                            onDismiss()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.buttonBg,
                            contentColor = colors.buttonFg,
                        ),
                    ) {
                        Text("Готово", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
