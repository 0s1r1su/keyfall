package com.keyfall.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import com.keyfall.app.audio.MelodyPreviewPlayer
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.data.CompletionAndSpeedPolicy
import com.keyfall.app.data.AppUpdateInfo
import com.keyfall.app.data.CustomTrackRepository
import com.keyfall.app.data.PlaylistRepository
import com.keyfall.app.data.ScoreRepository
import com.keyfall.app.data.UpdateChecker
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.GameLaunchConfig
import com.keyfall.app.game.TrackLibrary
import com.keyfall.app.ui.game.GameScreen
import com.keyfall.app.ui.home.HomeScreen
import com.keyfall.app.ui.theme.AlabasterBg
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.NightBg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val synth = PianoSynth()
    private val previewPlayer = MelodyPreviewPlayer(synth)
    private lateinit var scoreRepo: ScoreRepository
    private lateinit var customTrackRepo: CustomTrackRepository
    private lateinit var playlistRepo: PlaylistRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scoreRepo = ScoreRepository(applicationContext)
        customTrackRepo = CustomTrackRepository(applicationContext)
        playlistRepo = PlaylistRepository(applicationContext)
        synth.isMuted = !scoreRepo.isSoundEnabled()

        setContent {
            val scope = rememberCoroutineScope()
            var activeLaunchConfig by remember { mutableStateOf<GameLaunchConfig?>(null) }
            var soundEnabled by remember { mutableStateOf(scoreRepo.isSoundEnabled()) }
            var hapticsEnabled by remember { mutableStateOf(scoreRepo.isHapticsEnabled()) }
            var darkTheme by remember { mutableStateOf(scoreRepo.isDarkTheme()) }
            var audioOffsetMs by remember { mutableIntStateOf(scoreRepo.getAudioOffsetMs()) }
            var refreshKey by remember { mutableIntStateOf(0) }

            var customTracks by remember { mutableStateOf(customTrackRepo.loadAll()) }
            var playlists by remember { mutableStateOf(playlistRepo.loadAll()) }
            var pendingImportDifficulty by remember { mutableStateOf(Difficulty.MEDIUM) }
            var importProgress by remember { mutableStateOf<Float?>(null) }
            var importError by remember { mutableStateOf<String?>(null) }
            var availableUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }

            LaunchedEffect(Unit) {
                val currentVersion = try {
                    packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0"
                } catch (_: Exception) {
                    "1.0"
                }
                availableUpdate = withContext(Dispatchers.IO) {
                    UpdateChecker.checkLatestRelease(currentVersion)
                }
            }

            val audioPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    previewPlayer.stop()
                    importError = null
                    importProgress = 0.02f
                    val difficulty = pendingImportDifficulty
                    scope.launch {
                        try {
                            withContext(Dispatchers.Default) {
                                customTrackRepo.importFromUri(
                                    uri = uri,
                                    difficulty = difficulty,
                                    onProgress = { p ->
                                        scope.launch(Dispatchers.Main) {
                                            importProgress = p
                                        }
                                    },
                                )
                            }
                            customTracks = withContext(Dispatchers.IO) { customTrackRepo.loadAll() }
                        } catch (e: Exception) {
                            importError = e.message ?: "Не удалось проанализировать аудиофайл"
                        } finally {
                            importProgress = null
                        }
                    }
                }
            }

            LaunchedEffect(darkTheme) {
                if (darkTheme) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(NightBg.toArgb()),
                        navigationBarStyle = SystemBarStyle.dark(NightBg.toArgb()),
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(AlabasterBg.toArgb(), AlabasterBg.toArgb()),
                        navigationBarStyle = SystemBarStyle.light(AlabasterBg.toArgb(), AlabasterBg.toArgb()),
                    )
                }
            }

            KeyfallTheme(darkTheme = darkTheme) {
                val allTracks = remember(customTracks) { customTracks + TrackLibrary.tracks }
                val bestScores = remember(refreshKey, allTracks) {
                    allTracks.associate { it.id to scoreRepo.getBestScore(it.id) }
                }
                val bestRanks = remember(refreshKey, allTracks) {
                    allTracks.associate { it.id to scoreRepo.getBestRank(it.id) }
                }
                val playlistBestScores = remember(refreshKey, playlists) {
                    playlists.associate { it.id to scoreRepo.getPlaylistBestScore(it.id) }
                }
                val playlistBestRanks = remember(refreshKey, playlists) {
                    playlists.associate { it.id to scoreRepo.getPlaylistBestRank(it.id) }
                }
                val completedTrackIds = remember(refreshKey, allTracks) {
                    scoreRepo.getCompletedTrackIds(allTracks.map { it.id })
                }
                val bestCombo = remember(refreshKey) { scoreRepo.getBestCombo() }

                BackHandler(enabled = activeLaunchConfig != null) {
                    activeLaunchConfig = null
                    refreshKey++
                }

                Crossfade(
                    targetState = activeLaunchConfig,
                    animationSpec = tween(220),
                    label = "screenCrossfade",
                ) { launchConfig ->
                    if (launchConfig == null) {
                        HomeScreen(
                            tracks = allTracks,
                            playlists = playlists,
                            bestScores = bestScores,
                            bestRanks = bestRanks,
                            playlistBestScores = playlistBestScores,
                            playlistBestRanks = playlistBestRanks,
                            completedTrackIds = completedTrackIds,
                            preferredSpeedProvider = { targetId ->
                                scoreRepo.getPreferredStartSpeed(targetId)
                            },
                            bestCombo = bestCombo,
                            soundEnabled = soundEnabled,
                            hapticsEnabled = hapticsEnabled,
                            darkTheme = darkTheme,
                            audioOffsetMs = audioOffsetMs,
                            previewingTrackId = previewPlayer.playingTrackId,
                            importProgress = importProgress,
                            importError = importError,
                            onDismissImportError = { importError = null },
                            onRequestImportAudio = { diff ->
                                pendingImportDifficulty = diff
                                audioPickerLauncher.launch(
                                    arrayOf(
                                        "audio/*",
                                        "application/ogg",
                                        "application/x-flac",
                                    )
                                )
                            },
                            onDeleteCustomTrack = { trackId ->
                                if (previewPlayer.playingTrackId == trackId) {
                                    previewPlayer.stop()
                                }
                                customTrackRepo.deleteTrack(trackId)
                                val updatedCustom = customTrackRepo.loadAll()
                                customTracks = updatedCustom
                                playlists = playlistRepo.pruneDeletedTracks(
                                    updatedCustom.map { it.id }.toSet()
                                )
                            },
                            onChangeAudioOffset = { newOffset ->
                                audioOffsetMs = newOffset
                                scoreRepo.setAudioOffsetMs(newOffset)
                            },
                            onPlayCalibrationTick = {
                                if (!soundEnabled) {
                                    soundEnabled = true
                                    synth.isMuted = false
                                    scoreRepo.setSoundEnabled(true)
                                }
                                synth.playNote(76, velocity = 0.85)
                            },
                            onToggleSound = {
                                soundEnabled = !soundEnabled
                                synth.isMuted = !soundEnabled
                                if (!soundEnabled) previewPlayer.stop()
                                scoreRepo.setSoundEnabled(soundEnabled)
                            },
                            onToggleHaptics = {
                                hapticsEnabled = !hapticsEnabled
                                scoreRepo.setHapticsEnabled(hapticsEnabled)
                            },
                            onToggleTheme = {
                                darkTheme = !darkTheme
                                scoreRepo.setDarkTheme(darkTheme)
                            },
                            onTogglePreview = { previewTrack ->
                                if (!soundEnabled) {
                                    soundEnabled = true
                                    synth.isMuted = false
                                    scoreRepo.setSoundEnabled(true)
                                }
                                previewPlayer.togglePreview(previewTrack)
                            },
                            onSelectTrack = { chosen, startSpeed ->
                                previewPlayer.stop()
                                val clamped = CompletionAndSpeedPolicy.clampStartSpeed(startSpeed)
                                if (chosen.id in completedTrackIds) {
                                    scoreRepo.setPreferredStartSpeed(chosen.id, clamped)
                                }
                                activeLaunchConfig = GameLaunchConfig(
                                    tracks = listOf(chosen),
                                    startSpeedMultiplier = clamped,
                                )
                            },
                            onCreatePlaylist = { name, trackIds ->
                                playlistRepo.create(name, trackIds)
                                playlists = playlistRepo.loadAll()
                            },
                            onUpdatePlaylist = { updated ->
                                playlistRepo.update(updated)
                                playlists = playlistRepo.loadAll()
                            },
                            onDeletePlaylist = { playlistId ->
                                playlistRepo.delete(playlistId)
                                playlists = playlistRepo.loadAll()
                            },
                            onLaunchPlaylist = { playlist, startSpeed ->
                                val resolved = playlistRepo.resolveTracks(playlist, customTracks)
                                if (resolved.isNotEmpty()) {
                                    previewPlayer.stop()
                                    val clamped = CompletionAndSpeedPolicy.clampStartSpeed(startSpeed)
                                    val unlocked = CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
                                        trackIds = resolved.map { it.id },
                                        completedTrackIds = completedTrackIds,
                                    )
                                    if (unlocked) {
                                        scoreRepo.setPreferredStartSpeed("playlist_${playlist.id}", clamped)
                                    }
                                    activeLaunchConfig = GameLaunchConfig(
                                        tracks = resolved,
                                        playlistId = playlist.id,
                                        playlistName = playlist.name,
                                        startSpeedMultiplier = clamped,
                                    )
                                }
                            },
                            availableUpdate = availableUpdate,
                            onOpenUpdate = { info ->
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                                } catch (_: Exception) {
                                }
                            },
                        )
                    } else {
                        val bestBefore = if (launchConfig.isPlaylist && launchConfig.playlistId != null) {
                            playlistBestScores[launchConfig.playlistId] ?: 0
                        } else {
                            bestScores[launchConfig.primaryTrack.id] ?: 0
                        }
                        GameScreen(
                            launchConfig = launchConfig,
                            synth = synth,
                            hapticsEnabled = hapticsEnabled,
                            audioOffsetMs = audioOffsetMs,
                            bestScoreBefore = bestBefore,
                            onTrackCompleted = { completedTrackId ->
                                scoreRepo.markTrackCompleted(completedTrackId)
                                refreshKey++
                            },
                            onSaveScore = { score, maxCombo, rank, finishedMelody, isPlaylist, playlistId ->
                                scoreRepo.saveComboIfBest(maxCombo)
                                val isNew = if (isPlaylist && playlistId != null) {
                                    scoreRepo.savePlaylistRankIfBest(playlistId, rank)
                                    scoreRepo.savePlaylistScoreIfBest(playlistId, score)
                                } else {
                                    val trackId = launchConfig.primaryTrack.id
                                    if (finishedMelody) {
                                        scoreRepo.markTrackCompleted(trackId)
                                    }
                                    scoreRepo.saveRankIfBest(trackId, rank)
                                    scoreRepo.saveScoreIfBest(trackId, score)
                                }
                                refreshKey++
                                isNew
                            },
                            onExitToMenu = {
                                activeLaunchConfig = null
                                refreshKey++
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        synth.start()
    }

    override fun onStop() {
        super.onStop()
        previewPlayer.stop()
        synth.stop()
    }
}
