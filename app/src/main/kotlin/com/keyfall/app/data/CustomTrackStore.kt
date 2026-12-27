package com.keyfall.app.data

import com.keyfall.app.util.AppLog
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class StoredHoldNode(
    @SerialName("p") val progress: Float = 0f,
    @SerialName("l") val lane: Int = 0,
)

@Serializable
data class StoredBeatNote(
    @SerialName("t") val timeSec: Float,
    @SerialName("d") val durationSec: Float = 0f,
    @SerialName("l") val lane: Int = 0,
    @SerialName("hp") val holdPath: List<StoredHoldNode> = emptyList(),
    @SerialName("c") val isChord: Boolean = false,
    @SerialName("cl") val chordLane: Int = -1,
    @SerialName("acc") val isAccompaniment: Boolean = false,
    @SerialName("g") val isGold: Boolean = false,
)

@Serializable
data class StoredTrack(
    val id: String,
    val title: String,
    val composer: String = "Свой трек",
    val difficulty: String = "MEDIUM",
    val audioFilePath: String,
    val durationSec: Float,
    val beatmapVersion: Int = 1,
    val timedNotes: List<StoredBeatNote> = emptyList(),
    val albumArtPath: String? = null,
    val albumPrimaryArgb: Int? = null,
    val albumSecondaryArgb: Int? = null,
    val albumBgTintArgb: Int? = null,
    val albumArtChecked: Boolean = false,
    // v2.0 MIR cache metadata (lightweight index; notes stored in .kfchart sidecars)
    val mirCachePath: String? = null,
    val primaryBpm: Float = 0f,
    val gripMode: String = "TWO_THUMB",
    val proMlUsed: Boolean = false,
    val noteCount: Int = 0,
    val timeSignature: String = "4/4",
)

@Serializable
data class TrackIndexEnvelope(
    val version: Int = CustomTrackStore.CURRENT_INDEX_VERSION,
    val tracks: List<StoredTrack> = emptyList(),
)

/**
 * Pure-JVM atomic JSON persistence for custom track beatmap indices.
 * Supports legacy v1.1 root JsonArray, v1.2 TrackIndexEnvelope (with inline timedNotes),
 * and v2.0 lightweight MIR-indexed TrackIndexEnvelope formats, quarantining malformed files
 * without overwriting user data.
 */
class CustomTrackStore(private val dir: File) {

    companion object {
        const val CURRENT_INDEX_VERSION = 3
        private const val TAG = "CustomTrackStore"
        private const val INDEX_FILENAME = "tracks.json"
        private const val TMP_FILENAME = "tracks.json.tmp"
    }

    sealed interface LoadResult {
        data class Ok(val entries: List<StoredTrack>) : LoadResult
        data class Corrupted(val backup: File) : LoadResult
    }

    private val lock = Any()
    private val indexFile = File(dir, INDEX_FILENAME)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): LoadResult = synchronized(lock) {
        if (!indexFile.exists()) return@synchronized LoadResult.Ok(emptyList())

        val raw = try {
            indexFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read tracks index ${indexFile.absolutePath}", e)
            val backup = quarantineCorruptFileLocked()
            return@synchronized LoadResult.Corrupted(backup)
        }

        if (raw.isBlank()) return@synchronized LoadResult.Ok(emptyList())

        return@synchronized try {
            val element = json.parseToJsonElement(raw)
            val entries = when (element) {
                is JsonArray -> {
                    element.map { item ->
                        json.decodeFromJsonElement(StoredTrack.serializer(), item)
                    }
                }
                is JsonObject -> {
                    validateEnvelopeObject(element)
                    json.decodeFromJsonElement(TrackIndexEnvelope.serializer(), element).tracks
                }
                else -> throw IllegalArgumentException("Unexpected root JSON type for tracks index")
            }
            LoadResult.Ok(entries)
        } catch (e: Exception) {
            AppLog.w(TAG, "Corrupted tracks index detected; quarantining ${indexFile.name}", e)
            val backup = quarantineCorruptFileLocked()
            LoadResult.Corrupted(backup)
        }
    }

    fun mutate(block: (MutableList<StoredTrack>) -> Unit): List<StoredTrack> = synchronized(lock) {
        val current = when (val res = load()) {
            is LoadResult.Ok -> res.entries.toMutableList()
            is LoadResult.Corrupted -> throw IllegalStateException(
                "Индекс треков повреждён — изменение отменено (резервная копия: ${res.backup.name})"
            )
        }
        block(current)
        writeAtomicallyLocked(current)
        current.toList()
    }

    private fun validateEnvelopeObject(obj: JsonObject) {
        if ("tracks" !in obj || obj["tracks"] !is JsonArray) {
            throw IllegalArgumentException("Missing or non-array 'tracks' key in TrackIndexEnvelope")
        }
        if ("version" in obj) {
            val versionEl = obj["version"] as? JsonPrimitive
                ?: throw IllegalArgumentException("Non-primitive 'version' in TrackIndexEnvelope")
            val version = versionEl.intOrNull
            if (versionEl.isString || version == null || version < 1) {
                throw IllegalArgumentException("Invalid 'version' value in TrackIndexEnvelope: $versionEl")
            }
        }
    }

    private fun quarantineCorruptFileLocked(): File {
        dir.mkdirs()
        val ts = System.currentTimeMillis()
        var backup = File(dir, "$INDEX_FILENAME.corrupt-$ts")
        var counter = 1
        while (backup.exists()) {
            backup = File(dir, "$INDEX_FILENAME.corrupt-$ts-$counter")
            counter++
        }
        try {
            Files.move(
                indexFile.toPath(),
                backup.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "Files.move failed while quarantining $INDEX_FILENAME, trying renameTo", e)
            if (!indexFile.renameTo(backup)) {
                AppLog.w(TAG, "Failed to quarantine corrupted $INDEX_FILENAME to ${backup.name}")
            }
        }
        return backup
    }

    private fun writeAtomicallyLocked(entries: List<StoredTrack>) {
        dir.mkdirs()
        val envelope = TrackIndexEnvelope(
            version = CURRENT_INDEX_VERSION,
            tracks = entries,
        )
        val bytes = json.encodeToString(TrackIndexEnvelope.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        val tmpFile = File(dir, TMP_FILENAME)
        FileOutputStream(tmpFile).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()
        }
        try {
            Files.move(
                tmpFile.toPath(),
                indexFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            AppLog.w(TAG, "ATOMIC_MOVE unsupported for $INDEX_FILENAME; falling back to REPLACE_EXISTING", e)
            Files.move(
                tmpFile.toPath(),
                indexFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
