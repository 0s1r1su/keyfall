package com.keyfall.app.data

import android.content.Context
import androidx.compose.runtime.Immutable
import com.keyfall.app.game.Track
import com.keyfall.app.util.AppLog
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
import java.util.UUID

@Immutable
@Serializable
data class CustomPlaylist(
    val id: String,
    val name: String,
    val trackIds: List<String> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
)

@Serializable
data class PlaylistIndexEnvelope(
    val version: Int = PlaylistStore.CURRENT_INDEX_VERSION,
    val playlists: List<CustomPlaylist> = emptyList(),
)

/**
 * Pure-Kotlin atomic JSON persistence for custom track playlists.
 * Uses zero Android (`android.*`) or `org.json` dependencies so JVM unit tests run directly.
 */
class PlaylistStore(private val storageFile: File) {

    companion object {
        const val CURRENT_INDEX_VERSION = 1
        private const val TAG = "PlaylistStore"
    }

    sealed interface LoadResult {
        data class Ok(val playlists: List<CustomPlaylist>) : LoadResult
        data class Corrupted(val backup: File) : LoadResult
    }

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun loadOutcome(): LoadResult = synchronized(lock) {
        if (!storageFile.exists()) return@synchronized LoadResult.Ok(emptyList())

        val raw = try {
            storageFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read playlists index ${storageFile.absolutePath}", e)
            val backup = quarantineCorruptFileLocked()
            return@synchronized LoadResult.Corrupted(backup)
        }

        if (raw.isBlank()) return@synchronized LoadResult.Ok(emptyList())

        return@synchronized try {
            val element = json.parseToJsonElement(raw)
            val decoded = when (element) {
                is JsonArray -> {
                    element.map { item ->
                        json.decodeFromJsonElement(CustomPlaylist.serializer(), item)
                    }
                }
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
            AppLog.w(TAG, "Corrupted playlists index detected; quarantining ${storageFile.name}", e)
            val backup = quarantineCorruptFileLocked()
            LoadResult.Corrupted(backup)
        }
    }

    fun loadAll(): List<CustomPlaylist> = synchronized(lock) {
        when (val result = loadOutcome()) {
            is LoadResult.Ok -> result.playlists
            is LoadResult.Corrupted -> emptyList()
        }
    }

    fun create(name: String, trackIds: List<String>): CustomPlaylist = synchronized(lock) {
        val cleanName = name.trim().ifBlank { "Плейлист" }
        val cleanTrackIds = trackIds.filter { it.isNotBlank() }
        val playlist = CustomPlaylist(
            id = "pl_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            trackIds = cleanTrackIds,
            createdAtMs = System.currentTimeMillis(),
        )
        val current = loadAll().toMutableList()
        current.add(playlist)
        saveAllLocked(current)
        playlist
    }

    fun update(playlist: CustomPlaylist) = synchronized(lock) {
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

    fun delete(playlistId: String) = synchronized(lock) {
        val current = loadAll()
        val filtered = current.filterNot { it.id == playlistId }
        if (filtered.size != current.size) {
            saveAllLocked(filtered)
        }
    }

    /**
     * Removes deleted track IDs from all playlists and drops playlists that become empty.
     */
    fun pruneDeletedTracks(validTrackIds: Set<String>): List<CustomPlaylist> = synchronized(lock) {
        val current = loadAll()
        val pruned = current.mapNotNull { playlist ->
            val remainingIds = playlist.trackIds.filter { it in validTrackIds }
            if (remainingIds.isEmpty()) null else playlist.copy(trackIds = remainingIds)
        }
        if (pruned != current) {
            saveAllLocked(pruned)
        }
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

    private fun quarantineCorruptFileLocked(): File {
        val parentDir = storageFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val ts = System.currentTimeMillis()
        var backup = File(parentDir, "${storageFile.name}.corrupt-$ts")
        var counter = 1
        while (backup.exists()) {
            backup = File(parentDir, "${storageFile.name}.corrupt-$ts-$counter")
            counter++
        }
        try {
            Files.move(
                storageFile.toPath(),
                backup.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: Exception) {
            AppLog.w(TAG, "Files.move failed while quarantining ${storageFile.name}, trying renameTo", e)
            if (!storageFile.renameTo(backup)) {
                AppLog.w(TAG, "Failed to quarantine corrupted ${storageFile.name} to ${backup.name}")
            }
        }
        return backup
    }

    private fun saveAllLocked(playlists: List<CustomPlaylist>) {
        val parentDir = storageFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val envelope = PlaylistIndexEnvelope(
            version = CURRENT_INDEX_VERSION,
            playlists = playlists,
        )
        val bytes = json.encodeToString(PlaylistIndexEnvelope.serializer(), envelope)
            .toByteArray(Charsets.UTF_8)
        val tmpFile = File(parentDir, "${storageFile.name}.tmp")
        FileOutputStream(tmpFile).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()
        }
        try {
            Files.move(
                tmpFile.toPath(),
                storageFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            AppLog.w(TAG, "ATOMIC_MOVE unsupported for ${storageFile.name}; falling back to REPLACE_EXISTING", e)
            Files.move(
                tmpFile.toPath(),
                storageFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}

class PlaylistRepository(context: Context) {

    private val store = PlaylistStore(File(context.filesDir, "custom_tracks/playlists.json"))

    fun loadOutcome(): PlaylistStore.LoadResult = store.loadOutcome()

    fun loadAll(): List<CustomPlaylist> = store.loadAll()

    fun create(name: String, trackIds: List<String>): CustomPlaylist = store.create(name, trackIds)

    fun update(playlist: CustomPlaylist) = store.update(playlist)

    fun delete(playlistId: String) = store.delete(playlistId)

    fun pruneDeletedTracks(validTrackIds: Set<String>): List<CustomPlaylist> =
        store.pruneDeletedTracks(validTrackIds)

    fun resolveTracks(playlist: CustomPlaylist, allCustomTracks: List<Track>): List<Track> =
        store.resolveTracks(playlist, allCustomTracks)
}
