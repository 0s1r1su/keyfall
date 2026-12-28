package com.keyfall.app.data

import java.io.File

/**
 * Android `java.io.File` compatibility wrapper delegating to multiplatform [CommonCustomTrackStore].
 */
class CustomTrackStore(private val dir: File) {
    companion object {
        const val CURRENT_INDEX_VERSION = CommonCustomTrackStore.CURRENT_INDEX_VERSION
    }

    sealed interface LoadResult {
        data class Ok(val entries: List<StoredTrack>) : LoadResult
        data class Corrupted(val backup: File) : LoadResult
    }

    private val delegate = CommonCustomTrackStore(dir.absolutePath)

    fun load(): LoadResult = when (val res = delegate.load()) {
        is CommonCustomTrackStore.LoadResult.Ok -> LoadResult.Ok(res.entries)
        is CommonCustomTrackStore.LoadResult.Corrupted -> LoadResult.Corrupted(File(res.backupPath))
    }

    fun mutate(block: (MutableList<StoredTrack>) -> Unit): List<StoredTrack> = delegate.mutate(block)
}
