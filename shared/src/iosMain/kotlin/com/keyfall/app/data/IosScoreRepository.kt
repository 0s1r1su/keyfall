package com.keyfall.app.data

import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.AudioOffsetLimits
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.currentDefaultGameTheme
import platform.Foundation.NSUserDefaults

/**
 * `NSUserDefaults`-backed persistence mirroring Android's `ScoreRepository`.
 */
class IosScoreRepository {
    companion object {
        const val MIN_AUDIO_OFFSET_MS = AudioOffsetLimits.MIN_AUDIO_OFFSET_MS
        const val MAX_AUDIO_OFFSET_MS = AudioOffsetLimits.MAX_AUDIO_OFFSET_MS
    }

    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults

    fun getBestScore(trackId: String): Int =
        defaults.integerForKey("best_$trackId").toInt()

    fun saveScoreIfBest(trackId: String, score: Int): Boolean {
        val prev = getBestScore(trackId)
        if (score > prev) {
            defaults.setInteger(score.toLong(), forKey = "best_$trackId")
            return true
        }
        return false
    }

    fun getBestRank(trackId: String): TrackRank =
        TrackRank.fromName(defaults.stringForKey("rank_$trackId"))

    fun saveRankIfBest(trackId: String, rank: TrackRank) {
        val prev = getBestRank(trackId)
        if (rank.order > prev.order) {
            defaults.setObject(rank.name, forKey = "rank_$trackId")
        }
    }

    fun getBestCombo(): Int = defaults.integerForKey("best_combo").toInt()

    fun saveComboIfBest(combo: Int) {
        if (combo > getBestCombo()) {
            defaults.setInteger(combo.toLong(), forKey = "best_combo")
        }
    }

    fun isSoundEnabled(): Boolean =
        if (defaults.objectForKey("sound_enabled") != null) defaults.boolForKey("sound_enabled") else true

    fun setSoundEnabled(enabled: Boolean) {
        defaults.setBool(enabled, forKey = "sound_enabled")
    }

    fun isHapticsEnabled(): Boolean =
        if (defaults.objectForKey("haptics_enabled") != null) defaults.boolForKey("haptics_enabled") else true

    fun setHapticsEnabled(enabled: Boolean) {
        defaults.setBool(enabled, forKey = "haptics_enabled")
    }

    fun isDarkTheme(): Boolean = defaults.boolForKey("dark_theme")

    fun setDarkTheme(dark: Boolean) {
        defaults.setBool(dark, forKey = "dark_theme")
    }

    fun getGameTheme(): GameTheme {
        val saved = defaults.stringForKey("game_theme")
        return GameTheme.entries.firstOrNull { it.name == saved } ?: currentDefaultGameTheme()
    }

    fun setGameTheme(theme: GameTheme) {
        defaults.setObject(theme.name, forKey = "game_theme")
    }

    fun getPlaylistPlayOrder(): PlaylistPlayOrder {
        val saved = defaults.stringForKey("playlist_play_order")
        return PlaylistPlayOrder.entries.firstOrNull { it.name == saved } ?: PlaylistPlayOrder.IN_ORDER
    }

    fun setPlaylistPlayOrder(order: PlaylistPlayOrder) {
        defaults.setObject(order.name, forKey = "playlist_play_order")
    }

    fun getAudioOffsetMsForProfile(profileName: String, defaultMs: Int = 0): Int {
        val key = "audio_offset_profile_$profileName"
        return if (defaults.objectForKey(key) != null) {
            defaults.integerForKey(key).toInt().coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        } else {
            defaultMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        }
    }

    fun setAudioOffsetMsForProfile(profileName: String, offsetMs: Int) {
        val clamped = offsetMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        defaults.setInteger(clamped.toLong(), forKey = "audio_offset_profile_$profileName")
    }

    fun getGripMode(): GripMode {
        val saved = defaults.stringForKey("grip_mode")
        return GripMode.entries.firstOrNull { it.name == saved } ?: GripMode.TWO_THUMB
    }

    fun setGripMode(mode: GripMode) {
        defaults.setObject(mode.name, forKey = "grip_mode")
    }

    fun isProMlAnalysisEnabled(): Boolean =
        if (defaults.objectForKey("pro_ml_enabled") != null) defaults.boolForKey("pro_ml_enabled") else true

    fun setProMlAnalysisEnabled(enabled: Boolean) {
        defaults.setBool(enabled, forKey = "pro_ml_enabled")
    }

    fun isTrackCompleted(trackId: String): Boolean =
        defaults.boolForKey("completed_$trackId")

    fun markTrackCompleted(trackId: String) {
        defaults.setBool(true, forKey = "completed_$trackId")
    }

    fun getPreferredStartSpeed(trackId: String): Float {
        val key = "start_speed_$trackId"
        val raw = if (defaults.objectForKey(key) != null) {
            defaults.floatForKey(key)
        } else {
            SpeedProgression.MIN_START_MULTIPLIER
        }
        return CompletionAndSpeedPolicy.clampStartSpeed(raw)
    }

    fun setPreferredStartSpeed(trackId: String, multiplier: Float) {
        defaults.setFloat(
            CompletionAndSpeedPolicy.clampStartSpeed(multiplier),
            forKey = "start_speed_$trackId",
        )
    }

    fun getPlaylistBestScore(playlistId: String): Int =
        defaults.integerForKey("playlist_best_score_$playlistId").toInt()

    fun savePlaylistScoreIfBest(playlistId: String, score: Int): Boolean {
        val prev = getPlaylistBestScore(playlistId)
        if (score > prev) {
            defaults.setInteger(score.toLong(), forKey = "playlist_best_score_$playlistId")
            return true
        }
        return false
    }

    fun getPlaylistBestRank(playlistId: String): TrackRank =
        TrackRank.fromName(defaults.stringForKey("playlist_best_rank_$playlistId"))

    fun savePlaylistRankIfBest(playlistId: String, rank: TrackRank) {
        val prev = getPlaylistBestRank(playlistId)
        if (rank.order > prev.order) {
            defaults.setObject(rank.name, forKey = "playlist_best_rank_$playlistId")
        }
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
            if (isTrackCompleted(id)) {
                completed.add(id)
            }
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
