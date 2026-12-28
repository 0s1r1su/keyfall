package com.keyfall.app.audio

import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.game.Track
import com.keyfall.app.util.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Plays a short musical preview of a Track:
 * - Built-in piano tracks play via PianoSynth.
 * - Custom imported audio tracks play a 10-second highlight clip via MediaPlayer.
 */
class MelodyPreviewPlayer(
    private val synth: PianoSynth,
) {
    private companion object {
        const val TAG = "MelodyPreviewPlayer"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var previewJob: Job? = null
    private var activeVoiceId: Int = -1
    private var mediaPlayer: MediaPlayer? = null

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
            startCustomAudioPreview(track.id, audioPath, track.durationSec)
        } else {
            startSynthPreview(track)
        }
    }

    private fun startCustomAudioPreview(trackId: String, filePath: String, durationSec: Float) {
        previewJob = scope.launch {
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    setDataSource(filePath)
                    prepare()
                    val startMs = if (durationSec > 25f) (durationSec * 0.22f * 1000f).toInt() else 0
                    seekTo(startMs)
                    start()
                }
                mediaPlayer = mp
                delay(10_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Custom audio preview playback failed for $trackId", e)
            } finally {
                releaseMediaPlayer()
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
        releaseMediaPlayer()
        playingTrackId = null
    }

    private fun releaseMediaPlayer() {
        mediaPlayer?.let { mp ->
            try {
                if (mp.isPlaying) mp.stop()
                mp.release()
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to release preview MediaPlayer", e)
            }
        }
        mediaPlayer = null
    }
}
