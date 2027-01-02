@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.keyfall.app.data

import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.audio.WebAudioBeatAnalyzer
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import com.keyfall.app.game.Track
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.PhaseBChartSynthesizer
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PickedAudioPayload
import com.keyfall.app.util.PlatformFs
import com.keyfall.app.util.WebHost
import com.keyfall.app.util.randomUuidShort
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class WebCustomTracksLoadOutcome(
    val tracks: List<Track>,
    val corruptedBackupName: String? = null,
)

/**
 * Web IndexedDB-backed custom track repository reusing [CommonCustomTrackStore],
 * [CommonKfMirCodec], [CommonKfChartCodec], [PhaseBChartSynthesizer], and [AlbumArtMath].
 */
class WebCustomTrackRepository(
    val tracksDirPath: String = "custom_tracks",
) {
    private companion object {
        const val TAG = "WebCustomTrackRepo"
        const val BEATMAP_VERSION = 5
    }

    private val chartsDirPath = "$tracksDirPath/charts"
    private val store = CommonCustomTrackStore(tracksDirPath)
    private val mirPathByTrackId = HashMap<String, String>()
    private val json = Json { ignoreUnknownKeys = true }

    init {
        PlatformFs.mkdirs(tracksDirPath)
        PlatformFs.mkdirs(chartsDirPath)
    }

    fun loadAllOutcome(): WebCustomTracksLoadOutcome {
        val entries = when (val result = store.load()) {
            is CommonCustomTrackStore.LoadResult.Corrupted -> {
                return WebCustomTracksLoadOutcome(emptyList(), result.backupName)
            }
            is CommonCustomTrackStore.LoadResult.Ok -> result.entries
        }

        val tracks = ArrayList<Track>(entries.size)
        val removedIds = HashSet<String>()
        var needsIndexUpdate = false

        for (entry in entries) {
            if (!PlatformFs.isFile(entry.audioFilePath)) {
                mirPathByTrackId.remove(entry.id)
                removedIds.add(entry.id)
                needsIndexUpdate = true
                continue
            }

            val diff = Difficulty.entries.firstOrNull { it.name == entry.difficulty } ?: Difficulty.MEDIUM
            val unifiedGrip = GripMode.TWO_THUMB
            val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(diff)

            val sidecarMirPath = CommonKfMirCodec.sidecarPathFor(entry.audioFilePath)
            val effectiveMirPath = entry.mirCachePath?.takeIf { PlatformFs.isFile(it) }
                ?: sidecarMirPath.takeIf { PlatformFs.isFile(it) }
            if (effectiveMirPath != null) mirPathByTrackId[entry.id] = effectiveMirPath
            else mirPathByTrackId.remove(entry.id)

            val chartPath = CommonKfChartCodec.chartPathFor(chartsDirPath, entry.id, diff, unifiedGrip)
            val cachedChart = CommonKfChartCodec.readPath(chartPath, diff, unifiedGrip)
                ?.takeIf { it.isNotEmpty() }
                ?.let { notes ->
                    if (ExternalChartImporter.hasVisualOverlaps(notes, diff)) {
                        val sanitized = ExternalChartImporter.sanitizeForKeyfall(notes, diff)
                        if (sanitized.isNotEmpty()) {
                            runCatching {
                                CommonKfChartCodec.writePath(chartPath, sanitized, maxOf(entry.durationSec, sanitized.last().let { it.timeSec + it.durationSec }), diff, unifiedGrip)
                            }
                            sanitized
                        } else notes
                    } else notes
                }
            val finalNotes: List<TimedBeatNote> = cachedChart ?: run {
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
                    entry.timedNotes.map { it.toTimedBeatNote() }
                }
            }

            if (finalNotes.isEmpty()) continue

            val artPath = entry.albumArtPath?.takeIf { PlatformFs.isFile(it) }
            val p = entry.albumPrimaryArgb
            val s = entry.albumSecondaryArgb
            val bg = entry.albumBgTintArgb
            val palette = if (artPath != null && p != null && s != null && bg != null) {
                AlbumPalette(p, s, bg)
            } else {
                artPath?.let { loadCachedPalette(entry.audioFilePath) }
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
                    albumPalette = palette,
                ),
            )
        }

        if (needsIndexUpdate) {
            runCatching {
                store.mutate { list -> list.removeAll { it.id in removedIds } }
            }.onFailure { AppLog.w(TAG, "Failed to prune missing tracks", it) }
        }

        return WebCustomTracksLoadOutcome(tracks = tracks)
    }

    /**
     * Opens the browser file picker (audio or `.osz`/`.zip` chart archive), stores audio in IndexedDB
     * `audio_blobs`, extracts tags/cover art and any authored `.osu`/`.sm`/`.ssc` charts, runs
     * `mir-dsp-worker.js` (with `PureKotlinMirDsp` fallback) + optional ONNX Worker, and saves
     * `.kfmir` + `.kfchart`. Returns `null` if the user cancelled the file dialog.
     */
    suspend fun pickAndImport(
        difficulty: Difficulty,
        useProMl: Boolean,
        onProgress: (Float) -> Unit = {},
    ): Track? {
        val id = "custom_${randomUuidShort(8)}"
        val picked = WebHost.pickAndStageAudioFile(id)
        return importStagedPayload(id, picked, difficulty, useProMl, onProgress)
    }

    /**
     * Stages and imports a dropped browser `File` (audio or `.osz`/`.zip` archive).
     */
    suspend fun importDroppedFile(
        file: JsAny,
        difficulty: Difficulty,
        useProMl: Boolean,
        onProgress: (Float) -> Unit = {},
    ): Track? {
        val id = "custom_${randomUuidShort(8)}"
        val picked = WebHost.stageDroppedFile(file, id)
        return importStagedPayload(id, picked, difficulty, useProMl, onProgress)
    }

    private fun parseExternalChartsJson(chartsJson: String?): List<ParsedExternalChart> {
        if (chartsJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = json.parseToJsonElement(chartsJson).jsonArray
            val out = ArrayList<ParsedExternalChart>()
            for (el in arr) {
                val obj = el.jsonObject
                val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: continue
                val text = obj["text"]?.jsonPrimitive?.contentOrNull ?: continue
                val parsed = runCatching { ExternalChartImporter.parseChart(name, text) }
                    .onFailure { AppLog.w(TAG, "Skipping unreadable chart $name in archive", it) }
                    .getOrDefault(emptyList())
                for (chart in parsed) {
                    if (chart.notes.isNotEmpty()) out.add(chart)
                }
            }
            out
        }.onFailure {
            AppLog.w(TAG, "Failed to parse externalChartsJson payload", it)
        }.getOrDefault(emptyList())
    }

    private suspend fun importStagedPayload(
        id: String,
        picked: PickedAudioPayload,
        difficulty: Difficulty,
        useProMl: Boolean,
        onProgress: (Float) -> Unit,
    ): Track? {
        val metaObj = json.parseToJsonElement(picked.metaJson).jsonObject
        val status = metaObj["status"]?.jsonPrimitive?.contentOrNull ?: "error"
        if (status == "cancelled") return null
        if (status != "ok") {
            val msg = metaObj["message"]?.jsonPrimitive?.contentOrNull ?: "Не удалось открыть аудиофайл"
            error(msg)
        }

        val destPath = metaObj["destPath"]?.jsonPrimitive?.contentOrNull
            ?: error("Пустой путь импорта")
        val displayName = metaObj["displayName"]?.jsonPrimitive?.contentOrNull ?: "track.mp3"
        val metaTitle = metaObj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val metaArtist = metaObj["artist"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val sampleRate = metaObj["sampleRate"]?.jsonPrimitive?.intOrNull ?: 22050
        val durationSec = metaObj["durationSec"]?.jsonPrimitive?.floatOrNull ?: 0f

        val effectiveGrip = GripMode.TWO_THUMB
        val mirPath = CommonKfMirCodec.sidecarPathFor(destPath)
        val writtenChartPaths = ArrayList<String>()
        val artPath = "$destPath.art.jpg"
        val palPath = "$destPath.pal"

        try {
            val pcm = picked.pcm22050 ?: error("Не удалось декодировать PCM аудио")
            onProgress(0.08f)

            val authoredCharts = parseExternalChartsJson(picked.externalChartsJson)
            val previewChart = ExternalChartImporter.pickBestChartForDifficulty(authoredCharts, difficulty)
            val chartTitle = previewChart?.title?.trim().orEmpty()
            val chartArtist = previewChart?.artist?.trim().orEmpty()

            // Phase A: extract .kfmir even for .osz/.sm/.ssc so live spectrum & drops work
            val mirData = WebAudioBeatAnalyzer.analyzePhaseA(
                pcmMono = pcm,
                sampleRate = sampleRate,
                durationSecHint = durationSec,
                useProMl = useProMl,
            ) { p -> onProgress(0.08f + p * 0.80f) }

            CommonKfMirCodec.writePath(mirPath, mirData)

            // Phase B: persist authored charts from archive into .kfchart (or synthesize from MIR)
            val authoredByDifficulty = ExternalChartImporter.mapChartsToDifficulties(authoredCharts, difficulty)
            val selectedAuthored = authoredByDifficulty[difficulty]
            val notes = if (selectedAuthored != null && selectedAuthored.notes.isNotEmpty()) {
                for ((mappedDiff, chart) in authoredByDifficulty) {
                    if (chart.notes.isEmpty()) continue
                    val targetChartPath = CommonKfChartCodec.chartPathFor(chartsDirPath, id, mappedDiff, effectiveGrip)
                    CommonKfChartCodec.writePath(
                        targetChartPath,
                        chart.notes,
                        maxOf(mirData.durationSec, chart.durationSec),
                        mappedDiff,
                        effectiveGrip,
                    )
                    writtenChartPaths.add(targetChartPath)
                }
                selectedAuthored.notes
            } else {
                val synthesized = PhaseBChartSynthesizer.synthesize(mirData, difficulty, effectiveGrip)
                require(synthesized.isNotEmpty()) { "В файле не удалось распознать ритм" }
                val chartPath = CommonKfChartCodec.chartPathFor(chartsDirPath, id, difficulty, effectiveGrip)
                CommonKfChartCodec.writePath(chartPath, synthesized, mirData.durationSec, difficulty, effectiveGrip)
                writtenChartPaths.add(chartPath)
                synthesized
            }
            onProgress(0.94f)

            var finalArtPath: String? = null
            var palette: AlbumPalette? = null
            val jpegBytes = picked.artJpegBytes
            val argbPixels = picked.artArgbPixels
            if (jpegBytes != null && jpegBytes.isNotEmpty() && argbPixels != null && argbPixels.isNotEmpty()) {
                PlatformFs.writeBytesAtomic(artPath, jpegBytes)
                palette = AlbumArtMath.extractDominantColorsFromPixels(argbPixels)
                PlatformFs.writeTextAtomic(
                    palPath,
                    "${palette.primaryArgb},${palette.secondaryArgb},${palette.backgroundTintArgb}",
                )
                finalArtPath = artPath
            }

            val title = chartTitle.ifBlank {
                metaTitle.ifBlank { displayName.substringBeforeLast('.').ifBlank { "Мой трек" } }
            }
            val artist = chartArtist.ifBlank { metaArtist.ifBlank { "Свой трек" } }
            val effectiveBpm = selectedAuthored?.primaryBpm?.takeIf { it > 0f } ?: mirData.primaryBpm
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
                albumArtPath = finalArtPath,
                albumPalette = palette,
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
                albumArtPath = finalArtPath,
                albumPrimaryArgb = palette?.primaryArgb,
                albumSecondaryArgb = palette?.secondaryArgb,
                albumBgTintArgb = palette?.backgroundTintArgb,
                albumArtChecked = true,
                mirCachePath = mirPath,
                primaryBpm = effectiveBpm,
                gripMode = effectiveGrip.name,
                proMlUsed = mirData.proMlUsed,
                noteCount = notes.size,
                timeSignature = "${mirData.timeSignature.numerator}/${mirData.timeSignature.denominator}",
            )

            store.mutate { current -> current.add(0, storedTrack) }
            mirPathByTrackId[id] = mirPath
            onProgress(1.0f)
            return newTrack
        } catch (e: Exception) {
            mirPathByTrackId.remove(id)
            PlatformFs.delete(destPath)
            PlatformFs.delete(mirPath)
            for (chartPath in writtenChartPaths) PlatformFs.delete(chartPath)
            PlatformFs.delete(artPath)
            PlatformFs.delete(palPath)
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
        if (!cached.isNullOrEmpty()) {
            if (ExternalChartImporter.hasVisualOverlaps(cached, difficulty)) {
                val sanitized = ExternalChartImporter.sanitizeForKeyfall(cached, difficulty)
                if (sanitized.isNotEmpty()) {
                    runCatching {
                        CommonKfChartCodec.writePath(chartPath, sanitized, maxOf(track.durationSec, sanitized.last().let { it.timeSec + it.durationSec }), difficulty, effectiveGrip)
                    }
                    return sanitized
                }
            }
            return cached
        }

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
        mirPathByTrackId.remove(trackId)
        for (diff in Difficulty.entries) {
            for (grip in GripMode.entries) {
                PlatformFs.delete(CommonKfChartCodec.chartPathFor(chartsDirPath, trackId, diff, grip))
            }
        }
        val audioPath = removedAudioPath ?: return
        PlatformFs.delete(audioPath)
        val sidecarMir = CommonKfMirCodec.sidecarPathFor(audioPath)
        PlatformFs.delete(sidecarMir)
        removedMirPath?.let { if (it != sidecarMir) PlatformFs.delete(it) }
        PlatformFs.delete(AudioSpectrumTimeline.sidecarPathFor(audioPath))
        PlatformFs.delete("$audioPath.art.jpg")
        PlatformFs.delete("$audioPath.pal")
    }

    private fun resolveMirPath(trackId: String, audioPath: String): String? {
        mirPathByTrackId[trackId]?.let { if (PlatformFs.isFile(it)) return it }
        val sidecar = CommonKfMirCodec.sidecarPathFor(audioPath)
        return sidecar.takeIf { PlatformFs.isFile(it) }
    }

    private fun loadCachedPalette(audioFilePath: String): AlbumPalette? {
        val raw = PlatformFs.readTextUtf8("$audioFilePath.pal") ?: return null
        val parts = raw.trim().split(',')
        if (parts.size != 3) return null
        return try {
            AlbumPalette(parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
        } catch (_: Exception) {
            null
        }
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
