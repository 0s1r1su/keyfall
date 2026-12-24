package com.keyfall.app.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import com.keyfall.app.audio.AudioBeatAnalyzer
import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import com.keyfall.app.game.Track
import com.keyfall.app.util.AppLog
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class CustomTracksLoadOutcome(
    val tracks: List<Track>,
    val corruptedBackupName: String? = null,
)

/**
 * Persists user-imported audio tracks (MP3/OGG/WAV/M4A) and their analyzed beatmaps locally.
 */
class CustomTrackRepository(private val context: Context) {

    private companion object {
        const val TAG = "CustomTrackRepository"
        const val BEATMAP_VERSION = 4
    }

    private val tracksDir: File = File(context.filesDir, "custom_tracks").apply { mkdirs() }
    private val store = CustomTrackStore(tracksDir)
    private val inFlightImportPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val initialOrphanCleanupDone = AtomicBoolean(false)

    fun loadAllOutcome(): CustomTracksLoadOutcome {
        val entries = when (val result = store.load()) {
            is CustomTrackStore.LoadResult.Corrupted -> {
                // Do NOT run orphan cleanup when the index is corrupted — we cannot know valid files.
                return CustomTracksLoadOutcome(
                    tracks = emptyList(),
                    corruptedBackupName = result.backup.name,
                )
            }
            is CustomTrackStore.LoadResult.Ok -> result.entries
        }

        val tracks = ArrayList<Track>(entries.size)
        val migratedById = HashMap<String, StoredTrack>()
        val removedIds = HashSet<String>()
        var needsIndexUpdate = false

        for (entry in entries) {
            val audioFile = File(entry.audioFilePath)
            if (!audioFile.exists()) {
                needsIndexUpdate = true
                removedIds.add(entry.id)
                continue
            }

            val parsedNotes = entry.timedNotes.map { it.toTimedBeatNote() }
            val diff = Difficulty.entries.firstOrNull { it.name == entry.difficulty } ?: Difficulty.MEDIUM
            val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(diff)

            val finalNotes = if (entry.beatmapVersion < BEATMAP_VERSION) {
                needsIndexUpdate = true
                val cleanedForMigration = parsedNotes.map { note ->
                    note.copy(
                        durationSec = if (note.isLong) note.durationSec.coerceAtMost(0.85f) else 0f,
                        holdPath = emptyList(),
                    )
                }
                val rebalanced = ChartGenerator.rebalanceAndEnrichTimedNotes(
                    notes = cleanedForMigration,
                    difficulty = diff,
                    baseSpeed = baseSpeed,
                )
                val specFile = AudioSpectrumTimeline.sidecarFileFor(entry.audioFilePath)
                val spec = AudioSpectrumTimeline.readFromFile(specFile)
                if (spec != null && rebalanced.none { it.isGold }) {
                    ChartGenerator.enrichGoldNotesFromSpectrum(rebalanced, spec)
                } else {
                    rebalanced
                }
            } else {
                parsedNotes
            }

            if (finalNotes.isEmpty()) {
                needsIndexUpdate = true
                removedIds.add(entry.id)
                continue
            }

            var artPath = entry.albumArtPath?.takeIf { File(it).exists() }
            var albumPalette = if (
                artPath != null &&
                entry.albumPrimaryArgb != null &&
                entry.albumSecondaryArgb != null &&
                entry.albumBgTintArgb != null
            ) {
                AlbumPalette(
                    primaryArgb = entry.albumPrimaryArgb,
                    secondaryArgb = entry.albumSecondaryArgb,
                    backgroundTintArgb = entry.albumBgTintArgb,
                )
            } else {
                artPath?.let { AlbumArtExtractor.loadCachedPalette(entry.audioFilePath) }
            }

            var artJustChecked = false
            if (!entry.albumArtChecked && artPath == null) {
                val extracted = AlbumArtExtractor.extractAndCache(audioFile)
                if (extracted != null) {
                    artPath = extracted.artPath
                    albumPalette = extracted.palette
                }
                artJustChecked = true
                needsIndexUpdate = true
            }

            if (entry.beatmapVersion < BEATMAP_VERSION || artJustChecked) {
                migratedById[entry.id] = entry.copy(
                    beatmapVersion = BEATMAP_VERSION,
                    timedNotes = finalNotes.map { it.toStoredBeatNote() },
                    albumArtPath = artPath,
                    albumPrimaryArgb = albumPalette?.primaryArgb,
                    albumSecondaryArgb = albumPalette?.secondaryArgb,
                    albumBgTintArgb = albumPalette?.backgroundTintArgb,
                    albumArtChecked = true,
                )
            }

            tracks.add(
                Track(
                    id = entry.id,
                    title = entry.title,
                    composer = entry.composer.ifBlank { "Свой трек" },
                    difficulty = diff,
                    baseSpeed = baseSpeed,
                    maxSpeed = baseSpeed * 1.6f,
                    speedStepPerLap = 0.08f,
                    notes = emptyList(),
                    audioFilePath = entry.audioFilePath,
                    durationSec = entry.durationSec,
                    timedNotes = finalNotes,
                    albumArtPath = artPath,
                    albumPalette = albumPalette,
                )
            )
        }

        if (needsIndexUpdate) {
            try {
                store.mutate { list ->
                    list.removeAll { it.id in removedIds || !File(it.audioFilePath).exists() }
                    for (i in list.indices) {
                        val migrated = migratedById[list[i].id]
                        if (migrated != null && (list[i].beatmapVersion < BEATMAP_VERSION || !list[i].albumArtChecked)) {
                            list[i] = migrated
                        }
                    }
                }
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to save migrated custom track index", e)
            }
        }

        if (initialOrphanCleanupDone.compareAndSet(false, true)) {
            cleanupOrphanAudioFiles()
        }

        return CustomTracksLoadOutcome(tracks = tracks, corruptedBackupName = null)
    }

    fun loadAll(): List<Track> = loadAllOutcome().tracks

    fun importFromUri(
        uri: Uri,
        difficulty: Difficulty,
        onProgress: (Float) -> Unit = {},
    ): Track {
        val id = "custom_${UUID.randomUUID().toString().take(8)}"
        val displayName = resolveDisplayName(uri)
        val ext = displayName.substringAfterLast('.', "mp3").lowercase().take(6)
        val destFile = File(tracksDir, "$id.$ext")
        val destAbsPath = destFile.absolutePath

        inFlightImportPaths.add(destAbsPath)
        try {
            tracksDir.mkdirs()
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
                retriever.setDataSource(destAbsPath)
                val metaTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()
                val metaArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
                if (!metaTitle.isNullOrBlank()) title = metaTitle
                if (!metaArtist.isNullOrBlank()) artist = metaArtist
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to read metadata for imported audio $displayName", e)
            } finally {
                try {
                    retriever.release()
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to release MediaMetadataRetriever", e)
                }
            }

            val beatmap = AudioBeatAnalyzer.analyze(
                audioFile = destFile,
                difficulty = difficulty,
                onProgress = { p -> onProgress(0.05f + p * 0.95f) },
            )

            require(beatmap.notes.isNotEmpty()) { "В файле не удалось распознать ритм" }

            beatmap.spectrum?.let { spectrum ->
                try {
                    spectrum.writeToFile(AudioSpectrumTimeline.sidecarFileFor(destAbsPath))
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to write spectrum sidecar for $destAbsPath", e)
                }
            }

            val enrichedNotes = beatmap.spectrum?.let { spec ->
                if (beatmap.notes.none { it.isGold }) {
                    ChartGenerator.enrichGoldNotesFromSpectrum(beatmap.notes, spec)
                } else {
                    beatmap.notes
                }
            } ?: beatmap.notes

            val extractedArt = AlbumArtExtractor.extractAndCache(destFile)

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
                audioFilePath = destAbsPath,
                durationSec = beatmap.durationSec,
                timedNotes = enrichedNotes,
                albumArtPath = extractedArt?.artPath,
                albumPalette = extractedArt?.palette,
            )

            val storedTrack = StoredTrack(
                id = newTrack.id,
                title = newTrack.title,
                composer = newTrack.composer,
                difficulty = newTrack.difficulty.name,
                audioFilePath = destAbsPath,
                durationSec = newTrack.durationSec,
                beatmapVersion = BEATMAP_VERSION,
                timedNotes = newTrack.timedNotes.map { it.toStoredBeatNote() },
                albumArtPath = extractedArt?.artPath,
                albumPrimaryArgb = extractedArt?.palette?.primaryArgb,
                albumSecondaryArgb = extractedArt?.palette?.secondaryArgb,
                albumBgTintArgb = extractedArt?.palette?.backgroundTintArgb,
                albumArtChecked = true,
            )

            store.mutate { current ->
                current.add(0, storedTrack)
            }

            return newTrack
        } catch (e: Exception) {
            if (destFile.exists() && !destFile.delete()) {
                AppLog.w(TAG, "Failed to delete failed import file: $destAbsPath")
            }
            throw e
        } finally {
            inFlightImportPaths.remove(destAbsPath)
        }
    }

    fun deleteTrack(trackId: String) {
        var removedAudioPath: String? = null
        store.mutate { current ->
            val idx = current.indexOfFirst { it.id == trackId }
            if (idx >= 0) {
                removedAudioPath = current[idx].audioFilePath
                current.removeAt(idx)
            }
        }
        val audioPath = removedAudioPath ?: return
        val audioFile = File(audioPath)
        if (audioFile.exists() && !audioFile.delete()) {
            AppLog.w(TAG, "Failed to delete audio file for track $trackId: $audioPath")
        }
        val specFile = AudioSpectrumTimeline.sidecarFileFor(audioPath)
        if (specFile.exists() && !specFile.delete()) {
            AppLog.w(TAG, "Failed to delete spectrum sidecar for track $trackId: ${specFile.absolutePath}")
        }
        val artFile = AlbumArtExtractor.artCacheFileFor(audioPath)
        if (artFile.exists() && !artFile.delete()) {
            AppLog.w(TAG, "Failed to delete album art cache for track $trackId: ${artFile.absolutePath}")
        }
        val palFile = AlbumArtExtractor.paletteCacheFileFor(audioPath)
        if (palFile.exists() && !palFile.delete()) {
            AppLog.w(TAG, "Failed to delete album palette cache for track $trackId: ${palFile.absolutePath}")
        }
    }

    private fun cleanupOrphanAudioFiles() {
        val preSnapshotInFlight = inFlightImportPaths.toSet()
        val freshValidPaths = when (val fresh = store.load()) {
            is CustomTrackStore.LoadResult.Ok -> buildSet<String> {
                for (entry in fresh.entries) {
                    val abs = File(entry.audioFilePath).absolutePath
                    add(abs)
                    add(AudioSpectrumTimeline.sidecarFileFor(abs).absolutePath)
                    add(AlbumArtExtractor.artCacheFileFor(abs).absolutePath)
                    add(AlbumArtExtractor.paletteCacheFileFor(abs).absolutePath)
                }
            }
            is CustomTrackStore.LoadResult.Corrupted -> return
        }
        val inFlightSpecPaths = buildSet<String> {
            for (p in preSnapshotInFlight) {
                add(AudioSpectrumTimeline.sidecarFileFor(p).absolutePath)
                add(AlbumArtExtractor.artCacheFileFor(p).absolutePath)
                add(AlbumArtExtractor.paletteCacheFileFor(p).absolutePath)
            }
        }
        val files = tracksDir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (name.startsWith("tracks.json") || name.startsWith("playlists.json")) continue
            val absPath = file.absolutePath
            if (absPath in freshValidPaths ||
                absPath in preSnapshotInFlight ||
                absPath in inFlightSpecPaths ||
                absPath in inFlightImportPaths
            ) {
                continue
            }
            if (!file.delete()) {
                AppLog.w(TAG, "Failed to delete orphan audio file: $absPath")
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to resolve display name for $uri", e)
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "custom_track.mp3"
    }

    private fun StoredBeatNote.toTimedBeatNote(): TimedBeatNote {
        val hp = if (holdPath.isNotEmpty()) {
            holdPath.map { node ->
                HoldNode(
                    progress = node.progress.coerceIn(0f, 1f),
                    lane = node.lane.coerceIn(0, 3),
                )
            }
        } else {
            emptyList()
        }
        val validChordLane = if (isChord) chordLane.let { if (it in 0..3) it else -1 } else -1
        return TimedBeatNote(
            timeSec = timeSec,
            durationSec = durationSec,
            lane = lane.coerceIn(0, 3),
            holdPath = hp,
            isChord = isChord,
            chordLane = validChordLane,
            isAccompaniment = isAccompaniment,
            isGold = isGold,
        )
    }

    private fun TimedBeatNote.toStoredBeatNote(): StoredBeatNote {
        val hp = if (holdPath.isNotEmpty()) {
            holdPath.map { node ->
                StoredHoldNode(progress = node.progress, lane = node.lane)
            }
        } else {
            emptyList()
        }
        return StoredBeatNote(
            timeSec = timeSec,
            durationSec = durationSec,
            lane = lane,
            holdPath = hp,
            isChord = isChord,
            chordLane = if (isChord && chordLane in 0..3) chordLane else -1,
            isAccompaniment = isAccompaniment,
            isGold = isGold,
        )
    }
}
