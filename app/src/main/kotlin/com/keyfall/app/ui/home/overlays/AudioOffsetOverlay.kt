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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.ui.theme.KeyfallTheme
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun AudioOffsetOverlay(
    currentOffsetMs: Int,
    onChangeOffset: (Int) -> Unit,
    onPlayTick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    var testActive by remember { mutableStateOf(false) }
    var beatPhase by remember { mutableFloatStateOf(0f) }
    val latestOffsetMs by rememberUpdatedState(currentOffsetMs)

    // 100 BPM calibration metronome (600 ms period): audio ticks at phase == 0,
    // visual dot crosses center line shifted by currentOffsetMs!
    LaunchedEffect(testActive) {
        if (!testActive) {
            beatPhase = 0f
            return@LaunchedEffect
        }
        val periodSec = 0.60f
        var elapsed = 0f
        var lastBeatIndex = -1
        var lastNanos = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastNanos = now
            elapsed += dt

            val beatIndex = (elapsed / periodSec).toInt()
            if (beatIndex != lastBeatIndex) {
                lastBeatIndex = beatIndex
                onPlayTick()
            }
            // Shift visual indicator by offset so user aligns sound in BT headphones with center line
            val visualElapsed = elapsed - (latestOffsetMs / 1000f)
            val mod = ((visualElapsed % periodSec) + periodSec) % periodSec
            beatPhase = mod / periodSec
        }
    }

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
            Column(modifier = Modifier.padding(24.dp)) {
                Text(
                    text = "КАЛИБРОВКА ЗВУКА",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.8.sp,
                    color = colors.textLight,
                )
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
                    text = "Увеличь значение (+), если звук в наушниках немного отстаёт от плиток.",
                    fontSize = 12.sp,
                    color = colors.textMuted,
                    lineHeight = 17.sp,
                )

                Spacer(modifier = Modifier.height(14.dp))

                Slider(
                    value = currentOffsetMs.toFloat(),
                    onValueChange = { raw ->
                        val snapped = (raw / 5f).roundToInt() * 5
                        onChangeOffset(snapped.coerceIn(-150, 150))
                    },
                    valueRange = -150f..150f,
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
                    listOf(0 to "Динамик (0)", 80 to "BT (+80)", 135 to "BT+ (+135)").forEach { (preset, label) ->
                        val active = currentOffsetMs == preset
                        Surface(
                            onClick = { onChangeOffset(preset) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) colors.accentSoft else colors.surface,
                            border = BorderStroke(1.dp, if (active) colors.accent else colors.hairline),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (active) colors.accent else colors.textMuted,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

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
                        // Center target line
                        drawLine(
                            color = colors.accent,
                            start = Offset(cx, 8.dp.toPx()),
                            end = Offset(cx, size.height - 8.dp.toPx()),
                            strokeWidth = 2.5.dp.toPx(),
                        )
                        if (testActive) {
                            // Sweeping dot crosses center exactly when beatPhase == 0 (or 1)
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

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = { testActive = !testActive },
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
