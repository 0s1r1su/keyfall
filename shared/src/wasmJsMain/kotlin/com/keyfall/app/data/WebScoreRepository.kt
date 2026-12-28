package com.keyfall.app.data

import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.ui.AudioOffsetLimits
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.currentDefaultGameTheme
import com.keyfall.app.util.WebHost

/**
 * `localStorage`-backed persistence mirroring Android's `ScoreRepository`.
 */
class WebScoreRepository {
    companion object {
        const val MIN_AUDIO_OFFSET_MS = AudioOffsetLimits.MIN_AUDIO_OFFSET_MS
        const val MAX_AUDIO_OFFSET_MS = AudioOffsetLimits.MAX_AUDIO_OFFSET_MS
        private const val PREFIX = "kf_"
    }

    private fun getInt(key: String, default: Int = 0): Int =
        WebHost.lsGet(PREFIX + key)?.toIntOrNull() ?: default

    private fun setInt(key: String, value: Int) =
        WebHost.lsSet(PREFIX + key, value.toString())

    private fun getFloat(key: String, default: Float): Float =
        WebHost.lsGet(PREFIX + key)?.toFloatOrNull() ?: default

    private fun setFloat(key: String, value: Float) =
        WebHost.lsSet(PREFIX + key, value.toString())

    private fun getBool(key: String, default: Boolean): Boolean =
        when (WebHost.lsGet(PREFIX + key)) {
            "1", "true" -> true
            "0", "false" -> false
            else -> default
        }

    private fun setBool(key: String, value: Boolean) =
        WebHost.lsSet(PREFIX + key, if (value) "1" else "0")

    private fun getString(key: String): String? = WebHost.lsGet(PREFIX + key)

    private fun setString(key: String, value: String) = WebHost.lsSet(PREFIX + key, value)

    fun getBestScore(trackId: String): Int = getInt("best_$trackId", 0)

    fun saveScoreIfBest(trackId: String, score: Int): Boolean {
        val prev = getBestScore(trackId)
        if (score > prev) {
            setInt("best_$trackId", score)
            return true
        }
        return false
    }

    fun getBestRank(trackId: String): TrackRank =
        TrackRank.fromName(getString("rank_$trackId"))

    fun saveRankIfBest(trackId: String, rank: TrackRank) {
        val prev = getBestRank(trackId)
        if (rank.order > prev.order) {
            setString("rank_$trackId", rank.name)
        }
    }

    fun getBestCombo(): Int = getInt("best_combo", 0)

    fun saveComboIfBest(combo: Int) {
        if (combo > getBestCombo()) setInt("best_combo", combo)
    }

    fun isSoundEnabled(): Boolean = getBool("sound_enabled", true)
    fun setSoundEnabled(enabled: Boolean) = setBool("sound_enabled", enabled)

    fun isHapticsEnabled(): Boolean = getBool("haptics_enabled", true)
    fun setHapticsEnabled(enabled: Boolean) = setBool("haptics_enabled", enabled)

    fun isDarkTheme(): Boolean = getBool("dark_theme", false)
    fun setDarkTheme(dark: Boolean) = setBool("dark_theme", dark)

    fun getGameTheme(): GameTheme {
        val saved = getString("game_theme")
        return GameTheme.entries.firstOrNull { it.name == saved } ?: currentDefaultGameTheme()
    }
    fun setGameTheme(theme: GameTheme) = setString("game_theme", theme.name)

    fun getPlaylistPlayOrder(): PlaylistPlayOrder {
        val saved = getString("playlist_play_order")
        return PlaylistPlayOrder.entries.firstOrNull { it.name == saved } ?: PlaylistPlayOrder.IN_ORDER
    }
    fun setPlaylistPlayOrder(order: PlaylistPlayOrder) = setString("playlist_play_order", order.name)

    fun getAudioOffsetMsForProfile(profileName: String, defaultMs: Int = 0): Int =
        getInt("audio_offset_profile_$profileName", defaultMs).coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)

    fun setAudioOffsetMsForProfile(profileName: String, offsetMs: Int) =
        setInt("audio_offset_profile_$profileName", offsetMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS))

    fun isProMlAnalysisEnabled(): Boolean = getBool("pro_ml_enabled", true)
    fun setProMlAnalysisEnabled(enabled: Boolean) = setBool("pro_ml_enabled", enabled)

    fun isTrackCompleted(trackId: String): Boolean = getBool("completed_$trackId", false)
    fun markTrackCompleted(trackId: String) = setBool("completed_$trackId", true)

    fun getPreferredStartSpeed(trackId: String): Float =
        CompletionAndSpeedPolicy.clampStartSpeed(
            getFloat("start_speed_$trackId", SpeedProgression.MIN_START_MULTIPLIER),
        )

    fun setPreferredStartSpeed(trackId: String, multiplier: Float) =
        setFloat("start_speed_$trackId", CompletionAndSpeedPolicy.clampStartSpeed(multiplier))

    fun getPlaylistBestScore(playlistId: String): Int = getInt("playlist_best_score_$playlistId", 0)

    fun savePlaylistScoreIfBest(playlistId: String, score: Int): Boolean {
        val prev = getPlaylistBestScore(playlistId)
        if (score > prev) {
            setInt("playlist_best_score_$playlistId", score)
            return true
        }
        return false
    }

    fun getPlaylistBestRank(playlistId: String): TrackRank =
        TrackRank.fromName(getString("playlist_best_rank_$playlistId"))

    fun savePlaylistRankIfBest(playlistId: String, rank: TrackRank) {
        val prev = getPlaylistBestRank(playlistId)
        if (rank.order > prev.order) setString("playlist_best_rank_$playlistId", rank.name)
    }

    fun loadLibraryStats(
        trackIds: Collection<String>,
        playlistIds: Collection<String>,
    ): LibraryStatsSnapshot {
        val bestScores = HashMap<String, Int>(trackIds.size)
        val bestRanks = HashMap<String, TrackRank>(trackIds.size)
        val completed = LinkedHashSet<String>()
        val preferredSpeeds = HashMap<String, Float>(trackIds.size + playlistIds.size)

        for (id in trackIds) {
            bestScores[id] = getBestScore(id)
            bestRanks[id] = getBestRank(id)
            if (isTrackCompleted(id)) completed.add(id)
            preferredSpeeds[id] = getPreferredStartSpeed(id)
        }

        val playlistBestScores = HashMap<String, Int>(playlistIds.size)
        val playlistBestRanks = HashMap<String, TrackRank>(playlistIds.size)
        for (pid in playlistIds) {
            playlistBestScores[pid] = getPlaylistBestScore(pid)
            playlistBestRanks[pid] = getPlaylistBestRank(pid)
            val speedKey = "playlist_$pid"
            preferredSpeeds[speedKey] = getPreferredStartSpeed(speedKey)
        }

        return LibraryStatsSnapshot(
            bestScores = bestScores,
            bestRanks = bestRanks,
            playlistBestScores = playlistBestScores,
            playlistBestRanks = playlistBestRanks,
            completedTrackIds = completed,
            preferredSpeeds = preferredSpeeds,
            bestCombo = getBestCombo(),
        )
    }
}
