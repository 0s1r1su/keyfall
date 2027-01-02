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
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.PhaseBChartSynthesizer
import com.keyfall.app.util.AppLog
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

data class CustomTracksLoadOutcome(
    val tracks: List<Track>,
    val corruptedBackupName: String? = null,
)

/**
 * Persists user-imported audio tracks (MP3/OGG/WAV/M4A/FLAC), their `.kfmir` v3 MIR caches,
 * and unified `.kfchart` v3 synthesized beatmaps locally (auto-migrating stale v2 caches in place).
 * Legacy v1.x entries with inline `timedNotes` remain playable without re-decoding audio.
 */
class CustomTrackRepository(private val context: Context) {

    internal companion object {
        private const val TAG = "CustomTrackRepository"
        private const val LEGACY_BEATMAP_VERSION = 4
        private const val BEATMAP_VERSION = 5
        private const val CHART_FILE_SUFFIX = "_v2.kfchart"

        const val MAX_ZIP_SOURCE_BYTES = 100L * 1024L * 1024L
        const val MAX_ZIP_ENTRIES = 512
        const val MAX_ZIP_UNCOMPRESSED_BYTES = 120L * 1024L * 1024L
        const val MAX_ZIP_ENTRY_BYTES = 80L * 1024L * 1024L
        const val MAX_CHART_FILE_BYTES = 4L * 1024L * 1024L
        const val MAX_COVER_FILE_BYTES = 8L * 1024L * 1024L

        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "flac", "wav", "ogg", "m4a", "aac", "opus",
            "webm", "3gp", "amr", "aiff", "aif", "wma",
        )
        private val CHART_EXTENSIONS = setOf("osu", "sm", "ssc")
        private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

        internal data class ExtractedOszBundle(
            val audioFile: File,
            val audioExtension: String,
            val parsedCharts: List<ParsedExternalChart>,
            val coverImageFile: File? = null,
        )

        internal fun hasZipMagic(file: File): Boolean {
            if (!file.exists() || !file.isFile || file.length() < 4L) return false
            val header = ByteArray(4)
            return FileInputStream(file).use { input ->
                val read = input.read(header)
                ExternalChartImporter.isZipSignature(header, read)
            }
        }

        internal fun extractOszArchive(
            archiveFile: File,
            extractDir: File,
            maxEntries: Int = MAX_ZIP_ENTRIES,
            maxTotalBytes: Long = MAX_ZIP_UNCOMPRESSED_BYTES,
            maxEntryBytes: Long = MAX_ZIP_ENTRY_BYTES,
        ): ExtractedOszBundle {
            require(archiveFile.length() <= MAX_ZIP_SOURCE_BYTES) {
                "Архив .osz превышает допустимый размер (100 МБ)"
            }
            if (!extractDir.exists()) extractDir.mkdirs()
            val extractCanonical = extractDir.canonicalPath
            val extractedAudioFiles = ArrayList<File>()
            val extractedChartFiles = ArrayList<File>()
            val extractedImageFiles = ArrayList<File>()
            val buffer = ByteArray(16 * 1024)
            var entryCount = 0
            var totalUncompressedBytes = 0L

            try {
                ZipInputStream(FileInputStream(archiveFile).buffered()).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        try {
                            entryCount++
                            require(entryCount <= maxEntries) {
                                "В архиве слишком много файлов (максимум $maxEntries)"
                            }
                            if (entry.isDirectory) continue

                            val rawEntryName = entry.name ?: continue
                            require(!rawEntryName.contains('\u0000')) {
                                "Небезопасное имя файла в архиве"
                            }

                            val normalizedName = rawEntryName.replace('\\', '/')
                            val targetFile = File(extractDir, normalizedName)
                            val targetCanonical = targetFile.canonicalPath
                            require(targetCanonical.startsWith(extractCanonical + File.separator)) {
                                "Небезопасный путь в архиве (Zip Slip): $rawEntryName"
                            }

                            val ext = targetFile.extension.lowercase()
                            val isAudio = ext in AUDIO_EXTENSIONS
                            val isChart = ext in CHART_EXTENSIONS
                            val isImage = ext in IMAGE_EXTENSIONS
                            if (!isAudio && !isChart && !isImage) continue

                            val entryByteCap = when {
                                isChart -> minOf(maxEntryBytes, MAX_CHART_FILE_BYTES)
                                isImage -> minOf(maxEntryBytes, MAX_COVER_FILE_BYTES)
                                else -> maxEntryBytes
                            }
                            targetFile.parentFile?.mkdirs()

                            var entryBytes = 0L
                            targetFile.outputStream().buffered().use { out ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read <= 0) break
                                    entryBytes += read.toLong()
                                    totalUncompressedBytes += read.toLong()
                                    require(entryBytes <= entryByteCap) {
                                        "Файл в архиве превышает допустимый размер: ${targetFile.name}"
                                    }
                                    require(totalUncompressedBytes <= maxTotalBytes) {
                                        "Распакованный архив превышает допустимый размер"
                                    }
                                    out.write(buffer, 0, read)
                                }
                            }

                            if (isAudio) {
                                extractedAudioFiles.add(targetFile)
                            } else if (isChart) {
                                extractedChartFiles.add(targetFile)
                            } else {
                                extractedImageFiles.add(targetFile)
                            }
                        } finally {
                            zis.closeEntry()
                        }
                    }
                }
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: Exception) {
                throw IllegalArgumentException("Повреждённый или неподдерживаемый .osz/.zip архив", e)
            }

            require(extractedAudioFiles.isNotEmpty()) {
                "В архиве .osz не найден поддерживаемый аудиофайл"
            }

            val parsedEntries = ArrayList<Pair<File, ParsedExternalChart>>()
            for (chartFile in extractedChartFiles) {
                val parsedList = try {
                    ExternalChartImporter.parseChart(
                        fileName = chartFile.name,
                        content = chartFile.readText(Charsets.UTF_8),
                    )
                } catch (e: Exception) {
                    AppLog.w(TAG, "Skipping unreadable chart ${chartFile.name} in archive", e)
                    emptyList()
                }
                for (chart in parsedList) {
                    if (chart.notes.isNotEmpty()) {
                        parsedEntries.add(chartFile to chart)
                    }
                }
            }

            val referencedAudioNames = parsedEntries
                .map { it.second.audioFilename.replace('\\', '/').trim() }
                .filter { it.isNotEmpty() }

            val chosenAudio = findReferencedAudio(extractedAudioFiles, extractCanonical, referencedAudioNames)
                ?: extractedAudioFiles.maxBy { it.length() }

            val chosenRelPath = chosenAudio.canonicalPath
                .removePrefix(extractCanonical + File.separator)
                .replace('\\', '/')
            val chosenName = chosenAudio.name

            val matchingCharts = parsedEntries
                .filter { (_, chart) ->
                    val ref = chart.audioFilename.replace('\\', '/').trim()
                    ref.isEmpty() ||
                        ref.equals(chosenRelPath, ignoreCase = true) ||
                        ref.substringAfterLast('/').equals(chosenName, ignoreCase = true)
                }
                .map { it.second }

            val effectiveCharts = if (matchingCharts.isNotEmpty()) {
                matchingCharts
            } else {
                parsedEntries.map { it.second }
            }

            val audioExt = chosenAudio.extension.lowercase().filter { it.isLetterOrDigit() }.ifBlank { "mp3" }.take(6)
            val coverImageFile = extractedImageFiles.maxByOrNull { it.length() }
            return ExtractedOszBundle(
                audioFile = chosenAudio,
                audioExtension = audioExt,
                parsedCharts = effectiveCharts,
                coverImageFile = coverImageFile,
            )
        }

        private fun findReferencedAudio(
            audioFiles: List<File>,
            extractCanonical: String,
            referencedNames: List<String>,
        ): File? {
            if (referencedNames.isEmpty()) return null
            for (ref in referencedNames) {
                val exact = audioFiles.firstOrNull { f ->
                    val rel = f.canonicalPath.removePrefix(extractCanonical + File.separator).replace('\\', '/')
                    rel.equals(ref, ignoreCase = true)
                }
                if (exact != null) return exact

                val refBase = ref.substringAfterLast('/')
                val byName = audioFiles.firstOrNull { it.name.equals(refBase, ignoreCase = true) }
                if (byName != null) return byName
            }
            return null
        }
    }

    private val tracksDir: File = File(context.filesDir, "custom_tracks").apply { mkdirs() }
    private val chartsDir: File = File(tracksDir, "charts").apply { mkdirs() }
    private val store = CustomTrackStore(tracksDir)
    private val inFlightImportPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val inFlightTrackIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val mirPathByTrackId: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    private val initialOrphanCleanupDone = AtomicBoolean(false)

    init {
        AudioBeatAnalyzer.ensureMlBackendInitialized(context.applicationContext)
    }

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
                mirPathByTrackId.remove(entry.id)
                needsIndexUpdate = true
                removedIds.add(entry.id)
                continue
            }

            val diff = Difficulty.entries.firstOrNull { it.name == entry.difficulty } ?: Difficulty.MEDIUM
            val unifiedGrip = GripMode.TWO_THUMB
            val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(diff)

            val sidecarMirFile = KfMirBinaryCodec.sidecarFileFor(entry.audioFilePath)
            var effectiveMirFile = entry.mirCachePath?.let(::File)?.takeIf { it.exists() && it.isFile }
                ?: sidecarMirFile.takeIf { it.exists() && it.isFile }
            if (effectiveMirFile != null) {
                mirPathByTrackId[entry.id] = effectiveMirFile.absolutePath
            } else {
                mirPathByTrackId.remove(entry.id)
            }

            val isV2MirEntry = effectiveMirFile != null || !entry.mirCachePath.isNullOrBlank()
            val finalNotes: List<TimedBeatNote>
            val targetBeatmapVersion: Int
            var primaryBpm = entry.primaryBpm
            var proMlUsed = entry.proMlUsed
            var durationSec = entry.durationSec
            var timeSignature = entry.timeSignature
            var mirReExtracted = false

            if (isV2MirEntry) {
                targetBeatmapVersion = BEATMAP_VERSION
                val chartFile = KfChartBinaryCodec.chartFileFor(chartsDir, entry.id, diff, unifiedGrip)
                val cachedChart = KfChartBinaryCodec.read(chartFile, diff, unifiedGrip)
                    ?.takeIf { it.isNotEmpty() }
                finalNotes = if (cachedChart != null) {
                    if (entry.gripMode != unifiedGrip.name) {
                        deleteNonUnifiedChartsForTrack(entry.id, unifiedGrip)
                    }
                    if (ExternalChartImporter.hasVisualOverlaps(cachedChart, diff)) {
                        val sanitized = ExternalChartImporter.sanitizeForKeyfall(cachedChart, diff)
                        if (sanitized.isNotEmpty()) {
                            runCatching {
                                KfChartBinaryCodec.write(chartFile, sanitized, maxOf(durationSec, sanitized.last().let { it.timeSec + it.durationSec }), diff, unifiedGrip)
                            }
                            needsIndexUpdate = true
                            sanitized
                        } else {
                            cachedChart
                        }
                    } else {
                        cachedChart
                    }
                } else {
                    val mir = effectiveMirFile?.let { KfMirBinaryCodec.read(it) }
                    if (mir != null) {
                        val synthesized = PhaseBChartSynthesizer.synthesize(mir, diff, unifiedGrip)
                        if (synthesized.isNotEmpty()) {
                            try {
                                KfChartBinaryCodec.write(chartFile, synthesized, mir.durationSec, diff, unifiedGrip)
                            } catch (e: Exception) {
                                AppLog.w(TAG, "Failed to cache .kfchart for ${entry.id}", e)
                            }
                            deleteNonUnifiedChartsForTrack(entry.id, unifiedGrip)
                            synthesized
                        } else {
                            entry.timedNotes.map { it.toTimedBeatNote() }
                        }
                    } else {
                        // Stale schema v2 (or missing/corrupt) .kfmir: re-extract seamlessly from audioFile in place.
                        val reExtracted = try {
                            AudioBeatAnalyzer.analyzePhaseA(audioFile, useProMl = entry.proMlUsed)
                        } catch (e: Exception) {
                            AppLog.w(TAG, "Failed to re-extract MIR for ${entry.id}", e)
                            null
                        }
                        if (reExtracted != null) {
                            var mirWriteSucceeded = false
                            try {
                                KfMirBinaryCodec.write(sidecarMirFile, reExtracted)
                                effectiveMirFile = sidecarMirFile
                                mirPathByTrackId[entry.id] = sidecarMirFile.absolutePath
                                mirWriteSucceeded = true
                            } catch (e: Exception) {
                                AppLog.w(TAG, "Failed to write migrated .kfmir for ${entry.id}", e)
                            }
                            val reSynth = PhaseBChartSynthesizer.synthesize(reExtracted, diff, unifiedGrip)
                            if (reSynth.isNotEmpty()) {
                                try {
                                    KfChartBinaryCodec.write(chartFile, reSynth, reExtracted.durationSec, diff, unifiedGrip)
                                } catch (e: Exception) {
                                    AppLog.w(TAG, "Failed to cache migrated .kfchart for ${entry.id}", e)
                                }
                                deleteNonUnifiedChartsForTrack(entry.id, unifiedGrip)
                                if (mirWriteSucceeded) {
                                    primaryBpm = reExtracted.primaryBpm
                                    proMlUsed = reExtracted.proMlUsed
                                    durationSec = reExtracted.durationSec
                                    timeSignature = "${reExtracted.timeSignature.numerator}/${reExtracted.timeSignature.denominator}"
                                    mirReExtracted = true
                                    needsIndexUpdate = true
                                }
                                reSynth
                            } else {
                                entry.timedNotes.map { it.toTimedBeatNote() }
                            }
                        } else {
                            entry.timedNotes.map { it.toTimedBeatNote() }
                        }
                    }
                }
            } else {
                // Legacy v1.x entry: keep playable immediately without re-decoding audio.
                targetBeatmapVersion = LEGACY_BEATMAP_VERSION
                val parsedNotes = entry.timedNotes.map { it.toTimedBeatNote() }
                finalNotes = if (entry.beatmapVersion < LEGACY_BEATMAP_VERSION) {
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
                    val specPath = AudioSpectrumTimeline.sidecarPathFor(entry.audioFilePath)
                    val spec = AudioSpectrumTimeline.readFromPath(specPath)
                    if (spec != null && rebalanced.none { it.isGold }) {
                        ChartGenerator.enrichGoldNotesFromSpectrum(rebalanced, spec)
                    } else {
                        rebalanced
                    }
                } else {
                    parsedNotes
                }
            }

            if (finalNotes.isEmpty()) {
                // Never delete the user's song or index entry while the source audio file still exists.
                AppLog.w(TAG, "Skipping track ${entry.id} for this load due to empty notes; preserving audio & index entry")
                continue
            }

            var artPath = entry.albumArtPath?.takeIf { File(it).exists() }
            val primaryArgb = entry.albumPrimaryArgb
            val secondaryArgb = entry.albumSecondaryArgb
            val bgTintArgb = entry.albumBgTintArgb
            var albumPalette = if (
                artPath != null &&
                primaryArgb != null &&
                secondaryArgb != null &&
                bgTintArgb != null
            ) {
                AlbumPalette(
                    primaryArgb = primaryArgb,
                    secondaryArgb = secondaryArgb,
                    backgroundTintArgb = bgTintArgb,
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

            val v2MetadataChanged = isV2MirEntry && (
                mirReExtracted ||
                    entry.beatmapVersion < BEATMAP_VERSION ||
                    entry.timedNotes.isNotEmpty() ||
                    entry.noteCount != finalNotes.size ||
                    entry.gripMode != unifiedGrip.name ||
                    entry.primaryBpm != primaryBpm ||
                    entry.proMlUsed != proMlUsed ||
                    entry.durationSec != durationSec ||
                    entry.timeSignature != timeSignature ||
                    (effectiveMirFile != null && entry.mirCachePath != effectiveMirFile.absolutePath)
                )

            if (v2MetadataChanged || (!isV2MirEntry && entry.beatmapVersion < LEGACY_BEATMAP_VERSION) || artJustChecked) {
                needsIndexUpdate = true
                migratedById[entry.id] = entry.copy(
                    durationSec = durationSec,
                    beatmapVersion = targetBeatmapVersion,
                    timedNotes = if (isV2MirEntry) {
                        emptyList()
                    } else {
                        finalNotes.map { it.toStoredBeatNote() }
                    },
                    albumArtPath = artPath,
                    albumPrimaryArgb = albumPalette?.primaryArgb,
                    albumSecondaryArgb = albumPalette?.secondaryArgb,
                    albumBgTintArgb = albumPalette?.backgroundTintArgb,
                    albumArtChecked = true,
                    mirCachePath = if (isV2MirEntry) {
                        effectiveMirFile?.absolutePath ?: entry.mirCachePath
                    } else {
                        null
                    },
                    primaryBpm = if (isV2MirEntry) primaryBpm else entry.primaryBpm,
                    gripMode = if (isV2MirEntry) unifiedGrip.name else entry.gripMode,
                    proMlUsed = if (isV2MirEntry) proMlUsed else entry.proMlUsed,
                    noteCount = finalNotes.size,
                    timeSignature = if (isV2MirEntry) timeSignature else entry.timeSignature,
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
                    durationSec = durationSec,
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
                        val existing = list[i]
                        val migrated = migratedById[existing.id] ?: continue
                        val shouldApply = existing.beatmapVersion < migrated.beatmapVersion ||
                            !existing.albumArtChecked ||
                            (migrated.mirCachePath != null && (
                                existing.timedNotes.isNotEmpty() ||
                                    existing.noteCount != migrated.noteCount ||
                                    existing.primaryBpm != migrated.primaryBpm ||
                                    existing.gripMode != migrated.gripMode ||
                                    existing.proMlUsed != migrated.proMlUsed ||
                                    existing.durationSec != migrated.durationSec ||
                                    existing.timeSignature != migrated.timeSignature ||
                                    existing.mirCachePath != migrated.mirCachePath
                                ))
                        if (shouldApply) {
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

    /**
     * Two-phase import:
     * - Phase A: runs [AudioBeatAnalyzer.analyzePhaseA] and writes the compressed `.kfmir` v2 sidecar.
     * - Phase B: runs [PhaseBChartSynthesizer.synthesize] (< 10 ms), writes `.kfchart` v2, and saves
     *   lightweight metadata (with empty inline `timedNotes`) in `tracks.json`.
     */
    fun importFromUri(
        uri: Uri,
        difficulty: Difficulty,
        gripMode: GripMode = GripMode.TWO_THUMB,
        useProMl: Boolean = true,
        onProgress: (Float) -> Unit = {},
    ): Track {
        val effectiveGrip = GripMode.TWO_THUMB
        val id = "custom_${UUID.randomUUID().toString().take(8)}"
        val displayName = resolveDisplayName(uri)
        val rawExt = displayName.substringAfterLast('.', "mp3")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .ifBlank { "mp3" }
            .take(6)
        val tempImportFile = File(tracksDir, "$id.import_tmp")
        val extractDir = File(tracksDir, "${id}_unzip")
        var destFile = File(tracksDir, "$id.$rawExt")
        val initialDestAbsPath = destFile.absolutePath
        var destAbsPath = initialDestAbsPath
        var mirFile = KfMirBinaryCodec.sidecarFileFor(destAbsPath)
        val writtenChartFiles = ArrayList<File>()
        val tempAbsPath = tempImportFile.absolutePath

        inFlightTrackIds.add(id)
        inFlightImportPaths.add(tempAbsPath)
        inFlightImportPaths.add(initialDestAbsPath)
        try {
            tracksDir.mkdirs()
            chartsDir.mkdirs()
            context.contentResolver.openInputStream(uri)?.use { input ->
                tempImportFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: error("Не удалось открыть выбранный аудиофайл")

            onProgress(0.05f)

            val isArchive = rawExt == "osz" || rawExt == "zip" || hasZipMagic(tempImportFile)
            if (!isArchive && rawExt !in AUDIO_EXTENSIONS) {
                throw IllegalArgumentException(
                    "Неподдерживаемый формат файла (.$rawExt). Выберите аудио (MP3, FLAC, WAV, OGG, M4A) или карту .osz / .zip"
                )
            }
            var authoredCharts: List<ParsedExternalChart> = emptyList()
            var preferredChartTitle = ""
            var preferredChartArtist = ""
            var bundleCoverFile: File? = null

            if (isArchive) {
                val bundle = extractOszArchive(tempImportFile, extractDir)
                authoredCharts = bundle.parsedCharts
                bundleCoverFile = bundle.coverImageFile
                val newDestFile = File(tracksDir, "$id.${bundle.audioExtension}")
                if (newDestFile.absolutePath != destAbsPath) {
                    inFlightImportPaths.add(newDestFile.absolutePath)
                }
                destFile = newDestFile
                destAbsPath = destFile.absolutePath
                mirFile = KfMirBinaryCodec.sidecarFileFor(destAbsPath)
                bundle.audioFile.copyTo(destFile, overwrite = true)

                val previewChart = ExternalChartImporter.pickBestChartForDifficulty(authoredCharts, difficulty)
                if (previewChart != null) {
                    preferredChartTitle = previewChart.title.trim()
                    preferredChartArtist = previewChart.artist.trim()
                }
                onProgress(0.14f)
            } else {
                if (!tempImportFile.renameTo(destFile)) {
                    tempImportFile.copyTo(destFile, overwrite = true)
                    tempImportFile.delete()
                }
            }

            // Extract ID3 title & artist if present, fallback to chart metadata or clean filename
            var title = preferredChartTitle.ifBlank { displayName.substringBeforeLast('.').ifBlank { "Мой трек" } }
            var artist = preferredChartArtist.ifBlank { "Свой трек" }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(destAbsPath)
                val metaTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()
                val metaArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
                if (preferredChartTitle.isBlank() && !metaTitle.isNullOrBlank()) title = metaTitle
                if (preferredChartArtist.isBlank() && !metaArtist.isNullOrBlank()) artist = metaArtist
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to read metadata for imported audio $displayName", e)
            } finally {
                try {
                    retriever.release()
                } catch (e: Exception) {
                    AppLog.w(TAG, "Failed to release MediaMetadataRetriever", e)
                }
            }

            // Phase A: heavy DSP / beat grid / SSM extraction -> .kfmir v5 (live spectrum & drops even for .osz)
            val analysisStartProgress = if (isArchive) 0.14f else 0.05f
            val mirData = AudioBeatAnalyzer.analyzePhaseA(
                destFile,
                useProMl,
            ) { p -> onProgress(analysisStartProgress + p * (0.90f - analysisStartProgress)) }

            KfMirBinaryCodec.write(mirFile, mirData)

            // Phase B: persist authored charts from .osz into .kfchart (or synthesize from MIR on fallback)
            val authoredByDifficulty = ExternalChartImporter.mapChartsToDifficulties(authoredCharts, difficulty)
            val selectedAuthored = authoredByDifficulty[difficulty]
            val notes = if (selectedAuthored != null && selectedAuthored.notes.isNotEmpty()) {
                for ((mappedDiff, chart) in authoredByDifficulty) {
                    if (chart.notes.isEmpty()) continue
                    val targetChartFile = KfChartBinaryCodec.chartFileFor(chartsDir, id, mappedDiff, effectiveGrip)
                    KfChartBinaryCodec.write(
                        targetChartFile,
                        chart.notes,
                        maxOf(mirData.durationSec, chart.durationSec),
                        mappedDiff,
                        effectiveGrip,
                    )
                    writtenChartFiles.add(targetChartFile)
                }
                selectedAuthored.notes
            } else {
                val synthesized = PhaseBChartSynthesizer.synthesize(mirData, difficulty, effectiveGrip)
                require(synthesized.isNotEmpty()) { "В файле не удалось распознать ритм" }
                val chartFile = KfChartBinaryCodec.chartFileFor(chartsDir, id, difficulty, effectiveGrip)
                KfChartBinaryCodec.write(chartFile, synthesized, mirData.durationSec, difficulty, effectiveGrip)
                writtenChartFiles.add(chartFile)
                synthesized
            }
            onProgress(0.95f)

            val extractedArt = AlbumArtExtractor.extractAndCache(destFile)
                ?: bundleCoverFile?.let { coverFile ->
                    runCatching { AlbumArtExtractor.cacheFromImageBytes(destFile, coverFile.readBytes()) }.getOrNull()
                }
            val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(difficulty)
            val effectiveBpm = selectedAuthored?.primaryBpm?.takeIf { it > 0f } ?: mirData.primaryBpm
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
                durationSec = mirData.durationSec,
                timedNotes = notes,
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
                timedNotes = emptyList(),
                albumArtPath = extractedArt?.artPath,
                albumPrimaryArgb = extractedArt?.palette?.primaryArgb,
                albumSecondaryArgb = extractedArt?.palette?.secondaryArgb,
                albumBgTintArgb = extractedArt?.palette?.backgroundTintArgb,
                albumArtChecked = true,
                mirCachePath = mirFile.absolutePath,
                primaryBpm = effectiveBpm,
                gripMode = effectiveGrip.name,
                proMlUsed = mirData.proMlUsed,
                noteCount = notes.size,
                timeSignature = "${mirData.timeSignature.numerator}/${mirData.timeSignature.denominator}",
            )

            store.mutate { current ->
                current.add(0, storedTrack)
            }
            mirPathByTrackId[id] = mirFile.absolutePath
            onProgress(1.0f)

            return newTrack
        } catch (e: Exception) {
            mirPathByTrackId.remove(id)
            deleteIfExists(destFile, "failed import audio", id)
            deleteIfExists(mirFile, "failed import .kfmir", id)
            for (chartFile in writtenChartFiles) {
                deleteIfExists(chartFile, "failed import .kfchart", id)
            }
            deleteIfExists(AlbumArtExtractor.artCacheFileFor(destAbsPath), "failed import album art", id)
            deleteIfExists(AlbumArtExtractor.paletteCacheFileFor(destAbsPath), "failed import album palette", id)
            throw e
        } finally {
            deleteIfExists(tempImportFile, "temp import file", id)
            if (extractDir.exists()) {
                extractDir.deleteRecursively()
            }
            inFlightImportPaths.remove(tempAbsPath)
            inFlightImportPaths.remove(initialDestAbsPath)
            inFlightImportPaths.remove(destAbsPath)
            inFlightTrackIds.remove(id)
        }
    }

    /**
     * Returns `true` if a `.kfmir` v2 cache file exists for [track], enabling instant difficulty/grip switching.
     */
    fun hasMirCache(track: Track): Boolean {
        val audioPath = track.audioFilePath ?: return false
        return resolveMirFile(track.id, audioPath) != null
    }

    /**
     * Loads a cached unified `.kfchart` for [difficulty] or synthesizes it in < 10 ms from `.kfmir`
     * without re-decoding audio. If `.kfmir` is stale (schema v2) or missing while the audio file exists,
     * re-extracts MIR in place before synthesizing. Falls back to [Track.timedNotes] on error.
     */
    fun synthesizeOrLoadChart(
        track: Track,
        difficulty: Difficulty,
        gripMode: GripMode = GripMode.TWO_THUMB,
    ): List<TimedBeatNote> {
        val effectiveGrip = GripMode.TWO_THUMB
        val chartFile = KfChartBinaryCodec.chartFileFor(chartsDir, track.id, difficulty, effectiveGrip)
        val cached = KfChartBinaryCodec.read(chartFile, difficulty, effectiveGrip)
        if (!cached.isNullOrEmpty()) {
            if (ExternalChartImporter.hasVisualOverlaps(cached, difficulty)) {
                val sanitized = ExternalChartImporter.sanitizeForKeyfall(cached, difficulty)
                if (sanitized.isNotEmpty()) {
                    runCatching {
                        KfChartBinaryCodec.write(chartFile, sanitized, maxOf(track.durationSec, sanitized.last().let { it.timeSec + it.durationSec }), difficulty, effectiveGrip)
                    }
                    return sanitized
                }
            }
            return cached
        }

        val audioPath = track.audioFilePath
        if (audioPath != null) {
            val sidecarMirFile = KfMirBinaryCodec.sidecarFileFor(audioPath)
            var mir = resolveMirFile(track.id, audioPath)?.let { KfMirBinaryCodec.read(it) }
            var mirReExtracted = false
            var mirWriteSucceeded = false
            var storedEntry: StoredTrack? = null

            if (mir == null) {
                val audioFile = File(audioPath)
                if (audioFile.exists()) {
                    storedEntry = when (val loadRes = store.load()) {
                        is CustomTrackStore.LoadResult.Ok -> loadRes.entries.firstOrNull { it.id == track.id }
                        is CustomTrackStore.LoadResult.Corrupted -> null
                    }
                    val useProMl = storedEntry?.proMlUsed ?: true
                    val reExtracted = try {
                        AudioBeatAnalyzer.analyzePhaseA(audioFile, useProMl = useProMl)
                    } catch (e: Exception) {
                        AppLog.w(TAG, "Failed to re-extract MIR for ${track.id} during chart synthesis", e)
                        null
                    }
                    if (reExtracted != null) {
                        mirReExtracted = true
                        try {
                            KfMirBinaryCodec.write(sidecarMirFile, reExtracted)
                            mirPathByTrackId[track.id] = sidecarMirFile.absolutePath
                            mirWriteSucceeded = true
                        } catch (e: Exception) {
                            AppLog.w(TAG, "Failed to write migrated .kfmir for ${track.id}", e)
                        }
                        mir = reExtracted
                    }
                }
            }

            if (mir != null) {
                val synthesized = PhaseBChartSynthesizer.synthesize(mir, difficulty, effectiveGrip)
                if (synthesized.isNotEmpty()) {
                    try {
                        KfChartBinaryCodec.write(chartFile, synthesized, mir.durationSec, difficulty, effectiveGrip)
                    } catch (e: Exception) {
                        AppLog.w(TAG, "Failed to write .kfchart cache ${chartFile.name}", e)
                    }
                    if (mirReExtracted && mirWriteSucceeded) {
                        deleteNonUnifiedChartsForTrack(track.id, effectiveGrip)
                        if (storedEntry != null) {
                            try {
                                val refreshedBpm = mir.primaryBpm
                                val refreshedProMl = mir.proMlUsed
                                val refreshedDuration = mir.durationSec
                                val refreshedTimeSig = "${mir.timeSignature.numerator}/${mir.timeSignature.denominator}"
                                val refreshedMirPath = sidecarMirFile.absolutePath
                                store.mutate { list ->
                                    val idx = list.indexOfFirst { it.id == track.id }
                                    if (idx >= 0) {
                                        val existing = list[idx]
                                        list[idx] = existing.copy(
                                            durationSec = refreshedDuration,
                                            beatmapVersion = BEATMAP_VERSION,
                                            timedNotes = emptyList(),
                                            mirCachePath = refreshedMirPath,
                                            primaryBpm = refreshedBpm,
                                            gripMode = effectiveGrip.name,
                                            proMlUsed = refreshedProMl,
                                            noteCount = if (existing.difficulty == difficulty.name) synthesized.size else existing.noteCount,
                                            timeSignature = refreshedTimeSig,
                                        )
                                    }
                                }
                            } catch (e: Exception) {
                                AppLog.w(TAG, "Failed to update migrated track metadata for ${track.id}", e)
                            }
                        }
                    }
                    return synthesized
                }
            }
        }

        return track.timedNotes
    }

    /**
     * Loads the visualization spectrum timeline from `.kfmir` (converted via
     * [com.keyfall.app.mir.KfMirData.toAudioSpectrumTimeline]), falling back to legacy `.kfspec`.
     */
    fun loadSpectrumTimeline(track: Track): AudioSpectrumTimeline? {
        val audioPath = track.audioFilePath ?: return null
        val mir = resolveMirFile(track.id, audioPath)?.let { KfMirBinaryCodec.read(it) }
        if (mir != null) {
            return mir.toAudioSpectrumTimeline()
        }
        return AudioSpectrumTimeline.readFromPath(AudioSpectrumTimeline.sidecarPathFor(audioPath))
    }

    fun deleteTrack(trackId: String) {
        var removedAudioPath: String? = null
        var removedMirPath: String? = null
        store.mutate { current ->
            val idx = current.indexOfFirst { it.id == trackId }
            if (idx >= 0) {
                val entry = current[idx]
                removedAudioPath = entry.audioFilePath
                removedMirPath = entry.mirCachePath
                current.removeAt(idx)
            }
        }
        mirPathByTrackId.remove(trackId)
        deleteChartsForTrack(trackId)

        val audioPath = removedAudioPath ?: return
        deleteIfExists(File(audioPath), "audio file", trackId)
        val sidecarMirFile = KfMirBinaryCodec.sidecarFileFor(audioPath)
        deleteIfExists(sidecarMirFile, ".kfmir cache", trackId)
        removedMirPath?.let { customPath ->
            val customMirFile = File(customPath)
            if (customMirFile.absolutePath != sidecarMirFile.absolutePath) {
                deleteIfExists(customMirFile, "custom .kfmir cache", trackId)
            }
        }
        deleteIfExists(File(AudioSpectrumTimeline.sidecarPathFor(audioPath)), "spectrum sidecar", trackId)
        deleteIfExists(AlbumArtExtractor.artCacheFileFor(audioPath), "album art cache", trackId)
        deleteIfExists(AlbumArtExtractor.paletteCacheFileFor(audioPath), "album palette cache", trackId)
    }

    private fun resolveMirFile(trackId: String, audioPath: String): File? {
        mirPathByTrackId[trackId]?.let { path ->
            val f = File(path)
            if (f.exists() && f.isFile) return f
        }
        val sidecar = KfMirBinaryCodec.sidecarFileFor(audioPath)
        return if (sidecar.exists() && sidecar.isFile) sidecar else null
    }

    private fun deleteNonUnifiedChartsForTrack(trackId: String, unifiedGrip: GripMode) {
        for (diff in Difficulty.entries) {
            for (grip in GripMode.entries) {
                if (grip != unifiedGrip) {
                    val chartFile = KfChartBinaryCodec.chartFileFor(chartsDir, trackId, diff, grip)
                    deleteIfExists(chartFile, "stale ${grip.name} .kfchart cache", trackId)
                }
            }
        }
    }

    private fun deleteChartsForTrack(trackId: String) {
        for (diff in Difficulty.entries) {
            for (grip in GripMode.entries) {
                val chartFile = KfChartBinaryCodec.chartFileFor(chartsDir, trackId, diff, grip)
                deleteIfExists(chartFile, ".kfchart cache", trackId)
            }
        }
    }

    private fun deleteIfExists(file: File, label: String, trackId: String) {
        if (file.exists() && !file.delete()) {
            AppLog.w(TAG, "Failed to delete $label for track $trackId: ${file.absolutePath}")
        }
    }

    private fun cleanupOrphanAudioFiles() {
        val preSnapshotInFlight = inFlightImportPaths.toSet()
        val preSnapshotInFlightIds = inFlightTrackIds.toSet()
        val freshEntries = when (val fresh = store.load()) {
            is CustomTrackStore.LoadResult.Ok -> fresh.entries
            is CustomTrackStore.LoadResult.Corrupted -> return
        }

        val validTrackIds = HashSet<String>(freshEntries.size)
        val freshValidPaths = buildSet<String> {
            for (entry in freshEntries) {
                validTrackIds.add(entry.id)
                val abs = File(entry.audioFilePath).absolutePath
                add(abs)
                add(KfMirBinaryCodec.sidecarFileFor(abs).absolutePath)
                entry.mirCachePath?.let { add(File(it).absolutePath) }
                add(AudioSpectrumTimeline.sidecarPathFor(abs))
                add(AlbumArtExtractor.artCacheFileFor(abs).absolutePath)
                add(AlbumArtExtractor.paletteCacheFileFor(abs).absolutePath)
            }
        }
        val inFlightSidecarPaths = buildSet<String> {
            for (p in preSnapshotInFlight) {
                add(KfMirBinaryCodec.sidecarFileFor(p).absolutePath)
                add(AudioSpectrumTimeline.sidecarPathFor(p))
                add(AlbumArtExtractor.artCacheFileFor(p).absolutePath)
                add(AlbumArtExtractor.paletteCacheFileFor(p).absolutePath)
            }
        }

        val files = tracksDir.listFiles()
        if (files != null) {
            for (file in files) {
                if (!file.isFile) continue
                val name = file.name
                if (name.startsWith("tracks.json") || name.startsWith("playlists.json")) continue
                val absPath = file.absolutePath
                if (absPath in freshValidPaths ||
                    absPath in preSnapshotInFlight ||
                    absPath in inFlightSidecarPaths ||
                    absPath in inFlightImportPaths ||
                    preSnapshotInFlight.any { absPath.startsWith(it) } ||
                    inFlightImportPaths.any { absPath.startsWith(it) }
                ) {
                    continue
                }
                if (!file.delete()) {
                    AppLog.w(TAG, "Failed to delete orphan file: $absPath")
                }
            }
        }

        val chartFiles = chartsDir.listFiles()
        if (chartFiles != null) {
            for (chartFile in chartFiles) {
                if (!chartFile.isFile) continue
                val name = chartFile.name
                if (!name.endsWith(CHART_FILE_SUFFIX)) continue
                val ownerId = extractTrackIdFromChartFilename(name) ?: continue
                if (ownerId in validTrackIds ||
                    ownerId in preSnapshotInFlightIds ||
                    ownerId in inFlightTrackIds
                ) {
                    continue
                }
                if (!chartFile.delete()) {
                    AppLog.w(TAG, "Failed to delete orphan chart file: ${chartFile.absolutePath}")
                }
            }
        }
    }

    private fun extractTrackIdFromChartFilename(name: String): String? {
        for (diff in Difficulty.entries) {
            for (grip in GripMode.entries) {
                val suffix = "_${diff.name}_${grip.name}$CHART_FILE_SUFFIX"
                if (name.endsWith(suffix) && name.length > suffix.length) {
                    return name.substring(0, name.length - suffix.length)
                }
            }
        }
        return null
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
