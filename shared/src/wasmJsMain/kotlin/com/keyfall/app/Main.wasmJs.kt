@file:OptIn(
    androidx.compose.ui.ExperimentalComposeUiApi::class,
    kotlin.js.ExperimentalWasmJsInterop::class,
)

package com.keyfall.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.window.ComposeViewport
import com.keyfall.app.ui.WebAppStateHolder
import com.keyfall.app.ui.game.GameScreenContent
import com.keyfall.app.ui.home.HomeScreen
import com.keyfall.app.ui.theme.KeyfallTheme
import com.keyfall.app.ui.theme.LocalAppFontFamily
import com.keyfall.app.util.WebHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

fun main() {
    val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    bootScope.launch {
        WebHost.initVfs()

        // Preload primary Cyrillic UI fonts in parallel before mounting Compose UI
        val regDeferred = async { WebHost.fetchBinary("./fonts/NotoSans-Regular.ttf") }
        val medDeferred = async { WebHost.fetchBinary("./fonts/NotoSans-Medium.ttf") }
        val boldDeferred = async { WebHost.fetchBinary("./fonts/NotoSans-Bold.ttf") }

        val regBytes = regDeferred.await()
        val medBytes = medDeferred.await()
        val boldBytes = boldDeferred.await()

        val initialFontFamily = buildList {
            if (regBytes != null) add(Font("NotoSans-Regular", regBytes, FontWeight.Normal, FontStyle.Normal))
            if (medBytes != null) add(Font("NotoSans-Medium", medBytes, FontWeight.Medium, FontStyle.Normal))
            if (boldBytes != null) add(Font("NotoSans-Bold", boldBytes, FontWeight.Bold, FontStyle.Normal))
            if (regBytes != null) add(Font("NotoSans-SemiBold", medBytes ?: regBytes, FontWeight.SemiBold, FontStyle.Normal))
        }.takeIf { it.isNotEmpty() }?.let { FontFamily(it) }

        ComposeViewport(viewportContainerId = "appContainer") {
            val fontResolver = LocalFontFamilyResolver.current
            var fallbackFontsLoaded by remember { mutableStateOf(false) }

            LaunchedEffect(Unit) {
                if (initialFontFamily != null) {
                    runCatching { fontResolver.preload(initialFontFamily) }
                }
                withFrameNanos { }
                WebHost.notifyAppReady()

                // Lazy-load heavy fallback and emoji fonts after first frame for fast PWA boot
                if (!fallbackFontsLoaded) {
                    val monoDeferred = async { WebHost.fetchBinary("./fonts/NotoSansMono-Regular.ttf") }
                    val sym1Deferred = async { WebHost.fetchBinary("./fonts/NotoSansSymbols-Regular.ttf") }
                    val sym2Deferred = async { WebHost.fetchBinary("./fonts/NotoSansSymbols2-Regular.ttf") }
                    val emojiDeferred = async { WebHost.fetchBinary("./fonts/twemoji.ttf") }

                    val monoBytes = monoDeferred.await()
                    val sym1Bytes = sym1Deferred.await()
                    val sym2Bytes = sym2Deferred.await()
                    val emojiBytes = emojiDeferred.await()

                    val deferredFamilies = buildList {
                        if (monoBytes != null) add(FontFamily(Font("NotoSansMono-Regular", monoBytes, FontWeight.Normal, FontStyle.Normal)))
                        if (sym1Bytes != null) add(FontFamily(Font("NotoSansSymbols-Regular", sym1Bytes, FontWeight.Normal, FontStyle.Normal)))
                        if (sym2Bytes != null) add(FontFamily(Font("NotoSansSymbols2-Regular", sym2Bytes, FontWeight.Normal, FontStyle.Normal)))
                        if (emojiBytes != null) add(FontFamily(Font("Twemoji", emojiBytes, FontWeight.Normal, FontStyle.Normal)))
                    }
                    for (ff in deferredFamilies) {
                        runCatching { fontResolver.preload(ff) }
                    }
                    fallbackFontsLoaded = true
                }
            }

            val holder = remember { WebAppStateHolder() }
            val uiState by holder.uiState.collectAsState()

            DisposableEffect(holder) {
                WebHost.onFileDropped { file -> holder.importDroppedFile(file) }
                onDispose {
                    WebHost.onFileDropped(null)
                    holder.dispose()
                }
            }

            CompositionLocalProvider(LocalAppFontFamily provides initialFontFamily) {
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
                            onRequestImportAudio = { difficulty -> holder.requestImportAudio(difficulty) },
                            onDeleteCustomTrack = { holder.deleteCustomTrack(it) },
                            onChangeAudioOffset = { holder.setAudioOffsetMs(it) },
                            onPlayCalibrationTick = { holder.playCalibrationTick() },
                            onToggleSound = { holder.toggleSound() },
                            onToggleHaptics = { holder.toggleHaptics() },
                            onToggleHitSounds = { holder.toggleHitSounds() },
                            onToggleReduceMotion = { holder.toggleReduceMotion() },
                            onTogglePerspective25D = { holder.togglePerspective25D() },
                            onSelectTimbreIndex = { holder.setSynthTimbreIndex(it) },
                            onChangeLaneKeys = { holder.setLaneKeys(it) },
                            onExportBackup = { holder.exportBackup() },
                            onImportBackup = { holder.importBackup() },
                            onStartPractice = { track, practiceConfig, speed, diff, modifiers ->
                                holder.launchPracticeTrack(track, practiceConfig, speed, diff, modifiers)
                            },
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
                            onOpenUpdate = {},
                            onSelectTrackWithModifiers = { track, speed, endless, chill, diff, modifiers ->
                                holder.launchTrack(track, speed, endless, chill, diff, modifiers)
                            },
                            onLaunchPlaylistWithModifiers = { pl, speed, chill, order, modifiers ->
                                holder.launchPlaylist(pl, speed, chill, order, modifiers)
                            },
                        )
                    }
                } else {
                    val engine = remember(activeConfig) { holder.getOrCreateEngine(activeConfig) }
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
                            perspective25D = uiState.perspective25D,
                            laneKeys = uiState.laneKeys,
                            onChangeGameTheme = { holder.setGameTheme(it) },
                            onExitToMenu = { holder.exitGameToMenu() },
                        )
                    }
                }
            }
        }
    }
}
