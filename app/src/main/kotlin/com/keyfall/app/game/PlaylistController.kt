package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.random.Random

/**
 * Manages playlist order (sequential or shuffled), non-stop endless marathon continuation,
 * track advancement, and per-track completion notification.
 */
class PlaylistController(
    val launchConfig: GameLaunchConfig,
) {
    val isPlaylistMode: Boolean
        get() = launchConfig.isPlaylist || launchConfig.tracks.size > 1

    val playlistName: String?
        get() = launchConfig.playlistName

    val playlistTotal: Int
        get() = launchConfig.tracks.size

    private val orderedTracks = ArrayList<Track>(launchConfig.tracks.size)
    private var pendingMarathonQueue: List<Track> = emptyList()
    private var pendingMarathonStart: Boolean = false

    val currentTrack: Track
        get() = orderedTracks.getOrElse(playlistIndex) { launchConfig.primaryTrack }

    var playlistIndex by mutableIntStateOf(0)
        private set

    var isPlaylistCompleted by mutableStateOf(false)
        private set

    var isMarathonMode by mutableStateOf(false)
        private set

    var marathonLap by mutableIntStateOf(0)
        private set

    var pendingNextPlaylistIndex: Int = -1
        private set

    var trackCompletionNotified: Boolean = false
        private set

    init {
        buildInitialOrder()
    }

    fun reset() {
        buildInitialOrder()
        playlistIndex = 0
        isPlaylistCompleted = false
        isMarathonMode = false
        marathonLap = 0
        pendingNextPlaylistIndex = -1
        pendingMarathonQueue = emptyList()
        pendingMarathonStart = false
        trackCompletionNotified = false
    }

    private fun buildInitialOrder() {
        orderedTracks.clear()
        if (launchConfig.playOrder == PlaylistPlayOrder.SHUFFLE && launchConfig.tracks.size > 1) {
            val rng = if (launchConfig.shuffleSeed != 0L) Random(launchConfig.shuffleSeed) else Random.Default
            orderedTracks.addAll(launchConfig.tracks.shuffled(rng))
        } else {
            orderedTracks.addAll(launchConfig.tracks)
        }
    }

    fun orderedTrackIds(): List<String> = orderedTracks.map { it.id }

    fun hasNextTrack(): Boolean = isPlaylistMode

    fun peekNextTrack(): Track? {
        if (!isPlaylistMode) return null
        return if ((playlistIndex + 1) < orderedTracks.size) {
            orderedTracks[playlistIndex + 1]
        } else {
            pendingMarathonQueue.firstOrNull()
        }
    }

    fun stageNextTrack(random: Random = Random.Default): Track? {
        if (!isPlaylistMode) return null
        val nextIdx = playlistIndex + 1
        if (nextIdx < orderedTracks.size) {
            pendingMarathonQueue = emptyList()
            pendingMarathonStart = false
            pendingNextPlaylistIndex = nextIdx
            return orderedTracks[nextIdx]
        }

        // End of playlist reached -> enter endless shuffled marathon seamlessly
        val lastTrackId = currentTrack.id
        val rng = if (launchConfig.shuffleSeed != 0L) {
            Random(launchConfig.shuffleSeed + marathonLap + 1L)
        } else {
            random
        }
        val nextQueue = buildShuffledMarathonCycle(launchConfig.tracks, lastTrackId, rng)
        pendingMarathonQueue = nextQueue
        pendingMarathonStart = true
        pendingNextPlaylistIndex = 0
        return nextQueue.firstOrNull()
    }

    fun commitStagedTrack(): Track? {
        if (pendingNextPlaylistIndex < 0) return null
        if (pendingMarathonStart && pendingMarathonQueue.isNotEmpty()) {
            orderedTracks.clear()
            orderedTracks.addAll(pendingMarathonQueue)
            pendingMarathonQueue = emptyList()
            pendingMarathonStart = false
            isMarathonMode = true
            marathonLap += 1
        }
        playlistIndex = pendingNextPlaylistIndex
        pendingNextPlaylistIndex = -1
        trackCompletionNotified = false
        return orderedTracks[playlistIndex]
    }

    fun markCompleted() {
        isPlaylistCompleted = true
    }

    fun notifyTrackCompletedOnce(trackId: String, callback: ((String) -> Unit)?) {
        if (!trackCompletionNotified) {
            trackCompletionNotified = true
            callback?.invoke(trackId)
        }
    }

    companion object {
        fun buildShuffledMarathonCycle(
            source: List<Track>,
            avoidFirstTrackId: String?,
            random: Random = Random.Default,
        ): List<Track> {
            if (source.size <= 1) return source.toList()
            val shuffled = source.shuffled(random).toMutableList()
            if (avoidFirstTrackId != null && shuffled.first().id == avoidFirstTrackId) {
                val swapIdx = (1 until shuffled.size).firstOrNull { shuffled[it].id != avoidFirstTrackId } ?: 1
                val tmp = shuffled[0]
                shuffled[0] = shuffled[swapIdx]
                shuffled[swapIdx] = tmp
            }
            return shuffled
        }
    }
}
