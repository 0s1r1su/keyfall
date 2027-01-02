package com.keyfall.app.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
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

private enum class TrackFilter(val label: String) {
    ALL("Все"),
    CUSTOM("Свои"),
    COMPLETED("Пройденные"),
    RANK_S("Ранг S"),
    HARD_EXPERT("HARD/EXPERT"),
}

private enum class TrackSort(val label: String) {
    DEFAULT("По умолчанию"),
    BEST_SCORE("По рекорду"),
    ALPHA("А–Я"),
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
    onToggleHitSounds: () -> Unit = {},
    onToggleReduceMotion: () -> Unit = {},
    onTogglePerspective25D: () -> Unit = {},
    onSelectTimbreIndex: (Int) -> Unit = {},
    onChangeLaneKeys: (List<String>) -> Unit = {},
    onExportBackup: () -> Unit = {},
    onImportBackup: () -> Unit = {},
    onStartPractice: ((Track, com.keyfall.app.game.PracticeConfig, Float, Difficulty, Set<GameplayModifier>) -> Unit)? = null,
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
    var pendingDeleteTrack by remember { mutableStateOf<Track?>(null) }
    var pendingDeletePlaylist by remember { mutableStateOf<CustomPlaylist?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedFilter by remember { mutableStateOf(TrackFilter.ALL) }
    var selectedSort by remember { mutableStateOf(TrackSort.DEFAULT) }

    val hasModalOverlay = showSettingsDialog ||
        showImportDialog ||
        showOffsetDialog ||
        speedPickerTarget != null ||
        showPlaylistEditor ||
        pendingDeleteTrack != null ||
        pendingDeletePlaylist != null

    val trimmedQuery = remember(searchQuery) { searchQuery.trim().lowercase() }
    val hasActiveFilterOrSearch = trimmedQuery.isNotEmpty() || selectedFilter != TrackFilter.ALL

    val customTracks = remember(uiState.tracks) { uiState.tracks.filter { it.isCustomAudio } }
    val customTracksById = remember(customTracks) { customTracks.associateBy { it.id } }

    val filteredTracks = remember(
        uiState.tracks,
        trimmedQuery,
        selectedFilter,
        uiState.completedTrackIds,
        uiState.bestRanks,
    ) {
        uiState.tracks.filter { track ->
            val queryOk = trimmedQuery.isEmpty() ||
                track.title.lowercase().contains(trimmedQuery) ||
                track.composer.lowercase().contains(trimmedQuery)
            val filterOk = when (selectedFilter) {
                TrackFilter.ALL -> true
                TrackFilter.CUSTOM -> track.isCustomAudio
                TrackFilter.COMPLETED -> CompletionAndSpeedPolicy.isSpeedSelectionUnlocked(
                    trackId = track.id,
                    completedTrackIds = uiState.completedTrackIds,
                )
                TrackFilter.RANK_S -> (uiState.bestRanks[track.id] ?: TrackRank.NONE) == TrackRank.S
                TrackFilter.HARD_EXPERT ->
                    track.difficulty == Difficulty.HARD || track.difficulty == Difficulty.EXPERT
            }
            queryOk && filterOk
        }
    }

    val filteredCustomTracks = remember(filteredTracks) { filteredTracks.filter { it.isCustomAudio } }
    val filteredHolidayTracks = remember(filteredTracks) { filteredTracks.filter { it.isHoliday } }
    val filteredRegularTracks = remember(filteredTracks) { filteredTracks.filter { !it.isCustomAudio && !it.isHoliday } }
    val sortedFlatTracks = remember(filteredTracks, selectedSort, uiState.bestScores) {
        when (selectedSort) {
            TrackSort.DEFAULT -> filteredTracks
            TrackSort.BEST_SCORE -> filteredTracks.sortedWith(
                compareByDescending<Track> { uiState.bestScores[it.id] ?: 0 }
                    .thenBy { it.title.lowercase() }
            )
            TrackSort.ALPHA -> filteredTracks.sortedBy { it.title.lowercase() }
        }
    }
    val visiblePlaylists = remember(uiState.playlists, trimmedQuery, selectedFilter, selectedSort) {
        if (selectedSort != TrackSort.DEFAULT || selectedFilter != TrackFilter.ALL) {
            emptyList()
        } else if (trimmedQuery.isEmpty()) {
            uiState.playlists
        } else {
            uiState.playlists.filter { it.name.lowercase().contains(trimmedQuery) }
        }
    }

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
    LaunchedEffect(isHoliday, hasModalOverlay) {
        if (!isHoliday || hasModalOverlay) return@LaunchedEffect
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

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.bg)
    ) {
        val isWideLayout = maxWidth >= 680.dp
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
                .align(Alignment.TopCenter)
                .fillMaxSize()
                .widthIn(max = if (isWideLayout) 960.dp else 820.dp)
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
                        GameTheme.CYBER_NEON -> "⚡ Cyber"
                    }
                    TogglePill(
                        label = themeChipLabel,
                        active = uiState.gameTheme != GameTheme.NEON,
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
                    uiState.gameTheme == GameTheme.ALBUM_ADAPTIVE && uiState.darkTheme -> "АДАПТИВНАЯ · НОЧЬ"
                    uiState.gameTheme == GameTheme.ALBUM_ADAPTIVE -> "АДАПТИВНАЯ · ПОД ОБЛОЖКУ"
                    uiState.gameTheme == GameTheme.CYBER_NEON && uiState.darkTheme -> "NEON CYBER · НОЧЬ"
                    uiState.gameTheme == GameTheme.CYBER_NEON -> "NEON CYBER · ДЕНЬ"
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
                    text = if (hasActiveFilterOrSearch) {
                        "МЕЛОДИИ (${filteredTracks.size} ИЗ ${uiState.tracks.size})"
                    } else {
                        "МЕЛОДИИ (${uiState.tracks.size})"
                    },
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

            // Compact live search bar (filters by track title and composer)
            TrackSearchBar(
                query = searchQuery,
                onQueryChange = { searchQuery = it },
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Quick filter chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TrackFilter.entries.forEach { filter ->
                    CompactFilterChip(
                        label = filter.label,
                        selected = selectedFilter == filter,
                        onClick = { selectedFilter = filter },
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Compact sort selector
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "СОРТИРОВКА",
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp,
                    color = colors.textLight,
                    modifier = Modifier.padding(end = 2.dp),
                )
                TrackSort.entries.forEach { sort ->
                    CompactSortChip(
                        label = sort.label,
                        selected = selectedSort == sort,
                        onClick = { selectedSort = sort },
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 32.dp),
            ) {
                if (visiblePlaylists.isNotEmpty()) {
                    items(
                        items = visiblePlaylists,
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
                            onDelete = { pendingDeletePlaylist = playlist },
                        )
                    }
                }

                if (filteredTracks.isEmpty() && visiblePlaylists.isEmpty()) {
                    item(key = "empty_search_state", contentType = "empty") {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            shape = RoundedCornerShape(18.dp),
                            color = colors.surface,
                            border = BorderStroke(1.dp, colors.hairline),
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp, vertical = 22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = "Ничего не найдено",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.textPrimary,
                                )
                                Text(
                                    text = "Попробуйте другой запрос или сбросьте фильтры",
                                    fontSize = 12.sp,
                                    color = colors.textMuted,
                                )
                                if (hasActiveFilterOrSearch) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Surface(
                                        onClick = {
                                            searchQuery = ""
                                            selectedFilter = TrackFilter.ALL
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        color = colors.accentSoft,
                                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.4f)),
                                    ) {
                                        Text(
                                            text = "Сбросить фильтры",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.accent,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (selectedSort != TrackSort.DEFAULT) {
                    item(key = "sorted_tracks_divider", contentType = "divider") {
                        Text(
                            text = "${selectedSort.label.uppercase()} (${sortedFlatTracks.size})",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.4.sp,
                            color = colors.textLight,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    trackGridItems(
                        tracks = sortedFlatTracks,
                        isWideLayout = isWideLayout,
                        keyPrefix = "sorted",
                        contentType = "track",
                        uiState = uiState,
                        onTogglePreview = onTogglePreview,
                        onDelete = { track -> if (track.isCustomAudio) pendingDeleteTrack = track },
                        onClick = { track -> speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                    )
                } else {
                    if (filteredCustomTracks.isNotEmpty()) {
                        item(key = "custom_tracks_divider", contentType = "divider") {
                            Text(
                                text = "МОИ АУДИОТРЕКИ (${filteredCustomTracks.size})",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                                color = colors.textLight,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        trackGridItems(
                            tracks = filteredCustomTracks,
                            isWideLayout = isWideLayout,
                            keyPrefix = "custom",
                            contentType = "track_custom",
                            uiState = uiState,
                            onTogglePreview = onTogglePreview,
                            onDelete = { track -> pendingDeleteTrack = track },
                            onClick = { track -> speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                        )
                    }

                    if (filteredHolidayTracks.isNotEmpty()) {
                        item(key = "holiday_tracks_divider", contentType = "divider") {
                            Text(
                                text = "НОВОГОДНИЕ ❄️ (${filteredHolidayTracks.size})",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                                color = colors.accent,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        trackGridItems(
                            tracks = filteredHolidayTracks,
                            isWideLayout = isWideLayout,
                            keyPrefix = "holiday",
                            contentType = "track",
                            uiState = uiState,
                            onTogglePreview = onTogglePreview,
                            onDelete = null,
                            onClick = { track -> speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                        )
                    }

                    if (filteredRegularTracks.isNotEmpty()) {
                        item(key = "classic_tracks_divider", contentType = "divider") {
                            Text(
                                text = "КЛАССИКА И ХИТЫ (${filteredRegularTracks.size})",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.4.sp,
                                color = colors.textLight,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }

                        trackGridItems(
                            tracks = filteredRegularTracks,
                            isWideLayout = isWideLayout,
                            keyPrefix = "regular",
                            contentType = "track",
                            uiState = uiState,
                            onTogglePreview = onTogglePreview,
                            onDelete = null,
                            onClick = { track -> speedPickerTarget = SpeedPickerTarget.TrackTarget(track) },
                        )
                    }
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
                hitSoundsEnabled = uiState.hitSoundsEnabled,
                reduceMotion = uiState.reduceMotion,
                onToggleHitSounds = onToggleHitSounds,
                onToggleReduceMotion = onToggleReduceMotion,
                perspective25D = uiState.perspective25D,
                onTogglePerspective25D = onTogglePerspective25D,
                selectedTimbreIndex = uiState.synthTimbreIndex,
                onSelectTimbreIndex = onSelectTimbreIndex,
                laneKeys = uiState.laneKeys,
                onChangeLaneKeys = onChangeLaneKeys,
                onExportBackup = onExportBackup,
                onImportBackup = onImportBackup,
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
                                    val launchTrack = if (!target.track.isCustomAudio && !target.track.isEndless && difficulty != target.track.difficulty) {
                                        target.track.withDifficulty(difficulty)
                                    } else {
                                        target.track
                                    }
                                    if (onSelectTrackWithDifficulty != null) {
                                        onSelectTrackWithDifficulty(launchTrack, chosenSpeed, startEndless, chillMode, difficulty)
                                    } else {
                                        onSelectTrack(launchTrack, chosenSpeed, startEndless, chillMode)
                                    }
                                }
                                is SpeedPickerTarget.PlaylistTarget ->
                                    onLaunchPlaylist(target.playlist, chosenSpeed, chillMode, playOrder)
                            }
                        },
                        initialModifiers = selectedModifiers,
                        onModifiersChanged = { selectedModifiers = it },
                        onStartPractice = if (target is SpeedPickerTarget.TrackTarget && onStartPractice != null) {
                            { practiceConfig, chosenSpeed, difficulty, modifiers ->
                                speedPickerTarget = null
                                selectedModifiers = modifiers
                                val launchTrack = if (!target.track.isCustomAudio && !target.track.isEndless && difficulty != target.track.difficulty) {
                                    target.track.withDifficulty(difficulty)
                                } else {
                                    target.track
                                }
                                onStartPractice(launchTrack, practiceConfig, chosenSpeed, difficulty, modifiers)
                            }
                        } else {
                            null
                        },
                        onStartWithModifiers = { chosenSpeed, startEndless, chillMode, playOrder, difficulty, modifiers ->
                            speedPickerTarget = null
                            selectedModifiers = modifiers
                            when (target) {
                                is SpeedPickerTarget.TrackTarget -> {
                                    val launchTrack = if (!target.track.isCustomAudio && !target.track.isEndless && difficulty != target.track.difficulty) {
                                        target.track.withDifficulty(difficulty)
                                    } else {
                                        target.track
                                    }
                                    when {
                                        onSelectTrackWithModifiers != null ->
                                            onSelectTrackWithModifiers(
                                                launchTrack,
                                                chosenSpeed,
                                                startEndless,
                                                chillMode,
                                                difficulty,
                                                modifiers,
                                            )
                                        onSelectTrackWithDifficulty != null ->
                                            onSelectTrackWithDifficulty(
                                                launchTrack,
                                                chosenSpeed,
                                                startEndless,
                                                chillMode,
                                                difficulty,
                                            )
                                        else ->
                                            onSelectTrack(launchTrack, chosenSpeed, startEndless, chillMode)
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
                        track = (target as? SpeedPickerTarget.TrackTarget)?.track,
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

        pendingDeleteTrack?.let { toDelete ->
            AlertDialog(
                onDismissRequest = { pendingDeleteTrack = null },
                title = { Text("Удалить трек?", color = colors.textPrimary) },
                text = {
                    Text(
                        "«${toDelete.title}» будет удалён вместе с кэшем ритма и обложкой.",
                        color = colors.textMuted,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDeleteTrack = null
                            onDeleteCustomTrack(toDelete.id)
                        }
                    ) {
                        Text("Удалить", color = colors.error, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeleteTrack = null }) {
                        Text("Отмена", color = colors.textPrimary)
                    }
                },
                containerColor = colors.card,
            )
        }

        pendingDeletePlaylist?.let { toDelete ->
            AlertDialog(
                onDismissRequest = { pendingDeletePlaylist = null },
                title = { Text("Удалить плейлист?", color = colors.textPrimary) },
                text = {
                    Text(
                        "Плейлист «${toDelete.name}» будет удалён. Сами аудиотреки останутся в библиотеке.",
                        color = colors.textMuted,
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingDeletePlaylist = null
                            onDeletePlaylist(toDelete.id)
                        }
                    ) {
                        Text("Удалить", color = colors.error, fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDeletePlaylist = null }) {
                        Text("Отмена", color = colors.textPrimary)
                    }
                },
                containerColor = colors.card,
            )
        }
    }
}

private fun LazyListScope.trackGridItems(
    tracks: List<Track>,
    isWideLayout: Boolean,
    keyPrefix: String,
    contentType: String,
    uiState: AppUiState,
    onTogglePreview: (Track) -> Unit,
    onDelete: ((Track) -> Unit)?,
    onClick: (Track) -> Unit,
) {
    if (isWideLayout) {
        val rows = tracks.chunked(2)
        items(
            items = rows,
            key = { row -> "${keyPrefix}_row_${row.first().id}_${row.last().id}" },
            contentType = { "${contentType}_row" },
        ) { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                for (track in row) {
                    Box(modifier = Modifier.weight(1f)) {
                        HomeTrackCardItem(
                            track = track,
                            uiState = uiState,
                            onTogglePreview = onTogglePreview,
                            onDelete = onDelete,
                            onClick = onClick,
                        )
                    }
                }
                if (row.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    } else {
        items(
            items = tracks,
            key = { "${keyPrefix}_${it.id}" },
            contentType = { contentType },
        ) { track ->
            HomeTrackCardItem(
                track = track,
                uiState = uiState,
                onTogglePreview = onTogglePreview,
                onDelete = onDelete,
                onClick = onClick,
            )
        }
    }
}

@Composable
private fun HomeTrackCardItem(
    track: Track,
    uiState: AppUiState,
    onTogglePreview: (Track) -> Unit,
    onDelete: ((Track) -> Unit)?,
    onClick: (Track) -> Unit,
) {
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
        stars = trackStars(best, rank, isCompleted),
        isCompleted = isCompleted,
        preferredSpeed = prefSpeed,
        isPreviewing = uiState.previewingTrackId == track.id,
        onTogglePreview = { onTogglePreview(track) },
        onDelete = if (onDelete != null && track.isCustomAudio) ({ onDelete(track) }) else null,
        onClick = { onClick(track) },
        isFullCombo = track.id in uiState.fullComboTrackIds,
        isAllPerfect = track.id in uiState.allPerfectTrackIds,
    )
}

private fun trackStars(bestScore: Int, rank: TrackRank, isCompleted: Boolean): Int = when {
    rank == TrackRank.S -> 3
    rank == TrackRank.A || isCompleted -> 2
    rank.order >= TrackRank.C.order || bestScore >= 30 -> 1
    else -> 0
}

@Composable
private fun TrackSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp),
        shape = RoundedCornerShape(13.dp),
        color = colors.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (query.isNotEmpty()) colors.accent.copy(alpha = 0.50f) else colors.hairline,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Canvas(modifier = Modifier.size(14.dp)) {
                val stroke = 1.7.dp.toPx()
                val r = size.minDimension * 0.34f
                val center = Offset(size.width * 0.40f, size.height * 0.40f)
                drawCircle(
                    color = if (query.isNotEmpty()) colors.accent else colors.textLight,
                    radius = r,
                    center = center,
                    style = Stroke(width = stroke),
                )
                drawLine(
                    color = if (query.isNotEmpty()) colors.accent else colors.textLight,
                    start = Offset(center.x + r * 0.72f, center.y + r * 0.72f),
                    end = Offset(size.width * 0.88f, size.height * 0.88f),
                    strokeWidth = stroke,
                    cap = StrokeCap.Round,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (query.isEmpty()) {
                    Text(
                        text = "Поиск по названию или автору...",
                        fontSize = 13.sp,
                        color = colors.textLight,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.textPrimary,
                    ),
                    cursorBrush = SolidColor(colors.accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (query.isNotEmpty()) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable { onQueryChange("") },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "✕",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.textMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) colors.accentSoft else colors.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) colors.accent else colors.hairline,
        ),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
            color = if (selected) colors.accent else colors.textMuted,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun CompactSortChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = KeyfallTheme.colors
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) colors.buttonBg else Color.Transparent,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) colors.buttonBg else colors.hairline,
        ),
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) colors.buttonFg else colors.textMuted,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.5.dp),
        )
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
