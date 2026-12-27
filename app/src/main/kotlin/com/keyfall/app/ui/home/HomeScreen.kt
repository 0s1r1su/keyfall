package com.keyfall.app.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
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
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.Snowflake
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.AppUiState
import com.keyfall.app.ui.home.overlays.AudioOffsetOverlay
import com.keyfall.app.ui.home.overlays.ImportTrackOverlay
import com.keyfall.app.ui.home.overlays.PlaylistEditorOverlay
import com.keyfall.app.ui.home.overlays.SettingsOverlay
import com.keyfall.app.ui.home.overlays.SpeedSelectorOverlay
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import kotlin.math.sin
import kotlin.random.Random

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
    onCycleQuickGameTheme: () -> Unit = {},
    onSetGameTheme: (GameTheme) -> Unit = {},
    onToggleProMl: () -> Unit = {},
    onPlayHolidayBells: () -> Unit = {},
    onTogglePreview: (Track) -> Unit,
    onSelectTrack: (Track, Float, startInEndless: Boolean, chillMode: Boolean) -> Unit,
    onSelectTrackWithDifficulty: ((Track, Float, startInEndless: Boolean, chillMode: Boolean, difficulty: Difficulty) -> Unit)? = null,
    onCreatePlaylist: (name: String, trackIds: List<String>) -> Unit = { _, _ -> },
    onUpdatePlaylist: (CustomPlaylist) -> Unit = {},
    onDeletePlaylist: (String) -> Unit = {},
    onLaunchPlaylist: (CustomPlaylist, Float, chillMode: Boolean, playOrder: PlaylistPlayOrder) -> Unit = { _, _, _, _ -> },
    onOpenUpdate: (AppUpdateInfo) -> Unit = {},
    onSelectTrackWithModifiers: ((Track, Float, startInEndless: Boolean, chillMode: Boolean, difficulty: Difficulty, modifiers: Set<GameplayModifier>) -> Unit)? = null,
    onLaunchPlaylistWithModifiers: ((CustomPlaylist, Float, chillMode: Boolean, playOrder: PlaylistPlayOrder, modifiers: Set<GameplayModifier>) -> Unit)? = null,
) {
    val colors = KeyfallTheme.colors
    val isHoliday = uiState.gameTheme == GameTheme.WINTER_HOLIDAY
    var showImportDialog by remember { mutableStateOf(false) }
    var showOffsetDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var speedPickerTarget by remember { mutableStateOf<SpeedPickerTarget?>(null) }
    var showPlaylistEditor by remember { mutableStateOf(false) }
    var editingPlaylist by remember { mutableStateOf<CustomPlaylist?>(null) }
    var editorSessionKey by remember { mutableIntStateOf(0) }
    var selectedModifiers by remember { mutableStateOf<Set<GameplayModifier>>(emptySet()) }

    val customTracks = remember(uiState.tracks) { uiState.tracks.filter { it.isCustomAudio } }
    val holidayTracks = remember(uiState.tracks) { uiState.tracks.filter { it.isHoliday } }
    val regularTracks = remember(uiState.tracks) { uiState.tracks.filter { !it.isCustomAudio && !it.isHoliday } }
    val customTracksById = remember(customTracks) { customTracks.associateBy { it.id } }

    val listState = rememberLazyListState()
    var snappedToTopOnLoad by remember { mutableStateOf(false) }
    LaunchedEffect(customTracks.size, uiState.playlists.size) {
        if (!snappedToTopOnLoad && (customTracks.isNotEmpty() || uiState.playlists.isNotEmpty())) {
            listState.scrollToItem(0)
            snappedToTopOnLoad = true
        }
    }

    // Lightweight zero-allocation ambient snowfall loop for Winter Holiday lobby
    val lobbySnow = remember {
        Array(36) { idx ->
            val rng = Random(4411L + idx * 53L)
            Snowflake(
                x = rng.nextFloat(),
                y = rng.nextFloat(),
                baseSpeedY = 0.032f + rng.nextFloat() * 0.038f,
                radiusDp = 1.6f + rng.nextFloat() * 2.4f,
                alpha = 0.25f + rng.nextFloat() * 0.40f,
                phaseRad = rng.nextFloat() * 6.283f,
                swayFreq = 0.8f + rng.nextFloat() * 0.9f,
                parallaxLayer = idx % 3,
            )
        }
    }
    var lobbySnowTick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(isHoliday) {
        if (!isHoliday) return@LaunchedEffect
        var lastNs = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - lastNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastNs = now
            for (i in lobbySnow.indices) {
                val f = lobbySnow[i]
                f.phaseRad += dt * f.swayFreq
                f.y += f.baseSpeedY * dt
                f.x += sin(f.phaseRad) * 0.018f * dt
                if (f.y > 1.03f) f.y = -0.03f
                if (f.x > 1.03f) f.x -= 1.06f else if (f.x < -0.03f) f.x += 1.06f
            }
            lobbySnowTick++
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
    ) {
        if (isHoliday) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val _t = lobbySnowTick
                val w = size.width
                val h = size.height
                val flakeColor = if (colors.isDark) Color(0xFFF0F9FF) else Color(0xFF93C5FD)
                for (i in lobbySnow.indices) {
                    val f = lobbySnow[i]
                    drawCircle(
                        color = flakeColor.copy(alpha = f.alpha),
                        radius = f.radiusDp.dp.toPx(),
                        center = Offset(f.x * w, f.y * h),
                    )
                }
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 20.dp),
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            // Top HUD: Logo + Quick Theme Switcher (NEON / WINTER_HOLIDAY) + Settings Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PianoLogoMark(
                    isHoliday = isHoliday,
                    onClick = { if (isHoliday) onPlayHolidayBells() },
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val themeChipLabel = when (uiState.gameTheme) {
                        GameTheme.WINTER_HOLIDAY -> "❄️ Зима"
                        GameTheme.NEON -> "⚡ Неон"
                        GameTheme.ALBUM_ADAPTIVE -> "🎨 Обложка"
                    }
                    TogglePill(
                        label = themeChipLabel,
                        active = uiState.gameTheme == GameTheme.WINTER_HOLIDAY,
                        onClick = onCycleQuickGameTheme,
                    )
                    TogglePill(
                        label = "⚙ Настройки",
                        active = showSettingsDialog,
                        onClick = { showSettingsDialog = true },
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
                val subtitleLabel = when {
                    isHoliday && uiState.darkTheme -> "ЗИМНЯЯ СКАЗКА · НОЧЬ"
                    isHoliday -> "ЗИМНЯЯ СКАЗКА · ПРАЗДНИК"
                    uiState.darkTheme -> "КЛАССИКА+ · НОЧЬ"
                    else -> "КЛАССИКА+ · РИТМ И РЕАКЦИЯ"
                }
                Text(
                    text = subtitleLabel,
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

            // Clean section header with count (BT offset moved neatly into SettingsOverlay)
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
                if (uiState.audioOffsetMs != 0) {
                    val profileTag = if (uiState.activeOutputProfile.name.startsWith("BLUETOOTH")) {
                        "BT"
                    } else {
                        uiState.activeOutputProfile.label
                    }
                    Surface(
                        onClick = { showOffsetDialog = true },
                        shape = RoundedCornerShape(999.dp),
                        color = colors.goldSoft,
                        border = BorderStroke(1.dp, colors.gold.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = if (uiState.audioOffsetMs > 0) "$profileTag +${uiState.audioOffsetMs}мс" else "$profileTag ${uiState.audioOffsetMs}мс",
                            style = TextStyle(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                                color = colors.gold,
                            ),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }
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
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                if (uiState.playlists.isNotEmpty()) {
                    items(
                        items = uiState.playlists,
                        key = { "playlist_${it.id}" },
                        contentType = { "playlist" },
                    ) { playlist ->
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
                                    speedPickerTarget = SpeedPickerTarget.PlaylistTarget(playlist, resolvedTracks)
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
                }

                if (customTracks.isNotEmpty()) {
                    item(key = "custom_tracks_divider", contentType = "divider") {
                        Text(
                            text = "МОИ АУДИОТРЕКИ (${customTracks.size})",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.4.sp,
                            color = colors.textLight,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    items(
                        items = customTracks,
                        key = { it.id },
                        contentType = { "track_custom" },
                    ) { track ->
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
                            onDelete = { onDeleteCustomTrack(track.id) },
                            onClick = { speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                        )
                    }
                }

                if (holidayTracks.isNotEmpty()) {
                    item(key = "holiday_tracks_divider", contentType = "divider") {
                        Text(
                            text = "НОВОГОДНИЕ ❄️ (${holidayTracks.size})",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.4.sp,
                            color = colors.accent,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    items(
                        items = holidayTracks,
                        key = { it.id },
                        contentType = { "track" },
                    ) { track ->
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
                            onDelete = null,
                            onClick = { speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                        )
                    }
                }

                item(key = "classic_tracks_divider", contentType = "divider") {
                    Text(
                        text = "КЛАССИКА И ХИТЫ (${regularTracks.size})",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp,
                        color = colors.textLight,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }

                items(
                    items = regularTracks,
                    key = { it.id },
                    contentType = { "track" },
                ) { track ->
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
                        onDelete = null,
                        onClick = { speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                    )
                }
            }
        }

        // Settings modal overlay
        AnimatedVisibility(
            visible = showSettingsDialog,
            enter = fadeIn() + scaleIn(initialScale = 0.95f),
            exit = fadeOut(),
        ) {
            SettingsOverlay(
                darkTheme = uiState.darkTheme,
                gameTheme = uiState.gameTheme,
                soundEnabled = uiState.soundEnabled,
                hapticsEnabled = uiState.hapticsEnabled,
                audioOffsetMs = uiState.audioOffsetMs,
                onToggleDarkTheme = onToggleTheme,
                onSelectGameTheme = onSetGameTheme,
                onToggleSound = onToggleSound,
                onToggleHaptics = onToggleHaptics,
                onOpenBluetoothCalibration = {
                    showSettingsDialog = false
                    showOffsetDialog = true
                },
                onDismiss = { showSettingsDialog = false },
                proMlEnabled = uiState.proMlEnabled,
                activeOutputProfileLabel = uiState.activeOutputProfile.label,
                onToggleProMl = onToggleProMl,
            )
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
                proMlEnabled = uiState.proMlEnabled,
                onToggleProMl = onToggleProMl,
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
                activeOutputProfile = uiState.activeOutputProfile,
            )
        }

        // Pre-launch setup overlay (Chill Zone, Playlist order, Endless unlock, Speed)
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
                val isCompleted = when (target) {
                    is SpeedPickerTarget.TrackTarget -> CompletionAndSpeedPolicy.isSpeedSelectionUnlocked(
                        trackId = target.track.id,
                        completedTrackIds = uiState.completedTrackIds,
                    )
                    is SpeedPickerTarget.PlaylistTarget -> CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
                        trackIds = target.resolvedTracks.map { it.id },
                        completedTrackIds = uiState.completedTrackIds,
                    )
                }
                val targetSubtitle = when (target) {
                    is SpeedPickerTarget.TrackTarget -> if (isCompleted) {
                        "Трек пройден · доступны скорость и бесконечный режим"
                    } else {
                        "${target.track.composer} · настройки перед стартом"
                    }
                    is SpeedPickerTarget.PlaylistTarget ->
                        "Плейлист (${target.resolvedTracks.size} треков) · выбор порядка и режима"
                }
                val initialSpeed = uiState.preferredSpeeds[targetKey]
                    ?: SpeedProgression.MIN_START_MULTIPLIER
                key(targetKey) {
                    SpeedSelectorOverlay(
                        title = targetTitle,
                        subtitle = targetSubtitle,
                        isPlaylist = target is SpeedPickerTarget.PlaylistTarget,
                        isCompleted = isCompleted,
                        isEndlessTrack = target is SpeedPickerTarget.TrackTarget && target.track.isEndless,
                        isCustomAudio = target is SpeedPickerTarget.TrackTarget && target.track.isCustomAudio,
                        initialDifficulty = if (target is SpeedPickerTarget.TrackTarget) target.track.difficulty else Difficulty.MEDIUM,
                        initialSpeed = initialSpeed,
                        initialPlayOrder = uiState.playlistPlayOrder,
                        onDismiss = { speedPickerTarget = null },
                        onStart = { chosenSpeed, startEndless, chillMode, playOrder ->
                            speedPickerTarget = null
                            when (target) {
                                is SpeedPickerTarget.TrackTarget ->
                                    onSelectTrack(target.track, chosenSpeed, startEndless, chillMode)
                                is SpeedPickerTarget.PlaylistTarget ->
                                    onLaunchPlaylist(target.playlist, chosenSpeed, chillMode, playOrder)
                            }
                        },
                        onStartWithDifficulty = { chosenSpeed, startEndless, chillMode, playOrder, difficulty ->
                            speedPickerTarget = null
                            when (target) {
                                is SpeedPickerTarget.TrackTarget -> {
                                    if (onSelectTrackWithDifficulty != null) {
                                        onSelectTrackWithDifficulty(target.track, chosenSpeed, startEndless, chillMode, difficulty)
                                    } else {
                                        onSelectTrack(target.track, chosenSpeed, startEndless, chillMode)
                                    }
                                }
                                is SpeedPickerTarget.PlaylistTarget ->
                                    onLaunchPlaylist(target.playlist, chosenSpeed, chillMode, playOrder)
                            }
                        },
                        initialModifiers = selectedModifiers,
                        onModifiersChanged = { selectedModifiers = it },
                        onStartWithModifiers = { chosenSpeed, startEndless, chillMode, playOrder, difficulty, modifiers ->
                            speedPickerTarget = null
                            selectedModifiers = modifiers
                            when (target) {
                                is SpeedPickerTarget.TrackTarget -> {
                                    when {
                                        onSelectTrackWithModifiers != null ->
                                            onSelectTrackWithModifiers(
                                                target.track,
                                                chosenSpeed,
                                                startEndless,
                                                chillMode,
                                                difficulty,
                                                modifiers,
                                            )
                                        onSelectTrackWithDifficulty != null ->
                                            onSelectTrackWithDifficulty(
                                                target.track,
                                                chosenSpeed,
                                                startEndless,
                                                chillMode,
                                                difficulty,
                                            )
                                        else ->
                                            onSelectTrack(target.track, chosenSpeed, startEndless, chillMode)
                                    }
                                }
                                is SpeedPickerTarget.PlaylistTarget -> {
                                    if (onLaunchPlaylistWithModifiers != null) {
                                        onLaunchPlaylistWithModifiers(
                                            target.playlist,
                                            chosenSpeed,
                                            chillMode,
                                            playOrder,
                                            modifiers,
                                        )
                                    } else {
                                        onLaunchPlaylist(target.playlist, chosenSpeed, chillMode, playOrder)
                                    }
                                }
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

private val PIANO_LOGO_HEIGHTS = floatArrayOf(0.50f, 0.72f, 0.60f, 0.42f)
private val SANTA_HAT_COLOR = Color(0xFFE11D48)

@Composable
private fun PianoLogoMark(
    isHoliday: Boolean = false,
    onClick: () -> Unit = {},
) {
    val colors = KeyfallTheme.colors
    val hatPath = remember { Path() }
    Spacer(
        modifier = Modifier
            .size(width = 52.dp, height = 38.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .drawWithCache {
                val gap = 4.dp.toPx()
                val keyW = (size.width - gap * 3 - 6.dp.toPx()) / 4f
                val keyCorner = CornerRadius(4.dp.toPx(), 4.dp.toPx())
                val brimCorner = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                val brimY = size.height * 0.28f
                val hatLeft = keyW + gap - 3.dp.toPx()
                val hatRight = hatLeft + keyW * 1.75f
                val hatPeakX = hatLeft + (hatRight - hatLeft) * 0.55f
                val hatPeakY = 1.5.dp.toPx()
                val pomX = hatRight + 5.5.dp.toPx()
                val pomY = 7.5.dp.toPx()
                val brimTopLeft = Offset(hatLeft - 2.dp.toPx(), brimY - 2.5.dp.toPx())
                val brimSize = Size((hatRight - hatLeft) + 4.dp.toPx(), 5.5.dp.toPx())
                val pomCenter = Offset(pomX, pomY)
                val pomRadius = 3.8.dp.toPx()
                if (isHoliday) {
                    hatPath.rewind()
                    hatPath.moveTo(hatLeft, brimY)
                    hatPath.quadraticTo(hatPeakX - 2.dp.toPx(), hatPeakY, pomX, pomY)
                    hatPath.lineTo(hatRight, brimY)
                    hatPath.close()
                }
                onDrawBehind {
                    for (idx in PIANO_LOGO_HEIGHTS.indices) {
                        val h = size.height * PIANO_LOGO_HEIGHTS[idx]
                        val color = if (idx == 1) colors.accent else colors.textPrimary
                        drawRoundRect(
                            color = color,
                            topLeft = Offset(idx * (keyW + gap), size.height - h),
                            size = Size(keyW, h),
                            cornerRadius = keyCorner,
                        )
                    }
                    if (isHoliday) {
                        drawPath(path = hatPath, color = SANTA_HAT_COLOR)
                        drawRoundRect(
                            color = Color.White,
                            topLeft = brimTopLeft,
                            size = brimSize,
                            cornerRadius = brimCorner,
                        )
                        drawCircle(
                            color = Color.White,
                            radius = pomRadius,
                            center = pomCenter,
                        )
                    }
                }
            }
    )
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
            onSelectTrack = { _, _, _, _ -> },
        )
    }
}
