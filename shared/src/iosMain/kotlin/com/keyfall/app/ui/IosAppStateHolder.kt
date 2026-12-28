package com.keyfall.app.ui

import androidx.compose.runtime.snapshotFlow
import com.keyfall.app.audio.IosAudioClockPlayer
import com.keyfall.app.audio.IosAudioOutputProfileManager
import com.keyfall.app.audio.IosMelodyPreviewPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.CommonPlaylistStore
import com.keyfall.app.data.CompletionAndSpeedPolicy
import com.keyfall.app.data.CustomPlaylist
import com.keyfall.app.data.IosCustomTrackRepository
import com.keyfall.app.data.IosScoreRepository
import com.keyfall.app.data.TrackRank
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.GameEngine
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.GameplayModifier
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.Track
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import com.keyfall.app.util.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSHomeDirectory

/**
 * Multiplatform iOS equivalent of Android's `AppViewModel` + `GameViewModel`.
 */
class IosAppStateHolder {
    private companion object {
        const val TAG = "IosAppStateHolder"
    }

    private val tracksDir = "${NSHomeDirectory()}/Documents/custom_tracks"
    private val scoreRepo = IosScoreRepository()
    private val customTrackRepo = IosCustomTrackRepository(tracksDir)
    private val playlistStore = CommonPlaylistStore("$tracksDir/playlists.json")
    private val outputProfileManager = IosAudioOutputProfileManager()

    val synth = PianoSynth()
    val previewPlayer = IosMelodyPreviewPlayer(synth)
    val haptics = IosHaptics()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val libraryMutex = Mutex()
    private var nextLaunchSessionId: Long = 1L
    private var launchJob: Job? = null

    private var activeEngine: GameEngine? = null
    private var activeEngineConfig: GameLaunchConfig? = null

    private val _uiState = MutableStateFlow(AppUiState())
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()

    var pendingImportDifficulty: Difficulty = Difficulty.MEDIUM

    init {
        PlatformFs.mkdirs(tracksDir)
        synth.start()
        haptics.prepare()
        outputProfileManager.register()

        scope.launch {
            snapshotFlow { previewPlayer.playingTrackId }.collect { trackId ->
                _uiState.update { it.copy(previewingTrackId = trackId) }
            }
        }
        scope.launch {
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
    }

    private fun loadInitialState() {
        scope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                val soundEnabled = scoreRepo.isSoundEnabled()
                val hapticsEnabled = scoreRepo.isHapticsEnabled()
                val darkTheme = scoreRepo.isDarkTheme()
                val gameTheme = scoreRepo.getGameTheme()
                val playlistPlayOrder = scoreRepo.getPlaylistPlayOrder()
                val proMlEnabled = scoreRepo.isProMlAnalysisEnabled()
                val profile = outputProfileManager.activeProfile.value
                val audioOffsetMs = scoreRepo.getAudioOffsetMsForProfile(profile.name, profile.defaultOffsetMs)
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
        val customOutcome = runCatching { customTrackRepo.loadAllOutcome() }
            .onFailure { AppLog.w(TAG, "Failed to load custom tracks", it) }
            .getOrNull()
        val playlistOutcome = runCatching { playlistStore.loadOutcome() }
            .onFailure { AppLog.w(TAG, "Failed to load playlists", it) }
            .getOrNull()

        val customTracks = customOutcome?.tracks ?: emptyList()
        val allTracks = customTracks + TrackLibrary.tracks
        val playlists = when (playlistOutcome) {
            is CommonPlaylistStore.LoadResult.Ok -> playlistOutcome.playlists
            is CommonPlaylistStore.LoadResult.Corrupted, null -> emptyList()
        }

        val stats = scoreRepo.loadLibraryStats(
            trackIds = allTracks.map { it.id },
            playlistIds = playlists.map { it.id },
        )

        val errorParts = buildList {
            customOutcome?.corruptedBackupName?.let {
                add("Повреждён индекс своих треков. Резервная копия: $it")
            }
            if (playlistOutcome is CommonPlaylistStore.LoadResult.Corrupted) {
                add("Повреждён индекс плейлистов. Резервная копия: ${playlistOutcome.backupName}")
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

    fun getOrCreateEngine(launchConfig: GameLaunchConfig): GameEngine {
        val existing = activeEngine
        if (existing != null && !existing.isDisposed && activeEngineConfig == launchConfig) {
            return existing
        }
        existing?.dispose()

        var createdRef: GameEngine? = null
        val needsAudioClock = launchConfig.tracks.any { it.isCustomAudio }
        val audioPlayer = if (needsAudioClock) IosAudioClockPlayer() else null
        val created = GameEngine(
            track = launchConfig.primaryTrack,
            synth = synth,
            audioOffsetMs = _uiState.value.audioOffsetMs,
            onHapticTick = null,
            onGameFinished = { score, maxCombo, rank ->
                val eng = createdRef
                if (eng != null) saveGameResult(score, maxCombo, rank, eng, launchConfig) else false
            },
            audioPlayer = audioPlayer,
            launchConfig = launchConfig,
            onTrackCompleted = { trackId -> onTrackCompleted(trackId) },
            onHapticCue = { cue ->
                if (_uiState.value.hapticsEnabled) {
                    haptics.play(cue)
                }
            },
        )
        createdRef = created
        activeEngine = created
        activeEngineConfig = launchConfig
        return created
    }

    fun onHostWillResignActive() {
        activeEngine?.onHostPaused()
        previewPlayer.stop()
    }

    fun onHostDidBecomeActive() {
        synth.start()
        outputProfileManager.refreshActiveProfile()
    }

    fun importAudioFile(
        copiedPath: String,
        displayName: String,
        difficulty: Difficulty = pendingImportDifficulty,
        useProMl: Boolean = _uiState.value.proMlEnabled,
    ) {
        previewPlayer.stop()
        _uiState.update { it.copy(importError = null, importProgress = 0.02f) }

        scope.launch {
            try {
                withContext(Dispatchers.Default) {
                    customTrackRepo.importFromCopiedFile(
                        sourcePath = copiedPath,
                        displayName = displayName,
                        difficulty = difficulty,
                        gripMode = GripMode.TWO_THUMB,
                        useProMl = useProMl,
                        onProgress = { p -> _uiState.update { s -> s.copy(importProgress = p) } },
                    )
                }
                withContext(Dispatchers.IO) {
                    libraryMutex.withLock { reloadLibraryLocked() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "iOS audio import failed for $displayName", e)
                _uiState.update {
                    it.copy(importError = e.message ?: "Не удалось проанализировать аудиофайл")
                }
            } finally {
                _uiState.update { it.copy(importProgress = null) }
            }
        }
    }

    fun deleteCustomTrack(trackId: String) {
        if (previewPlayer.playingTrackId == trackId) previewPlayer.stop()
        scope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                try {
                    customTrackRepo.deleteTrack(trackId)
                    val outcome = customTrackRepo.loadAllOutcome()
                    if (outcome.corruptedBackupName == null) {
                        playlistStore.pruneDeletedTracks(outcome.tracks.map { it.id }.toSet())
                    }
                    reloadLibraryLocked()
                } catch (e: Exception) {
                    _uiState.update { it.copy(libraryError = e.message ?: "Не удалось удалить трек") }
                }
            }
        }
    }

    fun createPlaylist(name: String, trackIds: List<String>) {
        scope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                runCatching { playlistStore.create(name, trackIds) }
                    .onSuccess { reloadLibraryLocked() }
                    .onFailure { e -> _uiState.update { it.copy(libraryError = e.message ?: "Не удалось создать плейлист") } }
            }
        }
    }

    fun updatePlaylist(updated: CustomPlaylist) {
        scope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                runCatching { playlistStore.update(updated) }
                    .onSuccess { reloadLibraryLocked() }
                    .onFailure { e -> _uiState.update { it.copy(libraryError = e.message ?: "Не удалось обновить плейлист") } }
            }
        }
    }

    fun deletePlaylist(playlistId: String) {
        scope.launch(Dispatchers.IO) {
            libraryMutex.withLock {
                runCatching { playlistStore.delete(playlistId) }
                    .onSuccess { reloadLibraryLocked() }
                    .onFailure { e -> _uiState.update { it.copy(libraryError = e.message ?: "Не удалось удалить плейлист") } }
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
            _uiState.update { it.copy(preferredSpeeds = it.preferredSpeeds + (track.id to clamped)) }
            scope.launch(Dispatchers.IO) { scoreRepo.setPreferredStartSpeed(track.id, clamped) }
        }

        if (track.isCustomAudio) {
            launchJob = scope.launch {
                val launchTrackObj = withContext(Dispatchers.Default) {
                    try {
                        if (customTrackRepo.hasMirCache(track)) {
                            val notes = customTrackRepo.synthesizeOrLoadChart(track, selectedDifficulty, GripMode.TWO_THUMB)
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
                        AppLog.w(TAG, "MIR chart synthesis failed for ${track.id}", e)
                        track
                    }
                }
                _uiState.update { state ->
                    state.copy(
                        activeLaunchConfig = GameLaunchConfig(
                            tracks = listOf(launchTrackObj),
                            startSpeedMultiplier = if (completed || launchTrackObj.isEndless) clamped else 1.0f,
                            launchSessionId = nextLaunchSessionId++,
                            startInEndless = effectiveEndlessStart,
                            chillMode = chillMode,
                            modifiers = modifiers,
                        ),
                    )
                }
            }
        } else {
            _uiState.update { state ->
                state.copy(
                    activeLaunchConfig = GameLaunchConfig(
                        tracks = listOf(track),
                        startSpeedMultiplier = if (completed || track.isEndless) clamped else 1.0f,
                        launchSessionId = nextLaunchSessionId++,
                        startInEndless = effectiveEndlessStart,
                        chillMode = chillMode,
                        modifiers = modifiers,
                    ),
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
        val resolved = playlistStore.resolveTracks(playlist, currentState.tracks.filter { it.isCustomAudio })
        if (resolved.isEmpty()) return

        previewPlayer.stop()
        val clamped = CompletionAndSpeedPolicy.clampStartSpeed(startSpeed)
        val unlocked = CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
            trackIds = resolved.map { it.id },
            completedTrackIds = currentState.completedTrackIds,
        )
        val speedKey = "playlist_${playlist.id}"
        if (unlocked) {
            _uiState.update { it.copy(preferredSpeeds = it.preferredSpeeds + (speedKey to clamped)) }
            scope.launch(Dispatchers.IO) { scoreRepo.setPreferredStartSpeed(speedKey, clamped) }
        }
        _uiState.update { state ->
            state.copy(
                playlistPlayOrder = playOrder,
                activeLaunchConfig = GameLaunchConfig(
                    tracks = resolved,
                    playlistId = playlist.id,
                    playlistName = playlist.name,
                    startSpeedMultiplier = if (unlocked) clamped else 1.0f,
                    launchSessionId = nextLaunchSessionId++,
                    chillMode = chillMode,
                    playOrder = playOrder,
                    shuffleSeed = if (playOrder == PlaylistPlayOrder.SHUFFLE) currentTimeMillis() else 0L,
                    modifiers = modifiers,
                ),
            )
        }
        scope.launch(Dispatchers.IO) { scoreRepo.setPlaylistPlayOrder(playOrder) }
    }

    private fun onTrackCompleted(trackId: String) {
        _uiState.update { it.copy(completedTrackIds = it.completedTrackIds + trackId) }
        scope.launch(Dispatchers.IO) { scoreRepo.markTrackCompleted(trackId) }
    }

    private fun saveGameResult(
        score: Int,
        maxCombo: Int,
        rank: TrackRank,
        engine: GameEngine,
        launchConfig: GameLaunchConfig,
    ): Boolean {
        val finishedMelody = (!engine.track.isEndless && (engine.isEndlessMode || engine.canContinueEndless)) ||
            engine.isPlaylistCompleted ||
            engine.isMarathonMode
        val playlistId = launchConfig.playlistId
        val trackId = launchConfig.primaryTrack.id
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
                    playlistBestScores = if (score > prevScore) state.playlistBestScores + (playlistId to score) else state.playlistBestScores,
                    playlistBestRanks = if (rank.order > prevRank.order) state.playlistBestRanks + (playlistId to rank) else state.playlistBestRanks,
                )
            } else {
                val prevScore = state.bestScores[trackId] ?: 0
                val prevRank = state.bestRanks[trackId] ?: TrackRank.NONE
                state.copy(
                    bestCombo = newBestCombo,
                    completedTrackIds = if (finishedMelody) state.completedTrackIds + trackId else state.completedTrackIds,
                    bestScores = if (score > prevScore) state.bestScores + (trackId to score) else state.bestScores,
                    bestRanks = if (rank.order > prevRank.order) state.bestRanks + (trackId to rank) else state.bestRanks,
                )
            }
        }

        scope.launch(Dispatchers.IO) {
            scoreRepo.saveComboIfBest(maxCombo)
            if (playlistId != null) {
                scoreRepo.savePlaylistRankIfBest(playlistId, rank)
                scoreRepo.savePlaylistScoreIfBest(playlistId, score)
            } else {
                if (finishedMelody) scoreRepo.markTrackCompleted(trackId)
                scoreRepo.saveRankIfBest(trackId, rank)
                scoreRepo.saveScoreIfBest(trackId, score)
            }
        }
        return isNew
    }

    fun exitGameToMenu() {
        activeEngine?.dispose()
        activeEngine = null
        activeEngineConfig = null
        _uiState.update { it.copy(activeLaunchConfig = null) }
    }

    fun toggleSound() {
        val next = !_uiState.value.soundEnabled
        synth.isMuted = !next
        if (!next) previewPlayer.stop()
        _uiState.update { it.copy(soundEnabled = next) }
        scope.launch(Dispatchers.IO) { scoreRepo.setSoundEnabled(next) }
    }

    fun toggleHaptics() {
        val next = !_uiState.value.hapticsEnabled
        _uiState.update { it.copy(hapticsEnabled = next) }
        scope.launch(Dispatchers.IO) { scoreRepo.setHapticsEnabled(next) }
    }

    fun toggleTheme() {
        val next = !_uiState.value.darkTheme
        _uiState.update { it.copy(darkTheme = next) }
        scope.launch(Dispatchers.IO) { scoreRepo.setDarkTheme(next) }
    }

    fun setGameTheme(theme: GameTheme) {
        _uiState.update { it.copy(gameTheme = theme) }
        if (theme == GameTheme.WINTER_HOLIDAY && _uiState.value.activeLaunchConfig == null) {
            synth.playHolidayBells()
        }
        scope.launch(Dispatchers.IO) { scoreRepo.setGameTheme(theme) }
    }

    fun cycleQuickGameTheme() {
        val next = if (_uiState.value.gameTheme == GameTheme.WINTER_HOLIDAY) {
            GameTheme.NEON
        } else {
            GameTheme.WINTER_HOLIDAY
        }
        setGameTheme(next)
    }

    fun playLobbyHolidayBells() {
        if (_uiState.value.soundEnabled) synth.playHolidayBells()
    }

    fun setAudioOffsetMs(newOffset: Int) {
        val clamped = newOffset.coerceIn(IosScoreRepository.MIN_AUDIO_OFFSET_MS, IosScoreRepository.MAX_AUDIO_OFFSET_MS)
        val profile = _uiState.value.activeOutputProfile
        _uiState.update { it.copy(audioOffsetMs = clamped) }
        scope.launch(Dispatchers.IO) { scoreRepo.setAudioOffsetMsForProfile(profile.name, clamped) }
    }

    fun toggleProMlAnalysis() {
        val next = !_uiState.value.proMlEnabled
        _uiState.update { it.copy(proMlEnabled = next) }
        scope.launch(Dispatchers.IO) { scoreRepo.setProMlAnalysisEnabled(next) }
    }

    fun playCalibrationTick() {
        if (!_uiState.value.soundEnabled) {
            synth.isMuted = false
            _uiState.update { it.copy(soundEnabled = true) }
            scope.launch(Dispatchers.IO) { scoreRepo.setSoundEnabled(true) }
        }
        synth.playNote(76, velocity = 0.85)
    }

    fun togglePreview(track: Track) {
        if (!_uiState.value.soundEnabled) {
            synth.isMuted = false
            _uiState.update { it.copy(soundEnabled = true) }
            scope.launch(Dispatchers.IO) { scoreRepo.setSoundEnabled(true) }
        }
        previewPlayer.togglePreview(track)
    }

    fun dismissImportError() {
        _uiState.update { it.copy(importError = null) }
    }

    fun dismissLibraryError() {
        _uiState.update { it.copy(libraryError = null) }
    }

    fun dispose() {
        launchJob?.cancel()
        outputProfileManager.unregister()
        previewPlayer.stop()
        activeEngine?.dispose()
        synth.stop()
        scope.cancel()
    }
}
