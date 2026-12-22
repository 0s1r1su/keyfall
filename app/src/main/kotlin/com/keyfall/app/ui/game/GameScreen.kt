package com.keyfall.app.ui.game

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.GameOverReason
import com.keyfall.app.game.GamePhase
import com.keyfall.app.game.TileState
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.theme.KeyfallTheme
import java.util.Locale
import kotlin.math.sin

@Composable
fun GameScreen(
    launchConfig: GameLaunchConfig,
    synth: PianoSynth,
    hapticsEnabled: Boolean,
    audioOffsetMs: Int,
    bestScoreBefore: Int,
    onTrackCompleted: (String) -> Unit = {},
    onSaveScore: (
        score: Int,
        maxCombo: Int,
        rank: TrackRank,
        finishedMelody: Boolean,
        isPlaylist: Boolean,
        playlistId: String?,
    ) -> Boolean,
    onExitToMenu: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val engine = remember(launchConfig, audioOffsetMs) {
        var engineRef: GameEngine? = null
        val created = GameEngine(
            track = launchConfig.primaryTrack,
            synth = synth,
            audioOffsetMs = audioOffsetMs,
            onHapticTick = { strong ->
                if (hapticsEnabled) {
                    haptic.performHapticFeedback(
                        if (strong) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove
                    )
                }
            },
            onGameFinished = { score, maxCombo, rank ->
                val eng = engineRef
                val finishedMelody = eng != null &&
                    ((!eng.track.isEndless && eng.isEndlessMode) || eng.isPlaylistCompleted)
                onSaveScore(
                    score,
                    maxCombo,
                    rank,
                    finishedMelody,
                    launchConfig.isPlaylist,
                    launchConfig.playlistId,
                )
            },
            launchConfig = launchConfig,
            onTrackCompleted = onTrackCompleted,
        )
        engineRef = created
        created
    }

    DisposableEffect(engine) {
        onDispose { engine.dispose() }
    }

    LaunchedEffect(engine) {
        var lastNanos = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = (now - lastNanos) / 1_000_000_000f
            lastNanos = now
            engine.update(dt)
        }
    }

    GameScreenContent(
        engine = engine,
        bestScoreBefore = bestScoreBefore,
        onExitToMenu = onExitToMenu,
    )
}

@Composable
fun GameScreenContent(
    engine: GameEngine,
    bestScoreBefore: Int,
    onExitToMenu: () -> Unit,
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
    ) {
        Canvas(
            modifier = Modifier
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

            // 3. Subtle sweet-spot guide line + Fever golden pulse glow
            val guideY = GameEngine.HIT_ZONE_Y * h
            val feverGlow = engine.feverIntensity
            if (feverGlow > 0.01f) {
                val pulseBoost = engine.feverPulse
                // Soft warm golden ambient glow rising from the bottom
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            colors.gold.copy(alpha = feverGlow * (0.08f + 0.07f * pulseBoost)),
                        ),
                        startY = h * 0.55f,
                        endY = h,
                    ),
                    topLeft = Offset(0f, h * 0.55f),
                    size = Size(w, h * 0.45f),
                )
                // Glowing Fever hit-zone band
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

            for (tile in engine.tiles) {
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

                    fun slantX(p: Float): Float =
                        tile.centerXAtProgress(p.coerceIn(0f, 1f)) * w + shakeX

                    fun slantY(p: Float): Float =
                        (bottomYPx - inset) - p.coerceIn(0f, 1f) * spanY

                    fun buildSlantPath(pStart: Float, pEnd: Float): Path {
                        val s = pStart.coerceIn(0f, 1f)
                        val e = pEnd.coerceIn(s, 1f)
                        val samples = ArrayList<Float>(20)
                        val steps = 16
                        for (step in 0..steps) {
                            samples.add(s + (e - s) * (step.toFloat() / steps))
                        }
                        for (node in tile.holdPath) {
                            if (node.progress > s && node.progress < e) {
                                samples.add(node.progress)
                            }
                        }
                        samples.sort()
                        val path = Path()
                        val firstP = samples.first()
                        path.moveTo(slantX(firstP), slantY(firstP))
                        for (idx in 1 until samples.size) {
                            val p = samples[idx]
                            if (p - samples[idx - 1] > 1e-4f) {
                                path.lineTo(slantX(p), slantY(p))
                            }
                        }
                        return path
                    }

                    val fullPath = buildSlantPath(0f, 1f)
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
                                path = fullPath,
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
                                path = fullPath,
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
                                    path = fullPath,
                                    color = colors.tileShadow,
                                    style = ribbonStroke,
                                )
                            }

                            drawPath(
                                path = fullPath,
                                color = colors.tileLong,
                                style = ribbonStroke,
                            )

                            drawPath(
                                path = fullPath,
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
                                val fillPath = buildSlantPath(0f, fillFrac)
                                drawPath(
                                    path = fillPath,
                                    color = fillColor,
                                    style = ribbonStroke,
                                )
                            }

                            drawPath(
                                path = fullPath,
                                color = colors.tileStem,
                                style = Stroke(
                                    width = 3.dp.toPx(),
                                    cap = StrokeCap.Round,
                                    join = StrokeJoin.Round,
                                ),
                            )

                            for (node in tile.holdPath) {
                                if (node.progress in 0.02f..0.98f) {
                                    val kx = slantX(node.progress)
                                    val ky = slantY(node.progress)
                                    drawCircle(
                                        color = colors.tileText.copy(alpha = 0.72f),
                                        radius = 4.5.dp.toPx(),
                                        center = Offset(kx, ky),
                                    )
                                }
                            }

                            val indicatorP = if (tile.state == TileState.HOLDING) fillFrac else 0f
                            val ringX = slantX(indicatorP)
                            val ringY = slantY(indicatorP)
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

                        // Soft drop shadow (or subtle ambient glow in night mode)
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

                        // Subtle top edge highlight for tactile depth
                        drawRoundRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(colors.tileHighlight, Color.Transparent),
                                startY = rawTop,
                                endY = rawTop + 26.dp.toPx(),
                            ),
                            topLeft = Offset(rawLeft, rawTop),
                            size = Size(rawWidth, rawHeight.coerceAtMost(30.dp.toPx())),
                            cornerRadius = CornerRadius(cornerPx, cornerPx),
                        )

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
                            // Crisp twin-pip accent so players instantly recognize double-tap chords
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
            for (r in engine.ripples) {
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

            // 7. Minimalist particles
            for (p in engine.particles) {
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
            for (lbl in engine.floatingLabels) {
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

        // Top Floating HUD
        GameTopHud(
            engine = engine,
            onPauseClick = {
                if (engine.phase == GamePhase.PLAYING) engine.pause()
                else if (engine.phase == GamePhase.READY) onExitToMenu()
            },
        )

        // Speed-up / Endless mode banner
        val banner = engine.speedBannerText
        if (banner != null && engine.speedBannerAlpha > 0.02f) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = if (engine.isPlaylistMode) 158.dp else 132.dp),
                shape = RoundedCornerShape(999.dp),
                color = colors.buttonBg.copy(alpha = engine.speedBannerAlpha * 0.94f),
            ) {
                Text(
                    text = banner,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    color = colors.buttonFg.copy(alpha = engine.speedBannerAlpha),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                )
            }
        }

        // Hint pill before first tap
        AnimatedVisibility(
            visible = engine.phase == GamePhase.READY,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = if (engine.isPlaylistMode) 166.dp else 142.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = colors.card.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, colors.hairline),
            ) {
                Text(
                    text = "Нажми «СТАРТ» · Удерживай длинные плитки",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textMuted,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }

        // Pause Overlay
        AnimatedVisibility(
            visible = engine.phase == GamePhase.PAUSED,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            PauseOverlay(
                trackTitle = engine.track.title,
                score = engine.score,
                onResume = { engine.resume() },
                onRestart = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }

        // Game Over Overlay (snapshot prevents "Финиш / 0" flash during fade-out)
        AnimatedVisibility(
            visible = engine.phase == GamePhase.GAME_OVER,
            enter = fadeIn() + scaleIn(initialScale = 0.94f),
            exit = fadeOut(tween(120)),
        ) {
            GameOverOverlay(
                engine = engine,
                bestScoreBefore = bestScoreBefore,
                onReplay = { engine.reset() },
                onMenu = onExitToMenu,
            )
        }
    }
}

@Composable
private fun GameTopHud(
    engine: GameEngine,
    onPauseClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    val comboScale by animateFloatAsState(
        targetValue = if (engine.combo > 0) 1f else 0.85f,
        animationSpec = spring(stiffness = 700f, dampingRatio = 0.6f),
        label = "comboScale",
    )
    val smoothProgress by animateFloatAsState(
        targetValue = engine.melodyProgress,
        animationSpec = tween(durationMillis = 160),
        label = "melodyProgress",
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        // Melody progress bar — smoothly hides once melody completes & Endless Mode begins
        AnimatedVisibility(
            visible = !engine.isEndlessMode,
            exit = fadeOut(tween(420)) + shrinkVertically(tween(420)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(5.dp)
                        .background(colors.hairline.copy(alpha = 0.85f), RoundedCornerShape(999.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(smoothProgress.coerceIn(0f, 1f))
                            .height(5.dp)
                            .background(
                                color = if (engine.multiplier >= 4) colors.gold else colors.accent,
                                shape = RoundedCornerShape(999.dp),
                            )
                    )
                }
                Text(
                    text = "${(smoothProgress * 100).toInt()}%",
                    style = TextStyle(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = colors.textMuted,
                    ),
                )
            }
        }

        if (engine.isPlaylistMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = colors.card.copy(alpha = 0.90f),
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Text(
                        text = "${engine.playlistIndex + 1}/${engine.playlistTotal} · ${engine.track.title}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Surface(
                onClick = onPauseClick,
                shape = CircleShape,
                color = colors.card.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.size(42.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = if (engine.phase == GamePhase.READY) "←" else "❚❚",
                        fontSize = if (engine.phase == GamePhase.READY) 18.sp else 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textPrimary,
                    )
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "${engine.score}",
                    style = TextStyle(
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Black,
                        fontFeatureSettings = "tnum",
                        color = colors.textPrimary,
                        letterSpacing = (-1).sp,
                    ),
                )
                if (engine.combo >= 2) {
                    val (bg, fg) = when {
                        engine.isFever -> colors.goldSoft to colors.gold
                        engine.multiplier >= 2 -> colors.accentSoft to colors.accent
                        else -> colors.surface to colors.textMuted
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = bg,
                        modifier = Modifier.scale(comboScale),
                    ) {
                        val comboLabel = if (engine.isFever) {
                            "FEVER · ${engine.combo}  ×${engine.multiplier}"
                        } else {
                            "${engine.combo} КОМБО  ·  ×${engine.multiplier}"
                        }
                        Text(
                            text = comboLabel,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = fg,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (engine.isEndlessMode) colors.accentSoft.copy(alpha = 0.95f) else colors.card.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, if (engine.isEndlessMode) colors.accent.copy(alpha = 0.4f) else colors.hairline),
            ) {
                val formattedSpeed = String.format(Locale.US, "%.2f×", engine.speedRatio)
                Text(
                    text = if (engine.isEndlessMode) {
                        "∞ $formattedSpeed"
                    } else {
                        formattedSpeed
                    },
                    style = TextStyle(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                        color = if (engine.isEndlessMode) colors.accent else colors.textMuted,
                    ),
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                )
            }
        }
    }
}

@Composable
private fun PauseOverlay(
    trackTitle: String,
    score: Int,
    onResume: () -> Unit,
    onRestart: () -> Unit,
    onMenu: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp),
            shape = RoundedCornerShape(26.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = 12.dp,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "ПАУЗА",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = trackTitle,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Счёт: $score",
                    fontSize = 14.sp,
                    color = colors.textMuted,
                )
                Spacer(modifier = Modifier.height(22.dp))

                Button(
                    onClick = onResume,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text("Продолжить", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = onRestart,
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Text("Заново", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onMenu,
                        modifier = Modifier
                            .weight(1f)
                            .height(46.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                    ) {
                        Text("Меню", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun GameOverOverlay(
    engine: GameEngine,
    bestScoreBefore: Int,
    onReplay: () -> Unit,
    onMenu: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    val bestNow = maxOf(bestScoreBefore, engine.score)
    val perfectPct = if (engine.totalHits > 0) {
        (engine.perfectHits * 100) / engine.totalHits
    } else {
        0
    }
    val reasonLabel = when {
        engine.isPlaylistCompleted -> "ПЛЕЙЛИСТ ПРОЙДЕН"
        engine.gameOverReason == GameOverReason.MISSED_TILE -> "Плитка ускользнула"
        engine.gameOverReason == GameOverReason.WRONG_TAP -> "Промах мимо плитки"
        else -> "Финиш"
    }
    val overlayTitle = if (engine.isPlaylistMode && !engine.playlistName.isNullOrBlank()) {
        engine.playlistName!!
    } else {
        engine.track.title
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.scrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {},
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            shape = RoundedCornerShape(28.dp),
            color = colors.card,
            border = BorderStroke(1.dp, colors.hairline),
            shadowElevation = 16.dp,
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (engine.isNewRecord && engine.score > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.goldSoft,
                    ) {
                        Text(
                            text = "★  НОВЫЙ РЕКОРД",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            color = colors.gold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }

                Text(
                    text = reasonLabel.uppercase(),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    color = if (engine.isPlaylistCompleted) colors.ok else colors.textLight,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = overlayTitle,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                )
                if (engine.isPlaylistMode) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (engine.isPlaylistCompleted) {
                            "${engine.playlistTotal} из ${engine.playlistTotal} треков"
                        } else {
                            "Трек ${engine.playlistIndex + 1}/${engine.playlistTotal} · ${engine.track.title}"
                        },
                        fontSize = 12.sp,
                        color = colors.textMuted,
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        text = "${engine.score}",
                        style = TextStyle(
                            fontSize = 54.sp,
                            fontWeight = FontWeight.Black,
                            fontFeatureSettings = "tnum",
                            color = colors.textPrimary,
                        ),
                    )
                    if (engine.achievedRank != TrackRank.NONE) {
                        val (rankBg, rankFg) = when (engine.achievedRank) {
                            TrackRank.S -> colors.goldSoft to colors.gold
                            TrackRank.A -> colors.accentSoft to colors.accent
                            TrackRank.B -> colors.okSoft to colors.ok
                            TrackRank.C -> colors.surface to colors.textMuted
                            TrackRank.NONE -> colors.surface to colors.textMuted
                        }
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = rankBg,
                            border = BorderStroke(1.5.dp, rankFg.copy(alpha = 0.45f)),
                            modifier = Modifier.size(54.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = engine.achievedRank.label,
                                    fontSize = 28.sp,
                                    fontWeight = FontWeight.Black,
                                    color = rankFg,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surface, RoundedCornerShape(16.dp))
                        .padding(vertical = 12.dp, horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    StatCell(label = "РЕКОРД", value = "$bestNow")
                    StatCell(label = "КОМБО", value = "×${engine.maxCombo}")
                    StatCell(label = "ТОЧНОСТЬ", value = "$perfectPct%")
                }

                Spacer(modifier = Modifier.height(22.dp))

                Button(
                    onClick = onReplay,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text("Сыграть ещё раз", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onMenu,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, colors.hairline),
                ) {
                    Text("К списку мелодий", color = colors.textPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    val colors = KeyfallTheme.colors
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = TextStyle(
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
                color = colors.textPrimary,
            ),
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
            color = colors.textLight,
        )
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
fun GameScreenPreview() {
    val synth = remember { PianoSynth() }
    val engine = remember {
        GameEngine(
            track = TrackLibrary.tracks.first(),
            synth = synth,
            audioOffsetMs = 0,
            onHapticTick = {},
            onGameFinished = { _, _, _ -> false },
        )
    }
    KeyfallTheme(darkTheme = true) {
        GameScreenContent(
            engine = engine,
            bestScoreBefore = 120,
            onExitToMenu = {},
        )
    }
}
