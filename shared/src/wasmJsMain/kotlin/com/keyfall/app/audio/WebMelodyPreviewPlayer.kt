package com.keyfall.app.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.game.Track
import com.keyfall.app.util.WebHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Web preview player mirroring Android's `MelodyPreviewPlayer`:
 * - Built-in piano tracks play through the `AudioWorklet` [PianoSynth].
 * - Custom imported audio tracks play a 10-second highlight clip via WebAudio.
 */
class WebMelodyPreviewPlayer(
    private val synth: PianoSynth,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var previewJob: Job? = null
    private var activeVoiceId: Int = -1

    var playingTrackId by mutableStateOf<String?>(null)
        private set

    fun togglePreview(track: Track) {
        if (playingTrackId == track.id) {
            stop()
            return
        }
        stop()
        playingTrackId = track.id

        val audioPath = track.audioFilePath
        if (track.isCustomAudio && audioPath != null) {
            val startSec = if (track.durationSec > 25f) track.durationSec * 0.22f else 0f
            WebHost.startPreviewClip(audioPath, startSec, 10f) {
                if (playingTrackId == track.id) {
                    playingTrackId = null
                }
            }
        } else {
            startSynthPreview(track)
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
        WebHost.stopPreviewClip()
        playingTrackId = null
    }
}
