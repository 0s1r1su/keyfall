package com.keyfall.app.data

import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import com.keyfall.app.util.PlatformLock
import com.keyfall.app.util.currentTimeMillis
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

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
    val mirCachePath: String? = null,
    val primaryBpm: Float = 0f,
    val gripMode: String = "TWO_THUMB",
    val proMlUsed: Boolean = false,
    val noteCount: Int = 0,
    val timeSignature: String = "4/4",
)

@Serializable
data class TrackIndexEnvelope(
    val version: Int = CommonCustomTrackStore.CURRENT_INDEX_VERSION,
    val tracks: List<StoredTrack> = emptyList(),
)

/**
 * Pure-Kotlin multiplatform atomic JSON persistence for custom track beatmap indices.
 */
class CommonCustomTrackStore(private val dirPath: String) {
    companion object {
        const val CURRENT_INDEX_VERSION = 3
        private const val TAG = "CustomTrackStore"
        private const val INDEX_FILENAME = "tracks.json"
    }

    sealed interface LoadResult {
        data class Ok(val entries: List<StoredTrack>) : LoadResult
        data class Corrupted(val backupPath: String, val backupName: String) : LoadResult
    }

    private val lock = PlatformLock()
    private val indexPath = "${dirPath.trimEnd('/')}/$INDEX_FILENAME"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): LoadResult = lock.withLock {
        if (!PlatformFs.exists(indexPath)) return@withLock LoadResult.Ok(emptyList())

        val raw = try {
            PlatformFs.readTextUtf8(indexPath) ?: ""
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read tracks index $indexPath", e)
            val backup = quarantineCorruptFileLocked()
            return@withLock LoadResult.Corrupted(backup, PlatformFs.fileName(backup))
        }

        if (raw.isBlank()) {
            AppLog.w(TAG, "Empty tracks index detected; quarantining $INDEX_FILENAME")
            val backup = quarantineCorruptFileLocked()
            return@withLock LoadResult.Corrupted(backup, PlatformFs.fileName(backup))
        }

        try {
            val element = json.parseToJsonElement(raw)
            val entries = when (element) {
                is JsonArray -> element.map { json.decodeFromJsonElement(StoredTrack.serializer(), it) }
                is JsonObject -> {
                    validateEnvelopeObject(element)
                    json.decodeFromJsonElement(TrackIndexEnvelope.serializer(), element).tracks
                }
                else -> throw IllegalArgumentException("Unexpected root JSON type for tracks index")
            }
            LoadResult.Ok(entries)
        } catch (e: Exception) {
            AppLog.w(TAG, "Corrupted tracks index detected; quarantining $INDEX_FILENAME", e)
            val backup = quarantineCorruptFileLocked()
            LoadResult.Corrupted(backup, PlatformFs.fileName(backup))
        }
    }

    fun mutate(block: (MutableList<StoredTrack>) -> Unit): List<StoredTrack> = lock.withLock {
        val current = when (val res = load()) {
            is LoadResult.Ok -> res.entries.toMutableList()
            is LoadResult.Corrupted -> throw IllegalStateException(
                "Индекс треков повреждён — изменение отменено (резервная копия: ${res.backupName})"
            )
        }
        block(current)
        PlatformFs.mkdirs(dirPath)
        val envelope = TrackIndexEnvelope(version = CURRENT_INDEX_VERSION, tracks = current)
        val encoded = json.encodeToString(TrackIndexEnvelope.serializer(), envelope)
        PlatformFs.writeTextAtomic(indexPath, encoded)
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

    private fun quarantineCorruptFileLocked(): String {
        PlatformFs.mkdirs(dirPath)
        val ts = currentTimeMillis()
        val baseDir = dirPath.trimEnd('/')
        var backup = "$baseDir/$INDEX_FILENAME.corrupt-$ts"
        var counter = 1
        while (PlatformFs.exists(backup)) {
            backup = "$baseDir/$INDEX_FILENAME.corrupt-$ts-$counter"
            counter++
        }
        if (!PlatformFs.moveReplace(indexPath, backup)) {
            AppLog.w(TAG, "Failed to quarantine corrupted $INDEX_FILENAME to ${PlatformFs.fileName(backup)}")
        }
        return backup
    }
}
