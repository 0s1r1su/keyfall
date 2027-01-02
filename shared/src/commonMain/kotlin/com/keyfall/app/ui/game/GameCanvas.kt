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
import com.keyfall.app.data.CommonScoreStore
import com.keyfall.app.data.PlatformAlbumArt
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.HitJudgment
import com.keyfall.app.game.ScoreKeeper
import com.keyfall.app.game.Tile
import com.keyfall.app.game.TileState
import com.keyfall.app.ui.theme.CyberCyan
import com.keyfall.app.ui.theme.CyberGold
import com.keyfall.app.ui.theme.CyberMagenta
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.LocalAppFontFamily
import com.keyfall.app.util.ioDispatcher
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val HOLIDAY_EDGE_BULBS = 12
private const val HOLIDAY_TOP_BULBS = 10
private const val STAGE_EQ_BAR_COUNT = 16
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

private fun tileFadeInAlpha(tile: Tile, fadeInActive: Boolean): Float {
    if (!fadeInActive || tile.isStartTile || (tile.state != TileState.ACTIVE && tile.state != TileState.HOLDING)) {
        return 1f
    }
    val by = tile.bottomY
    return when {
        by <= 0.16f -> 0f
        by >= 0.44f -> 1f
        else -> {
            val u = ((by - 0.16f) / 0.28f).coerceIn(0f, 1f)
            u * u * (3f - 2f * u)
        }
    }
}

@Composable
fun GameCanvas(
    engine: GameEngine,
    modifier: Modifier = Modifier,
    perspective25D: Boolean = false,
    laneKeys: List<String> = CommonScoreStore.DEFAULT_LANE_KEYS,
) {
    val colors = KeyfallTheme.colors
    val gameTheme = KeyfallTheme.gameTheme
    val isHoliday = gameTheme == GameTheme.WINTER_HOLIDAY
    val isAlbumTheme = gameTheme == GameTheme.ALBUM_ADAPTIVE
    val isCyber = gameTheme == GameTheme.CYBER_NEON
    val enable25D = perspective25D && !engine.reduceMotion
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
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
        )
    }
    val floatingLabelCache = remember(textMeasurer, floatTextStyle) {
        HashMap<String, TextLayoutResult>(64)
    }
    val keyHintStyle = remember(appFontFamily) {
        TextStyle(
            color = Color.White,
            fontFamily = appFontFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
        )
    }
    val displayLaneKeys = remember(laneKeys) { CommonScoreStore.normalizeLaneKeys(laneKeys) }
    val keyHintLayouts = remember(textMeasurer, keyHintStyle, displayLaneKeys) {
        Array(displayLaneKeys.size) { idx ->
            textMeasurer.measure(text = displayLaneKeys[idx], style = keyHintStyle, maxLines = 1)
        }
    }
    val judgmentTextStyle = remember(appFontFamily) {
        TextStyle(
            color = Color.White,
            fontFamily = appFontFamily,
            fontSize = 20.sp,
            fontWeight = FontWeight.Black,
            letterSpacing = 1.8.sp,
        )
    }
    val judgmentLayouts = remember(textMeasurer, judgmentTextStyle) {
        Array(HitJudgment.entries.size) { idx ->
            textMeasurer.measure(
                text = HitJudgment.entries[idx].name,
                style = judgmentTextStyle,
                maxLines = 1,
            )
        }
    }
    val offsetBadgeStyle = remember(appFontFamily) {
        TextStyle(
            color = Color.White,
            fontFamily = appFontFamily,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            fontFeatureSettings = "tnum",
            letterSpacing = 0.4.sp,
        )
    }
    val offsetLabelCache = remember(textMeasurer, offsetBadgeStyle) {
        HashMap<Int, TextLayoutResult>(64)
    }

    val slantPath = remember { Path() }
    val slantFillPath = remember { Path() }
    val chevronPath = remember { Path() }
    val topGarlandWirePath = remember { Path() }
    val slantSamples = remember { FloatArray(64) }
    val laneHeldScratch = remember { BooleanArray(GameEngine.LANE_COUNT) }
    val reactiveTintCache = remember { QuantizedTintCache() }

    val reactiveViolet = remember(colors.isDark, isAlbumTheme, isCyber, colors.gold) {
        when {
            isCyber -> CyberMagenta
            isAlbumTheme -> colors.gold
            colors.isDark -> Color(0xFF9C6BFF)
            else -> Color(0xFF6B4EFF)
        }
    }
    val reactiveCyan = remember(colors.isDark, isAlbumTheme, isCyber, colors.accent) {
        when {
            isCyber -> CyberCyan
            isAlbumTheme -> colors.accent
            colors.isDark -> Color(0xFF38D9F5)
            else -> Color(0xFF0099CC)
        }
    }
    val cyberHaloAlphaScale = if (colors.isDark) 1f else 0.72f
    val cyberTapRim = if (colors.isDark) CyberCyan else colors.accent
    val cyberHoldRim = CyberMagenta
    val cyberGoldRim = if (colors.isDark) CyberGold else colors.gold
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
    val goldHighlightTop = remember { Color(0xFFFFE082) }
    val goldDeepBottom = remember { Color(0xFFB8700E) }
    val ribbonHighlightColor = remember(colors.tileHighlight) { colors.tileHighlight.copy(alpha = 0.28f) }
    val whiteHalfAlpha = remember { Color.White.copy(alpha = 0.45f) }
    val subtleGuideColor = remember(colors.hairline) { colors.hairline.copy(alpha = 0.78f) }
    val goldGuideColor = remember(colors.gold) { colors.gold.copy(alpha = 0.82f) }
    val goldBorderAlpha = remember(goldBorder) { goldBorder.copy(alpha = 0.90f) }
    val giftRibbonGoldAlpha = remember(giftRibbonGold) { giftRibbonGold.copy(alpha = 0.88f) }
    val giftRibbonRedAlpha = remember(giftRibbonRed) { giftRibbonRed.copy(alpha = 0.94f) }
    val giftBadgeBg = remember(colors.buttonBg) { colors.buttonBg.copy(alpha = 0.88f) }
    val nodeTextColor = remember(colors.tileText) { colors.tileText.copy(alpha = 0.84f) }
    val idleDotColor = remember(colors.tileText) { colors.tileText.copy(alpha = 0.88f) }
    val idleRingColor = remember(idleDotColor) { idleDotColor.copy(alpha = 0.35f) }
    val idleSlantRingColor = remember(idleDotColor) { idleDotColor.copy(alpha = 0.38f) }
    val activeRingColor = remember { Color.White.copy(alpha = 0.35f) }
    val activeSlantRingColor = remember { Color.White.copy(alpha = 0.38f) }
    val wireColor = remember(colors.hairline) { colors.hairline.copy(alpha = 0.65f) }
    val pillScrimBg = remember(colors.isDark, colors.bg) {
        if (colors.isDark) Color(0xFF0A0D14).copy(alpha = 0.86f) else Color.White.copy(alpha = 0.90f)
    }
    val floatPillBg = remember(colors.isDark) {
        if (colors.isDark) Color(0xFF0A0D14).copy(alpha = 0.72f) else Color.White.copy(alpha = 0.82f)
    }
    val receptorIdleFill = remember(colors.isDark, colors.card) {
        colors.card.copy(alpha = if (colors.isDark) 0.34f else 0.56f)
    }
    val receptorDeckFill = remember(colors.isDark, colors.surface) {
        colors.surface.copy(alpha = if (colors.isDark) 0.38f else 0.52f)
    }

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
        // Layer 1: Static screen-locked backdrop (zero tilt / shake so edges never detach)
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val dp1 = 1.dp.toPx()
                    val dp3_5 = 3.5.dp.toPx()
                    val dp10 = 10.dp.toPx()
                    val eqGuideY = GameEngine.HIT_ZONE_Y * h
                    val eqGap = 5.dp.toPx()
                    val eqSidePad = 8.dp.toPx()
                    val eqInnerW = (w - eqSidePad * 2f).coerceAtLeast(16f)
                    val eqBarW = ((eqInnerW - eqGap * (STAGE_EQ_BAR_COUNT - 1)) / STAGE_EQ_BAR_COUNT).coerceAtLeast(2f)
                    val eqMaxH = (eqGuideY * 0.42f).coerceAtLeast(48.dp.toPx())
                    val eqCapH = 2.5.dp.toPx()
                    val eqCr = CornerRadius((eqBarW * 0.32f).coerceAtLeast(2f), (eqBarW * 0.32f).coerceAtLeast(2f))
                    val eqBarXs = FloatArray(STAGE_EQ_BAR_COUNT) { idx ->
                        eqSidePad + idx * (eqBarW + eqGap)
                    }
                    // Normalized distance from center [0 = center/bass, 1 = outer/high]
                    val eqCenterDist = FloatArray(STAGE_EQ_BAR_COUNT) { idx ->
                        val midIdx = (STAGE_EQ_BAR_COUNT - 1) * 0.5f
                        abs(idx - midIdx) / midIdx.coerceAtLeast(1f)
                    }
                    val topGlowRad = 5.5.dp.toPx()
                    val topBulbRad = 2.6.dp.toPx()
                    val wireMarginX = 5.dp.toPx()
                    val wireStrokeW = 1.2.dp.toPx()
                    val edgeSagAmp = 8.dp.toPx()
                    val topYBase = 6.dp.toPx()
                    val dstIntSize = IntSize(w.toInt().coerceAtLeast(1), h.toInt().coerceAtLeast(1))
                    val fullSize = Size(w, h)
                    val edgeBulbYs = FloatArray(HOLIDAY_EDGE_BULBS) { b -> ((b + 0.5f) / HOLIDAY_EDGE_BULBS) * h }
                    val topBulbXs = FloatArray(HOLIDAY_TOP_BULBS) { b -> ((b + 0.5f) / HOLIDAY_TOP_BULBS) * w }
                    val topBulbYs = FloatArray(HOLIDAY_TOP_BULBS) { b ->
                        topYBase + sin((b.toFloat() / (HOLIDAY_TOP_BULBS - 1)) * PI_F) * edgeSagAmp
                    }
                    topGarlandWirePath.rewind()
                    if (w > 1f) {
                        topGarlandWirePath.moveTo(0f, topYBase)
                        for (b in 0 until HOLIDAY_TOP_BULBS) {
                            topGarlandWirePath.lineTo(topBulbXs[b], topBulbYs[b])
                        }
                        topGarlandWirePath.lineTo(w, topYBase)
                    }
                    val topWireStroke = Stroke(width = wireStrokeW, cap = StrokeCap.Round, join = StrokeJoin.Round)

                    val whiteReactiveBrush = Brush.verticalGradient(
                        colors = listOf(Color(1f, 1f, 1f, 0.25f), Color.Transparent, Color(1f, 1f, 1f, 0.45f)),
                        startY = 0f,
                        endY = h,
                    )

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
                    val cyberStageCyanBrush = Brush.radialGradient(
                        colors = listOf(CyberCyan.copy(alpha = if (colors.isDark) 0.22f else 0.14f), Color.Transparent),
                        center = Offset(w * 0.5f, eqGuideY),
                        radius = (maxOf(w * 0.85f, eqGuideY * 0.72f)).coerceAtLeast(1f),
                    )
                    val cyberStageMagentaBrush = Brush.radialGradient(
                        colors = listOf(CyberMagenta.copy(alpha = if (colors.isDark) 0.16f else 0.10f), Color.Transparent),
                        center = Offset(w * 0.15f, h * 0.18f),
                        radius = (maxOf(w, h) * 0.58f).coerceAtLeast(1f),
                    )
                    val cyberStageGoldBrush = Brush.radialGradient(
                        colors = listOf(CyberGold.copy(alpha = if (colors.isDark) 0.10f else 0.06f), Color.Transparent),
                        center = Offset(w * 0.88f, h * 0.24f),
                        radius = (maxOf(w, h) * 0.45f).coerceAtLeast(1f),
                    )
                    val stageHorizonH = 44.dp.toPx().coerceAtLeast(1f)
                    val stageHorizonTop = (eqGuideY - stageHorizonH).coerceAtLeast(0f)
                    val stageHorizonBrush = Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            (if (isCyber) CyberCyan else colors.accent).copy(alpha = if (isCyber) 0.14f else 0.08f),
                        ),
                        startY = stageHorizonTop,
                        endY = eqGuideY,
                    )
                    val bgPulseScale = if (colors.isDark) 0.55f else 0.32f

                    onDrawBehind {
                        val tick = engine.frameTick
                        val eff = engine.effects
                        val bass = eff.fftBass
                        val mid = eff.fftMid
                        val high = eff.fftHigh
                        val drop = eff.dropIntensity
                        val bgPulse = eff.reactiveBgPulse
                        val colorMix = eff.reactiveColorMix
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
                        } else if (isAlbumTheme && w > 1f && h > 1f) {
                            // Ambient orbs remain visible even if a track has no embedded cover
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
                        } else if (isCyber && w > 1f && h > 1f) {
                            val stageAlpha = (0.74f + bgPulse * 0.26f).coerceIn(0.65f, 1f)
                            drawRect(
                                brush = cyberStageCyanBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = stageAlpha,
                            )
                            drawRect(
                                brush = cyberStageMagentaBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = stageAlpha,
                            )
                            drawRect(
                                brush = cyberStageGoldBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = (0.65f + drop * 0.35f).coerceIn(0.5f, 1f),
                            )
                        }

                        if ((isCyber || enable25D) && w > 1f && h > 1f) {
                            drawRect(
                                brush = stageHorizonBrush,
                                topLeft = Offset(0f, stageHorizonTop),
                                size = Size(w, (eqGuideY - stageHorizonTop).coerceAtLeast(1f)),
                                alpha = (0.75f + bgPulse * 0.25f).coerceIn(0f, 1f),
                            )
                        }

                        val midHighTint = lerp(reactiveViolet, reactiveCyan, high.coerceIn(0f, 1f))
                        val reactiveBase = lerp(colors.accent, midHighTint, colorMix * 0.85f)
                        val reactiveAccent = if (drop > 0.15f) lerp(reactiveBase, colors.gold, drop * 0.65f) else reactiveBase

                        // 0. Audio-reactive background pulse
                        if (bgPulse > 0.015f) {
                            val bgTint = lerp(reactiveAccent, colors.gold, drop * 0.5f)
                            drawRect(
                                brush = whiteReactiveBrush,
                                topLeft = Offset.Zero,
                                size = fullSize,
                                alpha = (bgPulse * bgPulseScale).coerceIn(0f, 1f),
                                colorFilter = reactiveTintCache.filterFor(bgTint),
                            )
                        }

                        // 0a. Translucent background stage equalizer rising above HIT_ZONE_Y (never under thumbs)
                        if (bgPulse > 0.015f || bass > 0.02f || mid > 0.02f || high > 0.02f) {
                            val eqBoost = 0.42f + bgPulse * 0.68f + drop * 0.22f
                            val waveTime = tick * 0.075f
                            val baseAlpha = if (isCyber) 0.12f else 0.07f
                            val levelAlpha = if (isCyber) 0.18f else 0.12f
                            for (b in 0 until STAGE_EQ_BAR_COUNT) {
                                val dist = eqCenterDist[b]
                                val bandRaw = when {
                                    dist < 0.34f -> bass * 0.78f + mid * 0.22f
                                    dist < 0.68f -> mid * 0.72f + bass * 0.14f + high * 0.14f
                                    else -> high * 0.74f + mid * 0.26f
                                }
                                val shimmer = 0.78f + 0.22f * abs(sin(waveTime + b * 0.55f))
                                val level = (bandRaw * shimmer).coerceIn(0f, 1f)
                                val barH = (level * eqMaxH * eqBoost).coerceIn(0f, eqMaxH)
                                if (barH > 2f) {
                                    val bx = eqBarXs[b]
                                    val barTop = eqGuideY - barH
                                    val barColor = if (isCyber) {
                                        val edgeMix = lerp(CyberCyan, CyberMagenta, dist)
                                        if (drop > 0.2f) lerp(edgeMix, CyberGold, (drop * 0.45f).coerceIn(0f, 0.55f)) else edgeMix
                                    } else {
                                        lerp(reactiveAccent, midHighTint, dist * 0.65f)
                                    }
                                    drawRoundRect(
                                        color = barColor.copy(alpha = (baseAlpha + level * levelAlpha).coerceIn(0f, 0.32f)),
                                        topLeft = Offset(bx, barTop),
                                        size = Size(eqBarW, barH),
                                        cornerRadius = eqCr,
                                    )
                                    drawRoundRect(
                                        color = barColor.copy(alpha = (baseAlpha + level * 0.36f).coerceIn(0f, 0.52f)),
                                        topLeft = Offset(bx, barTop),
                                        size = Size(eqBarW, eqCapH.coerceAtMost(barH)),
                                        cornerRadius = eqCr,
                                    )
                                }
                            }
                        }

                        // 0b. Winter Holiday: parallax snowfall & edge/top garlands pinned firmly to screen bounds
                        if (isHoliday) {
                            val snowPool = eff.snowPool
                            for (sIdx in snowPool.indices) {
                                val flake = snowPool[sIdx]
                                val rPx = flake.radiusDp * dp1 * (1f + bass * 0.25f)
                                val sx = flake.x * w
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
                            drawPath(
                                path = topGarlandWirePath,
                                color = wireColor,
                                style = topWireStroke,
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

                        // 0c. DROP RUSH / high-drop vertical border energy rails pinned to real screen edges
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
                    }
                }
        )

        // Layer 2: Dynamic tilted/shaken highway gameplay layer
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val _tick = engine.frameTick
                    val active25D = perspective25D && !engine.reduceMotion
                    transformOrigin = TransformOrigin(0.5f, GameEngine.HIT_ZONE_Y)
                    cameraDistance = (if (active25D) 13f else 16f) * this.density
                    rotationZ = if (engine.reduceMotion) 0f else engine.effects.highwayTiltDeg
                    val basePitch = if (active25D) 15f else 0f
                    rotationX = if (engine.reduceMotion) 0f else (basePitch + engine.effects.highwayPitchDeg).coerceIn(0f, 22f)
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
                    val guideY = GameEngine.HIT_ZONE_Y * h
                    val dp1 = 1.dp.toPx()
                    val dp1_5 = 1.5.dp.toPx()
                    val dp2 = 2.dp.toPx()
                    val dp2_5 = 2.5.dp.toPx()
                    val dp3 = 3.dp.toPx()
                    val dp3_6 = 3.6.dp.toPx()
                    val dp4 = 4.dp.toPx()
                    val dp4_5 = 4.5.dp.toPx()
                    val dp5 = 5.dp.toPx()
                    val dp6 = 6.dp.toPx()
                    val dp7 = 7.dp.toPx()
                    val dp8 = 8.dp.toPx()
                    val dp9 = 9.dp.toPx()
                    val dp10 = 10.dp.toPx()
                    val dp11 = 11.dp.toPx()
                    val dp12 = 12.dp.toPx()
                    val dp13 = 13.dp.toPx()
                    val dp14 = 14.dp.toPx()
                    val dp16 = 16.dp.toPx()
                    val dp18 = 18.dp.toPx()
                    val dp22 = 22.dp.toPx()
                    val dp24 = 24.dp.toPx()
                    val dp26 = 26.dp.toPx()
                    val dp28 = 28.dp.toPx()
                    val tileCornerRadius = CornerRadius(cornerPx, cornerPx)
                    val goldInnerCr = CornerRadius((cornerPx - dp2).coerceAtLeast(4f), (cornerPx - dp2).coerceAtLeast(4f))
                    val frostInnerCr = CornerRadius((cornerPx - dp1_5).coerceAtLeast(4f), (cornerPx - dp1_5).coerceAtLeast(4f))
                    val giftBadgeCr = CornerRadius(dp8, dp8)
                    val receptorH = dp28
                    val receptorW = (rawWidth * 0.90f).coerceAtLeast(24f)
                    val receptorCr = CornerRadius(dp10, dp10)
                    val receptorDeckH = dp28 + dp8
                    val floatPillCr = CornerRadius(dp8, dp8)
                    val feverTopLeft = Offset(0f, h * 0.55f)
                    val feverSize = Size(w, h * 0.45f)
                    val dividerXs = FloatArray(GameEngine.LANE_COUNT - 1) { idx -> (idx + 1) * laneW }

                    val tileHighlightBrush = Brush.verticalGradient(
                        colors = listOf(colors.tileHighlight, Color.Transparent),
                        startY = 0f,
                        endY = dp26,
                    )
                    val goldRibbonBrush = Brush.verticalGradient(
                        colors = listOf(goldHighlightTop, colors.gold, goldDeepBottom),
                        startY = 0f,
                        endY = h,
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
                    val goldSlantOuterStroke = Stroke(
                        width = rawWidth + dp4,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val frostSlantOuterStroke = Stroke(
                        width = rawWidth + dp3,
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
                    val chevronStroke = Stroke(
                        width = dp2_5,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val holdRingStroke = Stroke(width = 1.8.dp.toPx())
                    val goldBorderStroke = Stroke(width = dp2)
                    val frostRimStroke = Stroke(width = 1.6.dp.toPx())
                    val cyberBorderStroke = Stroke(width = 1.8.dp.toPx())
                    val cyberGlowStroke = Stroke(width = dp5)
                    val cyberSlantGlowStroke = Stroke(
                        width = rawWidth + dp10,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val cyberSlantRimStroke = Stroke(
                        width = rawWidth + dp3_6,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    )
                    val cyberTileGlowCr = CornerRadius(cornerPx + dp2, cornerPx + dp2)
                    val cyberReceptorGlowCr = CornerRadius(dp12, dp12)
                    val giftBowStroke = Stroke(width = 2.5.dp.toPx())
                    val receptorIdleStroke = Stroke(width = 1.2.dp.toPx())
                    val receptorActiveStroke = Stroke(width = dp2)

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
                    val laneFlashScale = if (colors.isDark) 0.16f else 0.10f
                    val chevronArm = (rawWidth * 0.19f).coerceIn(dp8, dp14)
                    val chevronBack = chevronArm * 0.78f

                    onDrawBehind {
                        val tick = engine.frameTick
                        val shakeX = if (engine.screenShake > 0f) {
                            sin(tick * 1.9f) * engine.screenShake * shakeMaxPx
                        } else {
                            0f
                        }

                        val eff = engine.effects
                        val mid = eff.fftMid
                        val high = eff.fftHigh
                        val drop = eff.dropIntensity
                        val buildup = eff.buildupIntensity
                        val colorMix = eff.reactiveColorMix
                        val particleScale = eff.reactiveParticleScale

                        val midHighTint = lerp(reactiveViolet, reactiveCyan, high.coerceIn(0f, 1f))
                        val reactiveBase = lerp(colors.accent, midHighTint, colorMix * 0.85f)
                        val reactiveAccent = if (drop > 0.15f) lerp(reactiveBase, colors.gold, drop * 0.65f) else reactiveBase

                        // Compute held lanes for receptor highlights (zero allocation)
                        laneHeldScratch.fill(false)
                        for (i in engine.tiles.indices) {
                            val t = engine.tiles[i]
                            if (t.state == TileState.HOLDING) {
                                val hl = t.laneFAtProgress(t.holdProgress).roundToInt().coerceIn(0, GameEngine.LANE_COUNT - 1)
                                laneHeldScratch[hl] = true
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

                        // 2. Crisp hairline lane dividers (glowing neon lanes in CYBER_NEON + outer rails for 2.5D)
                        val dividerColor = if (isCyber) {
                            lerp(cyberTapRim.copy(alpha = 0.42f), cyberHoldRim.copy(alpha = 0.72f), (mid * 0.45f + drop * 0.40f).coerceIn(0f, 0.8f))
                        } else if (mid > 0.05f || drop > 0.05f) {
                            lerp(colors.hairline, reactiveAccent, (mid * 0.45f + drop * 0.35f).coerceIn(0f, 0.8f))
                        } else {
                            colors.hairline
                        }
                        val dividerStroke = (1f + mid * 0.7f + drop * 0.8f) * dp1
                        for (i in dividerXs.indices) {
                            val x = dividerXs[i] + shakeX
                            if (isCyber) {
                                drawLine(
                                    color = dividerColor.copy(alpha = (0.16f + mid * 0.14f + drop * 0.16f) * cyberHaloAlphaScale),
                                    start = Offset(x, 0f),
                                    end = Offset(x, h),
                                    strokeWidth = dp5 + mid * dp2,
                                )
                            }
                            drawLine(
                                color = dividerColor,
                                start = Offset(x, 0f),
                                end = Offset(x, h),
                                strokeWidth = if (isCyber) (1.25f + mid * 0.7f + drop * 0.8f) * dp1 else dividerStroke,
                            )
                        }
                        if (isCyber || enable25D) {
                            val railCol = if (isCyber) cyberTapRim else colors.hairline.copy(alpha = 0.85f)
                            val railGlowAlpha = if (isCyber) (0.18f + drop * 0.18f) * cyberHaloAlphaScale else 0f
                            if (railGlowAlpha > 0.01f) {
                                drawLine(
                                    color = railCol.copy(alpha = railGlowAlpha),
                                    start = Offset(dp1 + shakeX, 0f),
                                    end = Offset(dp1 + shakeX, h),
                                    strokeWidth = dp6,
                                )
                                drawLine(
                                    color = railCol.copy(alpha = railGlowAlpha),
                                    start = Offset(w - dp1 + shakeX, 0f),
                                    end = Offset(w - dp1 + shakeX, h),
                                    strokeWidth = dp6,
                                )
                            }
                            drawLine(
                                color = railCol.copy(alpha = if (isCyber) 0.78f else 0.70f),
                                start = Offset(dp1 + shakeX, 0f),
                                end = Offset(dp1 + shakeX, h),
                                strokeWidth = if (isCyber) dp2 else dp1_5,
                            )
                            drawLine(
                                color = railCol.copy(alpha = if (isCyber) 0.78f else 0.70f),
                                start = Offset(w - dp1 + shakeX, 0f),
                                end = Offset(w - dp1 + shakeX, h),
                                strokeWidth = if (isCyber) dp2 else dp1_5,
                            )
                        }

                        // 3. Buildup rising glow + Fever golden pulse glow + expressive hit zone deck & 4 key receptors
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

                        // Recessed translucent deck strip spanning the strike line
                        drawRect(
                            color = receptorDeckFill,
                            topLeft = Offset(shakeX, guideY - receptorDeckH * 0.5f),
                            size = Size(w, receptorDeckH),
                        )

                        // Expressive main strike line
                        val strikeColor = when {
                            feverGlow > 0.2f -> goldGuideColor
                            isCyber -> lerp(cyberTapRim.copy(alpha = 0.85f), cyberHoldRim, (drop * 0.55f + high * 0.25f).coerceIn(0f, 0.75f))
                            high > 0.15f || drop > 0.10f -> lerp(colors.hairline, reactiveAccent, (high * 0.65f + drop * 0.55f).coerceIn(0f, 0.9f))
                            else -> subtleGuideColor
                        }
                        drawLine(
                            color = strikeColor.copy(alpha = (strikeColor.alpha * if (isCyber) 0.42f * cyberHaloAlphaScale else 0.32f).coerceIn(0f, 0.55f)),
                            start = Offset(shakeX, guideY),
                            end = Offset(w + shakeX, guideY),
                            strokeWidth = if (isCyber) dp12 else dp8,
                        )
                        drawLine(
                            color = strikeColor,
                            start = Offset(shakeX, guideY),
                            end = Offset(w + shakeX, guideY),
                            strokeWidth = if (feverGlow > 0.2f || drop > 0.2f || isCyber) (2.0f + high * 1.4f) * dp1 else (1.5f + high * 0.9f) * dp1,
                        )

                        // 4 Lane key receptors with active lane key labels
                        for (lane in 0 until GameEngine.LANE_COUNT) {
                            val flash = engine.laneFlashAlpha[lane]
                            val isErr = engine.laneFlashError[lane]
                            val isHeld = laneHeldScratch[lane]
                            val pressStrength = maxOf(
                                if (isHeld) 0.92f else 0f,
                                if (!isErr) flash else 0f,
                            ).coerceIn(0f, 1f)
                            val errStrength = if (isErr) flash.coerceIn(0f, 1f) else 0f

                            val laneCx = (lane + 0.5f) * laneW + shakeX
                            val recTop = guideY - receptorH * 0.5f + pressStrength * dp1_5
                            val recLeft = laneCx - receptorW * 0.5f
                            val recSize = Size(receptorW, receptorH - pressStrength * dp1_5)

                            val accentTint = when {
                                errStrength > 0.05f -> colors.error
                                feverGlow > 0.25f -> colors.gold
                                else -> reactiveAccent
                            }

                            val fillCol = when {
                                errStrength > 0.05f -> colors.error.copy(alpha = 0.22f + errStrength * 0.30f)
                                pressStrength > 0.02f -> accentTint.copy(alpha = 0.16f + pressStrength * 0.34f)
                                else -> receptorIdleFill
                            }
                            drawRoundRect(
                                color = fillCol,
                                topLeft = Offset(recLeft, recTop),
                                size = recSize,
                                cornerRadius = receptorCr,
                            )

                            val borderCol = when {
                                errStrength > 0.05f -> colors.error.copy(alpha = 0.65f + errStrength * 0.35f)
                                pressStrength > 0.02f -> accentTint.copy(alpha = 0.58f + pressStrength * 0.42f)
                                isCyber -> cyberTapRim.copy(alpha = 0.58f)
                                else -> colors.hairline.copy(alpha = 0.90f)
                            }
                            if (isCyber) {
                                val haloCol = when {
                                    errStrength > 0.05f -> colors.error
                                    pressStrength > 0.02f || feverGlow > 0.25f -> accentTint
                                    else -> cyberTapRim
                                }
                                val haloAlpha = (if (pressStrength > 0.02f || errStrength > 0.05f) 0.36f else 0.14f) * cyberHaloAlphaScale
                                drawRoundRect(
                                    color = haloCol.copy(alpha = haloAlpha),
                                    topLeft = Offset(recLeft - dp2, recTop - dp2),
                                    size = Size(recSize.width + dp4, recSize.height + dp4),
                                    cornerRadius = cyberReceptorGlowCr,
                                    style = cyberGlowStroke,
                                )
                            }
                            drawRoundRect(
                                color = borderCol,
                                topLeft = Offset(recLeft, recTop),
                                size = recSize,
                                cornerRadius = receptorCr,
                                style = if (pressStrength > 0.05f || errStrength > 0.05f || isCyber) receptorActiveStroke else receptorIdleStroke,
                            )

                            if (pressStrength > 0.05f || errStrength > 0.05f) {
                                drawLine(
                                    color = accentTint.copy(alpha = (0.55f + maxOf(pressStrength, errStrength) * 0.45f).coerceIn(0f, 1f)),
                                    start = Offset(recLeft + dp8, guideY),
                                    end = Offset(recLeft + receptorW - dp8, guideY),
                                    strokeWidth = dp2_5,
                                    cap = StrokeCap.Round,
                                )
                            }

                            val keyLayout = keyHintLayouts[lane]
                            val keyTextColor = when {
                                errStrength > 0.05f -> colors.error
                                pressStrength > 0.15f -> if (colors.isDark) Color.White else accentTint
                                else -> colors.textMuted.copy(alpha = if (colors.isDark) 0.90f else 0.92f)
                            }
                            drawText(
                                textLayoutResult = keyLayout,
                                color = keyTextColor,
                                topLeft = Offset(
                                    x = laneCx - keyLayout.size.width * 0.5f,
                                    y = recTop + recSize.height * 0.5f - keyLayout.size.height * 0.5f,
                                ),
                            )
                        }

                        // 4. Wrong tap flash marker
                        engine.wrongTapMarker?.let { marker ->
                            drawRoundRect(
                                color = colors.error.copy(alpha = marker.alpha * 0.85f),
                                topLeft = Offset(marker.lane * laneW + dp5 + shakeX, marker.topY * h),
                                size = Size(rawWidth, marker.height * h),
                                cornerRadius = tileCornerRadius,
                            )
                        }

                        // 4b. Glowing horizontal chord connector bridges drawn behind paired chord tiles
                        val fadeInActive = engine.hasFadeInModifier
                        val tiles = engine.tiles
                        for (i in tiles.indices) {
                            val a = tiles[i]
                            if (!a.isChord || a.state == TileState.HIT || a.state == TileState.MISSED) continue
                            val aTop = a.topY * h + tilePadY
                            val aHeight = (a.height * h - tilePadY * 2).coerceAtLeast(12f)
                            if (aTop > h + 40f || aTop + aHeight < -40f) continue

                            var nextPartner: Tile? = null
                            var nextLane = Int.MAX_VALUE
                            for (j in tiles.indices) {
                                if (i == j) continue
                                val b = tiles[j]
                                if (!b.isChord || b.state == TileState.HIT || b.state == TileState.MISSED) continue
                                if (b.lane <= a.lane || b.lane >= nextLane) continue
                                val sameRow = abs(a.beatTimeSec - b.beatTimeSec) <= 0.01f &&
                                    abs(a.bottomY - b.bottomY) <= 0.012f
                                if (sameRow) {
                                    nextLane = b.lane
                                    nextPartner = b
                                }
                            }
                            if (nextPartner != null) {
                                val alphaA = tileFadeInAlpha(a, fadeInActive)
                                val alphaB = tileFadeInAlpha(nextPartner, fadeInActive)
                                val bridgeAlpha = minOf(alphaA, alphaB)
                                if (bridgeAlpha > 0.01f) {
                                    val startX = (a.lane + 0.5f) * laneW + shakeX
                                    val endX = (nextPartner.lane + 0.5f) * laneW + shakeX
                                    val bridgeY = aTop + aHeight * 0.5f
                                    val bridgeColor = if (a.isGold || nextPartner.isGold || engine.isFever) {
                                        colors.gold
                                    } else {
                                        reactiveAccent
                                    }
                                    drawLine(
                                        color = bridgeColor.copy(alpha = 0.28f * bridgeAlpha),
                                        start = Offset(startX, bridgeY),
                                        end = Offset(endX, bridgeY),
                                        strokeWidth = dp11,
                                        cap = StrokeCap.Round,
                                    )
                                    drawLine(
                                        color = bridgeColor.copy(alpha = 0.88f * bridgeAlpha),
                                        start = Offset(startX, bridgeY),
                                        end = Offset(endX, bridgeY),
                                        strokeWidth = dp3,
                                        cap = StrokeCap.Round,
                                    )
                                }
                            }
                        }

                        // 5. Tiles
                        for (i in tiles.indices) {
                            val tile = tiles[i]
                            val rawLeft = tile.lane * laneW + tilePadX + shakeX
                            val rawTop = tile.topY * h + tilePadY
                            val rawHeight = (tile.height * h - tilePadY * 2).coerceAtLeast(12f)

                            if (rawTop > h + 40f || rawTop + rawHeight < -40f) continue

                            val visAlpha = tileFadeInAlpha(tile, fadeInActive)
                            if (visAlpha <= 0.01f) continue

                            if (tile.isLong && tile.hasSlant) {
                                val isGoldTile = tile.isGold && !tile.isStartTile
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
                                        val hitTint = if (isGoldTile) colors.gold else colors.tileLong
                                        drawPath(
                                            path = slantPath,
                                            color = hitTint.copy(alpha = fade * 0.24f),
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
                                        val hiColor = if (isGoldTile) {
                                            goldBorder.copy(alpha = 0.26f * visAlpha)
                                        } else if (visAlpha < 0.999f) {
                                            ribbonHighlightColor.copy(alpha = ribbonHighlightColor.alpha * visAlpha)
                                        } else {
                                            ribbonHighlightColor
                                        }
                                        val stemColor = if (isGoldTile) {
                                            goldBorder.copy(alpha = 0.55f * visAlpha)
                                        } else if (visAlpha < 0.999f) {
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

                                        if (isGoldTile) {
                                            if (isCyber) {
                                                drawPath(
                                                    path = slantPath,
                                                    color = cyberGoldRim.copy(alpha = 0.24f * cyberHaloAlphaScale * visAlpha),
                                                    style = cyberSlantGlowStroke,
                                                )
                                            }
                                            drawPath(
                                                path = slantPath,
                                                color = if (visAlpha < 0.999f) goldBorderAlpha.copy(alpha = goldBorderAlpha.alpha * visAlpha) else goldBorderAlpha,
                                                style = goldSlantOuterStroke,
                                            )
                                            drawPath(
                                                path = slantPath,
                                                brush = goldRibbonBrush,
                                                style = ribbonStroke,
                                                alpha = visAlpha,
                                            )
                                        } else {
                                            if (isCyber) {
                                                drawPath(
                                                    path = slantPath,
                                                    color = cyberHoldRim.copy(alpha = 0.24f * cyberHaloAlphaScale * visAlpha),
                                                    style = cyberSlantGlowStroke,
                                                )
                                                drawPath(
                                                    path = slantPath,
                                                    color = cyberHoldRim.copy(alpha = 0.92f * visAlpha),
                                                    style = cyberSlantRimStroke,
                                                )
                                            } else if (isHoliday) {
                                                drawPath(
                                                    path = slantPath,
                                                    color = if (visAlpha < 0.999f) holidayFrostRim.copy(alpha = holidayFrostRim.alpha * visAlpha) else holidayFrostRim,
                                                    style = frostSlantOuterStroke,
                                                )
                                            }
                                            val bodyColor = if (visAlpha < 0.999f) {
                                                colors.tileLong.copy(alpha = colors.tileLong.alpha * visAlpha)
                                            } else {
                                                colors.tileLong
                                            }
                                            drawPath(
                                                path = slantPath,
                                                color = bodyColor,
                                                style = ribbonStroke,
                                            )
                                        }

                                        drawPath(
                                            path = slantPath,
                                            color = hiColor,
                                            style = highlightRibbonStroke,
                                        )

                                        val fillFrac = tile.holdProgress.coerceIn(0f, 1f)
                                        if (fillFrac > 0.01f) {
                                            val rawFillColor = when {
                                                isGoldTile -> goldBorder
                                                isHoliday -> holidayLongFill
                                                engine.multiplier >= 3 -> colors.gold
                                                else -> colors.accent
                                            }
                                            val fillColor = rawFillColor.copy(alpha = 0.88f * visAlpha)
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

                                        // Holiday snow cap at the top crown + frost sparkle near the head
                                        if (isHoliday && !isGoldTile) {
                                            val capX = tile.centerXAtProgress(1f) * w + shakeX
                                            val capY = (bottomYPx - inset) - spanY
                                            drawArc(
                                                color = holidaySnowWhite.copy(alpha = 0.85f * visAlpha),
                                                startAngle = 195f,
                                                sweepAngle = 150f,
                                                useCenter = false,
                                                topLeft = Offset(capX - halfWidth * 0.78f, capY - halfWidth * 0.78f),
                                                size = Size(halfWidth * 1.56f, halfWidth * 1.56f),
                                                style = Stroke(width = dp4_5, cap = StrokeCap.Round),
                                            )
                                            val headX = tile.centerXAtProgress(0f) * w + shakeX
                                            val headY = bottomYPx - inset
                                            drawLine(
                                                color = whiteHalfAlpha.copy(alpha = whiteHalfAlpha.alpha * visAlpha),
                                                start = Offset(headX - dp12, headY + dp4),
                                                end = Offset(headX - dp4, headY - dp6),
                                                strokeWidth = dp2,
                                                cap = StrokeCap.Round,
                                            )
                                        }

                                        // Bend dots + directional swipe chevrons along sortedHoldPath segments
                                        val nodes = tile.sortedHoldPath
                                        val chevronColor = if (isGoldTile) {
                                            goldBadgeColor.copy(alpha = 0.90f * visAlpha)
                                        } else {
                                            nodeTextColor.copy(alpha = nodeTextColor.alpha * visAlpha)
                                        }
                                        val dotNodeColor = if (isGoldTile) {
                                            goldBadgeColor.copy(alpha = 0.65f * visAlpha)
                                        } else if (visAlpha < 0.999f) {
                                            nodeTextColor.copy(alpha = nodeTextColor.alpha * visAlpha)
                                        } else {
                                            nodeTextColor
                                        }
                                        for (nIdx in 0 until nodes.lastIndex) {
                                            val a = nodes[nIdx]
                                            val b = nodes[nIdx + 1]
                                            if (a.lane != b.lane) {
                                                val ax = tile.centerXAtProgress(a.progress) * w + shakeX
                                                val ay = (bottomYPx - inset) - a.progress * spanY
                                                val bx = tile.centerXAtProgress(b.progress) * w + shakeX
                                                val by = (bottomYPx - inset) - b.progress * spanY
                                                val segDx = bx - ax
                                                val segDy = by - ay
                                                val segLen = sqrt(segDx * segDx + segDy * segDy)
                                                if (segLen > dp12) {
                                                    val vx = segDx / segLen
                                                    val vy = segDy / segLen
                                                    val nx = -vy
                                                    val ny = vx
                                                    val midX = (ax + bx) * 0.5f
                                                    val midY = (ay + by) * 0.5f
                                                    drawDirectionChevron(
                                                        path = chevronPath,
                                                        cx = midX,
                                                        cy = midY,
                                                        vx = vx,
                                                        vy = vy,
                                                        nx = nx,
                                                        ny = ny,
                                                        arm = chevronArm,
                                                        back = chevronBack,
                                                        color = chevronColor,
                                                        stroke = chevronStroke,
                                                    )
                                                }
                                            }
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

                                        if (isGoldTile) {
                                            val badgeX = tile.centerXAtProgress(0f) * w + shakeX
                                            val badgeY = (bottomYPx - inset - dp24).coerceAtLeast(rawTop + dp14)
                                            drawText(
                                                textLayoutResult = goldBadgeLayout,
                                                color = goldBadgeColor,
                                                topLeft = Offset(
                                                    x = badgeX - goldBadgeLayout.size.width * 0.5f,
                                                    y = badgeY - goldBadgeLayout.size.height * 0.5f,
                                                ),
                                                alpha = visAlpha,
                                            )
                                        }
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
                                    val hitColor = if (tile.isGold) colors.gold else colors.tilePrimary
                                    drawRoundRect(
                                        color = hitColor.copy(alpha = fade * 0.24f),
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
                                        if (isCyber) {
                                            drawRoundRect(
                                                color = cyberGoldRim.copy(alpha = 0.28f * cyberHaloAlphaScale * visAlpha),
                                                topLeft = Offset(rawLeft - dp1_5, rawTop - dp1_5),
                                                size = Size(rawWidth + dp3, rawHeight + dp3),
                                                cornerRadius = cyberTileGlowCr,
                                                style = cyberGlowStroke,
                                            )
                                        }
                                        drawRoundRect(
                                            color = if (visAlpha < 0.999f) goldBorderAlpha.copy(alpha = goldBorderAlpha.alpha * visAlpha) else goldBorderAlpha,
                                            topLeft = Offset(rawLeft + dp2, rawTop + dp2),
                                            size = Size((rawWidth - dp4).coerceAtLeast(4f), (rawHeight - dp4).coerceAtLeast(4f)),
                                            cornerRadius = goldInnerCr,
                                            style = goldBorderStroke,
                                        )
                                    } else if (isCyber) {
                                        val rimColor = if (tile.isLong && !tile.isStartTile) cyberHoldRim else cyberTapRim
                                        drawRoundRect(
                                            color = rimColor.copy(alpha = 0.26f * cyberHaloAlphaScale * visAlpha),
                                            topLeft = Offset(rawLeft - dp1_5, rawTop - dp1_5),
                                            size = Size(rawWidth + dp3, rawHeight + dp3),
                                            cornerRadius = cyberTileGlowCr,
                                            style = cyberGlowStroke,
                                        )
                                        drawRoundRect(
                                            color = rimColor.copy(alpha = 0.92f * visAlpha),
                                            topLeft = Offset(rawLeft + dp1, rawTop + dp1),
                                            size = Size((rawWidth - dp2).coerceAtLeast(4f), (rawHeight - dp2).coerceAtLeast(4f)),
                                            cornerRadius = frostInnerCr,
                                            style = cyberBorderStroke,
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

                        // 8. Floating score/combo labels (scale-pop + soft pill backing for contrast)
                        for (i in engine.floatingLabels.indices) {
                            val lbl = engine.floatingLabels[i]
                            val p = lbl.progress.coerceIn(0f, 1f)
                            val alpha = if (p < 0.65f) 1f else ((1f - p) / 0.35f).coerceIn(0f, 1f)
                            val popScale = when {
                                p < 0.14f -> 0.84f + (p / 0.14f) * 0.24f
                                p < 0.28f -> 1.08f - ((p - 0.14f) / 0.14f) * 0.08f
                                else -> 1f
                            }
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
                            val cx = (lbl.lane + 0.5f) * laneW + shakeX
                            val cy = lbl.y * h
                            val pillW = cached.size.width + dp12
                            val pillH = cached.size.height + dp4
                            withTransform({
                                scale(scaleX = popScale, scaleY = popScale, pivot = Offset(cx, cy))
                            }) {
                                drawRoundRect(
                                    color = floatPillBg.copy(alpha = floatPillBg.alpha * alpha),
                                    topLeft = Offset(cx - pillW * 0.5f, cy - pillH * 0.5f),
                                    size = Size(pillW, pillH),
                                    cornerRadius = floatPillCr,
                                )
                                drawText(
                                    textLayoutResult = cached,
                                    color = lblColor,
                                    topLeft = Offset(
                                        x = cx - cached.size.width * 0.5f,
                                        y = cy - cached.size.height * 0.5f,
                                    ),
                                    alpha = alpha,
                                )
                            }
                        }
                    }
                }
        )

        // Layer 3: Razor-sharp un-tilted live judgment popup (PERFECT/GREAT/GOOD/MISS + EARLY/LATE ms)
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val centerX = w * 0.5f
                    val baseCenterY = (GameEngine.HIT_ZONE_Y - 0.08f) * h
                    val dp4 = 4.dp.toPx()
                    val dp5 = 5.dp.toPx()
                    val dp8 = 8.dp.toPx()
                    val dp10 = 10.dp.toPx()
                    val dp12 = 12.dp.toPx()
                    val dp20 = 20.dp.toPx()
                    val pillCr = CornerRadius(dp12, dp12)
                    val subPillCr = CornerRadius(dp8, dp8)
                    val borderStroke = Stroke(width = 1.4.dp.toPx())
                    val subBorderStroke = Stroke(width = 1.dp.toPx())

                    onDrawBehind {
                        // Subscribe to per-frame updates
                        val _tick = engine.frameTick
                        val popup = engine.effects.activeJudgment
                        if (!popup.active) return@onDrawBehind

                        val p = popup.progress.coerceIn(0f, 1f)
                        val alpha = if (p < 0.60f) 1f else ((1f - p) / 0.40f).coerceIn(0f, 1f)
                        if (alpha <= 0.01f) return@onDrawBehind

                        val popScale = when {
                            p < 0.14f -> {
                                val u = p / 0.14f
                                0.78f + (1f - (1f - u) * (1f - u)) * 0.36f
                            }
                            p < 0.28f -> {
                                val u = (p - 0.14f) / 0.14f
                                1.14f - u * 0.14f
                            }
                            else -> 1f
                        }

                        val jColor = when (popup.judgment) {
                            HitJudgment.PERFECT -> colors.ok
                            HitJudgment.GREAT -> colors.accent
                            HitJudgment.GOOD -> colors.gold
                            HitJudgment.MISS -> colors.error
                        }
                        val jLayout = judgmentLayouts[popup.judgment.ordinal]
                        val cy = baseCenterY - p * dp8
                        val pillW = jLayout.size.width + dp20
                        val pillH = jLayout.size.height + dp8

                        withTransform({
                            scale(scaleX = popScale, scaleY = popScale, pivot = Offset(centerX, cy))
                        }) {
                            drawRoundRect(
                                color = pillScrimBg.copy(alpha = pillScrimBg.alpha * alpha),
                                topLeft = Offset(centerX - pillW * 0.5f, cy - pillH * 0.5f),
                                size = Size(pillW, pillH),
                                cornerRadius = pillCr,
                            )
                            drawRoundRect(
                                color = jColor.copy(alpha = 0.72f * alpha),
                                topLeft = Offset(centerX - pillW * 0.5f, cy - pillH * 0.5f),
                                size = Size(pillW, pillH),
                                cornerRadius = pillCr,
                                style = borderStroke,
                            )
                            // Crisp dark/light text outline offset for readability over bright tiles
                            val outlineColor = if (colors.isDark) Color.Black else Color.White
                            drawText(
                                textLayoutResult = jLayout,
                                color = outlineColor,
                                topLeft = Offset(
                                    x = centerX - jLayout.size.width * 0.5f,
                                    y = cy - jLayout.size.height * 0.5f + 1f,
                                ),
                                alpha = alpha * 0.55f,
                            )
                            drawText(
                                textLayoutResult = jLayout,
                                color = jColor,
                                topLeft = Offset(
                                    x = centerX - jLayout.size.width * 0.5f,
                                    y = cy - jLayout.size.height * 0.5f,
                                ),
                                alpha = alpha,
                            )

                            val offsetMs = popup.offsetMs
                            if (offsetMs != null && popup.judgment != HitJudgment.MISS && abs(offsetMs) >= ScoreKeeper.EARLY_LATE_DISPLAY_MS) {
                                val rounded = offsetMs.roundToInt().coerceIn(-165, 165)
                                var cachedOffset = offsetLabelCache[rounded]
                                if (cachedOffset == null) {
                                    if (offsetLabelCache.size >= 340) offsetLabelCache.clear()
                                    val subText = if (rounded < 0) {
                                        "РАНО $rounded мс"
                                    } else {
                                        "ПОЗДНО +$rounded мс"
                                    }
                                    cachedOffset = textMeasurer.measure(
                                        text = subText,
                                        style = offsetBadgeStyle,
                                        maxLines = 1,
                                    )
                                    offsetLabelCache[rounded] = cachedOffset
                                }
                                val subColor = if (rounded < 0) colors.accent else colors.gold
                                val subW = cachedOffset.size.width + dp12
                                val subH = cachedOffset.size.height + dp4
                                val rawSubCy = cy + pillH * 0.5f + dp5 + subH * 0.5f
                                val maxSubCy = (GameEngine.HIT_ZONE_Y - 0.045f) * h - subH * 0.5f
                                val subCy = minOf(rawSubCy, maxSubCy)
                                drawRoundRect(
                                    color = pillScrimBg.copy(alpha = pillScrimBg.alpha * alpha),
                                    topLeft = Offset(centerX - subW * 0.5f, subCy - subH * 0.5f),
                                    size = Size(subW, subH),
                                    cornerRadius = subPillCr,
                                )
                                drawRoundRect(
                                    color = subColor.copy(alpha = 0.58f * alpha),
                                    topLeft = Offset(centerX - subW * 0.5f, subCy - subH * 0.5f),
                                    size = Size(subW, subH),
                                    cornerRadius = subPillCr,
                                    style = subBorderStroke,
                                )
                                drawText(
                                    textLayoutResult = cachedOffset,
                                    color = subColor,
                                    topLeft = Offset(
                                        x = centerX - cachedOffset.size.width * 0.5f,
                                        y = subCy - cachedOffset.size.height * 0.5f,
                                    ),
                                    alpha = alpha,
                                )
                            }
                        }
                    }
                }
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDirectionChevron(
    path: Path,
    cx: Float,
    cy: Float,
    vx: Float,
    vy: Float,
    nx: Float,
    ny: Float,
    arm: Float,
    back: Float,
    color: Color,
    stroke: Stroke,
) {
    path.rewind()
    val tipX = cx + vx * (back * 0.55f)
    val tipY = cy + vy * (back * 0.55f)
    val tailX = cx - vx * (back * 0.65f)
    val tailY = cy - vy * (back * 0.65f)
    path.moveTo(tailX + nx * arm, tailY + ny * arm)
    path.lineTo(tipX, tipY)
    path.lineTo(tailX - nx * arm, tailY - ny * arm)
    drawPath(
        path = path,
        color = color,
        style = stroke,
    )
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
