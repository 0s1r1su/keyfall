package com.keyfall.app.ui.home.overlays

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.game.Track
import com.keyfall.app.ui.theme.KeyfallTheme

@Composable
fun PlaylistEditorOverlay(
    existingPlaylist: CustomPlaylist?,
    customTracks: List<Track>,
    onDismiss: () -> Unit,
    onSave: (name: String, selectedTrackIds: List<String>) -> Unit,
) {
    val colors = KeyfallTheme.colors
    val validIds = remember(customTracks) { customTracks.map { it.id }.toSet() }
    var name by remember { mutableStateOf(existingPlaylist?.name ?: "") }
    var selectedIds by remember {
        mutableStateOf(
            (existingPlaylist?.trackIds ?: emptyList()).filter { it in validIds }.distinct()
        )
    }
    val selectedIdSet = remember(selectedIds) { selectedIds.toHashSet() }
    val customTracksById = remember(customTracks) { customTracks.associateBy { it.id } }
    val canSave = name.isNotBlank() && selectedIds.isNotEmpty()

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
                .padding(horizontal = 20.dp)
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
                    .padding(22.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    text = if (existingPlaylist == null) "НОВЫЙ ПЛЕЙЛИСТ" else "РЕДАКТИРОВАТЬ ПЛЕЙЛИСТ",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = if (existingPlaylist == null) "Соберите плейлист" else existingPlaylist.name,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Spacer(modifier = Modifier.height(14.dp))

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("Название плейлиста", fontSize = 12.sp) },
                    placeholder = { Text("Например: Вечерний сет", fontSize = 13.sp) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = colors.accent,
                        unfocusedBorderColor = colors.hairline,
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedLabelColor = colors.accent,
                        unfocusedLabelColor = colors.textMuted,
                    ),
                )

                Spacer(modifier = Modifier.height(14.dp))

                if (customTracks.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = colors.surface,
                        border = BorderStroke(1.dp, colors.hairline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Сначала импортируйте аудио-трек",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textMuted,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                } else {
                    if (selectedIds.isNotEmpty()) {
                        Text(
                            text = "ПОРЯДОК ВОСПРОИЗВЕДЕНИЯ (${selectedIds.size})",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.3.sp,
                            color = colors.textLight,
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 165.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            itemsIndexed(
                                items = selectedIds,
                                key = { _, trackId -> "sel_$trackId" },
                                contentType = { _, _ -> "selected_track" },
                            ) { idx, trackId ->
                                val tr = customTracksById[trackId] ?: return@itemsIndexed
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = colors.accentSoft.copy(alpha = 0.65f),
                                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.30f)),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "${idx + 1}. ${tr.title}",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Surface(
                                                onClick = {
                                                    if (idx > 0) {
                                                        val mutable = selectedIds.toMutableList()
                                                        val tmp = mutable[idx - 1]
                                                        mutable[idx - 1] = mutable[idx]
                                                        mutable[idx] = tmp
                                                        selectedIds = mutable
                                                    }
                                                },
                                                enabled = idx > 0,
                                                shape = CircleShape,
                                                color = colors.card,
                                                modifier = Modifier
                                                    .size(26.dp)
                                                    .alpha(if (idx > 0) 1f else 0.35f),
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text("↑", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                                                }
                                            }
                                            Surface(
                                                onClick = {
                                                    if (idx < selectedIds.lastIndex) {
                                                        val mutable = selectedIds.toMutableList()
                                                        val tmp = mutable[idx + 1]
                                                        mutable[idx + 1] = mutable[idx]
                                                        mutable[idx] = tmp
                                                        selectedIds = mutable
                                                    }
                                                },
                                                enabled = idx < selectedIds.lastIndex,
                                                shape = CircleShape,
                                                color = colors.card,
                                                modifier = Modifier
                                                    .size(26.dp)
                                                    .alpha(if (idx < selectedIds.lastIndex) 1f else 0.35f),
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text("↓", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                                                }
                                            }
                                            Surface(
                                                onClick = {
                                                    selectedIds = selectedIds.filterIndexed { i, _ -> i != idx }
                                                },
                                                shape = CircleShape,
                                                color = colors.errorSoft,
                                                modifier = Modifier.size(26.dp),
                                            ) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    Text("✕", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = colors.error)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                    }

                    Text(
                        text = "ДОСТУПНЫЕ СВОИ ТРЕКИ",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp,
                        color = colors.textLight,
                    )
                    Spacer(modifier = Modifier.height(6.dp))

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 175.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(
                            items = customTracks,
                            key = { "avail_${it.id}" },
                            contentType = { "available_track" },
                        ) { track ->
                            val isSelected = track.id in selectedIdSet
                            Surface(
                                onClick = {
                                    selectedIds = if (isSelected) {
                                        selectedIds.filterNot { it == track.id }
                                    } else {
                                        selectedIds + track.id
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = if (isSelected) colors.okSoft else colors.surface,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) colors.ok.copy(alpha = 0.45f) else colors.hairline,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = track.title,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textPrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${track.composer} · ${track.difficulty.label}",
                                            fontSize = 11.sp,
                                            color = colors.textMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Text(
                                        text = if (isSelected) "✓" else "+",
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) colors.ok else colors.accent,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Button(
                    onClick = { onSave(name.trim(), selectedIds) },
                    enabled = canSave,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                        disabledContainerColor = colors.hairline,
                        disabledContentColor = colors.textMuted,
                    ),
                ) {
                    Text("Сохранить", fontWeight = FontWeight.Bold, fontSize = 15.sp)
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
