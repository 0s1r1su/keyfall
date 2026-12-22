package com.keyfall.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.keyfall.app.audio.AudioBeatAnalyzer
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import com.keyfall.app.game.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Persists user-imported audio tracks (MP3/OGG/WAV/M4A) and their analyzed beatmaps locally.
 */
class CustomTrackRepository(private val context: Context) {

    private companion object {
        const val BEATMAP_VERSION = 3
    }

    private val tracksDir: File = File(context.filesDir, "custom_tracks").apply { mkdirs() }
    private val indexFile: File = File(tracksDir, "tracks.json")

    fun loadAll(): List<Track> {
        if (!indexFile.exists()) return emptyList()
        return try {
            val root = JSONArray(indexFile.readText())
            val list = ArrayList<Track>(root.length())
            var needsMigrationSave = false
            for (i in 0 until root.length()) {
                val obj = root.getJSONObject(i)
                val audioPath = obj.getString("audioFilePath")
                if (!File(audioPath).exists()) continue

                val notesArr = obj.getJSONArray("timedNotes")
                val parsedNotes = ArrayList<TimedBeatNote>(notesArr.length())
                for (j in 0 until notesArr.length()) {
                    parsedNotes.add(decodeBeatNote(notesArr.getJSONObject(j)))
                }

                val diff = Difficulty.entries.firstOrNull { it.name == obj.optString("difficulty") }
                    ?: Difficulty.MEDIUM
                val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(diff)
                val beatmapVersion = obj.optInt("beatmapVersion", 1)
                val finalNotes = if (beatmapVersion < BEATMAP_VERSION) {
                    needsMigrationSave = true
                    val cleanedForMigration = parsedNotes.map { note ->
                        note.copy(
                            durationSec = if (note.isLong) note.durationSec.coerceAtMost(0.85f) else 0f,
                            holdPath = emptyList(),
                        )
                    }
                    ChartGenerator.rebalanceAndEnrichTimedNotes(
                        notes = cleanedForMigration,
                        difficulty = diff,
                        baseSpeed = baseSpeed,
                    )
                } else {
                    parsedNotes
                }
                if (finalNotes.isEmpty()) {
                    needsMigrationSave = true
                    continue
                }

                list.add(
                    Track(
                        id = obj.getString("id"),
                        title = obj.getString("title"),
                        composer = obj.optString("composer", "Свой трек"),
                        difficulty = diff,
                        baseSpeed = baseSpeed,
                        maxSpeed = baseSpeed * 1.6f,
                        speedStepPerLap = 0.08f,
                        notes = emptyList(),
                        audioFilePath = audioPath,
                        durationSec = obj.getDouble("durationSec").toFloat(),
                        timedNotes = finalNotes,
                    )
                )
            }
            if (needsMigrationSave) {
                try {
                    saveAll(list)
                } catch (_: Exception) {
                }
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun importFromUri(
        uri: Uri,
        difficulty: Difficulty,
        onProgress: (Float) -> Unit = {},
    ): Track {
        val id = "custom_${UUID.randomUUID().toString().take(8)}"
        val displayName = resolveDisplayName(uri)
        val ext = displayName.substringAfterLast('.', "mp3").lowercase().take(6)
        val destFile = File(tracksDir, "$id.$ext")

        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Не удалось открыть выбранный аудиофайл")

        onProgress(0.05f)

        // Extract ID3 title & artist if present, fallback to clean filename
        var title = displayName.substringBeforeLast('.').ifBlank { "Мой трек" }
        var artist = "Свой трек"
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(destFile.absolutePath)
            val metaTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()
            val metaArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
            if (!metaTitle.isNullOrBlank()) title = metaTitle
            if (!metaArtist.isNullOrBlank()) artist = metaArtist
        } catch (_: Exception) {
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }

        val beatmap = try {
            AudioBeatAnalyzer.analyze(
                audioFile = destFile,
                difficulty = difficulty,
                onProgress = { p -> onProgress(0.05f + p * 0.95f) },
            )
        } catch (e: Exception) {
            destFile.delete()
            throw e
        }

        require(beatmap.notes.isNotEmpty()) { "В файле не удалось распознать ритм" }

        val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(difficulty)

        val newTrack = Track(
            id = id,
            title = title,
            composer = artist,
            difficulty = difficulty,
            baseSpeed = baseSpeed,
            maxSpeed = baseSpeed * 1.6f,
            speedStepPerLap = 0.08f,
            notes = emptyList(),
            audioFilePath = destFile.absolutePath,
            durationSec = beatmap.durationSec,
            timedNotes = beatmap.notes,
        )

        val current = loadAll().toMutableList()
        current.add(0, newTrack)
        saveAll(current)
        return newTrack
    }

    fun deleteTrack(trackId: String) {
        val current = loadAll().toMutableList()
        val removed = current.firstOrNull { it.id == trackId }
        if (removed != null) {
            removed.audioFilePath?.let { File(it).delete() }
            current.removeAll { it.id == trackId }
            saveAll(current)
        }
    }

    private fun saveAll(tracks: List<Track>) {
        val root = JSONArray()
        for (t in tracks) {
            val path = t.audioFilePath ?: continue
            val obj = JSONObject().apply {
                put("id", t.id)
                put("title", t.title)
                put("composer", t.composer)
                put("difficulty", t.difficulty.name)
                put("audioFilePath", path)
                put("durationSec", t.durationSec.toDouble())
                put("beatmapVersion", BEATMAP_VERSION)
                val notesArr = JSONArray()
                for (n in t.timedNotes) {
                    notesArr.put(encodeBeatNote(n))
                }
                put("timedNotes", notesArr)
            }
            root.put(obj)
        }
        indexFile.writeText(root.toString())
    }

    private fun decodeBeatNote(n: JSONObject): TimedBeatNote {
        val hpArr = n.optJSONArray("hp")
        val holdPath = if (hpArr != null && hpArr.length() > 0) {
            List(hpArr.length()) { k ->
                val hn = hpArr.getJSONObject(k)
                HoldNode(
                    progress = hn.optDouble("p", 0.0).toFloat().coerceIn(0f, 1f),
                    lane = hn.optInt("l", 0).coerceIn(0, 3),
                )
            }
        } else {
            emptyList()
        }
        val isChord = n.optBoolean("c", false)
        val chordLane = if (isChord) n.optInt("cl", -1).let { if (it in 0..3) it else -1 } else -1
        return TimedBeatNote(
            timeSec = n.getDouble("t").toFloat(),
            durationSec = n.optDouble("d", 0.0).toFloat(),
            lane = n.optInt("l", 0).coerceIn(0, 3),
            holdPath = holdPath,
            isChord = isChord,
            chordLane = chordLane,
            isAccompaniment = n.optBoolean("acc", false),
        )
    }

    private fun encodeBeatNote(n: TimedBeatNote): JSONObject = JSONObject().apply {
        put("t", n.timeSec.toDouble())
        put("d", n.durationSec.toDouble())
        put("l", n.lane)
        if (n.holdPath.isNotEmpty()) {
            val hpArr = JSONArray()
            for (node in n.holdPath) {
                hpArr.put(
                    JSONObject().apply {
                        put("p", node.progress.toDouble())
                        put("l", node.lane)
                    }
                )
            }
            put("hp", hpArr)
        }
        if (n.isChord) {
            put("c", true)
            if (n.chordLane in 0..3) {
                put("cl", n.chordLane)
            }
        }
        if (n.isAccompaniment) {
            put("acc", true)
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "custom_track.mp3"
    }
}
