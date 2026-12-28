package com.keyfall.app.ui.game

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.PlatformAlbumArt
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.Tile
import com.keyfall.app.game.TileState
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.LocalAppFontFamily
import com.keyfall.app.util.ioDispatcher
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.sin

private const val HOLIDAY_EDGE_BULBS = 12
private const val HOLIDAY_TOP_BULBS = 10
private const val STROKE_BUCKETS = 16
private const val PI_F = 3.1415927f

private class QuantizedTintCache {
    var lastKey: Int = -1
    var lastFilter: ColorFilter? = null

    fun filterFor(color: Color): ColorFilter {
        val r5 = (color.red.coerceIn(0f, 1f) * 31f).toInt()
        val g5 = (color.green.coerceIn(0f, 1f) * 31f).toInt()
        val b5 = (color.blue.coerceIn(0f, 1f) * 31f).toInt()
        val key = (r5 shl 10) or (g5 shl 5) or b5
        val existing = lastFilter
        if (existing != null && key == lastKey) return existing
        val quantized = Color(
            red = r5 / 31f,
            green = g5 / 31f,
            blue = b5 / 31f,
            alpha = 1f,
        )
        return ColorFilter.tint(quantized, BlendMode.Modulate).also {
            lastKey = key
            lastFilter = it
        }
    }
}

@Composable
fun GameCanvas(
    engine: GameEngine,
    modifier: Modifier = Modifier,
) {
    val colors = KeyfallTheme.colors
    val gameTheme = KeyfallTheme.gameTheme
    val isHoliday = gameTheme == GameTheme.WINTER_HOLIDAY
    val isAlbumTheme = gameTheme == GameTheme.ALBUM_ADAPTIVE
    val textMeasurer = rememberTextMeasurer()

    val albumArtPath = engine.track.albumArtPath
    val albumArtBitmap by produceState<ImageBitmap?>(initialValue = null, albumArtPath, isAlbumTheme) {
        value = if (isAlbumTheme && !albumArtPath.isNullOrBlank()) {
            withContext(ioDispatcher) {
                try {
                    PlatformAlbumArt.decodeBlurredBackdrop(albumArtPath)
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            null
        }
    }

    val appFontFamily = LocalAppFontFamily.current
    val startTextStyle = remember(colors.tileText, appFontFamily) {
        TextStyle(
            color = colors.tileText,
            fontFamily = appFontFamily,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 2.1.sp,
        )
    }
    val startTextLayout = remember(textMeasurer, startTextStyle) {
        textMeasurer.measure(text = "СТАРТ", style = startTextStyle, maxLines = 1)
    }
    val goldBadgeColor = remember(colors.isDark) {
        if (colors.isDark) Color(0xFF1A1200) else Color.White
    }
    val goldBadgeStyle = remember(goldBadgeColor, appFontFamily) {
        TextStyle(
            color = goldBadgeColor,
            fontFamily = appFontFamily,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.96.sp,
        )
    }
    val goldBadgeLayout = remember(textMeasurer, goldBadgeStyle) {
        textMeasurer.measure(text = "★ ×2", style = goldBadgeStyle, maxLines = 1)
    }
    val floatTextStyle = remember(appFontFamily) {
        TextStyle(
            color = Color.White,
            fontFamily = appFontFamily,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
        )
    }
    val floatingLabelCache = remember(textMeasurer, floatTextStyle) {
        HashMap<String, TextLayoutResult>(64)
    }

    val slantPath = remember { Path() }
    val slantFillPath = remember { Path() }
    val slantSamples = remember { FloatArray(64) }
    val reactiveTintCache = remember { QuantizedTintCache() }

    val reactiveViolet = remember(colors.isDark, isAlbumTheme, colors.gold) {
        when {
            isAlbumTheme -> colors.gold
            colors.isDark -> Color(0xFF9C6BFF)
            else -> Color(0xFF6B4EFF)
        }
    }
    val reactiveCyan = remember(colors.isDark, isAlbumTheme, colors.accent) {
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
    val holidaySnowWhite = remember(colors.isDark) {
        if (colors.isDark) Color(0xFFF0F9FF) else Color(0xFFFFFFFF)
    }
    val giftRibbonRed = remember { Color(0xFFE11D48) }
    val giftRibbonGold = remember { Color(0xFFFBBF24) }
    val holidayLongFill = remember { Color(0xFF38BDF8) }
    val goldBorder = remember { Color(0xFFFFF3C4) }
    val ribbonHighlightColor = remember(colors.tileHighlight) { colors.tileHighlight.copy(alpha = 0.28f) }
    val whiteHalfAlpha = remember { Color.White.copy(alpha = 0.45f) }
    val subtleGuideColor = remember(colors.hairline) { colors.hairline.copy(alpha = 0.7f) }
    val goldGuideColor = remember(colors.gold) { colors.gold.copy(alpha = 0.72f) }
    val goldBorderAlpha = remember(goldBorder) { goldBorder.copy(alpha = 0.85f) }
    val giftRibbonGoldAlpha = remember(giftRibbonGold) { giftRibbonGold.copy(alpha = 0.88f) }
    val giftRibbonRedAlpha = remember(giftRibbonRed) { giftRibbonRed.copy(alpha = 0.94f) }
    val giftBadgeBg = remember(colors.buttonBg) { colors.buttonBg.copy(alpha = 0.88f) }
    val nodeTextColor = remember(colors.tileText) { colors.tileText.copy(alpha = 0.72f) }
    val idleDotColor = remember(colors.tileText) { colors.tileText.copy(alpha = 0.88f) }
    val idleRingColor = remember(idleDotColor) { idleDotColor.copy(alpha = 0.35f) }
    val idleSlantRingColor = remember(idleDotColor) { idleDotColor.copy(alpha = 0.38f) }
    val activeRingColor = remember { Color.White.copy(alpha = 0.35f) }
    val activeSlantRingColor = remember { Color.White.copy(alpha = 0.38f) }
    val wireColor = remember(colors.hairline) { colors.hairline.copy(alpha = 0.65f) }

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
        Spacer(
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
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val laneW = w / GameEngine.LANE_COUNT
                    val tilePadX = 5.dp.toPx()
                    val tilePadY = 2.dp.toPx()
                    val cornerPx = 14.dp.toPx()
                    val maxHighlightH = 30.dp.toPx()
                    val rawWidth = (laneW - tilePadX * 2).coerceAtLeast(12f)
                    val halfWidth = rawWidth * 0.5f
                    val shadowOffsetPx = 4.dp.toPx()
                    val shakeMaxPx = 10.dp.toPx()
                    val barPadX = 4.dp.toPx()
                    val barW = (laneW - 8.dp.toPx()).coerceAtLeast(1f)
                    val barMaxBase = 38.dp.toPx()
                    val guideY = GameEngine.HIT_ZONE_Y * h
                    val dp1 = 1.dp.toPx()
                    val dp1_5 = 1.5.dp.toPx()
                    val dp2 = 2.dp.toPx()
                    val dp3 = 3.dp.toPx()
                    val dp3_5 = 3.5.dp.toPx()
                    val dp3_6 = 3.6.dp.toPx()
                    val dp4 = 4.dp.toPx()
                    val dp4_5 = 4.5.dp.toPx()
                    val dp5 = 5.dp.toPx()
                    val dp6 = 6.dp.toPx()
                    val dp7 = 7.dp.toPx()
                    val dp8 = 8.dp.toPx()
                    val dp9 = 9.dp.toPx()
                    val dp10 = 10.dp.toPx()
                    val dp12 = 12.dp.toPx()
                    val dp13 = 13.dp.toPx()
                    val dp16 = 16.dp.toPx()
                    val dp18 = 18.dp.toPx()
                    val dp22 = 22.dp.toPx()
                    val dp24 = 24.dp.toPx()
                    val dp26 = 26.dp.toPx()
                    val topGlowRad = 5.5.dp.toPx()
                    val topBulbRad = 2.6.dp.toPx()
                    val wireMarginX = 5.dp.toPx()
                    val wireStrokeW = 1.2.dp.toPx()
                    val edgeSagAmp = 8.dp.toPx()
                    val topYBase = 6.dp.toPx()
                    val dstIntSize = IntSize(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1))
                    val fullSize = Size(w, h)
                    val feverTopLeft = Offset(0f, h * 0.55f)
                    val feverSize = Size(w, h * 0.45f)
                    val tileCornerRadius = CornerRadius(cornerPx, cornerPx)
                    val goldInnerCr = CornerRadius((cornerPx - dp2).coerceAtLeast(4f), (cornerPx - dp2).coerceAtLeast(4f))
                    val frostInnerCr = CornerRadius((cornerPx - dp1_5).coerceAtLeast(4f), (cornerPx - dp1_5).coerceAtLeast(4f))
                    val giftBadgeCr = CornerRadius(dp8, dp8)

                    val dividerXs = FloatArray(GameEngine.LANE_COUNT - 1) { idx -> (idx + 1) * laneW }
                    val edgeBulbYs = FloatArray(HOLIDAY_EDGE_BULBS) { b -> ((b + 0.5f) / HOLIDAY_EDGE_BULBS) * h }
                    val topBulbXs = FloatArray(HOLIDAY_TOP_BULBS) { b -> ((b + 0.5f) / HOLIDAY_TOP_BULBS) * w }
                    val topBulbYs = FloatArray(HOLIDAY_TOP_BULBS) { b ->
                        topYBase + sin((b.toFloat() / (HOLIDAY_TOP_BULBS - 1)) * PI_F) * edgeSagAmp
                    }

                    val whiteReactiveBrush = Brush.verticalGradient(
                        colors = listOf(Color(1f, 1f, 1f, 0.25f), Color.Transparent, Color(1f, 1f, 1f, 0.45f)),
                        startY = 0f,
                        endY = h,
                    )
                    val tileHighlightBrush = Brush.verticalGradient(
                        colors = listOf(colors.tileHighlight, Color.Transparent),
                        startY = 0f,
                        endY = dp26,
                    )
                    val feverBrush = Brush.verticalGradient(
                        colors = listOf(Color.Transparent, colors.gold),
                        startY = h * 0.55f,
                        endY = h,
                    )

                    val ribbonStroke = Stroke(
                        width = rawWidth,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val highlightRibbonStroke = Stroke(
                        width = (rawWidth - dp10).coerceAtLeast(4f),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val stemStroke = Stroke(
                        width = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val holdRingStroke = Stroke(width = 1.8.dp.toPx())
                    val goldBorderStroke = Stroke(width = dp2)
                    val frostRimStroke = Stroke(width = 1.6.dp.toPx())
                    val giftBowStroke = Stroke(width = 2.5.dp.toPx())

                    val shrunkRibbonStrokes = Array(STROKE_BUCKETS + 1) { idx ->
                        val anim = idx.toFloat() / STROKE_BUCKETS
                        Stroke(
                            width = (rawWidth - anim * dp12).coerceAtLeast(4f),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )
                    }
                    val rippleStrokes = Array(STROKE_BUCKETS + 1) { idx ->
                        val progress = idx.toFloat() / STROKE_BUCKETS
                        Stroke(width = (2.5.dp.toPx() * (1f - progress * 0.5f)).coerceAtLeast(1f))
                    }
                    val artBmp = albumArtBitmap
                    val artSrcOffset: IntOffset
                    val artSrcSize: IntSize
                    if (artBmp != null && artBmp.width > 0 && artBmp.height > 0 && w > 1f && h > 1f) {
                        val bw = artBmp.width.toFloat()
                        val bh = artBmp.height.toFloat()
                        val bmpAspect = bw / bh
                        val dstAspect = w / h
                        if (bmpAspect > dstAspect) {
                            val cropW = (bh * dstAspect).toInt().coerceIn(1, artBmp.width)
                            artSrcOffset = IntOffset((artBmp.width - cropW) / 2, 0)
                            artSrcSize = IntSize(cropW, artBmp.height)
                        } else {
                            val cropH = (bw / dstAspect).toInt().coerceIn(1, artBmp.height)
                            artSrcOffset = IntOffset(0, (artBmp.height - cropH) / 2)
                            artSrcSize = IntSize(artBmp.width, cropH)
                        }
                    } else {
                        artSrcOffset = IntOffset.Zero
                        artSrcSize = IntSize(1, 1)
                    }
                    val artAlpha = if (colors.isDark) 0.22f else 0.13f
                    val artScrimColor = colors.bg.copy(alpha = if (colors.isDark) 0.72f else 0.82f)
                    val orbRadius = (maxOf(w, h) * 0.62f).coerceAtLeast(1f)
                    val topLeftOrbBrush = Brush.radialGradient(
                        colors = listOf(colors.accent.copy(alpha = 0.20f), Color.Transparent),
                        center = Offset.Zero,
                        radius = orbRadius,
                    )
                    val bottomRightOrbBrush = Brush.radialGradient(
                        colors = listOf(colors.gold.copy(alpha = 0.16f), Color.Transparent),
                        center = Offset(w, h),
                        radius = orbRadius,
                    )
                    val buildupH = 68.dp.toPx()
                    val buildupTopY = (guideY - buildupH).coerceAtLeast(0f)
                    val buildupTopLeft = Offset(0f, buildupTopY)
                    val buildupSize = Size(w, (guideY - buildupTopY).coerceAtLeast(1f))
                    val buildupBrush = Brush.verticalGradient(
                        colors = listOf(Color.Transparent, colors.gold.copy(alpha = 0.24f), colors.gold.copy(alpha = 0.42f)),
                        startY = buildupTopY,
                        endY = guideY,
                    )
                    val mistHeight = (h * 0.28f).coerceAtLeast(1f)
                    val mistSize = Size(w, mistHeight)
                    val mistBrush = Brush.verticalGradient(
                        colors = listOf(colors.bg, colors.bg.copy(alpha = 0.82f), Color.Transparent),
                        startY = 0f,
                        endY = mistHeight,
                    )
                    val bgPulseScale = if (colors.isDark) 0.55f else 0.32f
                    val laneFlashScale = if (colors.isDark) 0.16f else 0.10f

                    onDrawBehind {
                        val tick = engine.frameTick
                        val shakeX = if (engine.screenShake > 0f) {
                            sin(tick * 1.9f) * engine.screenShake * shakeMaxPx
                        } else {
                            0f
                        }

                        val eff = engine.effects
                        val bass = eff.fftBass
                        val mid = eff.fftMid
                        val high = eff.fftHigh
                        val drop = eff.dropIntensity
                        val buildup = eff.buildupIntensity
                        val bgPulse = eff.reactiveBgPulse
                        val colorMix = eff.reactiveColorMix
                        val particleScale = eff.reactiveParticleScale
                        val isDropRush = engine.isDropRush

                        // -1. Center-cropped blurred album art + ambient corner orbs + highway scrim
                        if (isAlbumTheme && artBmp != null && w > 1f && h > 1f) {
                            drawImage(
                                image = artBmp,
                                srcOffset = artSrcOffset,
                                srcSize = artSrcSize,
                                dstOffset = IntOffset.Zero,
                                dstSize = dstIntSize,
                                alpha = artAlpha,
                                filterQuality = FilterQuality.High,
                            )
                            val orbAlpha = (0.72f + bgPulse * 0.28f).coerceIn(0.6f, 1f)
                            drawRect(
                                brush = topLeftOrbBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = orbAlpha,
                            )
                            drawRect(
                                brush = bottomRightOrbBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = orbAlpha,
                            )
                            drawRect(
                                color = artScrimColor,
                                topLeft = Offset.Zero,
                                size = fullSize,
                            )
                        }

                        // Dynamic FFT-driven color shift (low=base/gold, mid=violet, high=cyan)
                        val midHighTint = lerp(reactiveViolet, reactiveCyan, high.coerceIn(0f, 1f))
                        val reactiveBase = lerp(colors.accent, midHighTint, colorMix * 0.85f)
                        val reactiveAccent = if (drop > 0.15f) lerp(reactiveBase, colors.gold, drop * 0.65f) else reactiveBase

                        // 0. Audio-reactive background pulse & spectral lane aura (cached brush + modulated color filter)
                        if (bgPulse > 0.015f) {
                            val bgTint = lerp(reactiveAccent, colors.gold, drop * 0.5f)
                            drawRect(
                                brush = whiteReactiveBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = (bgPulse * bgPulseScale).coerceIn(0f, 1f),
                                colorFilter = reactiveTintCache.filterFor(bgTint),
                            )

                            // Subtle per-lane spectral energy bars along the bottom horizon
                            val barMaxH = barMaxBase * (0.4f + bgPulse * 0.85f)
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
                                        topLeft = Offset(lane * laneW + barPadX + shakeX, h - barH),
                                        size = Size(barW, barH),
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
                                    reactiveAccent.copy(alpha = alpha * laneFlashScale)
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
                        val dividerStroke = (1f + mid * 0.7f + drop * 0.8f) * dp1
                        for (i in dividerXs.indices) {
                            val x = dividerXs[i] + shakeX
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
                            for (sIdx in snowPool.indices) {
                                val flake = snowPool[sIdx]
                                val rPx = flake.radiusDp * dp1 * (1f + bass * 0.25f)
                                val sx = flake.x * w + shakeX * 0.35f
                                val sy = flake.y * h
                                val a = (flake.alpha + drop * 0.16f).coerceIn(0f, 0.92f)
                                if (flake.parallaxLayer >= 2) {
                                    drawCircle(
                                        color = holidaySnowWhite.copy(alpha = a * 0.22f),
                                        radius = rPx * 1.85f,
                                        center = Offset(sx, sy),
                                    )
                                }
                                drawCircle(
                                    color = holidaySnowWhite.copy(alpha = a),
                                    radius = rPx,
                                    center = Offset(sx, sy),
                                )
                            }

                            drawLine(
                                color = wireColor,
                                start = Offset(wireMarginX, 0f),
                                end = Offset(wireMarginX, h),
                                strokeWidth = wireStrokeW,
                            )
                            drawLine(
                                color = wireColor,
                                start = Offset(w - wireMarginX, 0f),
                                end = Offset(w - wireMarginX, h),
                                strokeWidth = wireStrokeW,
                            )
                            val beatTime = tick * 0.08f
                            for (b in 0 until HOLIDAY_EDGE_BULBS) {
                                val by = edgeBulbYs[b]
                                val bulbColorLeft = holidayGarlandPalette[b and 3]
                                val bulbColorRight = holidayGarlandPalette[(b + 2) and 3]
                                val pulseL = 0.45f + 0.55f * abs(sin(beatTime + b * 0.9f)) * (0.5f + bass * 0.6f + drop * 0.4f)
                                val pulseR = 0.45f + 0.55f * abs(sin(beatTime + b * 0.9f + 1.5f)) * (0.5f + high * 0.5f + mid * 0.4f + drop * 0.3f)
                                val radL = (2.6f + pulseL * 1.6f) * dp1
                                val radR = (2.6f + pulseR * 1.6f) * dp1
                                drawCircle(
                                    color = bulbColorLeft.copy(alpha = (0.18f * pulseL).coerceIn(0f, 0.45f)),
                                    radius = radL * 2.3f,
                                    center = Offset(wireMarginX, by),
                                )
                                drawCircle(
                                    color = bulbColorLeft.copy(alpha = pulseL.coerceIn(0.35f, 0.95f)),
                                    radius = radL,
                                    center = Offset(wireMarginX, by),
                                )
                                drawCircle(
                                    color = bulbColorRight.copy(alpha = (0.18f * pulseR).coerceIn(0f, 0.45f)),
                                    radius = radR * 2.3f,
                                    center = Offset(w - wireMarginX, by),
                                )
                                drawCircle(
                                    color = bulbColorRight.copy(alpha = pulseR.coerceIn(0.35f, 0.95f)),
                                    radius = radR,
                                    center = Offset(w - wireMarginX, by),
                                )
                            }

                            for (b in 0 until HOLIDAY_TOP_BULBS) {
                                val tx = topBulbXs[b]
                                val ty = topBulbYs[b]
                                val tc = holidayGarlandPalette[(b + 1) and 3]
                                val p = 0.45f + 0.55f * abs(sin(beatTime * 1.15f + b * 0.7f))
                                drawCircle(
                                    color = tc.copy(alpha = p * 0.25f),
                                    radius = topGlowRad,
                                    center = Offset(tx, ty),
                                )
                                drawCircle(
                                    color = tc.copy(alpha = p.coerceIn(0.4f, 0.95f)),
                                    radius = topBulbRad,
                                    center = Offset(tx, ty),
                                )
                            }
                        }

                        // 2c. DROP RUSH / high-drop vertical border energy rails (zero allocation)
                        if (drop > 0.20f || isDropRush) {
                            val railEnergy = (if (isDropRush) 0.58f else 0.26f) + bass * 0.32f + drop * 0.42f
                            val railColor = if (isDropRush) {
                                lerp(colors.gold, reactiveAccent, (0.25f + high * 0.30f).coerceIn(0f, 0.55f))
                            } else {
                                reactiveAccent
                            }
                            val glowAlpha = (railEnergy * 0.34f).coerceIn(0f, 0.52f)
                            val coreAlpha = (railEnergy * 0.90f).coerceIn(0f, 0.98f)
                            val glowStroke = dp10 * (0.85f + bass * 0.30f + drop * 0.20f)
                            val coreStroke = dp3_5 * (0.90f + bass * 0.20f + drop * 0.15f)
                            drawLine(
                                color = railColor.copy(alpha = glowAlpha),
                                start = Offset(0f, 0f),
                                end = Offset(0f, h),
                                strokeWidth = glowStroke,
                            )
                            drawLine(
                                color = railColor.copy(alpha = coreAlpha),
                                start = Offset(0f, 0f),
                                end = Offset(0f, h),
                                strokeWidth = coreStroke,
                            )
                            drawLine(
                                color = railColor.copy(alpha = glowAlpha),
                                start = Offset(w, 0f),
                                end = Offset(w, h),
                                strokeWidth = glowStroke,
                            )
                            drawLine(
                                color = railColor.copy(alpha = coreAlpha),
                                start = Offset(w, 0f),
                                end = Offset(w, h),
                                strokeWidth = coreStroke,
                            )
                        }

                        // 3. Subtle sweet-spot guide line + Buildup rising glow + Fever golden pulse glow (cached gradients)
                        if (buildup > 0.02f) {
                            val buildupPulse = 0.72f + 0.28f * abs(sin(tick * 0.16f))
                            drawRect(
                                brush = buildupBrush,
                                topLeft = buildupTopLeft,
                                size = buildupSize,
                                alpha = (buildup * buildupPulse).coerceIn(0f, 1f),
                            )
                            drawLine(
                                color = colors.gold.copy(alpha = (buildup * (0.28f + 0.30f * buildupPulse)).coerceIn(0f, 0.85f)),
                                start = Offset(0f, guideY),
                                end = Offset(w, guideY),
                                strokeWidth = dp2 + dp4 * buildup * buildupPulse,
                            )
                        }
                        val feverGlow = engine.feverIntensity
                        if (feverGlow > 0.01f) {
                            val pulseBoost = engine.feverPulse
                            drawRect(
                                brush = feverBrush,
                                topLeft = feverTopLeft,
                                size = feverSize,
                                alpha = (feverGlow * (0.08f + 0.07f * pulseBoost)).coerceIn(0f, 1f),
                            )
                            drawLine(
                                color = colors.gold.copy(alpha = feverGlow * (0.28f + 0.35f * pulseBoost)),
                                start = Offset(0f, guideY),
                                end = Offset(w, guideY),
                                strokeWidth = dp4 + dp6 * pulseBoost,
                            )
                        }
                        drawLine(
                            color = when {
                                feverGlow > 0.2f -> goldGuideColor
                                high > 0.15f || drop > 0.10f -> lerp(colors.hairline, reactiveAccent, (high * 0.65f + drop * 0.55f).coerceIn(0f, 0.9f))
                                else -> subtleGuideColor
                            },
                            start = Offset(0f, guideY),
                            end = Offset(w, guideY),
                            strokeWidth = if (feverGlow > 0.2f || drop > 0.2f) (1.6f + high * 1.4f) * dp1 else (1f + high * 0.9f) * dp1,
                        )

                        // 4. Wrong tap flash marker
                        engine.wrongTapMarker?.let { marker ->
                            drawRoundRect(
                                color = colors.error.copy(alpha = marker.alpha * 0.85f),
                                topLeft = Offset(marker.lane * laneW + dp5 + shakeX, marker.topY * h),
                                size = Size(rawWidth, marker.height * h),
                                cornerRadius = tileCornerRadius,
                            )
                        }

                        // 5. Tiles
                        val fadeInActive = engine.hasFadeInModifier
                        for (i in engine.tiles.indices) {
                            val tile = engine.tiles[i]
                            val rawLeft = tile.lane * laneW + tilePadX + shakeX
                            val rawTop = tile.topY * h + tilePadY
                            val rawHeight = (tile.height * h - tilePadY * 2).coerceAtLeast(12f)

                            if (rawTop > h + 40f || rawTop + rawHeight < -40f) continue

                            val visAlpha = if (
                                fadeInActive &&
                                !tile.isStartTile &&
                                (tile.state == TileState.ACTIVE || tile.state == TileState.HOLDING)
                            ) {
                                val by = tile.bottomY
                                when {
                                    by <= 0.16f -> 0f
                                    by >= 0.44f -> 1f
                                    else -> {
                                        val u = ((by - 0.16f) / 0.28f).coerceIn(0f, 1f)
                                        u * u * (3f - 2f * u)
                                    }
                                }
                            } else {
                                1f
                            }
                            if (visAlpha <= 0.01f) continue

                            if (tile.isLong && tile.hasSlant) {
                                val bottomYPx = rawTop + rawHeight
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

                                when (tile.state) {
                                    TileState.HIT -> {
                                        val anim = tile.hitAnim
                                        val fade = (1f - anim).coerceIn(0f, 1f)
                                        if (fade <= 0.01f) continue
                                        val bucket = (anim.coerceIn(0f, 1f) * STROKE_BUCKETS).toInt()
                                        drawPath(
                                            path = slantPath,
                                            color = colors.tileLong.copy(alpha = fade * 0.24f),
                                            style = shrunkRibbonStrokes[bucket],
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
                                        val shadowColor = if (visAlpha < 0.999f) {
                                            colors.tileShadow.copy(alpha = colors.tileShadow.alpha * visAlpha)
                                        } else {
                                            colors.tileShadow
                                        }
                                        val bodyColor = if (visAlpha < 0.999f) {
                                            colors.tileLong.copy(alpha = colors.tileLong.alpha * visAlpha)
                                        } else {
                                            colors.tileLong
                                        }
                                        val hiColor = if (visAlpha < 0.999f) {
                                            ribbonHighlightColor.copy(alpha = ribbonHighlightColor.alpha * visAlpha)
                                        } else {
                                            ribbonHighlightColor
                                        }
                                        val stemColor = if (visAlpha < 0.999f) {
                                            colors.tileStem.copy(alpha = colors.tileStem.alpha * visAlpha)
                                        } else {
                                            colors.tileStem
                                        }
                                        withTransform({
                                            translate(top = shadowOffsetPx)
                                        }) {
                                            drawPath(
                                                path = slantPath,
                                                color = shadowColor,
                                                style = ribbonStroke,
                                            )
                                        }

                                        drawPath(
                                            path = slantPath,
                                            color = bodyColor,
                                            style = ribbonStroke,
                                        )

                                        drawPath(
                                            path = slantPath,
                                            color = hiColor,
                                            style = highlightRibbonStroke,
                                        )

                                        val fillFrac = tile.holdProgress.coerceIn(0f, 1f)
                                        if (fillFrac > 0.01f) {
                                            val rawFillColor = if (tile.isGold || engine.multiplier >= 3) colors.gold else colors.accent
                                            val fillColor = if (visAlpha < 0.999f) {
                                                rawFillColor.copy(alpha = rawFillColor.alpha * visAlpha)
                                            } else {
                                                rawFillColor
                                            }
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
                                            color = stemColor,
                                            style = stemStroke,
                                        )

                                        val nodes = tile.sortedHoldPath
                                        val dotNodeColor = if (visAlpha < 0.999f) {
                                            nodeTextColor.copy(alpha = nodeTextColor.alpha * visAlpha)
                                        } else {
                                            nodeTextColor
                                        }
                                        for (nIdx in nodes.indices) {
                                            val node = nodes[nIdx]
                                            if (node.progress in 0.02f..0.98f) {
                                                val kx = tile.centerXAtProgress(node.progress) * w + shakeX
                                                val ky = (bottomYPx - inset) - node.progress * spanY
                                                drawCircle(
                                                    color = dotNodeColor,
                                                    radius = dp4_5,
                                                    center = Offset(kx, ky),
                                                )
                                            }
                                        }

                                        val isHolding = tile.state == TileState.HOLDING
                                        val indicatorP = if (isHolding) fillFrac else 0f
                                        val ringX = tile.centerXAtProgress(indicatorP) * w + shakeX
                                        val ringY = (bottomYPx - inset) - indicatorP * spanY
                                        val rawDot = if (isHolding) Color.White else idleDotColor
                                        val rawRing = if (isHolding) activeSlantRingColor else idleSlantRingColor
                                        drawCircle(
                                            color = if (visAlpha < 0.999f) rawDot.copy(alpha = rawDot.alpha * visAlpha) else rawDot,
                                            radius = dp7,
                                            center = Offset(ringX, ringY),
                                        )
                                        drawCircle(
                                            color = if (visAlpha < 0.999f) rawRing.copy(alpha = rawRing.alpha * visAlpha) else rawRing,
                                            radius = dp13,
                                            center = Offset(ringX, ringY),
                                            style = holdRingStroke,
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
                                    val shrink = anim * dp6
                                    drawRoundRect(
                                        color = colors.tilePrimary.copy(alpha = fade * 0.24f),
                                        topLeft = Offset(rawLeft + shrink, rawTop + shrink),
                                        size = Size(
                                            (rawWidth - shrink * 2).coerceAtLeast(4f),
                                            (rawHeight - shrink * 2).coerceAtLeast(4f),
                                        ),
                                        cornerRadius = tileCornerRadius,
                                    )
                                }

                                TileState.MISSED -> {
                                    drawRoundRect(
                                        color = colors.error,
                                        topLeft = Offset(rawLeft, rawTop),
                                        size = Size(rawWidth, rawHeight),
                                        cornerRadius = tileCornerRadius,
                                    )
                                }

                                TileState.ACTIVE, TileState.HOLDING -> {
                                    val isGoldTile = tile.isGold && !tile.isStartTile
                                    val baseColor = when {
                                        isGoldTile -> colors.gold
                                        tile.isStartTile && isHoliday -> giftRibbonRedAlpha
                                        tile.isStartTile -> colors.tilePrimary
                                        tile.isLong -> colors.tileLong
                                        else -> colors.tilePrimary
                                    }

                                    // Soft drop shadow
                                    val shadowColor = if (visAlpha < 0.999f) {
                                        colors.tileShadow.copy(alpha = colors.tileShadow.alpha * visAlpha)
                                    } else {
                                        colors.tileShadow
                                    }
                                    drawRoundRect(
                                        color = shadowColor,
                                        topLeft = Offset(rawLeft, rawTop + shadowOffsetPx),
                                        size = Size(rawWidth, rawHeight),
                                        cornerRadius = tileCornerRadius,
                                    )

                                    // Tile body
                                    val bodyColor = if (visAlpha < 0.999f) {
                                        baseColor.copy(alpha = baseColor.alpha * visAlpha)
                                    } else {
                                        baseColor
                                    }
                                    drawRoundRect(
                                        color = bodyColor,
                                        topLeft = Offset(rawLeft, rawTop),
                                        size = Size(rawWidth, rawHeight),
                                        cornerRadius = tileCornerRadius,
                                    )

                                    // Subtle top edge highlight for tactile depth (zero per-tile Brush allocation)
                                    withTransform({
                                        translate(top = rawTop)
                                    }) {
                                        drawRoundRect(
                                            brush = tileHighlightBrush,
                                            topLeft = Offset(rawLeft, 0f),
                                            size = Size(rawWidth, rawHeight.coerceAtMost(maxHighlightH)),
                                            cornerRadius = tileCornerRadius,
                                            alpha = visAlpha,
                                        )
                                    }

                                    if (isGoldTile) {
                                        drawRoundRect(
                                            color = if (visAlpha < 0.999f) goldBorderAlpha.copy(alpha = goldBorderAlpha.alpha * visAlpha) else goldBorderAlpha,
                                            topLeft = Offset(rawLeft + dp2, rawTop + dp2),
                                            size = Size((rawWidth - dp4).coerceAtLeast(4f), (rawHeight - dp4).coerceAtLeast(4f)),
                                            cornerRadius = goldInnerCr,
                                            style = goldBorderStroke,
                                        )
                                    } else if (isHoliday && !tile.isStartTile) {
                                        drawRoundRect(
                                            color = if (visAlpha < 0.999f) holidayFrostRim.copy(alpha = holidayFrostRim.alpha * visAlpha) else holidayFrostRim,
                                            topLeft = Offset(rawLeft + dp1_5, rawTop + dp1_5),
                                            size = Size((rawWidth - dp3).coerceAtLeast(4f), (rawHeight - dp3).coerceAtLeast(4f)),
                                            cornerRadius = frostInnerCr,
                                            style = frostRimStroke,
                                        )
                                        drawLine(
                                            color = if (visAlpha < 0.999f) whiteHalfAlpha.copy(alpha = whiteHalfAlpha.alpha * visAlpha) else whiteHalfAlpha,
                                            start = Offset(rawLeft + dp10, rawTop + dp6),
                                            end = Offset(rawLeft + dp22, rawTop + dp16),
                                            strokeWidth = dp2,
                                            cap = StrokeCap.Round,
                                        )
                                    }

                                    if (tile.isLong) {
                                        val centerX = rawLeft + halfWidth
                                        val anchorY = rawTop + rawHeight - dp24
                                        val topDotY = rawTop + dp22

                                        val fillFrac = tile.holdProgress.coerceIn(0f, 1f)
                                        if (fillFrac > 0.01f) {
                                            val fillH = rawHeight * fillFrac
                                            val fillColor = when {
                                                isGoldTile -> goldBorder
                                                isHoliday -> holidayLongFill
                                                engine.multiplier >= 3 -> colors.gold
                                                else -> colors.accent
                                            }
                                            drawRoundRect(
                                                color = fillColor.copy(alpha = 0.88f * visAlpha),
                                                topLeft = Offset(rawLeft, rawTop + rawHeight - fillH),
                                                size = Size(rawWidth, fillH),
                                                cornerRadius = tileCornerRadius,
                                            )
                                        }

                                        drawLine(
                                            color = if (visAlpha < 0.999f) colors.tileStem.copy(alpha = colors.tileStem.alpha * visAlpha) else colors.tileStem,
                                            start = Offset(centerX, topDotY),
                                            end = Offset(centerX, anchorY),
                                            strokeWidth = dp3,
                                            cap = StrokeCap.Round,
                                        )

                                        val isHolding = tile.state == TileState.HOLDING
                                        val rawDot = if (isHolding) Color.White else idleDotColor
                                        val rawRing = if (isHolding) activeRingColor else idleRingColor
                                        drawCircle(
                                            color = if (visAlpha < 0.999f) rawDot.copy(alpha = rawDot.alpha * visAlpha) else rawDot,
                                            radius = dp7,
                                            center = Offset(centerX, anchorY),
                                        )
                                        drawCircle(
                                            color = if (visAlpha < 0.999f) rawRing.copy(alpha = rawRing.alpha * visAlpha) else rawRing,
                                            radius = dp13,
                                            center = Offset(centerX, anchorY),
                                            style = holdRingStroke,
                                        )
                                    }

                                    if (tile.isChord && !tile.isLong) {
                                        val rawPipColor = if (engine.isFever) colors.gold else colors.accent
                                        val pipColor = if (visAlpha < 0.999f) rawPipColor.copy(alpha = rawPipColor.alpha * visAlpha) else rawPipColor
                                        val cx = rawLeft + halfWidth
                                        val cy = rawTop + rawHeight * 0.5f
                                        drawCircle(
                                            color = pipColor,
                                            radius = dp3_6,
                                            center = Offset(cx - dp7, cy),
                                        )
                                        drawCircle(
                                            color = pipColor,
                                            radius = dp3_6,
                                            center = Offset(cx + dp7, cy),
                                        )
                                    }

                                    if (isGoldTile && !tile.isLong && !tile.isStartTile) {
                                        drawText(
                                            textLayoutResult = goldBadgeLayout,
                                            color = goldBadgeColor,
                                            topLeft = Offset(
                                                x = rawLeft + halfWidth - goldBadgeLayout.size.width * 0.5f,
                                                y = rawTop + rawHeight * 0.5f - goldBadgeLayout.size.height * 0.5f,
                                            ),
                                            alpha = visAlpha,
                                        )
                                    }

                                    if (tile.isStartTile) {
                                        if (isHoliday) {
                                            val cx = rawLeft + halfWidth
                                            val cy = rawTop + rawHeight * 0.5f
                                            drawRect(
                                                color = giftRibbonGoldAlpha,
                                                topLeft = Offset(cx - dp5, rawTop),
                                                size = Size(dp10, rawHeight),
                                            )
                                            drawRect(
                                                color = giftRibbonGoldAlpha,
                                                topLeft = Offset(rawLeft, cy - dp4_5),
                                                size = Size(rawWidth, dp9),
                                            )
                                            drawCircle(
                                                color = giftRibbonGold,
                                                radius = dp6,
                                                center = Offset(cx - dp6, rawTop + dp5),
                                                style = giftBowStroke,
                                            )
                                            drawCircle(
                                                color = giftRibbonGold,
                                                radius = dp6,
                                                center = Offset(cx + dp6, rawTop + dp5),
                                                style = giftBowStroke,
                                            )
                                            drawRoundRect(
                                                color = giftBadgeBg,
                                                topLeft = Offset(rawLeft + dp8, cy - dp13),
                                                size = Size((rawWidth - dp16).coerceAtLeast(16f), dp26),
                                                cornerRadius = giftBadgeCr,
                                            )
                                        }
                                        drawText(
                                            textLayoutResult = startTextLayout,
                                            color = colors.tileText,
                                            topLeft = Offset(
                                                x = rawLeft + halfWidth - startTextLayout.size.width * 0.5f,
                                                y = rawTop + rawHeight * 0.5f - startTextLayout.size.height * 0.5f,
                                            ),
                                        )
                                    }
                                }
                            }
                        }

                        // 5b. FADE_IN top mist veil so emerging tiles dissolve softly from the horizon
                        if (fadeInActive) {
                            drawRect(
                                brush = mistBrush,
                                topLeft = Offset.Zero,
                                size = mistSize,
                            )
                        }

                        // 6. Expanding ripples
                        for (i in engine.ripples.indices) {
                            val r = engine.ripples[i]
                            val cx = (r.lane + 0.5f) * laneW + shakeX
                            val cy = r.centerY * h
                            val radius = dp18 + r.progress * laneW * 0.65f
                            val alpha = (1f - r.progress).coerceIn(0f, 1f)
                            val color = when {
                                r.isError -> colors.error
                                r.isGold -> colors.gold
                                r.isAccent -> colors.accent
                                else -> colors.textPrimary
                            }
                            val bucket = (r.progress.coerceIn(0f, 1f) * STROKE_BUCKETS).toInt()
                            drawCircle(
                                color = color.copy(alpha = alpha * 0.48f),
                                radius = radius,
                                center = Offset(cx, cy),
                                style = rippleStrokes[bucket],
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
                                radius = p.radiusDp * dp1 * (0.4f + 0.6f * p.life) * particleScale,
                                center = Offset(p.x * w + shakeX, p.y * h),
                            )
                        }

                        // 8. Floating score/combo labels (bounded layout cache — zero steady-state alloc)
                        for (i in engine.floatingLabels.indices) {
                            val lbl = engine.floatingLabels[i]
                            val alpha = (1f - lbl.progress).coerceIn(0f, 1f)
                            val lblColor = when {
                                lbl.isGold -> colors.gold
                                lbl.isAccent -> reactiveAccent
                                else -> colors.textPrimary
                            }
                            var cached = floatingLabelCache[lbl.text]
                            if (cached == null) {
                                if (floatingLabelCache.size >= 128) floatingLabelCache.clear()
                                cached = textMeasurer.measure(
                                    text = lbl.text,
                                    style = floatTextStyle,
                                    maxLines = 1,
                                )
                                floatingLabelCache[lbl.text] = cached
                            }
                            drawText(
                                textLayoutResult = cached,
                                color = lblColor,
                                topLeft = Offset(
                                    x = (lbl.lane + 0.5f) * laneW + shakeX - cached.size.width * 0.5f,
                                    y = lbl.y * h - cached.size.height * 0.5f,
                                ),
                                alpha = alpha,
                            )
                        }
                    }
                }
        )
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
    target.rewind()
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
