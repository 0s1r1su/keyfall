package com.keyfall.app.ui.game

import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.Tile
import com.keyfall.app.game.TileState
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.sin

@Composable
fun GameCanvas(
    engine: GameEngine,
    modifier: Modifier = Modifier,
) {
    val colors = KeyfallTheme.colors
    val gameTheme = KeyfallTheme.gameTheme
    val isHoliday = gameTheme == GameTheme.WINTER_HOLIDAY
    val isAlbumTheme = gameTheme == GameTheme.ALBUM_ADAPTIVE
    val density = LocalDensity.current

    val albumArtPath = engine.track.albumArtPath
    val albumArtBitmap by produceState<ImageBitmap?>(initialValue = null, albumArtPath, isAlbumTheme) {
        value = if (isAlbumTheme && !albumArtPath.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                try {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 3 }
                    val bmp = BitmapFactory.decodeFile(albumArtPath, opts) ?: return@withContext null
                    bmp.asImageBitmap()
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            null
        }
    }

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
    val goldBadgePaint = remember(density, colors.isDark) {
        Paint().apply {
            isAntiAlias = true
            color = if (colors.isDark) 0xFF1A1200.toInt() else 0xFFFFFFFF.toInt()
            textAlign = Paint.Align.CENTER
            textSize = with(density) { 12.sp.toPx() }
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.08f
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

    var cachedReactiveHeight by remember { mutableFloatStateOf(-1f) }
    var cachedReactiveColor by remember { mutableStateOf(Color.Unspecified) }
    var cachedReactiveBrush by remember { mutableStateOf<Brush?>(null) }

    val tileHighlightEndPx = with(density) { 26.dp.toPx() }
    val tileHighlightBrush = remember(tileHighlightEndPx, colors.tileHighlight) {
        Brush.verticalGradient(
            colors = listOf(colors.tileHighlight, Color.Transparent),
            startY = 0f,
            endY = tileHighlightEndPx,
        )
    }

    val reactiveViolet = remember(colors.isDark, colors.accent, isAlbumTheme) {
        when {
            isAlbumTheme -> colors.gold
            colors.isDark -> Color(0xFF9C6BFF)
            else -> Color(0xFF6B4EFF)
        }
    }
    val reactiveCyan = remember(colors.isDark, colors.accent, isAlbumTheme) {
        when {
            isAlbumTheme -> colors.accent
            colors.isDark -> Color(0xFF38D9F5)
            else -> Color(0xFF0099CC)
        }
    }
    val holidayGarlandPalette = remember {
        arrayOf(
            Color(0xFFEF4444), // Red
            Color(0xFF22C55E), // Pine Green
            Color(0xFFFBBF24), // Gold
            Color(0xFF38BDF8), // Ice Blue
        )
    }
    val holidayFrostRim = remember(colors.isDark) {
        if (colors.isDark) Color(0xFFFFFFFF).copy(alpha = 0.55f) else Color(0xFFBAE6FD).copy(alpha = 0.85f)
    }
    val giftRibbonRed = remember { Color(0xFFE11D48) }
    val giftRibbonGold = remember { Color(0xFFFBBF24) }
    val goldBorder = remember { Color(0xFFFFF3C4) }

    // Outer Box captures raw screen touch coordinates so dynamic highway tilt never shifts thumb hitboxes
    Box(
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
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val _tick = engine.frameTick
                transformOrigin = TransformOrigin(0.5f, GameEngine.HIT_ZONE_Y)
                cameraDistance = 16f * this.density
                rotationZ = engine.effects.highwayTiltDeg
                rotationX = engine.effects.highwayPitchDeg
                translationX = engine.cameraShakeOffsetXDp * this.density
                translationY = engine.cameraShakeOffsetYDp * this.density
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

        val eff = engine.effects
        val bass = eff.fftBass
        val mid = eff.fftMid
        val high = eff.fftHigh
        val drop = eff.dropIntensity
        val bgPulse = eff.reactiveBgPulse
        val colorMix = eff.reactiveColorMix
        val particleScale = eff.reactiveParticleScale

        // -1. Blurred & darkened album art backdrop when ALBUM_ADAPTIVE is active and cover art exists
        val artBmp = albumArtBitmap
        if (isAlbumTheme && artBmp != null && w > 1f && h > 1f) {
            drawImage(
                image = artBmp,
                dstSize = IntSize(w.toInt(), h.toInt()),
                alpha = if (colors.isDark) 0.44f else 0.25f,
                filterQuality = FilterQuality.Medium,
            )
            drawRect(
                color = colors.bg.copy(alpha = if (colors.isDark) 0.54f else 0.68f),
                topLeft = Offset.Zero,
                size = Size(w, h),
            )
        }

        // Dynamic FFT-driven color shift (low=base/gold, mid=violet, high=cyan)
        val midHighTint = lerp(reactiveViolet, reactiveCyan, high.coerceIn(0f, 1f))
        val reactiveBase = lerp(colors.accent, midHighTint, colorMix * 0.85f)
        val reactiveAccent = if (drop > 0.15f) lerp(reactiveBase, colors.gold, drop * 0.65f) else reactiveBase

        // 0. Audio-reactive background pulse & spectral lane aura
        if (bgPulse > 0.015f) {
            val bgTint = lerp(reactiveAccent, colors.gold, drop * 0.5f)
            if (cachedReactiveBrush == null || cachedReactiveHeight != h || cachedReactiveColor != bgTint) {
                cachedReactiveHeight = h
                cachedReactiveColor = bgTint
                cachedReactiveBrush = Brush.verticalGradient(
                    colors = listOf(bgTint.copy(alpha = 0.25f), Color.Transparent, bgTint.copy(alpha = 0.45f)),
                    startY = 0f,
                    endY = h,
                )
            }
            drawRect(
                brush = cachedReactiveBrush!!,
                topLeft = Offset.Zero,
                size = Size(w, h),
                alpha = (bgPulse * (if (colors.isDark) 0.55f else 0.32f)).coerceIn(0f, 1f),
            )

            // Subtle per-lane spectral energy bars along the bottom horizon
            val barMaxH = 38.dp.toPx() * (0.4f + bgPulse * 0.85f)
            for (lane in 0 until GameEngine.LANE_COUNT) {
                val bandLevel = when (lane) {
                    0 -> bass
                    1 -> (bass * 0.55f + mid * 0.45f)
                    2 -> (mid * 0.60f + high * 0.40f)
                    else -> high
                }
                val barH = (bandLevel * barMaxH).coerceAtLeast(0f)
                if (barH > 1.5f) {
                    drawRect(
                        color = reactiveAccent.copy(alpha = (0.14f + bandLevel * 0.24f).coerceIn(0f, 0.5f)),
                        topLeft = Offset(lane * laneW + 4.dp.toPx() + shakeX, h - barH),
                        size = Size(laneW - 8.dp.toPx(), barH),
                    )
                }
            }
        }

        // 1. Subtle lane flashes
        for (lane in 0 until GameEngine.LANE_COUNT) {
            val alpha = engine.laneFlashAlpha[lane]
            if (alpha > 0.01f) {
                val flashColor = if (engine.laneFlashError[lane]) {
                    colors.error.copy(alpha = alpha * 0.26f)
                } else {
                    reactiveAccent.copy(alpha = alpha * (if (colors.isDark) 0.16f else 0.10f))
                }
                drawRect(
                    color = flashColor,
                    topLeft = Offset(lane * laneW + shakeX, 0f),
                    size = Size(laneW, h),
                )
            }
        }

        // 2. Crisp hairline lane dividers (pulse subtly with mid/high frequencies)
        val dividerColor = if (mid > 0.05f || drop > 0.05f) {
            lerp(colors.hairline, reactiveAccent, (mid * 0.45f + drop * 0.35f).coerceIn(0f, 0.8f))
        } else {
            colors.hairline
        }
        val dividerStroke = (1f + mid * 0.7f + drop * 0.8f).dp.toPx()
        for (i in 1 until GameEngine.LANE_COUNT) {
            val x = i * laneW + shakeX
            drawLine(
                color = dividerColor,
                start = Offset(x, 0f),
                end = Offset(x, h),
                strokeWidth = dividerStroke,
            )
        }

        // 2b. Winter Holiday: Audio-reactive parallax snowfall & twinkling edge/top garlands
        if (isHoliday) {
            val snowPool = eff.snowPool
            val snowWhite = if (colors.isDark) Color(0xFFF0F9FF) else Color(0xFFFFFFFF)
            for (sIdx in snowPool.indices) {
                val flake = snowPool[sIdx]
                val rPx = flake.radiusDp.dp.toPx() * (1f + bass * 0.25f)
                val sx = flake.x * w + shakeX * 0.35f
                val sy = flake.y * h
                val a = (flake.alpha + drop * 0.16f).coerceIn(0f, 0.92f)
                if (flake.parallaxLayer >= 2) {
                    drawCircle(
                        color = snowWhite.copy(alpha = a * 0.22f),
                        radius = rPx * 1.85f,
                        center = Offset(sx, sy),
                    )
                }
                drawCircle(
                    color = snowWhite.copy(alpha = a),
                    radius = rPx,
                    center = Offset(sx, sy),
                )
            }

            // Festive side-edge garlands (vertical lights pulsing to beat/spectrum)
            val bulbCountEdge = 12
            val marginX = 5.dp.toPx()
            val wireColor = colors.hairline.copy(alpha = 0.65f)
            drawLine(
                color = wireColor,
                start = Offset(marginX, 0f),
                end = Offset(marginX, h),
                strokeWidth = 1.2.dp.toPx(),
            )
            drawLine(
                color = wireColor,
                start = Offset(w - marginX, 0f),
                end = Offset(w - marginX, h),
                strokeWidth = 1.2.dp.toPx(),
            )
            val beatTime = tick * 0.08f
            for (b in 0 until bulbCountEdge) {
                val by = ((b + 0.5f) / bulbCountEdge) * h
                val bulbColorLeft = holidayGarlandPalette[b and 3]
                val bulbColorRight = holidayGarlandPalette[(b + 2) and 3]
                val pulseL = 0.45f + 0.55f * abs(sin(beatTime + b * 0.9f)) * (0.5f + bass * 0.6f + drop * 0.4f)
                val pulseR = 0.45f + 0.55f * abs(sin(beatTime + b * 0.9f + 1.5f)) * (0.5f + high * 0.5f + mid * 0.4f + drop * 0.3f)
                val radL = (2.6f + pulseL * 1.6f).dp.toPx()
                val radR = (2.6f + pulseR * 1.6f).dp.toPx()
                drawCircle(
                    color = bulbColorLeft.copy(alpha = (0.18f * pulseL).coerceIn(0f, 0.45f)),
                    radius = radL * 2.3f,
                    center = Offset(marginX, by),
                )
                drawCircle(
                    color = bulbColorLeft.copy(alpha = pulseL.coerceIn(0.35f, 0.95f)),
                    radius = radL,
                    center = Offset(marginX, by),
                )
                drawCircle(
                    color = bulbColorRight.copy(alpha = (0.18f * pulseR).coerceIn(0f, 0.45f)),
                    radius = radR * 2.3f,
                    center = Offset(w - marginX, by),
                )
                drawCircle(
                    color = bulbColorRight.copy(alpha = pulseR.coerceIn(0.35f, 0.95f)),
                    radius = radR,
                    center = Offset(w - marginX, by),
                )
            }

            // Festive top-edge garland row
            val topBulbs = 10
            val topYBase = 6.dp.toPx()
            for (b in 0 until topBulbs) {
                val tx = ((b + 0.5f) / topBulbs) * w
                val sag = sin((b.toFloat() / (topBulbs - 1)) * 3.14159f) * 8.dp.toPx()
                val ty = topYBase + sag
                val tc = holidayGarlandPalette[(b + 1) and 3]
                val p = 0.45f + 0.55f * abs(sin(beatTime * 1.15f + b * 0.7f))
                drawCircle(
                    color = tc.copy(alpha = p * 0.25f),
                    radius = 5.5.dp.toPx(),
                    center = Offset(tx, ty),
                )
                drawCircle(
                    color = tc.copy(alpha = p.coerceIn(0.4f, 0.95f)),
                    radius = 2.6.dp.toPx(),
                    center = Offset(tx, ty),
                )
            }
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
            color = when {
                feverGlow > 0.2f -> colors.gold.copy(alpha = 0.72f)
                high > 0.15f || drop > 0.10f -> lerp(colors.hairline, reactiveAccent, (high * 0.65f + drop * 0.55f).coerceIn(0f, 0.9f))
                else -> colors.hairline.copy(alpha = 0.7f)
            },
            start = Offset(0f, guideY),
            end = Offset(w, guideY),
            strokeWidth = if (feverGlow > 0.2f || drop > 0.2f) (1.6f + high * 1.4f).dp.toPx() else (1f + high * 0.9f).dp.toPx(),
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
                            val fillColor = if (tile.isGold || engine.multiplier >= 3) colors.gold else colors.accent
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
                    val isGoldTile = tile.isGold && !tile.isStartTile
                    val baseColor = when {
                        isGoldTile -> colors.gold
                        tile.isStartTile && isHoliday -> giftRibbonRed.copy(alpha = 0.94f)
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

                    if (isGoldTile) {
                        drawRoundRect(
                            color = goldBorder.copy(alpha = 0.85f),
                            topLeft = Offset(rawLeft + 2.dp.toPx(), rawTop + 2.dp.toPx()),
                            size = Size((rawWidth - 4.dp.toPx()).coerceAtLeast(4f), (rawHeight - 4.dp.toPx()).coerceAtLeast(4f)),
                            cornerRadius = CornerRadius((cornerPx - 2.dp.toPx()).coerceAtLeast(4f), (cornerPx - 2.dp.toPx()).coerceAtLeast(4f)),
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    } else if (isHoliday && !tile.isStartTile) {
                        // Frosted ice rim + subtle crystalline sheen
                        drawRoundRect(
                            color = holidayFrostRim,
                            topLeft = Offset(rawLeft + 1.5.dp.toPx(), rawTop + 1.5.dp.toPx()),
                            size = Size((rawWidth - 3.dp.toPx()).coerceAtLeast(4f), (rawHeight - 3.dp.toPx()).coerceAtLeast(4f)),
                            cornerRadius = CornerRadius((cornerPx - 1.5.dp.toPx()).coerceAtLeast(4f), (cornerPx - 1.5.dp.toPx()).coerceAtLeast(4f)),
                            style = Stroke(width = 1.6.dp.toPx()),
                        )
                        drawLine(
                            color = Color.White.copy(alpha = 0.45f),
                            start = Offset(rawLeft + 10.dp.toPx(), rawTop + 6.dp.toPx()),
                            end = Offset(rawLeft + 22.dp.toPx(), rawTop + 16.dp.toPx()),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }

                    if (tile.isLong) {
                        val centerX = rawLeft + rawWidth * 0.5f
                        val anchorY = rawTop + rawHeight - 24.dp.toPx()
                        val topDotY = rawTop + 22.dp.toPx()

                        val fillFrac = tile.holdProgress.coerceIn(0f, 1f)
                        if (fillFrac > 0.01f) {
                            val fillH = rawHeight * fillFrac
                            val fillColor = when {
                                isGoldTile -> goldBorder
                                isHoliday -> Color(0xFF38BDF8)
                                engine.multiplier >= 3 -> colors.gold
                                else -> colors.accent
                            }
                            drawRoundRect(
                                color = fillColor.copy(alpha = 0.88f),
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

                    if (isGoldTile && !tile.isLong && !tile.isStartTile) {
                        drawContext.canvas.nativeCanvas.drawText(
                            "★ ×2",
                            rawLeft + rawWidth * 0.5f,
                            rawTop + rawHeight * 0.54f,
                            goldBadgePaint,
                        )
                    }

                    if (tile.isStartTile) {
                        if (isHoliday) {
                            // Gift box ribbons & bow on START tile
                            val cx = rawLeft + rawWidth * 0.5f
                            val cy = rawTop + rawHeight * 0.5f
                            val ribbonW = 10.dp.toPx()
                            drawRect(
                                color = giftRibbonGold.copy(alpha = 0.88f),
                                topLeft = Offset(cx - ribbonW * 0.5f, rawTop),
                                size = Size(ribbonW, rawHeight),
                            )
                            drawRect(
                                color = giftRibbonGold.copy(alpha = 0.88f),
                                topLeft = Offset(rawLeft, cy - ribbonW * 0.45f),
                                size = Size(rawWidth, ribbonW * 0.9f),
                            )
                            // Bow loops at top center
                            drawCircle(
                                color = giftRibbonGold,
                                radius = 6.dp.toPx(),
                                center = Offset(cx - 6.dp.toPx(), rawTop + 5.dp.toPx()),
                                style = Stroke(width = 2.5.dp.toPx()),
                            )
                            drawCircle(
                                color = giftRibbonGold,
                                radius = 6.dp.toPx(),
                                center = Offset(cx + 6.dp.toPx(), rawTop + 5.dp.toPx()),
                                style = Stroke(width = 2.5.dp.toPx()),
                            )
                            drawRoundRect(
                                color = colors.buttonBg.copy(alpha = 0.88f),
                                topLeft = Offset(rawLeft + 8.dp.toPx(), cy - 13.dp.toPx()),
                                size = Size((rawWidth - 16.dp.toPx()).coerceAtLeast(16f), 26.dp.toPx()),
                                cornerRadius = CornerRadius(8.dp.toPx(), 8.dp.toPx()),
                            )
                        }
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

        // 7. Minimalist particles & Holiday confetti/sparklers (zero-allocation fixed pool, scaled by FFT)
        val pool = engine.particlePool
        for (i in pool.indices) {
            val p = pool[i]
            if (!p.active) continue
            val color = when {
                p.isGold -> colors.gold
                isHoliday && p.colorKind == 2 -> holidayGarlandPalette[i and 3]
                p.isAccent -> reactiveAccent
                else -> lerp(colors.textPrimary, reactiveAccent, colorMix * 0.45f)
            }
            drawCircle(
                color = color.copy(alpha = p.life.coerceIn(0f, 1f) * 0.88f),
                radius = p.radiusDp.dp.toPx() * (0.4f + 0.6f * p.life) * particleScale,
                center = Offset(p.x * w + shakeX, p.y * h),
            )
        }

        // 8. Floating score/combo labels
        for (i in engine.floatingLabels.indices) {
            val lbl = engine.floatingLabels[i]
            val alpha = (1f - lbl.progress).coerceIn(0f, 1f)
            val lblColor = when {
                lbl.isGold -> colors.gold
                lbl.isAccent -> reactiveAccent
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
