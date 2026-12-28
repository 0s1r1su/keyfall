package com.keyfall.app.data

import android.content.Context
import com.keyfall.app.game.Track
import java.io.File

/**
 * Android `java.io.File` compatibility wrapper delegating to multiplatform [CommonPlaylistStore].
 */
class PlaylistStore(storageFile: File) {
    companion object {
        const val CURRENT_INDEX_VERSION = CommonPlaylistStore.CURRENT_INDEX_VERSION
    }

    sealed interface LoadResult {
        data class Ok(val playlists: List<CustomPlaylist>) : LoadResult
        data class Corrupted(val backup: File) : LoadResult
    }

    private val delegate = CommonPlaylistStore(storageFile.absolutePath)

    fun loadOutcome(): LoadResult = when (val res = delegate.loadOutcome()) {
        is CommonPlaylistStore.LoadResult.Ok -> LoadResult.Ok(res.playlists)
        is CommonPlaylistStore.LoadResult.Corrupted -> LoadResult.Corrupted(File(res.backupPath))
    }

    fun loadAll(): List<CustomPlaylist> = delegate.loadAll()

    fun create(name: String, trackIds: List<String>): CustomPlaylist = delegate.create(name, trackIds)

    fun update(playlist: CustomPlaylist) = delegate.update(playlist)

    fun delete(playlistId: String) = delegate.delete(playlistId)

    fun pruneDeletedTracks(validTrackIds: Set<String>): List<CustomPlaylist> =
        delegate.pruneDeletedTracks(validTrackIds)

    fun resolveTracks(playlist: CustomPlaylist, allCustomTracks: List<Track>): List<Track> =
        delegate.resolveTracks(playlist, allCustomTracks)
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
