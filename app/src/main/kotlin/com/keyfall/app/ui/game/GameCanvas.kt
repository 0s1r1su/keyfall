package com.keyfall.app.ui.game

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.Tile
import com.keyfall.app.game.TileState
import com.keyfall.app.ui.theme.KeyfallTheme
import kotlin.math.sin

@Composable
fun GameCanvas(
    engine: GameEngine,
    modifier: Modifier = Modifier,
) {
    val colors = KeyfallTheme.colors
    val density = LocalDensity.current

    val startTextPaint = remember(density, colors.tileText) {
        Paint().apply {
            isAntiAlias = true
            color = colors.tileText.toArgb()
            textAlign = Paint.Align.CENTER
            textSize = with(density) { 15.sp.toPx() }
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.14f
        }
    }
    val floatTextPaint = remember(density) {
        Paint().apply {
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            textSize = with(density) { 14.sp.toPx() }
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    }

    val slantPath = remember { Path() }
    val slantFillPath = remember { Path() }
    val slantSamples = remember { FloatArray(64) }

    var cachedFeverHeight by remember { mutableFloatStateOf(-1f) }
    var cachedFeverColor by remember { mutableStateOf(Color.Unspecified) }
    var cachedFeverBrush by remember { mutableStateOf<Brush?>(null) }

    val tileHighlightEndPx = with(density) { 26.dp.toPx() }
    val tileHighlightBrush = remember(tileHighlightEndPx, colors.tileHighlight) {
        Brush.verticalGradient(
            colors = listOf(colors.tileHighlight, Color.Transparent),
            startY = 0f,
            endY = tileHighlightEndPx,
        )
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(engine) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        event.changes.forEach { change ->
                            val nx = (change.position.x / w).coerceIn(0f, 0.999f)
                            val ny = (change.position.y / h).coerceIn(0f, 1f)
                            when {
                                change.pressed && !change.previousPressed -> {
                                    engine.onPointerDown(change.id.value, nx, ny)
                                    change.consume()
                                }
                                !change.pressed && change.previousPressed -> {
                                    engine.onPointerUp(change.id.value)
                                    change.consume()
                                }
                                change.pressed && change.previousPressed &&
                                    change.position != change.previousPosition -> {
                                    engine.onPointerMove(change.id.value, nx, ny)
                                    change.consume()
                                }
                            }
                        }
                    }
                }
            }
    ) {
        val tick = engine.frameTick
        val w = size.width
        val h = size.height
        val laneW = w / GameEngine.LANE_COUNT
        val shakeX = if (engine.screenShake > 0f) {
            sin(tick * 1.9f) * engine.screenShake * 10.dp.toPx()
        } else {
            0f
        }

        // 1. Subtle lane flashes
        for (lane in 0 until GameEngine.LANE_COUNT) {
            val alpha = engine.laneFlashAlpha[lane]
            if (alpha > 0.01f) {
                val flashColor = if (engine.laneFlashError[lane]) {
                    colors.error.copy(alpha = alpha * 0.26f)
                } else {
                    colors.accent.copy(alpha = alpha * (if (colors.isDark) 0.14f else 0.08f))
                }
                drawRect(
                    color = flashColor,
                    topLeft = Offset(lane * laneW + shakeX, 0f),
                    size = Size(laneW, h),
                )
            }
        }

        // 2. Crisp hairline lane dividers
        for (i in 1 until GameEngine.LANE_COUNT) {
            val x = i * laneW + shakeX
            drawLine(
                color = colors.hairline,
                start = Offset(x, 0f),
                end = Offset(x, h),
                strokeWidth = 1.dp.toPx(),
            )
        }

        // 3. Subtle sweet-spot guide line + Fever golden pulse glow (cached vertical gradient)
        val guideY = GameEngine.HIT_ZONE_Y * h
        val feverGlow = engine.feverIntensity
        if (feverGlow > 0.01f) {
            val pulseBoost = engine.feverPulse
            val feverBrush = if (cachedFeverBrush != null && cachedFeverHeight == h && cachedFeverColor == colors.gold) {
                cachedFeverBrush!!
            } else {
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, colors.gold),
                    startY = h * 0.55f,
                    endY = h,
                ).also {
                    cachedFeverHeight = h
                    cachedFeverColor = colors.gold
                    cachedFeverBrush = it
                }
            }
            drawRect(
                brush = feverBrush,
                topLeft = Offset(0f, h * 0.55f),
                size = Size(w, h * 0.45f),
                alpha = (feverGlow * (0.08f + 0.07f * pulseBoost)).coerceIn(0f, 1f),
            )
            drawLine(
                color = colors.gold.copy(alpha = feverGlow * (0.28f + 0.35f * pulseBoost)),
                start = Offset(0f, guideY),
                end = Offset(w, guideY),
                strokeWidth = (4.dp.toPx() + 6.dp.toPx() * pulseBoost),
            )
        }
        drawLine(
            color = if (feverGlow > 0.2f) {
                colors.gold.copy(alpha = 0.72f)
            } else {
                colors.hairline.copy(alpha = 0.7f)
            },
            start = Offset(0f, guideY),
            end = Offset(w, guideY),
            strokeWidth = if (feverGlow > 0.2f) 1.6.dp.toPx() else 1.dp.toPx(),
        )

        // 4. Wrong tap flash marker
        engine.wrongTapMarker?.let { marker ->
            val pad = 5.dp.toPx()
            val cr = 14.dp.toPx()
            drawRoundRect(
                color = colors.error.copy(alpha = marker.alpha * 0.85f),
                topLeft = Offset(marker.lane * laneW + pad + shakeX, marker.topY * h),
                size = Size(laneW - pad * 2, marker.height * h),
                cornerRadius = CornerRadius(cr, cr),
            )
        }

        // 5. Tiles
        val tilePadX = 5.dp.toPx()
        val tilePadY = 2.dp.toPx()
        val cornerPx = 14.dp.toPx()
        val maxHighlightH = 30.dp.toPx()

        for (i in engine.tiles.indices) {
            val tile = engine.tiles[i]
            val rawLeft = tile.lane * laneW + tilePadX + shakeX
            val rawTop = tile.topY * h + tilePadY
            val rawWidth = (laneW - tilePadX * 2).coerceAtLeast(12f)
            val rawHeight = (tile.height * h - tilePadY * 2).coerceAtLeast(12f)

            if (rawTop > h + 40f || rawTop + rawHeight < -40f) continue

            if (tile.isLong && tile.hasSlant) {
                val bottomYPx = rawTop + rawHeight
                val halfWidth = rawWidth * 0.5f
                val inset = halfWidth.coerceAtMost(rawHeight * 0.38f)
                val spanY = (rawHeight - inset * 2f).coerceAtLeast(1f)

                fillSlantPath(
                    target = slantPath,
                    tile = tile,
                    pStart = 0f,
                    pEnd = 1f,
                    w = w,
                    shakeX = shakeX,
                    bottomYPx = bottomYPx,
                    inset = inset,
                    spanY = spanY,
                    samples = slantSamples,
                )

                val ribbonStroke = Stroke(
                    width = rawWidth,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                )

                when (tile.state) {
                    TileState.HIT -> {
                        val anim = tile.hitAnim
                        val fade = (1f - anim).coerceIn(0f, 1f)
                        if (fade <= 0.01f) continue
                        val shrunkWidth = (rawWidth - anim * 12.dp.toPx()).coerceAtLeast(4f)
                        drawPath(
                            path = slantPath,
                            color = colors.tileLong.copy(alpha = fade * 0.24f),
                            style = Stroke(
                                width = shrunkWidth,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                    TileState.MISSED -> {
                        drawPath(
                            path = slantPath,
                            color = colors.error,
                            style = ribbonStroke,
                        )
                    }
                    TileState.ACTIVE, TileState.HOLDING -> {
                        val shadowOffsetPx = 4.dp.toPx()
                        withTransform({
                            translate(top = shadowOffsetPx)
                        }) {
                            drawPath(
                                path = slantPath,
                                color = colors.tileShadow,
                                style = ribbonStroke,
                            )
                        }

                        drawPath(
                            path = slantPath,
                            color = colors.tileLong,
                            style = ribbonStroke,
                        )

                        drawPath(
                            path = slantPath,
                            color = colors.tileHighlight.copy(alpha = 0.28f),
                            style = Stroke(
                                width = (rawWidth - 10.dp.toPx()).coerceAtLeast(4f),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )

                        val fillFrac = tile.holdProgress.coerceIn(0f, 1f)
                        if (fillFrac > 0.01f) {
                            val fillColor = if (engine.multiplier >= 3) colors.gold else colors.accent
                            fillSlantPath(
                                target = slantFillPath,
                                tile = tile,
                                pStart = 0f,
                                pEnd = fillFrac,
                                w = w,
                                shakeX = shakeX,
                                bottomYPx = bottomYPx,
                                inset = inset,
                                spanY = spanY,
                                samples = slantSamples,
                            )
                            drawPath(
                                path = slantFillPath,
                                color = fillColor,
                                style = ribbonStroke,
                            )
                        }

                        drawPath(
                            path = slantPath,
                            color = colors.tileStem,
                            style = Stroke(
                                width = 3.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )

                        val nodes = tile.sortedHoldPath
                        for (nIdx in nodes.indices) {
                            val node = nodes[nIdx]
                            if (node.progress in 0.02f..0.98f) {
                                val kx = tile.centerXAtProgress(node.progress) * w + shakeX
                                val ky = (bottomYPx - inset) - node.progress * spanY
                                drawCircle(
                                    color = colors.tileText.copy(alpha = 0.72f),
                                    radius = 4.5.dp.toPx(),
                                    center = Offset(kx, ky),
                                )
                            }
                        }

                        val indicatorP = if (tile.state == TileState.HOLDING) fillFrac else 0f
                        val ringX = tile.centerXAtProgress(indicatorP) * w + shakeX
                        val ringY = (bottomYPx - inset) - indicatorP * spanY
                        val dotColor = if (tile.state == TileState.HOLDING) {
                            Color.White
                        } else {
                            colors.tileText.copy(alpha = 0.88f)
                        }
                        drawCircle(
                            color = dotColor,
                            radius = 7.dp.toPx(),
                            center = Offset(ringX, ringY),
                        )
                        drawCircle(
                            color = dotColor.copy(alpha = 0.38f),
                            radius = 13.dp.toPx(),
                            center = Offset(ringX, ringY),
                            style = Stroke(width = 1.8.dp.toPx()),
                        )
                    }
                }
                continue
            }

            when (tile.state) {
                TileState.HIT -> {
                    val anim = tile.hitAnim
                    val fade = (1f - anim).coerceIn(0f, 1f)
                    if (fade <= 0.01f) continue
                    val shrink = anim * 6.dp.toPx()
                    drawRoundRect(
                        color = colors.tilePrimary.copy(alpha = fade * 0.24f),
                        topLeft = Offset(rawLeft + shrink, rawTop + shrink),
                        size = Size(
                            (rawWidth - shrink * 2).coerceAtLeast(4f),
                            (rawHeight - shrink * 2).coerceAtLeast(4f),
                        ),
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                    )
                }

                TileState.MISSED -> {
                    drawRoundRect(
                        color = colors.error,
                        topLeft = Offset(rawLeft, rawTop),
                        size = Size(rawWidth, rawHeight),
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                    )
                }

                TileState.ACTIVE, TileState.HOLDING -> {
                    val baseColor = when {
                        tile.isStartTile -> colors.tilePrimary
                        tile.isLong -> colors.tileLong
                        else -> colors.tilePrimary
                    }

                    // Soft drop shadow
                    drawRoundRect(
                        color = colors.tileShadow,
                        topLeft = Offset(rawLeft, rawTop + 4.dp.toPx()),
                        size = Size(rawWidth, rawHeight),
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                    )

                    // Tile body
                    drawRoundRect(
                        color = baseColor,
                        topLeft = Offset(rawLeft, rawTop),
                        size = Size(rawWidth, rawHeight),
                        cornerRadius = CornerRadius(cornerPx, cornerPx),
                    )

                    // Subtle top edge highlight for tactile depth (zero per-tile Brush allocation)
                    withTransform({
                        translate(top = rawTop)
                    }) {
                        drawRoundRect(
                            brush = tileHighlightBrush,
                            topLeft = Offset(rawLeft, 0f),
                            size = Size(rawWidth, rawHeight.coerceAtMost(maxHighlightH)),
                            cornerRadius = CornerRadius(cornerPx, cornerPx),
                        )
                    }

                    if (tile.isLong) {
                        val centerX = rawLeft + rawWidth * 0.5f
                        val anchorY = rawTop + rawHeight - 24.dp.toPx()
                        val topDotY = rawTop + 22.dp.toPx()

                        val fillFrac = tile.holdProgress.coerceIn(0f, 1f)
                        if (fillFrac > 0.01f) {
                            val fillH = rawHeight * fillFrac
                            val fillColor = if (engine.multiplier >= 3) colors.gold else colors.accent
                            drawRoundRect(
                                brush = Brush.verticalGradient(
                                    colors = listOf(fillColor, fillColor.copy(alpha = 0.80f)),
                                    startY = rawTop + rawHeight - fillH,
                                    endY = rawTop + rawHeight,
                                ),
                                topLeft = Offset(rawLeft, rawTop + rawHeight - fillH),
                                size = Size(rawWidth, fillH),
                                cornerRadius = CornerRadius(cornerPx, cornerPx),
                            )
                        }

                        drawLine(
                            color = colors.tileStem,
                            start = Offset(centerX, topDotY),
                            end = Offset(centerX, anchorY),
                            strokeWidth = 3.dp.toPx(),
                            cap = StrokeCap.Round,
                        )

                        val dotColor = if (tile.state == TileState.HOLDING) {
                            Color.White
                        } else {
                            colors.tileText.copy(alpha = 0.88f)
                        }
                        drawCircle(
                            color = dotColor,
                            radius = 7.dp.toPx(),
                            center = Offset(centerX, anchorY),
                        )
                        drawCircle(
                            color = dotColor.copy(alpha = 0.35f),
                            radius = 13.dp.toPx(),
                            center = Offset(centerX, anchorY),
                            style = Stroke(width = 1.8.dp.toPx()),
                        )
                    }

                    if (tile.isChord && !tile.isLong) {
                        val pipColor = if (engine.isFever) colors.gold else colors.accent
                        val cx = rawLeft + rawWidth * 0.5f
                        val cy = rawTop + rawHeight * 0.5f
                        val spread = 7.dp.toPx()
                        drawCircle(
                            color = pipColor,
                            radius = 3.6.dp.toPx(),
                            center = Offset(cx - spread, cy),
                        )
                        drawCircle(
                            color = pipColor,
                            radius = 3.6.dp.toPx(),
                            center = Offset(cx + spread, cy),
                        )
                    }

                    if (tile.isStartTile) {
                        drawContext.canvas.nativeCanvas.drawText(
                            "СТАРТ",
                            rawLeft + rawWidth * 0.5f,
                            rawTop + rawHeight * 0.54f,
                            startTextPaint,
                        )
                    }
                }
            }
        }

        // 6. Expanding ripples
        for (i in engine.ripples.indices) {
            val r = engine.ripples[i]
            val cx = (r.lane + 0.5f) * laneW + shakeX
            val cy = r.centerY * h
            val radius = (18.dp.toPx() + r.progress * laneW * 0.65f)
            val alpha = (1f - r.progress).coerceIn(0f, 1f)
            val color = when {
                r.isError -> colors.error
                r.isGold -> colors.gold
                r.isAccent -> colors.accent
                else -> colors.textPrimary
            }
            drawCircle(
                color = color.copy(alpha = alpha * 0.48f),
                radius = radius,
                center = Offset(cx, cy),
                style = Stroke(width = (2.5.dp.toPx() * (1f - r.progress * 0.5f)).coerceAtLeast(1f)),
            )
        }

        // 7. Minimalist particles (zero-allocation fixed pool)
        val pool = engine.particlePool
        for (i in pool.indices) {
            val p = pool[i]
            if (!p.active) continue
            val color = when {
                p.isGold -> colors.gold
                p.isAccent -> colors.accent
                else -> colors.textPrimary
            }
            drawCircle(
                color = color.copy(alpha = p.life.coerceIn(0f, 1f) * 0.82f),
                radius = p.radiusDp.dp.toPx() * (0.4f + 0.6f * p.life),
                center = Offset(p.x * w + shakeX, p.y * h),
            )
        }

        // 8. Floating score/combo labels
        for (i in engine.floatingLabels.indices) {
            val lbl = engine.floatingLabels[i]
            val alpha = (1f - lbl.progress).coerceIn(0f, 1f)
            val lblColor = when {
                lbl.isGold -> colors.gold
                lbl.isAccent -> colors.accent
                else -> colors.textPrimary
            }
            floatTextPaint.color = lblColor.copy(alpha = alpha).toArgb()
            drawContext.canvas.nativeCanvas.drawText(
                lbl.text,
                (lbl.lane + 0.5f) * laneW + shakeX,
                lbl.y * h,
                floatTextPaint,
            )
        }
    }
}

private fun fillSlantPath(
    target: Path,
    tile: Tile,
    pStart: Float,
    pEnd: Float,
    w: Float,
    shakeX: Float,
    bottomYPx: Float,
    inset: Float,
    spanY: Float,
    samples: FloatArray,
) {
    target.reset()
    val s = pStart.coerceIn(0f, 1f)
    val e = pEnd.coerceIn(s, 1f)
    val steps = 16
    var count = 0
    for (step in 0..steps) {
        if (count < samples.size) {
            samples[count++] = s + (e - s) * (step.toFloat() / steps)
        }
    }
    val nodes = tile.sortedHoldPath
    for (i in nodes.indices) {
        val nodeP = nodes[i].progress
        if (nodeP > s && nodeP < e && count < samples.size) {
            samples[count++] = nodeP
        }
    }
    // In-place insertion sort (zero allocations)
    for (i in 1 until count) {
        val key = samples[i]
        var j = i - 1
        while (j >= 0 && samples[j] > key) {
            samples[j + 1] = samples[j]
            j--
        }
        samples[j + 1] = key
    }

    if (count == 0) return
    val firstP = samples[0]
    target.moveTo(
        tile.centerXAtProgress(firstP) * w + shakeX,
        (bottomYPx - inset) - firstP * spanY,
    )
    var prevP = firstP
    for (idx in 1 until count) {
        val p = samples[idx]
        if (p - prevP > 1e-4f) {
            target.lineTo(
                tile.centerXAtProgress(p) * w + shakeX,
                (bottomYPx - inset) - p * spanY,
            )
            prevP = p
        }
    }
}
