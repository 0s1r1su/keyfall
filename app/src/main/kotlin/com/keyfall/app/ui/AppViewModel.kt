package com.keyfall.app.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.keyfall.app.BuildConfig
import com.keyfall.app.audio.AudioBeatAnalyzer
import com.keyfall.app.audio.AudioOutputProfile
import com.keyfall.app.audio.AudioOutputProfileManager
import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.MelodyPreviewPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.data.AppUpdateInfo
import com.keyfall.app.data.CompletionAndSpeedPolicy
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.data.CustomTrackRepository
import com.keyfall.app.data.PlaylistRepository
import com.keyfall.app.data.PlaylistStore
import com.keyfall.app.data.ScoreRepository
import com.keyfall.app.data.TrackRank
import com.keyfall.app.data.UpdateChecker
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.currentDefaultGameTheme
import com.keyfall.app.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

// Deliberately NOT annotated @Immutable: holds large List/Map/Set collections where
// Strong Skipping Mode O(1) reference equality (===) beats O(N) recursive equals().
data class AppUiState(
    val tracks: List<Track> = TrackLibrary.tracks,
    val playlists: List<CustomPlaylist> = emptyList(),
    val bestScores: Map<String, Int> = emptyMap(),
    val bestRanks: Map<String, TrackRank> = emptyMap(),
    val playlistBestScores: Map<String, Int> = emptyMap(),
    val playlistBestRanks: Map<String, TrackRank> = emptyMap(),
    val completedTrackIds: Set<String> = emptySet(),
    val preferredSpeeds: Map<String, Float> = emptyMap(),
    val bestCombo: Int = 0,
    val soundEnabled: Boolean = true,
    val hapticsEnabled: Boolean = true,
    val darkTheme: Boolean = false,
    val gameTheme: GameTheme = currentDefaultGameTheme(),
    val playlistPlayOrder: PlaylistPlayOrder = PlaylistPlayOrder.IN_ORDER,
    val audioOffsetMs: Int = 0,
    val activeOutputProfile: AudioOutputProfile = AudioOutputProfile.SPEAKER,
    val proMlEnabled: Boolean = true,
    val previewingTrackId: String? = null,
    val activeLaunchConfig: GameLaunchConfig? = null,
    val importProgress: Float? = null,
    val importError: String? = null,
    val libraryError: String? = null,
    val availableUpdate: AppUpdateInfo? = null,
)

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        const val TAG = "AppViewModel"
    }

    val synth = PianoSynth()
    val previewPlayer = MelodyPreviewPlayer(synth)

    private val scoreRepo = ScoreRepository(application)
    private val customTrackRepo = CustomTrackRepository(application)
    private val playlistRepo = PlaylistRepository(application)
    private val outputProfileManager = AudioOutputProfileManager(application)
    private val libraryMutex = Mutex()
    private val nextLaunchSessionId = AtomicLong(1L)
    private var launchJob: Job? = null

    private val _uiState = MutableStateFlow(AppUiState())
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()

    var pendingImportDifficulty: Difficulty = Difficulty.MEDIUM

    init {
        try {
            outputProfileManager.register()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to register AudioOutputProfileManager", e)
        }
        viewModelScope.launch {
            snapshotFlow { previewPlayer.playingTrackId }.collect { trackId ->
                _uiState.update { it.copy(previewingTrackId = trackId) }
            }
        }
        viewModelScope.launch {
            outputProfileManager.activeProfile.collect { profile ->
                val profileOffset = withContext(Dispatchers.IO) {
                    scoreRepo.getAudioOffsetMsForProfile(profile.name, profile.defaultOffsetMs)
                }
                _uiState.update {
                    it.copy(
                        activeOutputProfile = profile,
                        audioOffsetMs = profileOffset,
                    )
                }
            }
        }
        loadInitialState()
        checkForUpdates()
    }

    private fun loadInitialState() {
        viewModelScope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                val soundEnabled = scoreRepo.isSoundEnabled()
                val hapticsEnabled = scoreRepo.isHapticsEnabled()
                val darkTheme = scoreRepo.isDarkTheme()
                val gameTheme = scoreRepo.getGameTheme()
                val playlistPlayOrder = scoreRepo.getPlaylistPlayOrder()
                val proMlEnabled = scoreRepo.isProMlAnalysisEnabled()
                val profile = outputProfileManager.activeProfile.value
                val audioOffsetMs = scoreRepo.getAudioOffsetMsForProfile(
                    profileName = profile.name,
                    defaultMs = profile.defaultOffsetMs,
                )
                synth.isMuted = !soundEnabled

                _uiState.update {
                    it.copy(
                        soundEnabled = soundEnabled,
                        hapticsEnabled = hapticsEnabled,
                        darkTheme = darkTheme,
                        gameTheme = gameTheme,
                        playlistPlayOrder = playlistPlayOrder,
                        activeOutputProfile = profile,
                        audioOffsetMs = audioOffsetMs,
                        proMlEnabled = proMlEnabled,
                    )
                }
                reloadLibraryLocked()
            }
        }
    }

    private fun reloadLibraryLocked() {
        val customOutcome = try {
            customTrackRepo.loadAllOutcome()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to load custom tracks", e)
            null
        }
        val playlistOutcome = try {
            playlistRepo.loadOutcome()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to load playlists", e)
            null
        }

        val customTracks = customOutcome?.tracks ?: emptyList()
        val allTracks = customTracks + TrackLibrary.tracks
        val playlists = when (playlistOutcome) {
            is PlaylistStore.LoadResult.Ok -> playlistOutcome.playlists
            is PlaylistStore.LoadResult.Corrupted, null -> emptyList()
        }

        val stats = scoreRepo.loadLibraryStats(
            trackIds = allTracks.map { it.id },
            playlistIds = playlists.map { it.id },
        )

        val errorParts = buildList {
            customOutcome?.corruptedBackupName?.let { backup ->
                add("Повреждён индекс своих треков. Резервная копия: $backup")
            }
            if (playlistOutcome is PlaylistStore.LoadResult.Corrupted) {
                add("Повреждён индекс плейлистов. Резервная копия: ${playlistOutcome.backup.name}")
            }
        }

        _uiState.update { state ->
            state.copy(
                tracks = allTracks,
                playlists = playlists,
                bestScores = stats.bestScores,
                bestRanks = stats.bestRanks,
                playlistBestScores = stats.playlistBestScores,
                playlistBestRanks = stats.playlistBestRanks,
                completedTrackIds = stats.completedTrackIds,
                preferredSpeeds = stats.preferredSpeeds,
                bestCombo = stats.bestCombo,
                libraryError = errorParts.joinToString("\n").ifBlank { state.libraryError },
            )
        }
    }

    private fun checkForUpdates() {
        viewModelScope.launch(Dispatchers.IO) {
            val currentVersion = try {
                val app = getApplication<Application>()
                app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "1.0"
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to read installed versionName", e)
                "1.0"
            }
            val update = UpdateChecker.checkLatestRelease(currentVersion)
            if (update != null) {
                _uiState.update { it.copy(availableUpdate = update) }
            }
        }
    }

    fun onStart() {
        synth.start()
    }

    fun onStop() {
        previewPlayer.stop()
        synth.stop()
    }

    fun importAudio(
        uri: Uri,
        difficulty: Difficulty = pendingImportDifficulty,
        useProMl: Boolean = _uiState.value.proMlEnabled,
    ) {
        previewPlayer.stop()
        _uiState.update { it.copy(importError = null, importProgress = 0.02f) }

        viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) {
                    customTrackRepo.importFromUri(
                        uri = uri,
                        difficulty = difficulty,
                        gripMode = GripMode.TWO_THUMB,
                        useProMl = useProMl,
                        onProgress = { progress ->
                            _uiState.update { state -> state.copy(importProgress = progress) }
                        },
                    )
                }
                withContext(Dispatchers.IO) {
                    libraryMutex.withLock {
                        reloadLibraryLocked()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Audio import failed for $uri", e)
                _uiState.update {
                    it.copy(importError = e.message ?: "Не удалось проанализировать аудиофайл")
                }
            } finally {
                _uiState.update { it.copy(importProgress = null) }
            }
        }
    }

    fun deleteCustomTrack(trackId: String) {
        if (previewPlayer.playingTrackId == trackId) {
            previewPlayer.stop()
        }
        viewModelScope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                try {
                    customTrackRepo.deleteTrack(trackId)
                    val customOutcome = customTrackRepo.loadAllOutcome()
                    if (customOutcome.corruptedBackupName == null) {
                        playlistRepo.pruneDeletedTracks(customOutcome.tracks.map { it.id }.toSet())
                    }
                    reloadLibraryLocked()
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to delete custom track $trackId", e)
                    _uiState.update {
                        it.copy(libraryError = e.message ?: "Не удалось удалить трек")
                    }
                }
            }
        }
    }

    fun createPlaylist(name: String, trackIds: List<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                try {
                    playlistRepo.create(name, trackIds)
                    reloadLibraryLocked()
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to create playlist '$name'", e)
                    _uiState.update {
                        it.copy(libraryError = e.message ?: "Не удалось создать плейлист")
                    }
                }
            }
        }
    }

    fun updatePlaylist(updated: CustomPlaylist) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                try {
                    playlistRepo.update(updated)
                    reloadLibraryLocked()
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to update playlist ${updated.id}", e)
                    _uiState.update {
                        it.copy(libraryError = e.message ?: "Не удалось обновить плейлист")
                    }
                }
            }
        }
    }

    fun deletePlaylist(playlistId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                try {
                    playlistRepo.delete(playlistId)
                    reloadLibraryLocked()
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to delete playlist $playlistId", e)
                    _uiState.update {
                        it.copy(libraryError = e.message ?: "Не удалось удалить плейлист")
                    }
                }
            }
        }
    }

    fun launchTrack(
        track: Track,
        startSpeed: Float,
        startInEndless: Boolean = false,
        chillMode: Boolean = false,
        selectedDifficulty: Difficulty = track.difficulty,
        modifiers: Set<GameplayModifier> = emptySet(),
    ) {
        launchJob?.cancel()
        previewPlayer.stop()
        val clamped = CompletionAndSpeedPolicy.clampStartSpeed(startSpeed)
        val currentState = _uiState.value
        val completed = track.id in currentState.completedTrackIds
        val effectiveEndlessStart = startInEndless && (completed || track.isEndless)
        if (completed) {
            _uiState.update { state ->
                state.copy(preferredSpeeds = state.preferredSpeeds + (track.id to clamped))
            }
            viewModelScope.launch(Dispatchers.IO) {
                scoreRepo.setPreferredStartSpeed(track.id, clamped)
            }
        }

        if (track.isCustomAudio) {
            launchJob = viewModelScope.launch {
                val launchTrackObj = withContext(Dispatchers.Default) {
                    try {
                        if (customTrackRepo.hasMirCache(track)) {
                            val notes = customTrackRepo.synthesizeOrLoadChart(
                                track = track,
                                difficulty = selectedDifficulty,
                                gripMode = GripMode.TWO_THUMB,
                            )
                            if (notes.isNotEmpty()) {
                                val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(selectedDifficulty)
                                track.copy(
                                    difficulty = selectedDifficulty,
                                    baseSpeed = baseSpeed,
                                    maxSpeed = baseSpeed * 1.6f,
                                    timedNotes = notes,
                                )
                            } else {
                                track
                            }
                        } else {
                            track
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.w(TAG, "MIR chart synthesis failed for ${track.id}, using cached notes", e)
                        track
                    }
                }
                _uiState.update { state ->
                    state.copy(
                        activeLaunchConfig = GameLaunchConfig(
                            tracks = listOf(launchTrackObj),
                            startSpeedMultiplier = if (completed || launchTrackObj.isEndless) clamped else 1.0f,
                            launchSessionId = nextLaunchSessionId.getAndIncrement(),
                            startInEndless = effectiveEndlessStart,
                            chillMode = chillMode,
                            modifiers = modifiers,
                        )
                    )
                }
            }
        } else {
            _uiState.update { state ->
                state.copy(
                    activeLaunchConfig = GameLaunchConfig(
                        tracks = listOf(track),
                        startSpeedMultiplier = if (completed || track.isEndless) clamped else 1.0f,
                        launchSessionId = nextLaunchSessionId.getAndIncrement(),
                        startInEndless = effectiveEndlessStart,
                        chillMode = chillMode,
                        modifiers = modifiers,
                    )
                )
            }
        }
    }

    fun launchPlaylist(
        playlist: CustomPlaylist,
        startSpeed: Float,
        chillMode: Boolean = false,
        playOrder: PlaylistPlayOrder = _uiState.value.playlistPlayOrder,
        modifiers: Set<GameplayModifier> = emptySet(),
    ) {
        val currentState = _uiState.value
        val customTracks = currentState.tracks.filter { it.isCustomAudio }
        val resolved = playlistRepo.resolveTracks(playlist, customTracks)
        if (resolved.isEmpty()) return

        previewPlayer.stop()
        val clamped = CompletionAndSpeedPolicy.clampStartSpeed(startSpeed)
        val unlocked = CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
            trackIds = resolved.map { it.id },
            completedTrackIds = currentState.completedTrackIds,
        )
        val speedKey = "playlist_${playlist.id}"
        if (unlocked) {
            _uiState.update { state ->
                state.copy(preferredSpeeds = state.preferredSpeeds + (speedKey to clamped))
            }
            viewModelScope.launch(Dispatchers.IO) {
                scoreRepo.setPreferredStartSpeed(speedKey, clamped)
            }
        }
        _uiState.update { state ->
            state.copy(
                playlistPlayOrder = playOrder,
                activeLaunchConfig = GameLaunchConfig(
                    tracks = resolved,
                    playlistId = playlist.id,
                    playlistName = playlist.name,
                    startSpeedMultiplier = if (unlocked) clamped else 1.0f,
                    launchSessionId = nextLaunchSessionId.getAndIncrement(),
                    chillMode = chillMode,
                    playOrder = playOrder,
                    shuffleSeed = if (playOrder == PlaylistPlayOrder.SHUFFLE) System.currentTimeMillis() else 0L,
                    modifiers = modifiers,
                )
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setPlaylistPlayOrder(playOrder)
        }
    }

    fun launchDebugTrack(audioPath: String?, startSpeed: Float = 1.2f) {
        if (!BuildConfig.DEBUG) return
        viewModelScope.launch {
            val target = if (!audioPath.isNullOrBlank()) {
                val file = java.io.File(audioPath)
                if (file.exists()) {
                    withContext(Dispatchers.Default) {
                        val beatmap = AudioBeatAnalyzer.analyze(file, Difficulty.MEDIUM)
                        beatmap.spectrum?.writeToFile(AudioSpectrumTimeline.sidecarFileFor(file.absolutePath))
                        val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(Difficulty.MEDIUM)
                        Track(
                            id = "debug_${file.nameWithoutExtension}",
                            title = file.nameWithoutExtension,
                            composer = "Debug Test",
                            difficulty = Difficulty.MEDIUM,
                            baseSpeed = baseSpeed,
                            maxSpeed = baseSpeed * 1.6f,
                            speedStepPerLap = 0.08f,
                            notes = emptyList(),
                            audioFilePath = file.absolutePath,
                            durationSec = beatmap.durationSec,
                            timedNotes = beatmap.notes,
                        )
                    }
                } else {
                    null
                }
            } else {
                _uiState.value.tracks.firstOrNull { it.isCustomAudio } ?: _uiState.value.tracks.first()
            }
            if (target != null) {
                launchTrack(target, startSpeed)
            }
        }
    }

    fun onTrackCompleted(trackId: String) {
        _uiState.update { state ->
            state.copy(completedTrackIds = state.completedTrackIds + trackId)
        }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.markTrackCompleted(trackId)
        }
    }

    fun saveGameResult(
        score: Int,
        maxCombo: Int,
        rank: TrackRank,
        engine: GameEngine,
        launchConfig: GameLaunchConfig? = _uiState.value.activeLaunchConfig,
    ): Boolean {
        val finishedMelody = (!engine.track.isEndless && (engine.isEndlessMode || engine.canContinueEndless)) ||
            engine.isPlaylistCompleted ||
            engine.isMarathonMode
        val effectiveConfig = launchConfig ?: GameLaunchConfig(tracks = listOf(engine.track))
        val playlistId = effectiveConfig.playlistId
        val trackId = effectiveConfig.primaryTrack.id
        val stateBefore = _uiState.value

        val isNew = if (playlistId != null) {
            score > (stateBefore.playlistBestScores[playlistId] ?: 0)
        } else {
            score > (stateBefore.bestScores[trackId] ?: 0)
        }

        _uiState.update { state ->
            val newBestCombo = maxOf(state.bestCombo, maxCombo)
            if (playlistId != null) {
                val prevScore = state.playlistBestScores[playlistId] ?: 0
                val prevRank = state.playlistBestRanks[playlistId] ?: TrackRank.NONE
                state.copy(
                    bestCombo = newBestCombo,
                    playlistBestScores = if (score > prevScore) {
                        state.playlistBestScores + (playlistId to score)
                    } else {
                        state.playlistBestScores
                    },
                    playlistBestRanks = if (rank.order > prevRank.order) {
                        state.playlistBestRanks + (playlistId to rank)
                    } else {
                        state.playlistBestRanks
                    },
                )
            } else {
                val prevScore = state.bestScores[trackId] ?: 0
                val prevRank = state.bestRanks[trackId] ?: TrackRank.NONE
                state.copy(
                    bestCombo = newBestCombo,
                    completedTrackIds = if (finishedMelody) {
                        state.completedTrackIds + trackId
                    } else {
                        state.completedTrackIds
                    },
                    bestScores = if (score > prevScore) {
                        state.bestScores + (trackId to score)
                    } else {
                        state.bestScores
                    },
                    bestRanks = if (rank.order > prevRank.order) {
                        state.bestRanks + (trackId to rank)
                    } else {
                        state.bestRanks
                    },
                )
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.saveComboIfBest(maxCombo)
            if (playlistId != null) {
                scoreRepo.savePlaylistRankIfBest(playlistId, rank)
                scoreRepo.savePlaylistScoreIfBest(playlistId, score)
            } else {
                if (finishedMelody) {
                    scoreRepo.markTrackCompleted(trackId)
                }
                scoreRepo.saveRankIfBest(trackId, rank)
                scoreRepo.saveScoreIfBest(trackId, score)
            }
        }

        return isNew
    }

    fun exitGameToMenu() {
        _uiState.update { it.copy(activeLaunchConfig = null) }
    }

    fun toggleSound() {
        val next = !_uiState.value.soundEnabled
        synth.isMuted = !next
        if (!next) previewPlayer.stop()
        _uiState.update { it.copy(soundEnabled = next) }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setSoundEnabled(next)
        }
    }

    fun toggleHaptics() {
        val next = !_uiState.value.hapticsEnabled
        _uiState.update { it.copy(hapticsEnabled = next) }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setHapticsEnabled(next)
        }
    }

    fun toggleTheme() {
        val next = !_uiState.value.darkTheme
        _uiState.update { it.copy(darkTheme = next) }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setDarkTheme(next)
        }
    }

    fun setGameTheme(theme: GameTheme) {
        _uiState.update { it.copy(gameTheme = theme) }
        if (theme == GameTheme.WINTER_HOLIDAY && _uiState.value.activeLaunchConfig == null) {
            synth.playHolidayBells()
        }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setGameTheme(theme)
        }
    }

    fun cycleQuickGameTheme() {
        val next = if (_uiState.value.gameTheme == GameTheme.WINTER_HOLIDAY) {
            GameTheme.NEON
        } else {
            GameTheme.WINTER_HOLIDAY
        }
        setGameTheme(next)
    }

    fun setPlaylistPlayOrder(order: PlaylistPlayOrder) {
        _uiState.update { it.copy(playlistPlayOrder = order) }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setPlaylistPlayOrder(order)
        }
    }

    fun playLobbyHolidayBells() {
        if (_uiState.value.soundEnabled) {
            synth.playHolidayBells()
        }
    }

    fun setAudioOffsetMs(newOffset: Int) {
        val clamped = newOffset.coerceIn(
            ScoreRepository.MIN_AUDIO_OFFSET_MS,
            ScoreRepository.MAX_AUDIO_OFFSET_MS,
        )
        val profile = _uiState.value.activeOutputProfile
        _uiState.update { it.copy(audioOffsetMs = clamped) }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setAudioOffsetMsForProfile(profile.name, clamped)
        }
    }

    fun toggleProMlAnalysis() {
        val next = !_uiState.value.proMlEnabled
        _uiState.update { it.copy(proMlEnabled = next) }
        viewModelScope.launch(Dispatchers.IO) {
            scoreRepo.setProMlAnalysisEnabled(next)
        }
    }

    fun playCalibrationTick() {
        if (!_uiState.value.soundEnabled) {
            synth.isMuted = false
            _uiState.update { it.copy(soundEnabled = true) }
            viewModelScope.launch(Dispatchers.IO) {
                scoreRepo.setSoundEnabled(true)
            }
        }
        synth.playNote(76, velocity = 0.85)
    }

    fun togglePreview(track: Track) {
        if (!_uiState.value.soundEnabled) {
            synth.isMuted = false
            _uiState.update { it.copy(soundEnabled = true) }
            viewModelScope.launch(Dispatchers.IO) {
                scoreRepo.setSoundEnabled(true)
            }
        }
        previewPlayer.togglePreview(track)
    }

    fun dismissImportError() {
        _uiState.update { it.copy(importError = null) }
    }

    fun dismissLibraryError() {
        _uiState.update { it.copy(libraryError = null) }
    }

    fun reportLibraryError(message: String) {
        _uiState.update { it.copy(libraryError = message) }
    }

    override fun onCleared() {
        launchJob?.cancel()
        try {
            outputProfileManager.unregister()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to unregister AudioOutputProfileManager", e)
        }
        previewPlayer.stop()
        synth.stop()
        super.onCleared()
    }
}
