package com.keyfall.app.data

import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.game.SpeedProgression
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.AudioOffsetLimits
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.ui.theme.currentDefaultGameTheme
import com.keyfall.app.util.currentTimeMillis
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Platform-agnostic key-value storage backend shared by Android `SharedPreferences`
 * and Web `localStorage` repositories.
 */
interface KeyValueBackend {
    fun getInt(key: String, default: Int): Int
    fun putInt(key: String, value: Int)
    fun getFloat(key: String, default: Float): Float
    fun putFloat(key: String, value: Float)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun contains(key: String): Boolean
    fun allKeys(): Set<String>
}

@Serializable
data class ProfileBackupSettings(
    val soundEnabled: Boolean? = null,
    val hapticsEnabled: Boolean? = null,
    val hitSoundsEnabled: Boolean? = null,
    val reduceMotion: Boolean? = null,
    val darkTheme: Boolean? = null,
    val gameTheme: String? = null,
    val playlistPlayOrder: String? = null,
    val audioOffsetMs: Int? = null,
    val audioOffsetProfiles: Map<String, Int> = emptyMap(),
    val gripMode: String? = null,
    val proMlEnabled: Boolean? = null,
    val perspective25D: Boolean? = null,
    val synthTimbreIndex: Int? = null,
    val laneKeys: List<String>? = null,
)

@Serializable
data class ProfileBackupEnvelope(
    val version: Int = CommonScoreStore.CURRENT_BACKUP_VERSION,
    val exportedAtMs: Long = 0L,
    val bestCombo: Int = 0,
    val bestScores: Map<String, Int> = emptyMap(),
    val bestRanks: Map<String, String> = emptyMap(),
    val completedTrackIds: Set<String> = emptySet(),
    val preferredSpeeds: Map<String, Float> = emptyMap(),
    val playlistBestScores: Map<String, Int> = emptyMap(),
    val playlistBestRanks: Map<String, String> = emptyMap(),
    val settings: ProfileBackupSettings = ProfileBackupSettings(),
    val fullComboTrackIds: Set<String> = emptySet(),
    val allPerfectTrackIds: Set<String> = emptySet(),
)

data class BackupImportResult(
    val ok: Boolean,
    val mergedTracks: Int = 0,
    val mergedPlaylists: Int = 0,
    val updatedCombo: Boolean = false,
    val errorMessage: String? = null,
)

/**
 * Shared persistence logic for scores, ranks, completions, preferred speeds, settings,
 * and safe JSON profile backup/merge-import.
 */
class CommonScoreStore(private val backend: KeyValueBackend) {
    companion object {
        const val MIN_AUDIO_OFFSET_MS = AudioOffsetLimits.MIN_AUDIO_OFFSET_MS
        const val MAX_AUDIO_OFFSET_MS = AudioOffsetLimits.MAX_AUDIO_OFFSET_MS
        const val CURRENT_BACKUP_VERSION = 1
        const val MAX_BACKUP_CHARS = 2 * 1024 * 1024
        private const val MAX_LANE_KEY_LENGTH = 16

        internal const val PREFIX_BEST_SCORE = "best_"
        internal const val PREFIX_BEST_RANK = "rank_"
        internal const val KEY_BEST_COMBO = "best_combo"
        internal const val KEY_SOUND_ENABLED = "sound_enabled"
        internal const val KEY_HAPTICS_ENABLED = "haptics_enabled"
        internal const val KEY_HIT_SOUNDS_ENABLED = "hit_sounds_enabled"
        internal const val KEY_REDUCE_MOTION = "reduce_motion"
        internal const val KEY_PERSPECTIVE_25D = "perspective_25d"
        internal const val KEY_SYNTH_TIMBRE = "synth_timbre"
        internal const val KEY_DARK_THEME = "dark_theme"
        internal const val KEY_GAME_THEME = "game_theme"
        internal const val KEY_PLAYLIST_PLAY_ORDER = "playlist_play_order"
        internal const val KEY_AUDIO_OFFSET_MS = "audio_offset_ms"
        internal const val PREFIX_AUDIO_OFFSET_PROFILE = "audio_offset_profile_"
        internal const val KEY_GRIP_MODE = "grip_mode"
        internal const val KEY_PRO_ML_ENABLED = "pro_ml_enabled"
        internal const val KEY_LANE_KEYS = "lane_keys"
        val DEFAULT_LANE_KEYS: List<String> = listOf("D", "F", "J", "K")
        internal const val PREFIX_COMPLETED = "completed_"
        internal const val PREFIX_TRACK_FC = "fc_"
        internal const val PREFIX_TRACK_AP = "ap_"
        internal const val PREFIX_START_SPEED = "start_speed_"
        internal const val PREFIX_PLAYLIST_BEST_SCORE = "playlist_best_score_"
        internal const val PREFIX_PLAYLIST_BEST_RANK = "playlist_best_rank_"

        fun normalizeLaneKeys(keys: List<String>): List<String> {
            if (keys.size != 4) return DEFAULT_LANE_KEYS
            val normalized = keys.map { it.trim().uppercase() }
            if (normalized.any { it.isEmpty() || it.any(Char::isWhitespace) }) {
                return DEFAULT_LANE_KEYS
            }
            if (normalized.toSet().size != 4) return DEFAULT_LANE_KEYS
            return normalized
        }

        fun rebindLaneKey(keys: List<String>, laneIndex: Int, rawKey: String): List<String> {
            val current = normalizeLaneKeys(keys).toMutableList()
            if (laneIndex !in 0..3) return current
            val normalized = rawKey.trim().uppercase()
            if (normalized.isEmpty() || normalized.any(Char::isWhitespace)) return current
            val existingIndex = current.indexOf(normalized)
            if (existingIndex == laneIndex) return current
            if (existingIndex != -1) {
                current[existingIndex] = current[laneIndex]
            }
            current[laneIndex] = normalized
            return current
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun getBestScore(trackId: String): Int = backend.getInt(PREFIX_BEST_SCORE + trackId, 0)

    fun saveScoreIfBest(trackId: String, score: Int): Boolean {
        val prev = getBestScore(trackId)
        if (score > prev) {
            backend.putInt(PREFIX_BEST_SCORE + trackId, score)
            return true
        }
        return false
    }

    fun getBestRank(trackId: String): TrackRank =
        TrackRank.fromName(backend.getString(PREFIX_BEST_RANK + trackId))

    fun saveRankIfBest(trackId: String, rank: TrackRank) {
        val prev = getBestRank(trackId)
        if (rank.order > prev.order) {
            backend.putString(PREFIX_BEST_RANK + trackId, rank.name)
        }
    }

    fun getBestCombo(): Int = backend.getInt(KEY_BEST_COMBO, 0)

    fun saveComboIfBest(combo: Int) {
        if (combo > getBestCombo()) {
            backend.putInt(KEY_BEST_COMBO, combo)
        }
    }

    fun isSoundEnabled(): Boolean = backend.getBoolean(KEY_SOUND_ENABLED, true)

    fun setSoundEnabled(enabled: Boolean) {
        backend.putBoolean(KEY_SOUND_ENABLED, enabled)
    }

    fun isHapticsEnabled(): Boolean = backend.getBoolean(KEY_HAPTICS_ENABLED, true)

    fun setHapticsEnabled(enabled: Boolean) {
        backend.putBoolean(KEY_HAPTICS_ENABLED, enabled)
    }

    fun isHitSoundsEnabled(): Boolean = backend.getBoolean(KEY_HIT_SOUNDS_ENABLED, true)

    fun setHitSoundsEnabled(enabled: Boolean) {
        backend.putBoolean(KEY_HIT_SOUNDS_ENABLED, enabled)
    }

    fun isReduceMotion(): Boolean = backend.getBoolean(KEY_REDUCE_MOTION, false)

    fun setReduceMotion(enabled: Boolean) {
        backend.putBoolean(KEY_REDUCE_MOTION, enabled)
    }

    fun isPerspective25D(): Boolean = backend.getBoolean(KEY_PERSPECTIVE_25D, false)

    fun setPerspective25D(enabled: Boolean) {
        backend.putBoolean(KEY_PERSPECTIVE_25D, enabled)
    }

    fun getSynthTimbreIndex(): Int = backend.getInt(KEY_SYNTH_TIMBRE, 0).coerceIn(0, 3)

    fun setSynthTimbreIndex(index: Int) {
        backend.putInt(KEY_SYNTH_TIMBRE, index.coerceIn(0, 3))
    }

    fun isDarkTheme(): Boolean = backend.getBoolean(KEY_DARK_THEME, false)

    fun setDarkTheme(dark: Boolean) {
        backend.putBoolean(KEY_DARK_THEME, dark)
    }

    fun getGameTheme(): GameTheme {
        val saved = backend.getString(KEY_GAME_THEME)
        return GameTheme.entries.firstOrNull { it.name == saved } ?: currentDefaultGameTheme()
    }

    fun setGameTheme(theme: GameTheme) {
        backend.putString(KEY_GAME_THEME, theme.name)
    }

    fun getPlaylistPlayOrder(): PlaylistPlayOrder {
        val saved = backend.getString(KEY_PLAYLIST_PLAY_ORDER)
        return PlaylistPlayOrder.entries.firstOrNull { it.name == saved } ?: PlaylistPlayOrder.IN_ORDER
    }

    fun setPlaylistPlayOrder(order: PlaylistPlayOrder) {
        backend.putString(KEY_PLAYLIST_PLAY_ORDER, order.name)
    }

    fun getAudioOffsetMs(): Int =
        backend.getInt(KEY_AUDIO_OFFSET_MS, 0).coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)

    fun setAudioOffsetMs(offsetMs: Int) {
        backend.putInt(KEY_AUDIO_OFFSET_MS, offsetMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS))
    }

    fun getAudioOffsetMsForProfile(profileName: String, defaultMs: Int = 0): Int {
        val key = PREFIX_AUDIO_OFFSET_PROFILE + profileName
        return if (backend.contains(key)) {
            backend.getInt(key, defaultMs).coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        } else {
            defaultMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        }
    }

    fun setAudioOffsetMsForProfile(profileName: String, offsetMs: Int) {
        val clamped = offsetMs.coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
        backend.putInt(PREFIX_AUDIO_OFFSET_PROFILE + profileName, clamped)
    }

    fun getGripMode(): GripMode {
        val saved = backend.getString(KEY_GRIP_MODE)
        return GripMode.entries.firstOrNull { it.name == saved } ?: GripMode.TWO_THUMB
    }

    fun setGripMode(mode: GripMode) {
        backend.putString(KEY_GRIP_MODE, mode.name)
    }

    fun isProMlAnalysisEnabled(): Boolean = backend.getBoolean(KEY_PRO_ML_ENABLED, true)

    fun setProMlAnalysisEnabled(enabled: Boolean) {
        backend.putBoolean(KEY_PRO_ML_ENABLED, enabled)
    }

    fun getLaneKeys(): List<String> {
        val raw = backend.getString(KEY_LANE_KEYS) ?: return DEFAULT_LANE_KEYS
        if (raw.isBlank()) return DEFAULT_LANE_KEYS
        val parsed = if (raw.trimStart().startsWith("[")) {
            runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }
                .getOrNull() ?: return DEFAULT_LANE_KEYS
        } else {
            raw.split(',')
        }
        return normalizeLaneKeys(parsed)
    }

    fun setLaneKeys(keys: List<String>) {
        val normalized = normalizeLaneKeys(keys)
        backend.putString(KEY_LANE_KEYS, json.encodeToString(ListSerializer(String.serializer()), normalized))
    }

    fun isTrackFullCombo(trackId: String): Boolean =
        backend.getBoolean(PREFIX_TRACK_FC + trackId, false) || isTrackAllPerfect(trackId)

    fun isTrackAllPerfect(trackId: String): Boolean =
        backend.getBoolean(PREFIX_TRACK_AP + trackId, false)

    fun markTrackFullCombo(trackId: String) {
        backend.putBoolean(PREFIX_TRACK_FC + trackId, true)
    }

    fun markTrackAllPerfect(trackId: String) {
        backend.putBoolean(PREFIX_TRACK_AP + trackId, true)
        backend.putBoolean(PREFIX_TRACK_FC + trackId, true)
    }

    fun getFullComboTrackIds(): Set<String> {
        val result = LinkedHashSet<String>()
        for (key in backend.allKeys()) {
            when {
                key.startsWith(PREFIX_TRACK_FC) && backend.getBoolean(key, false) -> {
                    val trackId = key.removePrefix(PREFIX_TRACK_FC)
                    if (trackId.isNotBlank()) result.add(trackId)
                }
                key.startsWith(PREFIX_TRACK_AP) && backend.getBoolean(key, false) -> {
                    val trackId = key.removePrefix(PREFIX_TRACK_AP)
                    if (trackId.isNotBlank()) result.add(trackId)
                }
            }
        }
        return result
    }

    fun getAllPerfectTrackIds(): Set<String> {
        val result = LinkedHashSet<String>()
        for (key in backend.allKeys()) {
            if (key.startsWith(PREFIX_TRACK_AP) && backend.getBoolean(key, false)) {
                val trackId = key.removePrefix(PREFIX_TRACK_AP)
                if (trackId.isNotBlank()) result.add(trackId)
            }
        }
        return result
    }

    fun isTrackCompleted(trackId: String): Boolean =
        backend.getBoolean(PREFIX_COMPLETED + trackId, false)

    fun markTrackCompleted(trackId: String) {
        backend.putBoolean(PREFIX_COMPLETED + trackId, true)
    }

    fun getCompletedTrackIds(trackIds: Collection<String>): Set<String> =
        trackIds.filterTo(LinkedHashSet()) { isTrackCompleted(it) }

    fun getAllCompletedTrackIds(): Set<String> {
        val result = LinkedHashSet<String>()
        for (key in backend.allKeys()) {
            if (key.startsWith(PREFIX_COMPLETED) && backend.getBoolean(key, false)) {
                val trackId = key.removePrefix(PREFIX_COMPLETED)
                if (trackId.isNotBlank()) result.add(trackId)
            }
        }
        return result
    }

    fun getPreferredStartSpeed(trackId: String): Float =
        CompletionAndSpeedPolicy.clampStartSpeed(
            backend.getFloat(PREFIX_START_SPEED + trackId, SpeedProgression.MIN_START_MULTIPLIER),
        )

    fun setPreferredStartSpeed(trackId: String, multiplier: Float) {
        backend.putFloat(
            PREFIX_START_SPEED + trackId,
            CompletionAndSpeedPolicy.clampStartSpeed(multiplier),
        )
    }

    fun getPlaylistBestScore(playlistId: String): Int =
        backend.getInt(PREFIX_PLAYLIST_BEST_SCORE + playlistId, 0)

    fun savePlaylistScoreIfBest(playlistId: String, score: Int): Boolean {
        val prev = getPlaylistBestScore(playlistId)
        if (score > prev) {
            backend.putInt(PREFIX_PLAYLIST_BEST_SCORE + playlistId, score)
            return true
        }
        return false
    }

    fun getPlaylistBestRank(playlistId: String): TrackRank =
        TrackRank.fromName(backend.getString(PREFIX_PLAYLIST_BEST_RANK + playlistId))

    fun savePlaylistRankIfBest(playlistId: String, rank: TrackRank) {
        val prev = getPlaylistBestRank(playlistId)
        if (rank.order > prev.order) {
            backend.putString(PREFIX_PLAYLIST_BEST_RANK + playlistId, rank.name)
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

    fun exportBackupJson(): String {
        val bestScores = LinkedHashMap<String, Int>()
        val bestRanks = LinkedHashMap<String, String>()
        val completedTrackIds = LinkedHashSet<String>()
        val fullComboTrackIds = LinkedHashSet<String>()
        val allPerfectTrackIds = LinkedHashSet<String>()
        val preferredSpeeds = LinkedHashMap<String, Float>()
        val playlistBestScores = LinkedHashMap<String, Int>()
        val playlistBestRanks = LinkedHashMap<String, String>()
        val audioOffsetProfiles = LinkedHashMap<String, Int>()

        for (key in backend.allKeys().sorted()) {
            when {
                key == KEY_BEST_COMBO -> Unit
                key.startsWith(PREFIX_BEST_SCORE) -> {
                    val id = key.removePrefix(PREFIX_BEST_SCORE)
                    val value = backend.getInt(key, 0)
                    if (id.isNotBlank() && value > 0) bestScores[id] = value
                }
                key.startsWith(PREFIX_BEST_RANK) -> {
                    val id = key.removePrefix(PREFIX_BEST_RANK)
                    val rank = TrackRank.fromName(backend.getString(key))
                    if (id.isNotBlank() && rank != TrackRank.NONE) bestRanks[id] = rank.name
                }
                key.startsWith(PREFIX_COMPLETED) -> {
                    val id = key.removePrefix(PREFIX_COMPLETED)
                    if (id.isNotBlank() && backend.getBoolean(key, false)) completedTrackIds.add(id)
                }
                key.startsWith(PREFIX_TRACK_FC) -> {
                    val id = key.removePrefix(PREFIX_TRACK_FC)
                    if (id.isNotBlank() && backend.getBoolean(key, false)) fullComboTrackIds.add(id)
                }
                key.startsWith(PREFIX_TRACK_AP) -> {
                    val id = key.removePrefix(PREFIX_TRACK_AP)
                    if (id.isNotBlank() && backend.getBoolean(key, false)) {
                        allPerfectTrackIds.add(id)
                        fullComboTrackIds.add(id)
                    }
                }
                key.startsWith(PREFIX_START_SPEED) -> {
                    val id = key.removePrefix(PREFIX_START_SPEED)
                    val speed = backend.getFloat(key, SpeedProgression.MIN_START_MULTIPLIER)
                    if (id.isNotBlank() && speed.isFinite()) {
                        preferredSpeeds[id] = CompletionAndSpeedPolicy.clampStartSpeed(speed)
                    }
                }
                key.startsWith(PREFIX_PLAYLIST_BEST_SCORE) -> {
                    val id = key.removePrefix(PREFIX_PLAYLIST_BEST_SCORE)
                    val value = backend.getInt(key, 0)
                    if (id.isNotBlank() && value > 0) playlistBestScores[id] = value
                }
                key.startsWith(PREFIX_PLAYLIST_BEST_RANK) -> {
                    val id = key.removePrefix(PREFIX_PLAYLIST_BEST_RANK)
                    val rank = TrackRank.fromName(backend.getString(key))
                    if (id.isNotBlank() && rank != TrackRank.NONE) playlistBestRanks[id] = rank.name
                }
                key.startsWith(PREFIX_AUDIO_OFFSET_PROFILE) -> {
                    val profile = key.removePrefix(PREFIX_AUDIO_OFFSET_PROFILE)
                    if (profile.isNotBlank()) {
                        audioOffsetProfiles[profile] =
                            backend.getInt(key, 0).coerceIn(MIN_AUDIO_OFFSET_MS, MAX_AUDIO_OFFSET_MS)
                    }
                }
            }
        }

        val settings = ProfileBackupSettings(
            soundEnabled = if (backend.contains(KEY_SOUND_ENABLED)) isSoundEnabled() else null,
            hapticsEnabled = if (backend.contains(KEY_HAPTICS_ENABLED)) isHapticsEnabled() else null,
            hitSoundsEnabled = if (backend.contains(KEY_HIT_SOUNDS_ENABLED)) isHitSoundsEnabled() else null,
            reduceMotion = if (backend.contains(KEY_REDUCE_MOTION)) isReduceMotion() else null,
            darkTheme = if (backend.contains(KEY_DARK_THEME)) isDarkTheme() else null,
            gameTheme = if (backend.contains(KEY_GAME_THEME)) backend.getString(KEY_GAME_THEME) else null,
            playlistPlayOrder = if (backend.contains(KEY_PLAYLIST_PLAY_ORDER)) backend.getString(KEY_PLAYLIST_PLAY_ORDER) else null,
            audioOffsetMs = if (backend.contains(KEY_AUDIO_OFFSET_MS)) getAudioOffsetMs() else null,
            audioOffsetProfiles = audioOffsetProfiles,
            gripMode = if (backend.contains(KEY_GRIP_MODE)) backend.getString(KEY_GRIP_MODE) else null,
            proMlEnabled = if (backend.contains(KEY_PRO_ML_ENABLED)) isProMlAnalysisEnabled() else null,
            perspective25D = if (backend.contains(KEY_PERSPECTIVE_25D)) isPerspective25D() else null,
            synthTimbreIndex = if (backend.contains(KEY_SYNTH_TIMBRE)) getSynthTimbreIndex() else null,
            laneKeys = if (backend.contains(KEY_LANE_KEYS)) getLaneKeys() else null,
        )

        val envelope = ProfileBackupEnvelope(
            version = CURRENT_BACKUP_VERSION,
            exportedAtMs = currentTimeMillis(),
            bestCombo = getBestCombo().coerceAtLeast(0),
            bestScores = bestScores,
            bestRanks = bestRanks,
            completedTrackIds = completedTrackIds,
            preferredSpeeds = preferredSpeeds,
            playlistBestScores = playlistBestScores,
            playlistBestRanks = playlistBestRanks,
            settings = settings,
            fullComboTrackIds = fullComboTrackIds,
            allPerfectTrackIds = allPerfectTrackIds,
        )
        return json.encodeToString(ProfileBackupEnvelope.serializer(), envelope)
    }

    /**
     * Safely merges an exported backup JSON into the current profile without losing progress:
     * keeps `maxOf(localScore, importedScore)`, best `TrackRank`, max `bestCombo`, and unions
     * `completedTrackIds`.
     */
    fun importBackupJson(raw: String): BackupImportResult {
        if (raw.isBlank()) {
            return BackupImportResult(ok = false, errorMessage = "Пустой файл бэкапа")
        }
        if (raw.length > MAX_BACKUP_CHARS) {
            return BackupImportResult(ok = false, errorMessage = "Файл бэкапа превышает допустимый размер (2 МБ)")
        }

        val envelope = try {
            val element = json.parseToJsonElement(raw)
            if (element !is JsonObject) {
                return BackupImportResult(ok = false, errorMessage = "Некорректный формат JSON")
            }
            if ("version" in element) {
                val versionEl = element["version"] as? JsonPrimitive
                val version = versionEl?.intOrNull
                if (versionEl == null || versionEl.isString || version == null || version < 1 || version > CURRENT_BACKUP_VERSION) {
                    return BackupImportResult(ok = false, errorMessage = "Неподдерживаемая версия бэкапа")
                }
            }
            json.decodeFromJsonElement(ProfileBackupEnvelope.serializer(), element)
        } catch (e: Exception) {
            return BackupImportResult(ok = false, errorMessage = e.message ?: "Ошибка чтения бэкапа")
        }

        val mergedTrackIds = LinkedHashSet<String>()
        val mergedPlaylistIds = LinkedHashSet<String>()
        var updatedCombo = false

        val localCombo = getBestCombo()
        val bestCombo = maxOf(localCombo, envelope.bestCombo.coerceAtLeast(0))
        if (bestCombo > localCombo) {
            backend.putInt(KEY_BEST_COMBO, bestCombo)
            updatedCombo = true
        }

        for ((trackId, importedScore) in envelope.bestScores) {
            if (trackId.isBlank() || importedScore <= 0) continue
            val merged = maxOf(getBestScore(trackId), importedScore)
            if (merged > getBestScore(trackId)) {
                backend.putInt(PREFIX_BEST_SCORE + trackId, merged)
                mergedTrackIds.add(trackId)
            }
        }

        for ((trackId, rankName) in envelope.bestRanks) {
            if (trackId.isBlank()) continue
            val importedRank = TrackRank.fromName(rankName)
            val prevRank = getBestRank(trackId)
            if (importedRank.order > prevRank.order) {
                backend.putString(PREFIX_BEST_RANK + trackId, importedRank.name)
                mergedTrackIds.add(trackId)
            }
        }

        for (trackId in envelope.completedTrackIds) {
            if (trackId.isBlank()) continue
            if (!isTrackCompleted(trackId)) {
                markTrackCompleted(trackId)
                mergedTrackIds.add(trackId)
            }
        }

        for (trackId in envelope.fullComboTrackIds) {
            if (trackId.isBlank()) continue
            if (!isTrackFullCombo(trackId)) {
                markTrackFullCombo(trackId)
                mergedTrackIds.add(trackId)
            }
        }

        for (trackId in envelope.allPerfectTrackIds) {
            if (trackId.isBlank()) continue
            if (!isTrackAllPerfect(trackId)) {
                markTrackAllPerfect(trackId)
                mergedTrackIds.add(trackId)
            }
        }

        for ((speedKey, speed) in envelope.preferredSpeeds) {
            if (speedKey.isBlank() || !speed.isFinite()) continue
            val storageKey = PREFIX_START_SPEED + speedKey
            if (!backend.contains(storageKey)) {
                backend.putFloat(storageKey, CompletionAndSpeedPolicy.clampStartSpeed(speed))
            }
        }

        for ((playlistId, importedScore) in envelope.playlistBestScores) {
            if (playlistId.isBlank() || importedScore <= 0) continue
            val merged = maxOf(getPlaylistBestScore(playlistId), importedScore)
            if (merged > getPlaylistBestScore(playlistId)) {
                backend.putInt(PREFIX_PLAYLIST_BEST_SCORE + playlistId, merged)
                mergedPlaylistIds.add(playlistId)
            }
        }

        for ((playlistId, rankName) in envelope.playlistBestRanks) {
            if (playlistId.isBlank()) continue
            val importedRank = TrackRank.fromName(rankName)
            val prevRank = getPlaylistBestRank(playlistId)
            if (importedRank.order > prevRank.order) {
                backend.putString(PREFIX_PLAYLIST_BEST_RANK + playlistId, importedRank.name)
                mergedPlaylistIds.add(playlistId)
            }
        }

        val s = envelope.settings
        s.soundEnabled?.let { setSoundEnabled(it) }
        s.hapticsEnabled?.let { setHapticsEnabled(it) }
        s.hitSoundsEnabled?.let { setHitSoundsEnabled(it) }
        s.reduceMotion?.let { setReduceMotion(it) }
        s.darkTheme?.let { setDarkTheme(it) }
        s.gameTheme?.let { name -> GameTheme.entries.firstOrNull { it.name == name }?.let(::setGameTheme) }
        s.playlistPlayOrder?.let { name ->
            PlaylistPlayOrder.entries.firstOrNull { it.name == name }?.let(::setPlaylistPlayOrder)
        }
        s.audioOffsetMs?.let { setAudioOffsetMs(it) }
        for ((profile, offset) in s.audioOffsetProfiles) {
            if (profile.isNotBlank()) setAudioOffsetMsForProfile(profile, offset)
        }
        s.gripMode?.let { name -> GripMode.entries.firstOrNull { it.name == name }?.let(::setGripMode) }
        s.proMlEnabled?.let { setProMlAnalysisEnabled(it) }
        s.perspective25D?.let { setPerspective25D(it) }
        s.synthTimbreIndex?.let { setSynthTimbreIndex(it) }
        s.laneKeys?.let { imported ->
            val normalized = normalizeLaneKeys(imported)
            val rawUpper = imported.map { it.trim().uppercase() }
            if (imported.size == 4 && normalized == rawUpper && normalized.all { it.length <= MAX_LANE_KEY_LENGTH }) {
                setLaneKeys(normalized)
            }
        }

        return BackupImportResult(
            ok = true,
            mergedTracks = mergedTrackIds.size,
            mergedPlaylists = mergedPlaylistIds.size,
            updatedCombo = updatedCombo,
        )
    }
}
