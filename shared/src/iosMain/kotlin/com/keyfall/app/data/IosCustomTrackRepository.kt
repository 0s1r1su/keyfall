package com.keyfall.app.data

import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.IosAudioBeatAnalyzer
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import com.keyfall.app.game.Track
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.PhaseBChartSynthesizer
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import com.keyfall.app.util.PlatformLock
import com.keyfall.app.util.randomUuidShort

data class IosCustomTracksLoadOutcome(
    val tracks: List<Track>,
    val corruptedBackupName: String? = null,
)

/**
 * iOS custom track repository reusing shared [CommonCustomTrackStore], [CommonKfMirCodec],
 * [CommonKfChartCodec], and [PhaseBChartSynthesizer].
 */
class IosCustomTrackRepository(
    val tracksDirPath: String,
) {
    private companion object {
        const val TAG = "IosCustomTrackRepo"
        const val BEATMAP_VERSION = 5
        const val LEGACY_BEATMAP_VERSION = 4
    }

    private val chartsDirPath = "${tracksDirPath.trimEnd('/')}/charts"
    private val store = CommonCustomTrackStore(tracksDirPath)
    private val lock = PlatformLock()
    private val mirPathByTrackId = HashMap<String, String>()

    init {
        PlatformFs.mkdirs(tracksDirPath)
        PlatformFs.mkdirs(chartsDirPath)
    }

    fun loadAllOutcome(): IosCustomTracksLoadOutcome {
        val entries = when (val result = store.load()) {
            is CommonCustomTrackStore.LoadResult.Corrupted -> {
                return IosCustomTracksLoadOutcome(emptyList(), result.backupName)
            }
            is CommonCustomTrackStore.LoadResult.Ok -> result.entries
        }

        val tracks = ArrayList<Track>(entries.size)
        val removedIds = HashSet<String>()
        val migratedById = HashMap<String, StoredTrack>()
        var needsIndexUpdate = false

        for (entry in entries) {
            if (!PlatformFs.isFile(entry.audioFilePath)) {
                lock.withLock { mirPathByTrackId.remove(entry.id) }
                removedIds.add(entry.id)
                needsIndexUpdate = true
                continue
            }

            val diff = Difficulty.entries.firstOrNull { it.name == entry.difficulty } ?: Difficulty.MEDIUM
            val unifiedGrip = GripMode.TWO_THUMB
            val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(diff)

            val sidecarMirPath = CommonKfMirCodec.sidecarPathFor(entry.audioFilePath)
            var effectiveMirPath = entry.mirCachePath?.takeIf { PlatformFs.isFile(it) }
                ?: sidecarMirPath.takeIf { PlatformFs.isFile(it) }
            val resolvedMir = effectiveMirPath
            lock.withLock {
                if (resolvedMir != null) mirPathByTrackId[entry.id] = resolvedMir
                else mirPathByTrackId.remove(entry.id)
            }

            val isV2MirEntry = effectiveMirPath != null || !entry.mirCachePath.isNullOrBlank()
            var primaryBpm = entry.primaryBpm
            var proMlUsed = entry.proMlUsed
            var durationSec = entry.durationSec
            var timeSignature = entry.timeSignature
            var mirReExtracted = false

            val finalNotes: List<TimedBeatNote> = if (isV2MirEntry) {
                val chartPath = CommonKfChartCodec.chartPathFor(chartsDirPath, entry.id, diff, unifiedGrip)
                val cachedChart = CommonKfChartCodec.readPath(chartPath, diff, unifiedGrip)
                    ?.takeIf { it.isNotEmpty() }
                if (cachedChart != null) {
                    cachedChart
                } else {
                    val mir = effectiveMirPath?.let { CommonKfMirCodec.readPath(it) }
                    if (mir != null) {
                        val synthesized = PhaseBChartSynthesizer.synthesize(mir, diff, unifiedGrip)
                        if (synthesized.isNotEmpty()) {
                            runCatching {
                                CommonKfChartCodec.writePath(chartPath, synthesized, mir.durationSec, diff, unifiedGrip)
                            }
                            synthesized
                        } else {
                            entry.timedNotes.map { it.toTimedBeatNote() }
                        }
                    } else {
                        val reExtracted = runCatching {
                            IosAudioBeatAnalyzer.analyzePhaseA(entry.audioFilePath, useProMl = entry.proMlUsed)
                        }.onFailure { AppLog.w(TAG, "Failed to re-extract MIR for ${entry.id}", it) }.getOrNull()
                        if (reExtracted != null) {
                            runCatching {
                                CommonKfMirCodec.writePath(sidecarMirPath, reExtracted)
                                effectiveMirPath = sidecarMirPath
                                lock.withLock { mirPathByTrackId[entry.id] = sidecarMirPath }
                                primaryBpm = reExtracted.primaryBpm
                                proMlUsed = reExtracted.proMlUsed
                                durationSec = reExtracted.durationSec
                                timeSignature = "${reExtracted.timeSignature.numerator}/${reExtracted.timeSignature.denominator}"
                                mirReExtracted = true
                                needsIndexUpdate = true
                            }
                            val reSynth = PhaseBChartSynthesizer.synthesize(reExtracted, diff, unifiedGrip)
                            if (reSynth.isNotEmpty()) {
                                runCatching {
                                    CommonKfChartCodec.writePath(chartPath, reSynth, reExtracted.durationSec, diff, unifiedGrip)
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
                entry.timedNotes.map { it.toTimedBeatNote() }
            }

            if (finalNotes.isEmpty()) continue

            var artPath = entry.albumArtPath?.takeIf { PlatformFs.isFile(it) }
            var albumPalette = if (
                artPath != null &&
                entry.albumPrimaryArgb != null &&
                entry.albumSecondaryArgb != null &&
                entry.albumBgTintArgb != null
            ) {
                AlbumPalette(entry.albumPrimaryArgb, entry.albumSecondaryArgb, entry.albumBgTintArgb)
            } else {
                artPath?.let { IosAlbumArtExtractor.loadCachedPalette(entry.audioFilePath) }
            }

            if (!entry.albumArtChecked && artPath == null) {
                val extracted = IosAlbumArtExtractor.extractAndCache(entry.audioFilePath)
                if (extracted != null) {
                    artPath = extracted.artPath
                    albumPalette = extracted.palette
                }
                needsIndexUpdate = true
                migratedById[entry.id] = entry.copy(
                    durationSec = durationSec,
                    beatmapVersion = if (isV2MirEntry) BEATMAP_VERSION else LEGACY_BEATMAP_VERSION,
                    albumArtPath = artPath,
                    albumPrimaryArgb = albumPalette?.primaryArgb,
                    albumSecondaryArgb = albumPalette?.secondaryArgb,
                    albumBgTintArgb = albumPalette?.backgroundTintArgb,
                    albumArtChecked = true,
                    mirCachePath = if (isV2MirEntry) effectiveMirPath ?: entry.mirCachePath else null,
                    primaryBpm = primaryBpm,
                    gripMode = unifiedGrip.name,
                    proMlUsed = proMlUsed,
                    noteCount = finalNotes.size,
                    timeSignature = timeSignature,
                )
            } else if (mirReExtracted) {
                migratedById[entry.id] = entry.copy(
                    durationSec = durationSec,
                    beatmapVersion = BEATMAP_VERSION,
                    timedNotes = emptyList(),
                    mirCachePath = effectiveMirPath,
                    primaryBpm = primaryBpm,
                    gripMode = unifiedGrip.name,
                    proMlUsed = proMlUsed,
                    noteCount = finalNotes.size,
                    timeSignature = timeSignature,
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
                ),
            )
        }

        if (needsIndexUpdate) {
            runCatching {
                store.mutate { list ->
                    list.removeAll { it.id in removedIds || !PlatformFs.isFile(it.audioFilePath) }
                    for (i in list.indices) {
                        migratedById[list[i].id]?.let { list[i] = it }
                    }
                }
            }.onFailure { AppLog.w(TAG, "Failed to update migrated track index", it) }
        }

        return IosCustomTracksLoadOutcome(tracks = tracks, corruptedBackupName = null)
    }

    fun importFromCopiedFile(
        sourcePath: String,
        displayName: String,
        difficulty: Difficulty,
        gripMode: GripMode = GripMode.TWO_THUMB,
        useProMl: Boolean = true,
        onProgress: (Float) -> Unit = {},
    ): Track {
        val effectiveGrip = GripMode.TWO_THUMB
        val id = "custom_${randomUuidShort(8)}"
        val ext = displayName.substringAfterLast('.', "mp3")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .ifBlank { "mp3" }
            .take(6)
        val destPath = "${tracksDirPath.trimEnd('/')}/$id.$ext"
        val mirPath = CommonKfMirCodec.sidecarPathFor(destPath)
        val chartPath = CommonKfChartCodec.chartPathFor(chartsDirPath, id, difficulty, effectiveGrip)

        try {
            PlatformFs.mkdirs(tracksDirPath)
            PlatformFs.mkdirs(chartsDirPath)
            val bytes = PlatformFs.readBytes(sourcePath)
                ?: error("Не удалось прочитать выбранный аудиофайл")
            if (bytes.isEmpty()) error("Выбранный аудиофайл пуст")
            PlatformFs.writeBytesAtomic(destPath, bytes)
            PlatformFs.delete(sourcePath)

            onProgress(0.05f)

            val meta = IosAlbumArtExtractor.readMetadata(destPath)
            val title = meta.title ?: displayName.substringBeforeLast('.').ifBlank { "Мой трек" }
            val artist = meta.artist ?: "Свой трек"

            val mirData = IosAudioBeatAnalyzer.analyzePhaseA(
                audioFilePath = destPath,
                useProMl = useProMl,
            ) { p -> onProgress(0.05f + p * 0.85f) }

            CommonKfMirCodec.writePath(mirPath, mirData)

            val notes = PhaseBChartSynthesizer.synthesize(mirData, difficulty, effectiveGrip)
            require(notes.isNotEmpty()) { "В файле не удалось распознать ритм" }

            CommonKfChartCodec.writePath(chartPath, notes, mirData.durationSec, difficulty, effectiveGrip)
            onProgress(0.95f)

            val extractedArt = IosAlbumArtExtractor.extractAndCache(destPath)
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
                audioFilePath = destPath,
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
                audioFilePath = destPath,
                durationSec = newTrack.durationSec,
                beatmapVersion = BEATMAP_VERSION,
                timedNotes = emptyList(),
                albumArtPath = extractedArt?.artPath,
                albumPrimaryArgb = extractedArt?.palette?.primaryArgb,
                albumSecondaryArgb = extractedArt?.palette?.secondaryArgb,
                albumBgTintArgb = extractedArt?.palette?.backgroundTintArgb,
                albumArtChecked = true,
                mirCachePath = mirPath,
                primaryBpm = mirData.primaryBpm,
                gripMode = effectiveGrip.name,
                proMlUsed = mirData.proMlUsed,
                noteCount = notes.size,
                timeSignature = "${mirData.timeSignature.numerator}/${mirData.timeSignature.denominator}",
            )

            store.mutate { current -> current.add(0, storedTrack) }
            lock.withLock { mirPathByTrackId[id] = mirPath }
            onProgress(1.0f)
            return newTrack
        } catch (e: Exception) {
            lock.withLock { mirPathByTrackId.remove(id) }
            PlatformFs.delete(destPath)
            PlatformFs.delete(mirPath)
            PlatformFs.delete(chartPath)
            PlatformFs.delete(IosAlbumArtExtractor.artCachePathFor(destPath))
            PlatformFs.delete(IosAlbumArtExtractor.paletteCachePathFor(destPath))
            throw e
        }
    }

    fun hasMirCache(track: Track): Boolean {
        val audioPath = track.audioFilePath ?: return false
        return resolveMirPath(track.id, audioPath) != null
    }

    fun synthesizeOrLoadChart(
        track: Track,
        difficulty: Difficulty,
        gripMode: GripMode = GripMode.TWO_THUMB,
    ): List<TimedBeatNote> {
        val effectiveGrip = GripMode.TWO_THUMB
        val chartPath = CommonKfChartCodec.chartPathFor(chartsDirPath, track.id, difficulty, effectiveGrip)
        val cached = CommonKfChartCodec.readPath(chartPath, difficulty, effectiveGrip)
        if (!cached.isNullOrEmpty()) return cached

        val audioPath = track.audioFilePath
        if (audioPath != null) {
            val mir = resolveMirPath(track.id, audioPath)?.let { CommonKfMirCodec.readPath(it) }
            if (mir != null) {
                val synthesized = PhaseBChartSynthesizer.synthesize(mir, difficulty, effectiveGrip)
                if (synthesized.isNotEmpty()) {
                    runCatching {
                        CommonKfChartCodec.writePath(chartPath, synthesized, mir.durationSec, difficulty, effectiveGrip)
                    }
                    return synthesized
                }
            }
        }
        return track.timedNotes
    }

    fun deleteTrack(trackId: String) {
        var removedAudioPath: String? = null
        var removedMirPath: String? = null
        store.mutate { current ->
            val idx = current.indexOfFirst { it.id == trackId }
            if (idx >= 0) {
                val entry = current.removeAt(idx)
                removedAudioPath = entry.audioFilePath
                removedMirPath = entry.mirCachePath
            }
        }
        lock.withLock { mirPathByTrackId.remove(trackId) }
        for (diff in Difficulty.entries) {
            for (grip in GripMode.entries) {
                PlatformFs.delete(CommonKfChartCodec.chartPathFor(chartsDirPath, trackId, diff, grip))
            }
        }
        val audioPath = removedAudioPath ?: return
        PlatformFs.delete(audioPath)
        PlatformFs.delete(CommonKfMirCodec.sidecarPathFor(audioPath))
        removedMirPath?.let { if (it != CommonKfMirCodec.sidecarPathFor(audioPath)) PlatformFs.delete(it) }
        PlatformFs.delete(AudioSpectrumTimeline.sidecarPathFor(audioPath))
        PlatformFs.delete(IosAlbumArtExtractor.artCachePathFor(audioPath))
        PlatformFs.delete(IosAlbumArtExtractor.paletteCachePathFor(audioPath))
    }

    private fun resolveMirPath(trackId: String, audioPath: String): String? {
        lock.withLock {
            mirPathByTrackId[trackId]?.let { if (PlatformFs.isFile(it)) return it }
        }
        val sidecar = CommonKfMirCodec.sidecarPathFor(audioPath)
        return sidecar.takeIf { PlatformFs.isFile(it) }
    }

    private fun StoredBeatNote.toTimedBeatNote(): TimedBeatNote = TimedBeatNote(
        timeSec = timeSec,
        durationSec = durationSec,
        lane = lane.coerceIn(0, 3),
        holdPath = holdPath.map { HoldNode(it.progress.coerceIn(0f, 1f), it.lane.coerceIn(0, 3)) },
        isChord = isChord,
        chordLane = if (isChord && chordLane in 0..3) chordLane else -1,
        isAccompaniment = isAccompaniment,
        isGold = isGold,
    )
}
