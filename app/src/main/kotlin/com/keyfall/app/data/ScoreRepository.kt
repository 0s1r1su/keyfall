package com.keyfall.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.currentDefaultGameTheme

@Immutable
data class LibraryStatsSnapshot(
    val bestScores: Map<String, Int>,
    val bestRanks: Map<String, TrackRank>,
    val playlistBestScores: Map<String, Int>,
    val playlistBestRanks: Map<String, TrackRank>,
    val completedTrackIds: Set<String>,
    val preferredSpeeds: Map<String, Float>,
    val bestCombo: Int,
)

object CompletionAndSpeedPolicy {
    fun clampStartSpeed(multiplier: Float): Float =
        multiplier.coerceIn(
            SpeedProgression.MIN_START_MULTIPLIER,
            SpeedProgression.MAX_START_MULTIPLIER,
        )

    fun isSpeedSelectionUnlocked(trackId: String, completedTrackIds: Set<String>): Boolean =
        trackId in completedTrackIds

    fun isPlaylistSpeedSelectionUnlocked(
        trackIds: Collection<String>,
        completedTrackIds: Set<String>,
    ): Boolean = trackIds.isNotEmpty() && trackIds.all { it in completedTrackIds }
}

enum class TrackRank(val label: String, val order: Int) {
    NONE("", 0),
    C("C", 1),
    B("B", 2),
    A("A", 3),
    S("S", 4);

    companion object {
        fun fromName(name: String?): TrackRank =
            entries.firstOrNull { it.name == name } ?: NONE

        fun compute(score: Int, accuracyPct: Int, finishedMelody: Boolean): TrackRank = when {
            (finishedMelody && accuracyPct >= 55) || (score >= 220 && accuracyPct >= 65) -> S
            score >= 120 || finishedMelody -> A
            score >= 55 -> B
            score >= 15 -> C
            else -> NONE
        }
    }
}

class ScoreRepository(context: Context) {
    companion object {
        const val MIN_AUDIO_OFFSET_MS = -150
        const val MAX_AUDIO_OFFSET_MS = 280
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("keyfall_prefs", Context.MODE_PRIVATE)

    fun getBestScore(trackId: String): Int = prefs.getInt("best_$trackId", 0)

    fun saveScoreIfBest(trackId: String, score: Int): Boolean {
        val prev = getBestScore(trackId)
        if (score > prev) {
            prefs.edit().putInt("best_$trackId", score).apply()
            return true
        }
        return false
    }

    fun getBestRank(trackId: String): TrackRank =
        TrackRank.fromName(prefs.getString("rank_$trackId", null))

    fun saveRankIfBest(trackId: String, rank: TrackRank) {
        val prev = getBestRank(trackId)
        if (rank.order > prev.order) {
            prefs.edit().putString("rank_$trackId", rank.name).apply()
        }
    }

    fun getBestCombo(): Int = prefs.getInt("best_combo", 0)

    fun saveComboIfBest(combo: Int) {
        if (combo > getBestCombo()) {
            prefs.edit().putInt("best_combo", combo).apply()
        }
    }

    fun isSoundEnabled(): Boolean = prefs.getBoolean("sound_enabled", true)

    fun setSoundEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("sound_enabled", enabled).apply()
    }

    fun isHapticsEnabled(): Boolean = prefs.getBoolean("haptics_enabled", true)

    fun setHapticsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("haptics_enabled", enabled).apply()
    }

    fun isDarkTheme(): Boolean = prefs.getBoolean("dark_theme", false)

    fun setDarkTheme(dark: Boolean) {
        prefs.edit().putBoolean("dark_theme", dark).apply()
    }

    fun getGameTheme(): GameTheme {
        val saved = prefs.getString("game_theme", null)
        return GameTheme.entries.firstOrNull { it.name == saved } ?: currentDefaultGameTheme()
    }

    fun setGameTheme(theme: GameTheme) {
        prefs.edit().putString("game_theme", theme.name).apply()
    }

    fun getPlaylistPlayOrder(): PlaylistPlayOrder {
        val saved = prefs.getString("playlist_play_order", null)
        return PlaylistPlayOrder.entries.firstOrNull { it.name == saved } ?: PlaylistPlayOrder.IN_ORDER
    }

    fun setPlaylistPlayOrder(order: PlaylistPlayOrder) {
        prefs.edit().putString("playlist_play_order", order.name).apply()
    }

    fun getAudioOffsetMs(): Int = prefs.getInt("audio_offset_ms", 0).coerceIn(-150, 150)

    fun setAudioOffsetMs(offsetMs: Int) {
        prefs.edit().putInt("audio_offset_ms", offsetMs.coerceIn(-150, 150)).apply()
    }

    fun getAudioOffsetMsForProfile(profileName: String, defaultMs: Int = 0): Int {
        val key = "audio_offset_profile_$profileName"
        return if (prefs.contains(key)) {
            prefs.getInt(key, defaultMs).coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        } else {
            defaultMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        }
    }

    fun setAudioOffsetMsForProfile(profileName: String, offsetMs: Int) {
        val clamped = offsetMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        prefs.edit().putInt("audio_offset_profile_$profileName", clamped).apply()
    }

    fun getGripMode(): GripMode {
        val saved = prefs.getString("grip_mode", null)
        return GripMode.entries.firstOrNull { it.name == saved } ?: GripMode.TWO_THUMB
    }

    fun setGripMode(mode: GripMode) {
        prefs.edit().putString("grip_mode", mode.name).apply()
    }

    fun isProMlAnalysisEnabled(): Boolean = prefs.getBoolean("pro_ml_enabled", true)

    fun setProMlAnalysisEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("pro_ml_enabled", enabled).apply()
    }

    fun isTrackCompleted(trackId: String): Boolean =
        prefs.getBoolean("completed_$trackId", false)

    fun markTrackCompleted(trackId: String) {
        prefs.edit().putBoolean("completed_$trackId", true).apply()
    }

    fun getCompletedTrackIds(trackIds: Collection<String>): Set<String> =
        trackIds.filterTo(LinkedHashSet()) { isTrackCompleted(it) }

    fun getAllCompletedTrackIds(): Set<String> {
        val result = LinkedHashSet<String>()
        for ((key, value) in prefs.all) {
            if (key.startsWith("completed_") && value == true) {
                result.add(key.removePrefix("completed_"))
            }
        }
        return result
    }

    fun getPreferredStartSpeed(trackId: String): Float =
        CompletionAndSpeedPolicy.clampStartSpeed(
            prefs.getFloat("start_speed_$trackId", SpeedProgression.MIN_START_MULTIPLIER)
        )

    fun setPreferredStartSpeed(trackId: String, multiplier: Float) {
        prefs.edit()
            .putFloat("start_speed_$trackId", CompletionAndSpeedPolicy.clampStartSpeed(multiplier))
            .apply()
    }

    fun getPlaylistBestScore(playlistId: String): Int =
        prefs.getInt("playlist_best_score_$playlistId", 0)

    fun savePlaylistScoreIfBest(playlistId: String, score: Int): Boolean {
        val prev = getPlaylistBestScore(playlistId)
        if (score > prev) {
            prefs.edit().putInt("playlist_best_score_$playlistId", score).apply()
            return true
        }
        return false
    }

    fun getPlaylistBestRank(playlistId: String): TrackRank =
        TrackRank.fromName(prefs.getString("playlist_best_rank_$playlistId", null))

    fun savePlaylistRankIfBest(playlistId: String, rank: TrackRank) {
        val prev = getPlaylistBestRank(playlistId)
        if (rank.order > prev.order) {
            prefs.edit().putString("playlist_best_rank_$playlistId", rank.name).apply()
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
