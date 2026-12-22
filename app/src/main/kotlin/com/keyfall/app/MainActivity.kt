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
import com.keyfall.app.ui.AppViewModel
import com.keyfall.app.ui.game.GameScreen
import com.keyfall.app.ui.game.GameViewModel
import com.keyfall.app.ui.home.HomeScreen
import com.keyfall.app.ui.theme.AlabasterBg
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.NightBg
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

            val audioPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument()
            ) { uri ->
                if (uri != null) {
                    vm.importAudio(uri)
                }
            }

            LaunchedEffect(uiState.darkTheme) {
                if (uiState.darkTheme) {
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

            KeyfallTheme(darkTheme = uiState.darkTheme) {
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
                            onTogglePreview = vm::togglePreview,
                            onSelectTrack = vm::launchTrack,
                            onCreatePlaylist = vm::createPlaylist,
                            onUpdatePlaylist = vm::updatePlaylist,
                            onDeletePlaylist = vm::deletePlaylist,
                            onLaunchPlaylist = vm::launchPlaylist,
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
