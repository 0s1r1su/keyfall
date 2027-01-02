package com.keyfall.app.ui.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.PlatformAlbumArt
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.Track
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.format1f
import com.keyfall.app.util.ioDispatcher
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrackCard(
    track: Track,
    bestScore: Int,
    bestRank: TrackRank,
    stars: Int,
    isCompleted: Boolean,
    preferredSpeed: Float,
    isPreviewing: Boolean,
    onTogglePreview: () -> Unit,
    onDelete: (() -> Unit)?,
    onClick: () -> Unit,
    isFullCombo: Boolean = false,
    isAllPerfect: Boolean = false,
) {
    val colors = KeyfallTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.975f else 1f,
        animationSpec = spring(stiffness = 650f, dampingRatio = 0.7f),
        label = "cardScale",
    )
    val thumbBitmap by produceState<ImageBitmap?>(initialValue = null, track.albumArtPath) {
        val p = track.albumArtPath
        value = if (!p.isNullOrBlank()) {
            withContext(ioDispatcher) {
                try {
                    PlatformAlbumArt.decodeThumbnail(p)
                } catch (_: Exception) {
                    null
                }
            }
        } else {
            null
        }
    }

    val (badgeBg, badgeFg) = when (track.difficulty) {
        Difficulty.EASY -> colors.okSoft to colors.ok
        Difficulty.MEDIUM -> colors.accentSoft to colors.accent
        Difficulty.HARD -> colors.errorSoft to colors.error
        Difficulty.ENDLESS -> colors.goldSoft to colors.gold
        Difficulty.EXPERT -> colors.buttonBg to colors.buttonFg
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .scale(scale)
            .clip(RoundedCornerShape(20.dp))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        color = colors.card,
        border = BorderStroke(
            width = if (isPreviewing) 1.5.dp else 1.dp,
            color = if (isPreviewing) colors.accent else colors.hairline,
        ),
        shadowElevation = if (pressed || colors.isDark) 0.dp else 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (thumbBitmap != null) {
                Image(
                    bitmap = thumbBitmap!!,
                    contentDescription = track.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(12.dp)),
                )
                Spacer(modifier = Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (track.isHoliday) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.accentSoft,
                        ) {
                            Text(
                                text = "❄️ НГ",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                    }
                    if (track.isCustomAudio) {
                        val formatLabel = track.audioFilePath
                            ?.substringAfterLast('.', "АУДИО")
                            ?.uppercase()
                            ?.take(5)
                            ?: "АУДИО"
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.surface,
                            border = BorderStroke(1.dp, colors.hairline),
                        ) {
                            Text(
                                text = formatLabel,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp,
                                color = colors.textPrimary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = badgeBg,
                    ) {
                        Text(
                            text = track.difficulty.label.uppercase(),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = badgeFg,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    if (bestRank != TrackRank.NONE) {
                        val (rBg, rFg) = when (bestRank) {
                            TrackRank.S -> colors.goldSoft to colors.gold
                            TrackRank.A -> colors.accentSoft to colors.accent
                            TrackRank.B -> colors.okSoft to colors.ok
                            TrackRank.C -> colors.surface to colors.textMuted
                            TrackRank.NONE -> colors.surface to colors.textMuted
                        }
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = rBg,
                            border = BorderStroke(1.dp, rFg.copy(alpha = 0.35f)),
                        ) {
                            Text(
                                text = bestRank.label,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black,
                                color = rFg,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (isAllPerfect) {
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = colors.goldSoft,
                            border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.55f)),
                        ) {
                            Text(
                                text = "AP",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 0.4.sp,
                                color = colors.gold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    } else if (isFullCombo) {
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = colors.accentSoft,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                        ) {
                            Text(
                                text = "FC",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Black,
                                letterSpacing = 0.4.sp,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    if (bestScore > 0) {
                        Text(
                            text = "★".repeat(stars) + "☆".repeat(3 - stars),
                            fontSize = 12.sp,
                            color = colors.gold,
                            letterSpacing = 1.sp,
                        )
                    }
                    if (isCompleted) {
                        val speedBadge = if (preferredSpeed > 1.005f) {
                            "⚡ ${format1f(preferredSpeed)}×"
                        } else {
                            "⚡ Скорость"
                        }
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = colors.accentSoft,
                            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.30f)),
                        ) {
                            Text(
                                text = speedBadge,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.accent,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = track.title,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (track.isCustomAudio) {
                        "${track.composer} · ${track.timedNotes.size} нот"
                    } else {
                        track.composer
                    },
                    fontSize = 13.sp,
                    color = colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            Column(horizontalAlignment = Alignment.End) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        onClick = onTogglePreview,
                        shape = CircleShape,
                        color = if (isPreviewing) colors.accent else colors.surface,
                        border = BorderStroke(
                            1.dp,
                            if (isPreviewing) colors.accent else colors.hairline,
                        ),
                        modifier = Modifier.size(38.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = if (isPreviewing) "■" else "♪",
                                fontSize = if (isPreviewing) 12.sp else 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isPreviewing) Color.White else colors.textPrimary,
                            )
                        }
                    }

                    Surface(
                        shape = CircleShape,
                        color = colors.buttonBg,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "▶",
                                fontSize = 15.sp,
                                color = colors.buttonFg,
                                modifier = Modifier.padding(start = 2.dp),
                            )
                        }
                    }
                }
                if (bestScore > 0 || onDelete != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (bestScore > 0) {
                            Text(
                                text = "$bestScore",
                                style = TextStyle(
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                    color = colors.textMuted,
                                ),
                            )
                        }
                        if (onDelete != null) {
                            Surface(
                                onClick = onDelete,
                                shape = CircleShape,
                                color = colors.errorSoft,
                                modifier = Modifier.size(26.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "✕",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
