@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.keyfall.app.data

import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.util.WebHost

private fun jsLsLength(): Int =
    js("(() => { try { return window.localStorage.length | 0; } catch (e) { return 0; } })()")

private fun jsLsKey(index: Int): String? =
    js("(() => { try { return window.localStorage.key(index); } catch (e) { return null; } })()")

/**
 * `localStorage`-backed persistence mirroring Android's `ScoreRepository`.
 */
class WebScoreRepository {
    companion object {
        const val MIN_AUDIO_OFFSET_MS = CommonScoreStore.MIN_AUDIO_OFFSET_MS
        const val MAX_AUDIO_OFFSET_MS = CommonScoreStore.MAX_AUDIO_OFFSET_MS
        private const val PREFIX = "kf_"
    }

    private val store = CommonScoreStore(LocalStorageBackend())

    private class LocalStorageBackend : KeyValueBackend {
        override fun getInt(key: String, default: Int): Int =
            WebHost.lsGet(PREFIX + key)?.toIntOrNull() ?: default

        override fun putInt(key: String, value: Int) {
            WebHost.lsSet(PREFIX + key, value.toString())
        }

        override fun getFloat(key: String, default: Float): Float =
            WebHost.lsGet(PREFIX + key)?.toFloatOrNull() ?: default

        override fun putFloat(key: String, value: Float) {
            WebHost.lsSet(PREFIX + key, value.toString())
        }

        override fun getBoolean(key: String, default: Boolean): Boolean =
            when (WebHost.lsGet(PREFIX + key)) {
                "1", "true" -> true
                "0", "false" -> false
                else -> default
            }

        override fun putBoolean(key: String, value: Boolean) {
            WebHost.lsSet(PREFIX + key, if (value) "1" else "0")
        }

        override fun getString(key: String): String? = WebHost.lsGet(PREFIX + key)

        override fun putString(key: String, value: String) {
            WebHost.lsSet(PREFIX + key, value)
        }

        override fun contains(key: String): Boolean = WebHost.lsGet(PREFIX + key) != null

        override fun allKeys(): Set<String> {
            val result = LinkedHashSet<String>()
            val count = jsLsLength()
            for (i in 0 until count) {
                val rawKey = jsLsKey(i) ?: continue
                if (rawKey.startsWith(PREFIX)) {
                    result.add(rawKey.removePrefix(PREFIX))
                }
            }
            return result
        }
    }

    fun getBestScore(trackId: String): Int = store.getBestScore(trackId)

    fun saveScoreIfBest(trackId: String, score: Int): Boolean = store.saveScoreIfBest(trackId, score)

    fun getBestRank(trackId: String): TrackRank = store.getBestRank(trackId)

    fun saveRankIfBest(trackId: String, rank: TrackRank) = store.saveRankIfBest(trackId, rank)

    fun getBestCombo(): Int = store.getBestCombo()

    fun saveComboIfBest(combo: Int) = store.saveComboIfBest(combo)

    fun isSoundEnabled(): Boolean = store.isSoundEnabled()
    fun setSoundEnabled(enabled: Boolean) = store.setSoundEnabled(enabled)

    fun isHapticsEnabled(): Boolean = store.isHapticsEnabled()
    fun setHapticsEnabled(enabled: Boolean) = store.setHapticsEnabled(enabled)

    fun isHitSoundsEnabled(): Boolean = store.isHitSoundsEnabled()
    fun setHitSoundsEnabled(enabled: Boolean) = store.setHitSoundsEnabled(enabled)

    fun isReduceMotion(): Boolean = store.isReduceMotion()
    fun setReduceMotion(enabled: Boolean) = store.setReduceMotion(enabled)

    fun isPerspective25D(): Boolean = store.isPerspective25D()
    fun setPerspective25D(enabled: Boolean) = store.setPerspective25D(enabled)

    fun getSynthTimbreIndex(): Int = store.getSynthTimbreIndex()
    fun setSynthTimbreIndex(index: Int) = store.setSynthTimbreIndex(index)

    fun getLaneKeys(): List<String> = store.getLaneKeys()
    fun setLaneKeys(keys: List<String>) = store.setLaneKeys(keys)

    fun isDarkTheme(): Boolean = store.isDarkTheme()
    fun setDarkTheme(dark: Boolean) = store.setDarkTheme(dark)

    fun getGameTheme(): GameTheme = store.getGameTheme()
    fun setGameTheme(theme: GameTheme) = store.setGameTheme(theme)

    fun getPlaylistPlayOrder(): PlaylistPlayOrder = store.getPlaylistPlayOrder()
    fun setPlaylistPlayOrder(order: PlaylistPlayOrder) = store.setPlaylistPlayOrder(order)

    fun getAudioOffsetMs(): Int = store.getAudioOffsetMs()
    fun setAudioOffsetMs(offsetMs: Int) = store.setAudioOffsetMs(offsetMs)

    fun getAudioOffsetMsForProfile(profileName: String, defaultMs: Int = 0): Int =
        store.getAudioOffsetMsForProfile(profileName, defaultMs)

    fun setAudioOffsetMsForProfile(profileName: String, offsetMs: Int) =
        store.setAudioOffsetMsForProfile(profileName, offsetMs)

    fun getGripMode(): GripMode = store.getGripMode()
    fun setGripMode(mode: GripMode) = store.setGripMode(mode)

    fun isProMlAnalysisEnabled(): Boolean = store.isProMlAnalysisEnabled()
    fun setProMlAnalysisEnabled(enabled: Boolean) = store.setProMlAnalysisEnabled(enabled)

    fun isTrackCompleted(trackId: String): Boolean = store.isTrackCompleted(trackId)
    fun markTrackCompleted(trackId: String) = store.markTrackCompleted(trackId)

    fun getCompletedTrackIds(trackIds: Collection<String>): Set<String> =
        store.getCompletedTrackIds(trackIds)

    fun getAllCompletedTrackIds(): Set<String> = store.getAllCompletedTrackIds()

    fun isTrackFullCombo(trackId: String): Boolean = store.isTrackFullCombo(trackId)
    fun isTrackAllPerfect(trackId: String): Boolean = store.isTrackAllPerfect(trackId)
    fun markTrackFullCombo(trackId: String) = store.markTrackFullCombo(trackId)
    fun markTrackAllPerfect(trackId: String) = store.markTrackAllPerfect(trackId)
    fun getFullComboTrackIds(): Set<String> = store.getFullComboTrackIds()
    fun getAllPerfectTrackIds(): Set<String> = store.getAllPerfectTrackIds()

    fun getPreferredStartSpeed(trackId: String): Float = store.getPreferredStartSpeed(trackId)

    fun setPreferredStartSpeed(trackId: String, multiplier: Float) =
        store.setPreferredStartSpeed(trackId, multiplier)

    fun getPlaylistBestScore(playlistId: String): Int = store.getPlaylistBestScore(playlistId)

    fun savePlaylistScoreIfBest(playlistId: String, score: Int): Boolean =
        store.savePlaylistScoreIfBest(playlistId, score)

    fun getPlaylistBestRank(playlistId: String): TrackRank = store.getPlaylistBestRank(playlistId)

    fun savePlaylistRankIfBest(playlistId: String, rank: TrackRank) =
        store.savePlaylistRankIfBest(playlistId, rank)

    fun loadLibraryStats(
        trackIds: Collection<String>,
        playlistIds: Collection<String>,
    ): LibraryStatsSnapshot = store.loadLibraryStats(trackIds, playlistIds)

    fun exportBackupJson(): String = store.exportBackupJson()

    fun importBackupJson(raw: String): BackupImportResult = store.importBackupJson(raw)
}
