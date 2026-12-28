@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.keyfall.app.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.game.Track
import com.keyfall.app.util.AppLog
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSError
import platform.Foundation.NSURL

/**
 * iOS preview player mirroring Android's `MelodyPreviewPlayer`:
 * - Built-in piano tracks play via [PianoSynth].
 * - Custom audio tracks play a 10-second highlight clip via `AVAudioPlayer`.
 */
class IosMelodyPreviewPlayer(
    private val synth: PianoSynth,
) {
    private companion object {
        const val TAG = "IosMelodyPreviewPlayer"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var previewJob: Job? = null
    private var activeVoiceId: Int = -1
    private var audioPlayer: AVAudioPlayer? = null

    var playingTrackId by mutableStateOf<String?>(null)
        private set

    fun togglePreview(track: Track) {
        if (playingTrackId == track.id) {
            stop()
            return
        }
        stop()
        playingTrackId = track.id

        if (track.isCustomAudio && track.audioFilePath != null) {
            startCustomAudioPreview(track.id, track.audioFilePath, track.durationSec)
        } else {
            startSynthPreview(track)
        }
    }

    private fun startCustomAudioPreview(trackId: String, filePath: String, durationSec: Float) {
        previewJob = scope.launch {
            try {
                val player = createPlayer(filePath) ?: return@launch
                val startSec = if (durationSec > 25f) (durationSec * 0.22f).toDouble() else 0.0
                player.currentTime = startSec
                player.prepareToPlay()
                player.play()
                audioPlayer = player
                delay(10_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Custom audio preview failed for $trackId", e)
            } finally {
                releaseAudioPlayer()
                if (playingTrackId == trackId) {
                    playingTrackId = null
                }
            }
        }
    }

    private fun startSynthPreview(track: Track) {
        val previewNotes = if (track.isEndless) {
            val scale = track.notes
            listOf(0, 2, 3, 4, 5, 4, 3, 2, 3, 5, 7, 8, 9, 5).map { scale[it % scale.size] }
        } else {
            track.notes.take(track.previewNoteCount)
        }

        val beatMs = (210f / (track.baseSpeed / 0.60f)).toLong().coerceIn(135L, 285L)

        previewJob = scope.launch {
            try {
                for (note in previewNotes) {
                    if (!isActive) break
                    val durationMs = (beatMs * note.beats.coerceIn(0.9f, 2.2f)).toLong()
                    if (note.isLong) {
                        val voiceId = synth.startSustainedNote(note.midiNote)
                        activeVoiceId = voiceId
                        delay((durationMs * 0.85f).toLong().coerceAtLeast(120L))
                        synth.stopSustainedNote(voiceId)
                        activeVoiceId = -1
                        delay((durationMs * 0.15f).toLong().coerceAtLeast(35L))
                    } else {
                        synth.playNote(note.midiNote, velocity = 0.88)
                        delay(durationMs)
                    }
                }
            } finally {
                if (activeVoiceId > 0) {
                    synth.stopSustainedNote(activeVoiceId)
                    activeVoiceId = -1
                }
                if (playingTrackId == track.id) {
                    playingTrackId = null
                }
            }
        }
    }

    fun stop() {
        previewJob?.cancel()
        previewJob = null
        if (activeVoiceId > 0) {
            synth.stopSustainedNote(activeVoiceId)
            activeVoiceId = -1
        }
        releaseAudioPlayer()
        playingTrackId = null
    }

    private fun releaseAudioPlayer() {
        audioPlayer?.let { p ->
            try {
                if (p.playing) p.stop()
            } catch (_: Exception) {
            }
        }
        audioPlayer = null
    }

    private fun createPlayer(filePath: String): AVAudioPlayer? = memScoped {
        val errPtr = alloc<ObjCObjectVar<NSError?>>()
        val player = AVAudioPlayer(contentsOfURL = NSURL.fileURLWithPath(filePath), error = errPtr.ptr)
        val err = errPtr.value
        if (err != null) {
            AppLog.w(TAG, "Failed to create preview AVAudioPlayer for $filePath: ${err.localizedDescription}")
            return@memScoped null
        }
        player
    }
}
