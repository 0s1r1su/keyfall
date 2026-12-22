package com.keyfall.app.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.keyfall.app.data.CompletionAndSpeedPolicy
import com.keyfall.app.data.AppUpdateInfo
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.theme.KeyfallTheme
import java.util.Locale
import kotlin.math.roundToInt

private sealed interface SpeedPickerTarget {
    data class TrackTarget(val track: Track) : SpeedPickerTarget
    data class PlaylistTarget(
        val playlist: CustomPlaylist,
        val resolvedTracks: List<Track>,
    ) : SpeedPickerTarget
}

@Composable
fun HomeScreen(
    tracks: List<Track>,
    playlists: List<CustomPlaylist> = emptyList(),
    bestScores: Map<String, Int>,
    bestRanks: Map<String, TrackRank>,
    playlistBestScores: Map<String, Int> = emptyMap(),
    playlistBestRanks: Map<String, TrackRank> = emptyMap(),
    completedTrackIds: Set<String> = emptySet(),
    preferredSpeedProvider: (String) -> Float = { 1.0f },
    bestCombo: Int,
    soundEnabled: Boolean,
    hapticsEnabled: Boolean,
    darkTheme: Boolean,
    audioOffsetMs: Int,
    previewingTrackId: String?,
    importProgress: Float?,
    importError: String?,
    onDismissImportError: () -> Unit,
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
    availableUpdate: AppUpdateInfo? = null,
    onOpenUpdate: (AppUpdateInfo) -> Unit = {},
) {
    val colors = KeyfallTheme.colors
    var showImportDialog by remember { mutableStateOf(false) }
    var showOffsetDialog by remember { mutableStateOf(false) }
    var speedPickerTarget by remember { mutableStateOf<SpeedPickerTarget?>(null) }
    var showPlaylistEditor by remember { mutableStateOf(false) }
    var editingPlaylist by remember { mutableStateOf<CustomPlaylist?>(null) }
    var editorSessionKey by remember { mutableIntStateOf(0) }

    val customTracks = remember(tracks) { tracks.filter { it.isCustomAudio } }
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
                        label = if (darkTheme) "Ночь" else "День",
                        active = darkTheme,
                        onClick = onToggleTheme,
                    )
                    TogglePill(
                        label = if (soundEnabled) "Звук" else "Тихо",
                        active = soundEnabled,
                        onClick = onToggleSound,
                    )
                    TogglePill(
                        label = "Вибро",
                        active = hapticsEnabled,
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
                    visible = availableUpdate != null,
                    enter = fadeIn() + scaleIn(initialScale = 0.9f),
                    exit = fadeOut(),
                ) {
                    val info = availableUpdate ?: return@AnimatedVisibility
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
                    text = if (darkTheme) "КЛАССИКА+ · НОЧЬ" else "КЛАССИКА+ · РИТМ И РЕАКЦИЯ",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.4.sp,
                    color = colors.textMuted,
                )
                if (bestCombo > 0) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = colors.accentSoft,
                    ) {
                        Text(
                            text = "МАКС КОМБО ×$bestCombo",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.accent,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Section header + BT offset + "+ Свой трек" + "+ Плейлист" buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "МЕЛОДИИ (${tracks.size})",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.5.sp,
                    color = colors.textLight,
                )

                val offsetText = when {
                    audioOffsetMs > 0 -> "BT +${audioOffsetMs}мс"
                    audioOffsetMs < 0 -> "BT ${audioOffsetMs}мс"
                    else -> "BT 0мс"
                }
                Surface(
                    onClick = { showOffsetDialog = true },
                    shape = RoundedCornerShape(999.dp),
                    color = if (audioOffsetMs != 0) colors.goldSoft else colors.surface,
                    border = BorderStroke(
                        1.dp,
                        if (audioOffsetMs != 0) colors.gold.copy(alpha = 0.45f) else colors.hairline,
                    ),
                ) {
                    Text(
                        text = offsetText,
                        style = TextStyle(
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            color = if (audioOffsetMs != 0) colors.gold else colors.textMuted,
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
                    text = if (playlists.isNotEmpty()) {
                        "ПЛЕЙЛИСТЫ (${playlists.size})"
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
                        onClick = { if (importProgress == null) showImportDialog = true },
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
            if (importProgress != null) {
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
                                text = "${(importProgress * 100).toInt()}%",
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
                                    .fillMaxWidth(importProgress.coerceIn(0.05f, 1f))
                                    .height(5.dp)
                                    .background(colors.accent, RoundedCornerShape(999.dp))
                            )
                        }
                    }
                }
            }

            // Import error banner
            if (importError != null) {
                Spacer(modifier = Modifier.height(10.dp))
                Surface(
                    onClick = onDismissImportError,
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
                            text = importError,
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

            Spacer(modifier = Modifier.height(10.dp))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                if (playlists.isNotEmpty()) {
                    items(playlists, key = { "playlist_${it.id}" }) { playlist ->
                        val resolvedTracks = remember(playlist.trackIds, customTracksById) {
                            playlist.trackIds.mapNotNull { customTracksById[it] }
                        }
                        val playlistCompleted = CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
                            trackIds = resolvedTracks.map { it.id },
                            completedTrackIds = completedTrackIds,
                        )
                        val prefSpeed = preferredSpeedProvider("playlist_${playlist.id}")
                        PlaylistCard(
                            playlist = playlist,
                            resolvedTracks = resolvedTracks,
                            bestScore = playlistBestScores[playlist.id] ?: 0,
                            bestRank = playlistBestRanks[playlist.id] ?: TrackRank.NONE,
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

                items(tracks, key = { it.id }) { track ->
                    val best = bestScores[track.id] ?: 0
                    val rank = bestRanks[track.id] ?: TrackRank.NONE
                    val isCompleted = CompletionAndSpeedPolicy.isSpeedSelectionUnlocked(
                        trackId = track.id,
                        completedTrackIds = completedTrackIds,
                    )
                    val prefSpeed = preferredSpeedProvider(track.id)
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
                        isPreviewing = previewingTrackId == track.id,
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
                currentOffsetMs = audioOffsetMs,
                onChangeOffset = onChangeAudioOffset,
                onPlayTick = onPlayCalibrationTick,
                onDismiss = { showOffsetDialog = false },
            )
        }

        // Pre-launch speed selector overlay (R6)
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
                key(targetKey) {
                    SpeedSelectorOverlay(
                        title = targetTitle,
                        subtitle = targetSubtitle,
                        initialSpeed = preferredSpeedProvider(targetKey),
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

        // Playlist builder / editor overlay (R5)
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
private fun ImportTrackOverlay(
    onDismiss: () -> Unit,
    onPickFile: (Difficulty) -> Unit,
) {
    val colors = KeyfallTheme.colors
    var selectedDiff by remember { mutableStateOf(Difficulty.MEDIUM) }
    val options = listOf(
        Difficulty.EASY to "Спокойный ритм",
        Difficulty.MEDIUM to "Сбалансированно",
        Difficulty.HARD to "Максимум нот",
    )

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
                    text = "СВОЙ ТРЕК",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.8.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Импорт музыки",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "MP3, FLAC, WAV, OGG или M4A · Приложение разберёт ритм и синхронизирует плитки с песней.",
                    fontSize = 13.sp,
                    color = colors.textMuted,
                    lineHeight = 18.sp,
                )

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = "ПЛОТНОСТЬ ПЛИТОК",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.3.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    options.forEach { (diff, subtitle) ->
                        val active = selectedDiff == diff
                        Surface(
                            onClick = { selectedDiff = diff },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) colors.accentSoft else colors.surface,
                            border = BorderStroke(
                                width = if (active) 1.5.dp else 1.dp,
                                color = if (active) colors.accent else colors.hairline,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = diff.label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (active) colors.accent else colors.textPrimary,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = subtitle,
                                    fontSize = 9.sp,
                                    color = colors.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))

                Button(
                    onClick = { onPickFile(selectedDiff) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text("Выбрать аудиофайл", fontWeight = FontWeight.Bold, fontSize = 15.sp)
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

@Composable
private fun AudioOffsetOverlay(
    currentOffsetMs: Int,
    onChangeOffset: (Int) -> Unit,
    onPlayTick: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    var testActive by remember { mutableStateOf(false) }
    var beatPhase by remember { mutableFloatStateOf(0f) }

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
            val visualElapsed = elapsed - (currentOffsetMs / 1000f)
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
                            val nearCenter = kotlin.math.abs(signed) < 0.08f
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

@Composable
private fun TrackCard(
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
) {
    val colors = KeyfallTheme.colors
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.975f else 1f,
        animationSpec = spring(stiffness = 650f, dampingRatio = 0.7f),
        label = "cardScale",
    )

    val (badgeBg, badgeFg) = when (track.difficulty) {
        Difficulty.EASY -> colors.okSoft to colors.ok
        Difficulty.MEDIUM -> colors.accentSoft to colors.accent
        Difficulty.HARD -> colors.errorSoft to colors.error
        Difficulty.ENDLESS -> colors.goldSoft to colors.gold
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
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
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
                            String.format(Locale.US, "⚡ %.1f×", preferredSpeed)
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
                    if (onDelete != null) {
                        Surface(
                            onClick = onDelete,
                            shape = CircleShape,
                            color = colors.errorSoft,
                            modifier = Modifier.size(22.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "✕",
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.error,
                                )
                            }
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

@Composable
private fun PlaylistCard(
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
        val m = totalSec / 60
        val s = totalSec % 60
        String.format(Locale.US, "%d:%02d", m, s)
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                            String.format(Locale.US, "⚡ %.1f×", preferredSpeed)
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
                val infoText = if (!canPlay) {
                    "Нет доступных треков"
                } else if (durationLabel != null) {
                    "${resolvedTracks.size} трек(а/ов) · $durationLabel"
                } else {
                    "${resolvedTracks.size} трек(а/ов)"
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
                        modifier = Modifier.size(34.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "✎",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                            )
                        }
                    }

                    Surface(
                        onClick = onDelete,
                        shape = CircleShape,
                        color = colors.errorSoft,
                        modifier = Modifier.size(34.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "✕",
                                fontSize = 12.sp,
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

@Composable
private fun SpeedSelectorOverlay(
    title: String,
    subtitle: String,
    initialSpeed: Float,
    onDismiss: () -> Unit,
    onStart: (Float) -> Unit,
) {
    val colors = KeyfallTheme.colors
    var selectedSpeed by remember(initialSpeed) {
        mutableFloatStateOf(
            SpeedProgression.START_PRESETS.minByOrNull { kotlin.math.abs(it - initialSpeed) } ?: 1.0f
        )
    }
    val topRow = SpeedProgression.START_PRESETS.take(3)
    val bottomRow = SpeedProgression.START_PRESETS.drop(3)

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
                    text = "НАСТРОЙКА СТАРТА",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.8.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = title,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = colors.textPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = subtitle,
                    fontSize = 13.sp,
                    color = colors.textMuted,
                    lineHeight = 18.sp,
                )

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = "НАЧАЛЬНАЯ СКОРОСТЬ",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.3.sp,
                    color = colors.textLight,
                )
                Spacer(modifier = Modifier.height(10.dp))

                listOf(topRow, bottomRow).forEachIndexed { rowIdx, rowPresets ->
                    if (rowIdx > 0) Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowPresets.forEach { preset ->
                            val active = kotlin.math.abs(selectedSpeed - preset) < 0.02f
                            Surface(
                                onClick = { selectedSpeed = preset },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(14.dp),
                                color = if (active) colors.accentSoft else colors.surface,
                                border = BorderStroke(
                                    width = if (active) 1.5.dp else 1.dp,
                                    color = if (active) colors.accent else colors.hairline,
                                ),
                            ) {
                                Box(
                                    modifier = Modifier.padding(vertical = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = String.format(Locale.US, "%.1f×", preset),
                                        style = TextStyle(
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFeatureSettings = "tnum",
                                            color = if (active) colors.accent else colors.textPrimary,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))

                Button(
                    onClick = { onStart(selectedSpeed) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.buttonBg,
                        contentColor = colors.buttonFg,
                    ),
                ) {
                    Text(
                        text = String.format(Locale.US, "Старт · %.1f×", selectedSpeed),
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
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

@Composable
private fun PlaylistEditorOverlay(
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
            (existingPlaylist?.trackIds ?: emptyList()).filter { it in validIds }
        )
    }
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

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 165.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            selectedIds.forEachIndexed { idx, trackId ->
                                val tr = customTracksById[trackId] ?: return@forEachIndexed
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

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 175.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        customTracks.forEach { track ->
                            val isSelected = track.id in selectedIds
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

@Preview(showBackground = true, widthDp = 412, heightDp = 915)
@Composable
fun HomeScreenPreview() {
    KeyfallTheme(darkTheme = false) {
        HomeScreen(
            tracks = TrackLibrary.tracks,
            bestScores = mapOf("fur_elise" to 142, "interstellar" to 96),
            bestRanks = mapOf("fur_elise" to TrackRank.S, "interstellar" to TrackRank.A),
            completedTrackIds = setOf("fur_elise"),
            preferredSpeedProvider = { if (it == "fur_elise") 1.2f else 1.0f },
            bestCombo = 47,
            soundEnabled = true,
            hapticsEnabled = true,
            darkTheme = false,
            audioOffsetMs = 80,
            previewingTrackId = "interstellar",
            importProgress = null,
            importError = null,
            onDismissImportError = {},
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
