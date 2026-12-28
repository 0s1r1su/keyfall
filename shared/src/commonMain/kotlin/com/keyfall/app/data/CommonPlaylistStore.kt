package com.keyfall.app.data

import androidx.compose.runtime.Immutable
import com.keyfall.app.game.Track
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import com.keyfall.app.util.PlatformLock
import com.keyfall.app.util.currentTimeMillis
import com.keyfall.app.util.randomUuidShort
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Immutable
@Serializable
data class CustomPlaylist(
    val id: String,
    val name: String,
    val trackIds: List<String> = emptyList(),
    val createdAtMs: Long = currentTimeMillis(),
)

@Serializable
data class PlaylistIndexEnvelope(
    val version: Int = CommonPlaylistStore.CURRENT_INDEX_VERSION,
    val playlists: List<CustomPlaylist> = emptyList(),
)

/**
 * Pure-Kotlin multiplatform atomic JSON persistence for custom track playlists.
 */
class CommonPlaylistStore(private val storagePath: String) {
    companion object {
        const val CURRENT_INDEX_VERSION = 1
        private const val TAG = "PlaylistStore"
    }

    sealed interface LoadResult {
        data class Ok(val playlists: List<CustomPlaylist>) : LoadResult
        data class Corrupted(val backupPath: String, val backupName: String) : LoadResult
    }

    private val lock = PlatformLock()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun loadOutcome(): LoadResult = lock.withLock {
        if (!PlatformFs.exists(storagePath)) return@withLock LoadResult.Ok(emptyList())

        val raw = try {
            PlatformFs.readTextUtf8(storagePath) ?: ""
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read playlists index $storagePath", e)
            val backup = quarantineCorruptFileLocked()
            return@withLock LoadResult.Corrupted(backup, PlatformFs.fileName(backup))
        }

        if (raw.isBlank()) return@withLock LoadResult.Ok(emptyList())

        try {
            val element = json.parseToJsonElement(raw)
            val decoded = when (element) {
                is JsonArray -> element.map { json.decodeFromJsonElement(CustomPlaylist.serializer(), it) }
                is JsonObject -> {
                    validateEnvelopeObject(element)
                    json.decodeFromJsonElement(PlaylistIndexEnvelope.serializer(), element).playlists
                }
                else -> throw IllegalArgumentException("Unexpected root JSON type for playlists index")
            }
            val sanitized = decoded
                .filter { it.id.isNotBlank() }
                .map { playlist ->
                    playlist.copy(
                        name = playlist.name.ifBlank { "Плейлист" },
                        trackIds = playlist.trackIds.filter { it.isNotBlank() },
                    )
                }
            LoadResult.Ok(sanitized)
        } catch (e: Exception) {
            AppLog.w(TAG, "Corrupted playlists index detected; quarantining ${PlatformFs.fileName(storagePath)}", e)
            val backup = quarantineCorruptFileLocked()
            LoadResult.Corrupted(backup, PlatformFs.fileName(backup))
        }
    }

    fun loadAll(): List<CustomPlaylist> = lock.withLock {
        when (val result = loadOutcome()) {
            is LoadResult.Ok -> result.playlists
            is LoadResult.Corrupted -> emptyList()
        }
    }

    fun create(name: String, trackIds: List<String>): CustomPlaylist = lock.withLock {
        val cleanName = name.trim().ifBlank { "Плейлист" }
        val cleanTrackIds = trackIds.filter { it.isNotBlank() }
        val playlist = CustomPlaylist(
            id = "pl_${randomUuidShort(8)}",
            name = cleanName,
            trackIds = cleanTrackIds,
            createdAtMs = currentTimeMillis(),
        )
        val current = loadAll().toMutableList()
        current.add(playlist)
        saveAllLocked(current)
        playlist
    }

    fun update(playlist: CustomPlaylist) = lock.withLock {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.id == playlist.id }
        val sanitized = playlist.copy(
            name = playlist.name.trim().ifBlank { "Плейлист" },
            trackIds = playlist.trackIds.filter { it.isNotBlank() },
        )
        if (idx >= 0) {
            current[idx] = sanitized
            saveAllLocked(current)
        }
    }

    fun delete(playlistId: String) = lock.withLock {
        val current = loadAll()
        val filtered = current.filterNot { it.id == playlistId }
        if (filtered.size != current.size) {
            saveAllLocked(filtered)
        }
    }

    fun pruneDeletedTracks(validTrackIds: Set<String>): List<CustomPlaylist> = lock.withLock {
        val current = loadAll()
        val pruned = current.mapNotNull { playlist ->
            val remainingIds = playlist.trackIds.filter { it in validTrackIds }
            if (remainingIds.isEmpty()) null else playlist.copy(trackIds = remainingIds)
        }
        if (pruned != current) saveAllLocked(pruned)
        pruned
    }

    fun resolveTracks(playlist: CustomPlaylist, allCustomTracks: List<Track>): List<Track> {
        if (playlist.trackIds.isEmpty() || allCustomTracks.isEmpty()) return emptyList()
        val tracksById = allCustomTracks.associateBy { it.id }
        return playlist.trackIds.mapNotNull { tracksById[it] }
    }

    private fun validateEnvelopeObject(obj: JsonObject) {
        if ("playlists" !in obj || obj["playlists"] !is JsonArray) {
            throw IllegalArgumentException("Missing or non-array 'playlists' key in PlaylistIndexEnvelope")
        }
        if ("version" in obj) {
            val versionEl = obj["version"] as? JsonPrimitive
                ?: throw IllegalArgumentException("Non-primitive 'version' in PlaylistIndexEnvelope")
            val version = versionEl.intOrNull
            if (versionEl.isString || version == null || version < 1) {
                throw IllegalArgumentException("Invalid 'version' value in PlaylistIndexEnvelope: $versionEl")
            }
        }
    }

    private fun quarantineCorruptFileLocked(): String {
        val parent = PlatformFs.parentDir(storagePath) ?: "."
        PlatformFs.mkdirs(parent)
        val ts = currentTimeMillis()
        val name = PlatformFs.fileName(storagePath)
        var backup = "${parent.trimEnd('/')}/$name.corrupt-$ts"
        var counter = 1
        while (PlatformFs.exists(backup)) {
            backup = "${parent.trimEnd('/')}/$name.corrupt-$ts-$counter"
            counter++
        }
        if (!PlatformFs.moveReplace(storagePath, backup)) {
            AppLog.w(TAG, "Failed to quarantine corrupted $name to ${PlatformFs.fileName(backup)}")
        }
        return backup
    }

    private fun saveAllLocked(playlists: List<CustomPlaylist>) {
        val parent = PlatformFs.parentDir(storagePath)
        if (parent != null) PlatformFs.mkdirs(parent)
        val envelope = PlaylistIndexEnvelope(version = CURRENT_INDEX_VERSION, playlists = playlists)
        PlatformFs.writeTextAtomic(storagePath, json.encodeToString(PlaylistIndexEnvelope.serializer(), envelope))
    }
}
