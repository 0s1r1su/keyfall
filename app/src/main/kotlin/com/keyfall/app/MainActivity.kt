package com.keyfall.app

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
import com.keyfall.app.data.CustomTrackRepository
import com.keyfall.app.data.ScoreRepository
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.Track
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scoreRepo = ScoreRepository(applicationContext)
        customTrackRepo = CustomTrackRepository(applicationContext)
        synth.isMuted = !scoreRepo.isSoundEnabled()

        setContent {
            val scope = rememberCoroutineScope()
            var selectedTrack by remember { mutableStateOf<Track?>(null) }
            var soundEnabled by remember { mutableStateOf(scoreRepo.isSoundEnabled()) }
            var hapticsEnabled by remember { mutableStateOf(scoreRepo.isHapticsEnabled()) }
            var darkTheme by remember { mutableStateOf(scoreRepo.isDarkTheme()) }
            var audioOffsetMs by remember { mutableIntStateOf(scoreRepo.getAudioOffsetMs()) }
            var refreshKey by remember { mutableIntStateOf(0) }

            var customTracks by remember { mutableStateOf(customTrackRepo.loadAll()) }
            var pendingImportDifficulty by remember { mutableStateOf(Difficulty.MEDIUM) }
            var importProgress by remember { mutableStateOf<Float?>(null) }
            var importError by remember { mutableStateOf<String?>(null) }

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
                val bestCombo = remember(refreshKey) { scoreRepo.getBestCombo() }

                BackHandler(enabled = selectedTrack != null) {
                    selectedTrack = null
                    refreshKey++
                }

                Crossfade(
                    targetState = selectedTrack,
                    animationSpec = tween(220),
                    label = "screenCrossfade",
                ) { track ->
                    if (track == null) {
                        HomeScreen(
                            tracks = allTracks,
                            bestScores = bestScores,
                            bestRanks = bestRanks,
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
                                customTracks = customTrackRepo.loadAll()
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
                            onSelectTrack = { chosen ->
                                previewPlayer.stop()
                                selectedTrack = chosen
                            },
                        )
                    } else {
                        GameScreen(
                            track = track,
                            synth = synth,
                            hapticsEnabled = hapticsEnabled,
                            audioOffsetMs = audioOffsetMs,
                            bestScoreBefore = bestScores[track.id] ?: 0,
                            onSaveScore = { score, maxCombo, rank ->
                                scoreRepo.saveComboIfBest(maxCombo)
                                scoreRepo.saveRankIfBest(track.id, rank)
                                val isNew = scoreRepo.saveScoreIfBest(track.id, score)
                                refreshKey++
                                isNew
                            },
                            onExitToMenu = {
                                selectedTrack = null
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
