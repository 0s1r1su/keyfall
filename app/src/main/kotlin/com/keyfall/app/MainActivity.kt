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
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.keyfall.app.BuildConfig
import com.keyfall.app.ui.AppViewModel
import com.keyfall.app.ui.game.GameScreen
import com.keyfall.app.ui.game.GameViewModel
import com.keyfall.app.ui.home.HomeScreen
import com.keyfall.app.ui.theme.AlabasterBg
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.NightBg
import com.keyfall.app.ui.theme.WinterDayBg
import com.keyfall.app.ui.theme.WinterNightBg
import com.keyfall.app.util.AppLog

class MainActivity : ComponentActivity() {

    private companion object {
        const val TAG = "MainActivity"
    }

    private val appViewModel: AppViewModel by lazy {
        ViewModelProvider(this)[AppViewModel::class.java]
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            val vm: AppViewModel = viewModel()
            val gameVm: GameViewModel = viewModel()
            val uiState by vm.uiState.collectAsStateWithLifecycle()

            val debugAutoStart = BuildConfig.DEBUG && intent?.getBooleanExtra("debug_auto_start", false) == true
            val debugAutoPlay = BuildConfig.DEBUG && intent?.getBooleanExtra("debug_auto_play", false) == true
            val debugAudioPath = if (BuildConfig.DEBUG) intent?.getStringExtra("debug_audio_path") else null

            LaunchedEffect(debugAutoStart, debugAudioPath) {
                if (debugAutoStart) {
                    vm.launchDebugTrack(debugAudioPath)
                }
            }

            val audioPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    vm.importAudio(uri)
                }
            }

            LaunchedEffect(uiState.darkTheme, uiState.gameTheme) {
                val barColor = when (uiState.gameTheme) {
                    GameTheme.WINTER_HOLIDAY -> if (uiState.darkTheme) WinterNightBg else WinterDayBg
                    GameTheme.NEON, GameTheme.ALBUM_ADAPTIVE -> if (uiState.darkTheme) NightBg else AlabasterBg
                }
                if (uiState.darkTheme) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(barColor.toArgb()),
                        navigationBarStyle = SystemBarStyle.dark(barColor.toArgb()),
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(barColor.toArgb(), barColor.toArgb()),
                        navigationBarStyle = SystemBarStyle.light(barColor.toArgb(), barColor.toArgb()),
                    )
                }
            }

            val outerAlbumPalette = uiState.activeLaunchConfig?.primaryTrack?.albumPalette

            KeyfallTheme(
                darkTheme = uiState.darkTheme,
                gameTheme = uiState.gameTheme,
                albumPalette = outerAlbumPalette,
            ) {
                BackHandler(enabled = uiState.activeLaunchConfig != null) {
                    gameVm.releaseEngine()
                    vm.exitGameToMenu()
                }

                Crossfade(
                    targetState = uiState.activeLaunchConfig,
                    animationSpec = tween(220),
                    label = "screenCrossfade",
                ) { launchConfig ->
                    if (launchConfig == null) {
                        HomeScreen(
                            uiState = uiState,
                            onDismissImportError = vm::dismissImportError,
                            onDismissLibraryError = vm::dismissLibraryError,
                            onRequestImportAudio = { diff ->
                                vm.pendingImportDifficulty = diff
                                audioPickerLauncher.launch(
                                    arrayOf("audio/*", "application/ogg", "application/x-flac")
                                )
                            },
                            onDeleteCustomTrack = vm::deleteCustomTrack,
                            onChangeAudioOffset = vm::setAudioOffsetMs,
                            onPlayCalibrationTick = vm::playCalibrationTick,
                            onToggleSound = vm::toggleSound,
                            onToggleHaptics = vm::toggleHaptics,
                            onToggleTheme = vm::toggleTheme,
                            onCycleQuickGameTheme = vm::cycleQuickGameTheme,
                            onSetGameTheme = vm::setGameTheme,
                            onToggleProMl = vm::toggleProMlAnalysis,
                            onPlayHolidayBells = vm::playLobbyHolidayBells,
                            onTogglePreview = vm::togglePreview,
                            onSelectTrack = { track, speed, startEndless, chill ->
                                vm.launchTrack(
                                    track = track,
                                    startSpeed = speed,
                                    startInEndless = startEndless,
                                    chillMode = chill,
                                )
                            },
                            onSelectTrackWithDifficulty = { track, speed, startEndless, chill, difficulty ->
                                vm.launchTrack(
                                    track = track,
                                    startSpeed = speed,
                                    startInEndless = startEndless,
                                    chillMode = chill,
                                    selectedDifficulty = difficulty,
                                )
                            },
                            onCreatePlaylist = vm::createPlaylist,
                            onUpdatePlaylist = vm::updatePlaylist,
                            onDeletePlaylist = vm::deletePlaylist,
                            onLaunchPlaylist = { playlist, speed, chill, order ->
                                vm.launchPlaylist(
                                    playlist = playlist,
                                    startSpeed = speed,
                                    chillMode = chill,
                                    playOrder = order,
                                )
                            },
                            onSelectTrackWithModifiers = { track, speed, startEndless, chill, difficulty, modifiers ->
                                vm.launchTrack(
                                    track = track,
                                    startSpeed = speed,
                                    startInEndless = startEndless,
                                    chillMode = chill,
                                    selectedDifficulty = difficulty,
                                    modifiers = modifiers,
                                )
                            },
                            onLaunchPlaylistWithModifiers = { playlist, speed, chill, order, modifiers ->
                                vm.launchPlaylist(
                                    playlist = playlist,
                                    startSpeed = speed,
                                    chillMode = chill,
                                    playOrder = order,
                                    modifiers = modifiers,
                                )
                            },
                            onOpenUpdate = { info ->
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                                } catch (e: Exception) {
                                    AppLog.w(TAG, "Failed to open update URL: ${info.downloadUrl}", e)
                                    vm.reportLibraryError("Не удалось открыть страницу обновления")
                                }
                            },
                        )
                    } else {
                        val bestBefore = if (launchConfig.isPlaylist && launchConfig.playlistId != null) {
                            uiState.playlistBestScores[launchConfig.playlistId] ?: 0
                        } else {
                            uiState.bestScores[launchConfig.primaryTrack.id] ?: 0
                        }
                        GameScreen(
                            launchConfig = launchConfig,
                            gameViewModel = gameVm,
                            synth = vm.synth,
                            hapticsEnabled = uiState.hapticsEnabled,
                            audioOffsetMs = uiState.audioOffsetMs,
                            bestScoreBefore = bestBefore,
                            darkTheme = uiState.darkTheme,
                            gameTheme = uiState.gameTheme,
                            onSetGameTheme = vm::setGameTheme,
                            debugAutoPlay = debugAutoPlay,
                            onTrackCompleted = vm::onTrackCompleted,
                            onSaveScore = { score, maxCombo, rank, engine ->
                                vm.saveGameResult(score, maxCombo, rank, engine, launchConfig)
                            },
                            onExitToMenu = {
                                gameVm.releaseEngine()
                                vm.exitGameToMenu()
                            },
                        )
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        appViewModel.onStart()
    }

    override fun onStop() {
        super.onStop()
        appViewModel.onStop()
    }
}
