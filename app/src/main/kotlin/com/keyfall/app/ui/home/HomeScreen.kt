package com.keyfall.app.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.AppUpdateInfo
import com.keyfall.app.data.CompletionAndSpeedPolicy
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.AppUiState
import com.keyfall.app.ui.home.overlays.AudioOffsetOverlay
import com.keyfall.app.ui.home.overlays.ImportTrackOverlay
import com.keyfall.app.ui.home.overlays.PlaylistEditorOverlay
import com.keyfall.app.ui.home.overlays.SpeedSelectorOverlay
import com.keyfall.app.ui.theme.KeyfallTheme

private sealed interface SpeedPickerTarget {
    data class TrackTarget(val track: Track) : SpeedPickerTarget
    data class PlaylistTarget(
        val playlist: CustomPlaylist,
        val resolvedTracks: List<Track>,
    ) : SpeedPickerTarget
}

@Composable
fun HomeScreen(
    uiState: AppUiState,
    onDismissImportError: () -> Unit,
    onDismissLibraryError: () -> Unit,
    onRequestImportAudio: (Difficulty) -> Unit,
    onDeleteCustomTrack: (String) -> Unit,
    onChangeAudioOffset: (Int) -> Unit,
    onPlayCalibrationTick: () -> Unit,
    onToggleSound: () -> Unit,
    onToggleHaptics: () -> Unit,
    onToggleTheme: () -> Unit,
    onTogglePreview: (Track) -> Unit,
    onSelectTrack: (Track, Float) -> Unit,
    onCreatePlaylist: (name: String, trackIds: List<String>) -> Unit = { _, _ -> },
    onUpdatePlaylist: (CustomPlaylist) -> Unit = {},
    onDeletePlaylist: (String) -> Unit = {},
    onLaunchPlaylist: (CustomPlaylist, Float) -> Unit = { _, _ -> },
    onOpenUpdate: (AppUpdateInfo) -> Unit = {},
) {
    val colors = KeyfallTheme.colors
    var showImportDialog by remember { mutableStateOf(false) }
    var showOffsetDialog by remember { mutableStateOf(false) }
    var speedPickerTarget by remember { mutableStateOf<SpeedPickerTarget?>(null) }
    var showPlaylistEditor by remember { mutableStateOf(false) }
    var editingPlaylist by remember { mutableStateOf<CustomPlaylist?>(null) }
    var editorSessionKey by remember { mutableIntStateOf(0) }

    val customTracks = remember(uiState.tracks) { uiState.tracks.filter { it.isCustomAudio } }
    val customTracksById = remember(customTracks) { customTracks.associateBy { it.id } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 20.dp),
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            // Top controls row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PianoLogoMark()

                Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    TogglePill(
                        label = if (uiState.darkTheme) "Ночь" else "День",
                        active = uiState.darkTheme,
                        onClick = onToggleTheme,
                    )
                    TogglePill(
                        label = if (uiState.soundEnabled) "Звук" else "Тихо",
                        active = uiState.soundEnabled,
                        onClick = onToggleSound,
                    )
                    TogglePill(
                        label = "Вибро",
                        active = uiState.hapticsEnabled,
                        onClick = onToggleHaptics,
                    )
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            // Title block + discreet side update badge when a newer GitHub release is available
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "KEYFALL",
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 3.sp,
                    color = colors.textPrimary,
                )

                AnimatedVisibility(
                    visible = uiState.availableUpdate != null,
                    enter = fadeIn() + scaleIn(initialScale = 0.9f),
                    exit = fadeOut(),
                ) {
                    val info = uiState.availableUpdate ?: return@AnimatedVisibility
                    Surface(
                        onClick = { onOpenUpdate(info) },
                        shape = RoundedCornerShape(999.dp),
                        color = colors.goldSoft,
                        border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.5f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(colors.gold)
                            )
                            Text(
                                text = "Обнова ${info.latestVersion}",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.gold,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = if (uiState.darkTheme) "КЛАССИКА+ · НОЧЬ" else "КЛАССИКА+ · РИТМ И РЕАКЦИЯ",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.4.sp,
                    color = colors.textMuted,
                )
                if (uiState.bestCombo > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentSoft,
                    ) {
                        Text(
                            text = "МАКС КОМБО ×${uiState.bestCombo}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Section header + BT offset
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "МЕЛОДИИ (${uiState.tracks.size})",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp,
                    color = colors.textLight,
                )

                val offsetText = when {
                    uiState.audioOffsetMs > 0 -> "BT +${uiState.audioOffsetMs}мс"
                    uiState.audioOffsetMs < 0 -> "BT ${uiState.audioOffsetMs}мс"
                    else -> "BT 0мс"
                }
                Surface(
                    onClick = { showOffsetDialog = true },
                    shape = RoundedCornerShape(999.dp),
                    color = if (uiState.audioOffsetMs != 0) colors.goldSoft else colors.surface,
                    border = BorderStroke(
                        1.dp,
                        if (uiState.audioOffsetMs != 0) colors.gold.copy(alpha = 0.45f) else colors.hairline,
                    ),
                ) {
                    Text(
                        text = offsetText,
                        style = TextStyle(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            color = if (uiState.audioOffsetMs != 0) colors.gold else colors.textMuted,
                        ),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (uiState.playlists.isNotEmpty()) {
                        "ПЛЕЙЛИСТЫ (${uiState.playlists.size})"
                    } else {
                        "СВОИ ТРЕКИ И ПЛЕЙЛИСТЫ"
                    },
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.3.sp,
                    color = colors.textLight,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        onClick = { if (uiState.importProgress == null) showImportDialog = true },
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentSoft,
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.35f)),
                    ) {
                        Text(
                            text = "+ Свой трек",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }

                    Surface(
                        onClick = {
                            editingPlaylist = null
                            editorSessionKey++
                            showPlaylistEditor = true
                        },
                        shape = RoundedCornerShape(999.dp),
                        color = colors.goldSoft,
                        border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.40f)),
                    ) {
                        Text(
                            text = "+ Плейлист",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.gold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            // Active audio analysis progress banner
            val progress = uiState.importProgress
            if (progress != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.card,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Анализ ритма...",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textPrimary,
                            )
                            Text(
                                text = "${(progress * 100).toInt()}%",
                                style = TextStyle(
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFeatureSettings = "tnum",
                                    color = colors.accent,
                                ),
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .background(colors.hairline, RoundedCornerShape(999.dp))
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(progress.coerceIn(0.05f, 1f))
                                    .height(5.dp)
                                    .background(colors.accent, RoundedCornerShape(999.dp))
                            )
                        }
                    }
                }
            }

            // Library/storage error banner (corrupted index backup notice, link failures, etc.)
            uiState.libraryError?.let { libErr ->
                Spacer(modifier = Modifier.height(10.dp))
                DismissibleErrorBanner(
                    message = libErr,
                    onDismiss = onDismissLibraryError,
                )
            }

            // Import error banner
            uiState.importError?.let { impErr ->
                Spacer(modifier = Modifier.height(10.dp))
                DismissibleErrorBanner(
                    message = impErr,
                    onDismiss = onDismissImportError,
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                if (uiState.playlists.isNotEmpty()) {
                    items(uiState.playlists, key = { "playlist_${it.id}" }) { playlist ->
                        val resolvedTracks = remember(playlist.trackIds, customTracksById) {
                            playlist.trackIds.mapNotNull { customTracksById[it] }
                        }
                        val playlistCompleted = CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
                            trackIds = resolvedTracks.map { it.id },
                            completedTrackIds = uiState.completedTrackIds,
                        )
                        val prefSpeed = uiState.preferredSpeeds["playlist_${playlist.id}"]
                            ?: SpeedProgression.MIN_START_MULTIPLIER
                        PlaylistCard(
                            playlist = playlist,
                            resolvedTracks = resolvedTracks,
                            bestScore = uiState.playlistBestScores[playlist.id] ?: 0,
                            bestRank = uiState.playlistBestRanks[playlist.id] ?: TrackRank.NONE,
                            isSpeedUnlocked = playlistCompleted,
                            preferredSpeed = prefSpeed,
                            onPlay = {
                                if (resolvedTracks.isNotEmpty()) {
                                    if (playlistCompleted) {
                                        speedPickerTarget = SpeedPickerTarget.PlaylistTarget(playlist, resolvedTracks)
                                    } else {
                                        onLaunchPlaylist(playlist, 1.0f)
                                    }
                                }
                            },
                            onEdit = {
                                editingPlaylist = playlist
                                editorSessionKey++
                                showPlaylistEditor = true
                            },
                            onDelete = { onDeletePlaylist(playlist.id) },
                        )
                    }

                    item(key = "tracks_divider") {
                        Text(
                            text = "ВСЕ ТРЕКИ",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.4.sp,
                            color = colors.textLight,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }

                items(uiState.tracks, key = { it.id }) { track ->
                    val best = uiState.bestScores[track.id] ?: 0
                    val rank = uiState.bestRanks[track.id] ?: TrackRank.NONE
                    val isCompleted = CompletionAndSpeedPolicy.isSpeedSelectionUnlocked(
                        trackId = track.id,
                        completedTrackIds = uiState.completedTrackIds,
                    )
                    val prefSpeed = uiState.preferredSpeeds[track.id]
                        ?: SpeedProgression.MIN_START_MULTIPLIER
                    TrackCard(
                        track = track,
                        bestScore = best,
                        bestRank = rank,
                        stars = when {
                            best >= 160 -> 3
                            best >= 80 -> 2
                            best >= 30 -> 1
                            else -> 0
                        },
                        isCompleted = isCompleted,
                        preferredSpeed = prefSpeed,
                        isPreviewing = uiState.previewingTrackId == track.id,
                        onTogglePreview = { onTogglePreview(track) },
                        onDelete = if (track.isCustomAudio) {
                            { onDeleteCustomTrack(track.id) }
                        } else {
                            null
                        },
                        onClick = {
                            if (isCompleted) {
                                speedPickerTarget = SpeedPickerTarget.TrackTarget(track)
                            } else {
                                onSelectTrack(track, 1.0f)
                            }
                        },
                    )
                }
            }
        }

        // Import difficulty chooser overlay
        AnimatedVisibility(
            visible = showImportDialog,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            ImportTrackOverlay(
                onDismiss = { showImportDialog = false },
                onPickFile = { difficulty ->
                    showImportDialog = false
                    onRequestImportAudio(difficulty)
                },
            )
        }

        // Bluetooth audio offset calibration overlay
        AnimatedVisibility(
            visible = showOffsetDialog,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            AudioOffsetOverlay(
                currentOffsetMs = uiState.audioOffsetMs,
                onChangeOffset = onChangeAudioOffset,
                onPlayTick = onPlayCalibrationTick,
                onDismiss = { showOffsetDialog = false },
            )
        }

        // Pre-launch speed selector overlay
        AnimatedVisibility(
            visible = speedPickerTarget != null,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            val target = speedPickerTarget
            if (target != null) {
                val targetKey = when (target) {
                    is SpeedPickerTarget.TrackTarget -> target.track.id
                    is SpeedPickerTarget.PlaylistTarget -> "playlist_${target.playlist.id}"
                }
                val targetTitle = when (target) {
                    is SpeedPickerTarget.TrackTarget -> target.track.title
                    is SpeedPickerTarget.PlaylistTarget -> target.playlist.name
                }
                val targetSubtitle = when (target) {
                    is SpeedPickerTarget.TrackTarget -> "Трек пройден · можно выбрать начальную скорость"
                    is SpeedPickerTarget.PlaylistTarget ->
                        "Плейлист (${target.resolvedTracks.size} треков) · все треки пройдены"
                }
                val initialSpeed = uiState.preferredSpeeds[targetKey]
                    ?: SpeedProgression.MIN_START_MULTIPLIER
                key(targetKey) {
                    SpeedSelectorOverlay(
                        title = targetTitle,
                        subtitle = targetSubtitle,
                        initialSpeed = initialSpeed,
                        onDismiss = { speedPickerTarget = null },
                        onStart = { chosenSpeed ->
                            speedPickerTarget = null
                            when (target) {
                                is SpeedPickerTarget.TrackTarget -> onSelectTrack(target.track, chosenSpeed)
                                is SpeedPickerTarget.PlaylistTarget -> onLaunchPlaylist(target.playlist, chosenSpeed)
                            }
                        },
                    )
                }
            }
        }

        // Playlist builder / editor overlay
        AnimatedVisibility(
            visible = showPlaylistEditor,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            key(editorSessionKey) {
                PlaylistEditorOverlay(
                    existingPlaylist = editingPlaylist,
                    customTracks = customTracks,
                    onDismiss = { showPlaylistEditor = false },
                    onSave = { name, selectedIds ->
                        showPlaylistEditor = false
                        val existing = editingPlaylist
                        if (existing == null) {
                            onCreatePlaylist(name, selectedIds)
                        } else {
                            onUpdatePlaylist(
                                existing.copy(
                                    name = name,
                                    trackIds = selectedIds,
                                )
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun DismissibleErrorBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        onClick = onDismiss,
        shape = RoundedCornerShape(14.dp),
        color = colors.errorSoft,
        border = BorderStroke(1.dp, colors.error.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = colors.error,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "✕",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = colors.error,
                modifier = Modifier.padding(start = 10.dp),
            )
        }
    }
}

@Composable
private fun PianoLogoMark() {
    val colors = KeyfallTheme.colors
    Canvas(modifier = Modifier.size(width = 46.dp, height = 28.dp)) {
        val gap = 4.dp.toPx()
        val keyW = (size.width - gap * 3) / 4f
        val heights = listOf(0.68f, 1.0f, 0.82f, 0.56f)
        heights.forEachIndexed { idx, frac ->
            val h = size.height * frac
            val color = if (idx == 1) colors.accent else colors.textPrimary
            drawRoundRect(
                color = color,
                topLeft = Offset(idx * (keyW + gap), size.height - h),
                size = Size(keyW, h),
                cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
            )
        }
    }
}

@Composable
private fun TogglePill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (active) colors.buttonBg else colors.surface,
        border = BorderStroke(1.dp, if (active) colors.buttonBg else colors.hairline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (active) colors.accent else colors.textLight)
            )
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (active) colors.buttonFg else colors.textMuted,
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
fun HomeScreenPreview() {
    KeyfallTheme(darkTheme = false) {
        HomeScreen(
            uiState = AppUiState(
                tracks = TrackLibrary.tracks,
                bestScores = mapOf("fur_elise" to 142, "interstellar" to 96),
                bestRanks = mapOf("fur_elise" to TrackRank.S, "interstellar" to TrackRank.A),
                completedTrackIds = setOf("fur_elise"),
                preferredSpeeds = mapOf("fur_elise" to 1.2f),
                bestCombo = 47,
                audioOffsetMs = 80,
                previewingTrackId = "interstellar",
            ),
            onDismissImportError = {},
            onDismissLibraryError = {},
            onRequestImportAudio = {},
            onDeleteCustomTrack = {},
            onChangeAudioOffset = {},
            onPlayCalibrationTick = {},
            onToggleSound = {},
            onToggleHaptics = {},
            onToggleTheme = {},
            onTogglePreview = {},
            onSelectTrack = { _, _ -> },
        )
    }
}
