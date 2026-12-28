@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.keyfall.app

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.window.ComposeUIViewController
import com.keyfall.app.audio.IosAudioBeatAnalyzer
import com.keyfall.app.audio.IosAudioDecoderProvider
import com.keyfall.app.audio.IosAudioStreamDecoder
import com.keyfall.app.audio.IosNativeSynthProvider
import com.keyfall.app.audio.PianoSynth
import com.keyfall.app.mir.BeatInferenceBackend
import com.keyfall.app.mir.IosNativeDspProvider
import com.keyfall.app.mir.NativeDspBridge
import com.keyfall.app.ui.IosAppStateHolder
import com.keyfall.app.ui.IosDocumentPicker
import com.keyfall.app.ui.game.GameScreenContent
import com.keyfall.app.ui.home.HomeScreen
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.util.AppLog
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFAudio.setPreferredIOBufferDuration
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UIViewController

/**
 * Called once from Swift (`KeyfallApp.swift`) before presenting [MainViewController]
 * to wire native C++17 PFFFT DSP, CoreAudio RemoteIO synth, `ExtAudioFile` decoder,
 * and optional `onnxruntime-objc` Keyfall-Net beat inference.
 */
fun registerHostBridges(
    dspProvider: IosNativeDspProvider?,
    synthProvider: IosNativeSynthProvider?,
    decoderProvider: IosAudioDecoderProvider?,
    mlBackend: BeatInferenceBackend?,
) {
    NativeDspBridge.registerProvider(dspProvider)
    PianoSynth.registerNativeProvider(synthProvider)
    IosAudioStreamDecoder.registerProvider(decoderProvider)
    IosAudioBeatAnalyzer.setBeatInferenceBackend(mlBackend)
}

fun configureIosAudioSession() {
    try {
        val session = AVAudioSession.sharedInstance()
        session.setCategory(AVAudioSessionCategoryPlayback, error = null)
        session.setPreferredIOBufferDuration(0.005, error = null)
        session.setActive(true, error = null)
    } catch (e: Exception) {
        AppLog.w("KeyfallAudio", "Failed to configure AVAudioSession", e)
    }
}

fun MainViewController(): UIViewController {
    configureIosAudioSession()
    return ComposeUIViewController {
        val holder = remember { IosAppStateHolder() }
        val uiState by holder.uiState.collectAsState()

        DisposableEffect(holder) {
            val nc = NSNotificationCenter.defaultCenter
            val resignToken = nc.addObserverForName(
                name = UIApplicationWillResignActiveNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                holder.onHostWillResignActive()
            }
            val activeToken = nc.addObserverForName(
                name = UIApplicationDidBecomeActiveNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                holder.onHostDidBecomeActive()
            }
            onDispose {
                nc.removeObserver(resignToken)
                nc.removeObserver(activeToken)
                holder.dispose()
            }
        }

        val activeConfig = uiState.activeLaunchConfig
        if (activeConfig == null) {
            KeyfallTheme(
                darkTheme = uiState.darkTheme,
                gameTheme = uiState.gameTheme,
            ) {
                HomeScreen(
                    uiState = uiState,
                    onDismissImportError = { holder.dismissImportError() },
                    onDismissLibraryError = { holder.dismissLibraryError() },
                    onRequestImportAudio = { difficulty ->
                        holder.pendingImportDifficulty = difficulty
                        IosDocumentPicker.presentAudioPicker(
                            onPicked = { copiedPath, displayName ->
                                holder.importAudioFile(copiedPath, displayName, difficulty)
                            },
                        )
                    },
                    onDeleteCustomTrack = { holder.deleteCustomTrack(it) },
                    onChangeAudioOffset = { holder.setAudioOffsetMs(it) },
                    onPlayCalibrationTick = { holder.playCalibrationTick() },
                    onToggleSound = { holder.toggleSound() },
                    onToggleHaptics = { holder.toggleHaptics() },
                    onToggleTheme = { holder.toggleTheme() },
                    onCycleQuickGameTheme = { holder.cycleQuickGameTheme() },
                    onSetGameTheme = { holder.setGameTheme(it) },
                    onToggleProMl = { holder.toggleProMlAnalysis() },
                    onPlayHolidayBells = { holder.playLobbyHolidayBells() },
                    onTogglePreview = { holder.togglePreview(it) },
                    onSelectTrack = { track, speed, endless, chill ->
                        holder.launchTrack(track, speed, endless, chill)
                    },
                    onSelectTrackWithDifficulty = { track, speed, endless, chill, diff ->
                        holder.launchTrack(track, speed, endless, chill, diff)
                    },
                    onCreatePlaylist = { name, trackIds -> holder.createPlaylist(name, trackIds) },
                    onUpdatePlaylist = { holder.updatePlaylist(it) },
                    onDeletePlaylist = { holder.deletePlaylist(it) },
                    onLaunchPlaylist = { pl, speed, chill, order ->
                        holder.launchPlaylist(pl, speed, chill, order)
                    },
                    onOpenUpdate = { /* Sideloaded iOS updates come via GitHub Releases */ },
                    onSelectTrackWithModifiers = { track, speed, endless, chill, diff, modifiers ->
                        holder.launchTrack(track, speed, endless, chill, diff, modifiers)
                    },
                    onLaunchPlaylistWithModifiers = { pl, speed, chill, order, modifiers ->
                        holder.launchPlaylist(pl, speed, chill, order, modifiers)
                    },
                )
            }
        } else {
            val engine = remember(activeConfig) {
                holder.getOrCreateEngine(activeConfig)
            }
            val bestScoreBefore = remember(activeConfig) {
                val pid = activeConfig.playlistId
                if (pid != null) {
                    uiState.playlistBestScores[pid] ?: 0
                } else {
                    uiState.bestScores[activeConfig.primaryTrack.id] ?: 0
                }
            }

            LaunchedEffect(engine) {
                var lastNanos = withFrameNanos { it }
                while (!engine.isDisposed) {
                    val now = withFrameNanos { it }
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceAtLeast(0f)
                    lastNanos = now
                    if (engine.isDisposed) break
                    engine.update(dt)
                }
            }

            KeyfallTheme(
                darkTheme = uiState.darkTheme,
                gameTheme = uiState.gameTheme,
                albumPalette = engine.track.albumPalette,
            ) {
                GameScreenContent(
                    engine = engine,
                    bestScoreBefore = bestScoreBefore,
                    gameTheme = uiState.gameTheme,
                    onChangeGameTheme = { holder.setGameTheme(it) },
                    onExitToMenu = { holder.exitGameToMenu() },
                )
            }
        }
    }
}
