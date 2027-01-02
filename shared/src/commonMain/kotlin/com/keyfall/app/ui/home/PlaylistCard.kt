package com.keyfall.app.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.Track
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.format1f
import com.keyfall.app.util.formatDurationMmSs

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlaylistCard(
    playlist: CustomPlaylist,
    resolvedTracks: List<Track>,
    bestScore: Int,
    bestRank: TrackRank,
    isSpeedUnlocked: Boolean,
    preferredSpeed: Float,
    onPlay: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    val canPlay = resolvedTracks.isNotEmpty()
    val totalSec = resolvedTracks.sumOf { it.durationSec.toDouble() }.toInt()
    val durationLabel = if (totalSec > 0) {
        formatDurationMmSs(totalSec)
    } else {
        null
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(enabled = canPlay, onClick = onPlay),
        shape = RoundedCornerShape(20.dp),
        color = colors.card,
        border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.38f)),
        shadowElevation = if (colors.isDark) 0.dp else 2.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                FlowRow(
                    itemVerticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.goldSoft,
                    ) {
                        Text(
                            text = "ПЛЕЙЛИСТ",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                            color = colors.gold,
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
                    if (isSpeedUnlocked) {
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
                    text = playlist.name,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                val countLabel = pluralizeTracks(resolvedTracks.size)
                val infoText = if (!canPlay) {
                    "Нет доступных треков"
                } else if (durationLabel != null) {
                    "$countLabel · $durationLabel"
                } else {
                    countLabel
                }
                Text(
                    text = infoText,
                    fontSize = 12.sp,
                    color = if (canPlay) colors.textMuted else colors.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.width(10.dp))

            Column(horizontalAlignment = Alignment.End) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Surface(
                        onClick = onEdit,
                        shape = CircleShape,
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.hairline),
                        modifier = Modifier.size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "✎",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                            )
                        }
                    }

                    Surface(
                        onClick = onDelete,
                        shape = CircleShape,
                        color = colors.errorSoft,
                        modifier = Modifier.size(40.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "✕",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.error,
                            )
                        }
                    }

                    Surface(
                        onClick = onPlay,
                        enabled = canPlay,
                        shape = CircleShape,
                        color = if (canPlay) colors.buttonBg else colors.hairline,
                        modifier = Modifier
                            .size(42.dp)
                            .alpha(if (canPlay) 1f else 0.45f),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "▶",
                                fontSize = 14.sp,
                                color = if (canPlay) colors.buttonFg else colors.textMuted,
                                modifier = Modifier.padding(start = 2.dp),
                            )
                        }
                    }
                }
                if (bestScore > 0) {
                    Spacer(modifier = Modifier.height(6.dp))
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
            }
        }
    }
}

private fun pluralizeTracks(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    val word = when {
        mod100 in 11..14 -> "треков"
        mod10 == 1 -> "трек"
        mod10 in 2..4 -> "трека"
        else -> "треков"
    }
    return "$count $word"
}
