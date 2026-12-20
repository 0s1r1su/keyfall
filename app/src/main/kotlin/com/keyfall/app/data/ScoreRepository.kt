package com.keyfall.app.data

import android.content.Context
import android.content.SharedPreferences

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

    fun getAudioOffsetMs(): Int = prefs.getInt("audio_offset_ms", 0).coerceIn(-150, 150)

    fun setAudioOffsetMs(offsetMs: Int) {
        prefs.edit().putInt("audio_offset_ms", offsetMs.coerceIn(-150, 150)).apply()
    }
}
