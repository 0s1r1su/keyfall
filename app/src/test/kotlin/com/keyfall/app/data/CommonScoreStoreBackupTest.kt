package com.keyfall.app.data

import com.keyfall.app.game.PlaylistPlayOrder
import com.keyfall.app.mir.GripMode
import com.keyfall.app.ui.theme.GameTheme
import com.keyfall.app.util.KEYFALL_VERSION_NAME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommonScoreStoreBackupTest {

    private class InMemoryKeyValueBackend : KeyValueBackend {
        val data = LinkedHashMap<String, Any>()

        override fun getInt(key: String, default: Int): Int = (data[key] as? Int) ?: default

        override fun putInt(key: String, value: Int) {
            data[key] = value
        }

        override fun getFloat(key: String, default: Float): Float = (data[key] as? Float) ?: default

        override fun putFloat(key: String, value: Float) {
            data[key] = value
        }

        override fun getBoolean(key: String, default: Boolean): Boolean =
            (data[key] as? Boolean) ?: default

        override fun putBoolean(key: String, value: Boolean) {
            data[key] = value
        }

        override fun getString(key: String): String? = data[key] as? String

        override fun putString(key: String, value: String) {
            data[key] = value
        }

        override fun contains(key: String): Boolean = data.containsKey(key)

        override fun allKeys(): Set<String> = LinkedHashSet(data.keys)
    }

    @Test
    fun legacyKeysAndNewSettingsArePreservedExactly() {
        val backend = InMemoryKeyValueBackend()
        val store = CommonScoreStore(backend)

        assertTrue(store.saveScoreIfBest("fur_elise", 320))
        store.saveRankIfBest("fur_elise", TrackRank.A)
        store.saveComboIfBest(77)
        store.setSoundEnabled(false)
        store.setHapticsEnabled(false)
        store.setHitSoundsEnabled(false)
        store.setReduceMotion(true)
        store.setDarkTheme(true)
        store.setGameTheme(GameTheme.WINTER_HOLIDAY)
        store.setPlaylistPlayOrder(PlaylistPlayOrder.SHUFFLE)
        store.setAudioOffsetMs(95)
        store.setAudioOffsetMsForProfile("BLUETOOTH", 210)
        store.setGripMode(GripMode.FOUR_FINGER)
        store.setProMlAnalysisEnabled(false)
        store.markTrackCompleted("fur_elise")
        store.setPreferredStartSpeed("fur_elise", 1.25f)
        assertTrue(store.savePlaylistScoreIfBest("pl_1", 900))
        store.savePlaylistRankIfBest("pl_1", TrackRank.S)

        assertEquals(320, backend.data["best_fur_elise"])
        assertEquals("A", backend.data["rank_fur_elise"])
        assertEquals(77, backend.data["best_combo"])
        assertEquals(false, backend.data["sound_enabled"])
        assertEquals(false, backend.data["haptics_enabled"])
        assertEquals(false, backend.data["hit_sounds_enabled"])
        assertEquals(true, backend.data["reduce_motion"])
        assertEquals(true, backend.data["dark_theme"])
        assertEquals("WINTER_HOLIDAY", backend.data["game_theme"])
        assertEquals("SHUFFLE", backend.data["playlist_play_order"])
        assertEquals(95, backend.data["audio_offset_ms"])
        assertEquals(210, backend.data["audio_offset_profile_BLUETOOTH"])
        assertEquals("FOUR_FINGER", backend.data["grip_mode"])
        assertEquals(false, backend.data["pro_ml_enabled"])
        assertEquals(true, backend.data["completed_fur_elise"])
        assertEquals(1.25f, backend.data["start_speed_fur_elise"])
        assertEquals(900, backend.data["playlist_best_score_pl_1"])
        assertEquals("S", backend.data["playlist_best_rank_pl_1"])

        assertEquals(setOf("fur_elise"), store.getAllCompletedTrackIds())
        assertEquals(false, store.isHitSoundsEnabled())
        assertEquals(true, store.isReduceMotion())
        assertEquals("3.0.0", KEYFALL_VERSION_NAME)
    }

    @Test
    fun backupExportImportRoundTripRestoresFullProfile() {
        val srcBackend = InMemoryKeyValueBackend()
        val src = CommonScoreStore(srcBackend)

        src.saveScoreIfBest("canon_in_d", 540)
        src.saveRankIfBest("canon_in_d", TrackRank.S)
        src.markTrackCompleted("canon_in_d")
        src.setPreferredStartSpeed("canon_in_d", 1.5f)
        src.savePlaylistScoreIfBest("pl_mix", 1200)
        src.savePlaylistRankIfBest("pl_mix", TrackRank.A)
        src.setPreferredStartSpeed("playlist_pl_mix", 1.25f)
        src.saveComboIfBest(140)
        src.setSoundEnabled(false)
        src.setHapticsEnabled(true)
        src.setHitSoundsEnabled(false)
        src.setReduceMotion(true)
        src.setDarkTheme(true)
        src.setGameTheme(GameTheme.ALBUM_ADAPTIVE)
        src.setPlaylistPlayOrder(PlaylistPlayOrder.SHUFFLE)
        src.setAudioOffsetMs(350)
        src.setAudioOffsetMsForProfile("WIRED", -40)
        src.setGripMode(GripMode.FOUR_FINGER)
        src.setProMlAnalysisEnabled(false)

        val json = src.exportBackupJson()

        val dstBackend = InMemoryKeyValueBackend()
        val dst = CommonScoreStore(dstBackend)
        val result = dst.importBackupJson(json)

        assertTrue(result.ok)
        assertTrue(result.updatedCombo)
        assertEquals(1, result.mergedTracks)
        assertEquals(1, result.mergedPlaylists)
        assertEquals(540, dst.getBestScore("canon_in_d"))
        assertEquals(TrackRank.S, dst.getBestRank("canon_in_d"))
        assertTrue(dst.isTrackCompleted("canon_in_d"))
        assertEquals(1.5f, dst.getPreferredStartSpeed("canon_in_d"), 0.0001f)
        assertEquals(1200, dst.getPlaylistBestScore("pl_mix"))
        assertEquals(TrackRank.A, dst.getPlaylistBestRank("pl_mix"))
        assertEquals(1.25f, dst.getPreferredStartSpeed("playlist_pl_mix"), 0.0001f)
        assertEquals(140, dst.getBestCombo())
        assertFalse(dst.isSoundEnabled())
        assertTrue(dst.isHapticsEnabled())
        assertFalse(dst.isHitSoundsEnabled())
        assertTrue(dst.isReduceMotion())
        assertTrue(dst.isDarkTheme())
        assertEquals(GameTheme.ALBUM_ADAPTIVE, dst.getGameTheme())
        assertEquals(PlaylistPlayOrder.SHUFFLE, dst.getPlaylistPlayOrder())
        assertEquals(350, dst.getAudioOffsetMs())
        assertEquals(-40, dst.getAudioOffsetMsForProfile("WIRED"))
        assertEquals(GripMode.FOUR_FINGER, dst.getGripMode())
        assertFalse(dst.isProMlAnalysisEnabled())
    }

    @Test
    fun mergeImportNeverDowngradesScoresRanksOrCombo() {
        val localBackend = InMemoryKeyValueBackend()
        val local = CommonScoreStore(localBackend)
        local.saveScoreIfBest("track_a", 500)
        local.saveRankIfBest("track_a", TrackRank.S)
        local.markTrackCompleted("track_a")
        local.saveScoreIfBest("track_b", 120)
        local.saveRankIfBest("track_b", TrackRank.C)
        local.setPreferredStartSpeed("track_a", 1.1f)
        local.savePlaylistScoreIfBest("pl_1", 800)
        local.savePlaylistRankIfBest("pl_1", TrackRank.S)
        local.saveComboIfBest(90)
        local.setSoundEnabled(false)

        val incomingBackend = InMemoryKeyValueBackend()
        val incoming = CommonScoreStore(incomingBackend)
        incoming.saveScoreIfBest("track_a", 200) // lower than local 500
        incoming.saveRankIfBest("track_a", TrackRank.B) // lower than local S
        incoming.saveScoreIfBest("track_b", 450) // higher than local 120
        incoming.saveRankIfBest("track_b", TrackRank.A) // higher than local C
        incoming.markTrackCompleted("track_b")
        incoming.saveScoreIfBest("track_c", 310) // brand new track
        incoming.saveRankIfBest("track_c", TrackRank.B)
        incoming.setPreferredStartSpeed("track_a", 1.4f) // must keep local 1.1f
        incoming.setPreferredStartSpeed("track_c", 1.3f) // missing locally -> import
        incoming.savePlaylistScoreIfBest("pl_1", 400) // lower than local 800
        incoming.savePlaylistRankIfBest("pl_1", TrackRank.B) // lower than local S
        incoming.savePlaylistScoreIfBest("pl_2", 650) // new playlist
        incoming.savePlaylistRankIfBest("pl_2", TrackRank.A)
        incoming.saveComboIfBest(40) // lower than local 90

        val backupJson = incoming.exportBackupJson()
        val res = local.importBackupJson(backupJson)

        assertTrue(res.ok)
        assertFalse(res.updatedCombo)
        assertEquals(2, res.mergedTracks) // track_b upgraded, track_c added
        assertEquals(1, res.mergedPlaylists) // pl_2 added

        assertEquals(500, local.getBestScore("track_a"))
        assertEquals(TrackRank.S, local.getBestRank("track_a"))
        assertTrue(local.isTrackCompleted("track_a"))
        assertEquals(1.1f, local.getPreferredStartSpeed("track_a"), 0.0001f)

        assertEquals(450, local.getBestScore("track_b"))
        assertEquals(TrackRank.A, local.getBestRank("track_b"))
        assertTrue(local.isTrackCompleted("track_b"))

        assertEquals(310, local.getBestScore("track_c"))
        assertEquals(TrackRank.B, local.getBestRank("track_c"))
        assertEquals(1.3f, local.getPreferredStartSpeed("track_c"), 0.0001f)

        assertEquals(800, local.getPlaylistBestScore("pl_1"))
        assertEquals(TrackRank.S, local.getPlaylistBestRank("pl_1"))
        assertEquals(650, local.getPlaylistBestScore("pl_2"))
        assertEquals(TrackRank.A, local.getPlaylistBestRank("pl_2"))
        assertEquals(90, local.getBestCombo())
        // Source never explicitly set sound_enabled, so local mute is preserved.
        assertFalse(local.isSoundEnabled())
    }

    @Test
    fun importBackupRejectsInvalidPayloadsWithoutMutatingStore() {
        val backend = InMemoryKeyValueBackend()
        val store = CommonScoreStore(backend)
        store.saveScoreIfBest("keep_me", 777)

        assertFalse(store.importBackupJson("").ok)
        assertFalse(store.importBackupJson("[]").ok)
        assertFalse(store.importBackupJson("{not json").ok)
        assertFalse(store.importBackupJson("""{"version":999,"bestScores":{"keep_me":9999}}""").ok)
        assertFalse(store.importBackupJson("""{"version":0,"bestScores":{"keep_me":9999}}""").ok)
        assertFalse(store.importBackupJson("""{"version":"1","bestScores":{"keep_me":9999}}""").ok)

        assertEquals(777, store.getBestScore("keep_me"))
    }

    @Test
    fun laneKeysValidationSwapAndPersistence() {
        val backend = InMemoryKeyValueBackend()
        val store = CommonScoreStore(backend)

        assertEquals(listOf("D", "F", "J", "K"), store.getLaneKeys())
        assertEquals(listOf("A", "S", "K", "L"), CommonScoreStore.normalizeLaneKeys(listOf("a", " s ", "k", "L")))
        assertEquals(listOf("D", "F", "J", "K"), CommonScoreStore.normalizeLaneKeys(listOf("A", "S", "K")))
        assertEquals(listOf("D", "F", "J", "K"), CommonScoreStore.normalizeLaneKeys(listOf("A", "A", "K", "L")))
        assertEquals(listOf("D", "F", "J", "K"), CommonScoreStore.normalizeLaneKeys(listOf("A", " ", "K", "L")))
        assertEquals(listOf("D", "F", "J", "K"), CommonScoreStore.normalizeLaneKeys(listOf("A", "F 1", "K", "L")))

        // Rebind fresh key
        val rebound = CommonScoreStore.rebindLaneKey(listOf("D", "F", "J", "K"), 0, "a")
        assertEquals(listOf("A", "F", "J", "K"), rebound)

        // Rebind to key already bound to another lane -> automatic swap
        val swapped = CommonScoreStore.rebindLaneKey(rebound, 1, "J")
        assertEquals(listOf("A", "J", "F", "K"), swapped)

        // Self-rebind and out-of-range lane are no-ops
        assertEquals(swapped, CommonScoreStore.rebindLaneKey(swapped, 1, "j"))
        assertEquals(swapped, CommonScoreStore.rebindLaneKey(swapped, 4, "Z"))
        assertEquals(swapped, CommonScoreStore.rebindLaneKey(swapped, 0, "   "))

        // Punctuation keys including comma survive JSON persistence round-trip
        val punctKeys = listOf("Z", "X", ",", "/")
        store.setLaneKeys(punctKeys)
        assertEquals(punctKeys, store.getLaneKeys())
        assertTrue(backend.contains("lane_keys"))

        // Invalid keys fall back to defaults when persisted
        store.setLaneKeys(listOf("Q", "Q", "E", "R"))
        assertEquals(CommonScoreStore.DEFAULT_LANE_KEYS, store.getLaneKeys())
    }

    @Test
    fun fullComboAndAllPerfectPersistenceIsMonotonic() {
        val backend = InMemoryKeyValueBackend()
        val store = CommonScoreStore(backend)

        assertFalse(store.isTrackFullCombo("t1"))
        assertFalse(store.isTrackAllPerfect("t1"))

        store.markTrackFullCombo("t1")
        assertTrue(store.isTrackFullCombo("t1"))
        assertFalse(store.isTrackAllPerfect("t1"))
        assertEquals(setOf("t1"), store.getFullComboTrackIds())
        assertTrue(store.getAllPerfectTrackIds().isEmpty())

        // AP automatically marks FC
        store.markTrackAllPerfect("t2")
        assertTrue(store.isTrackAllPerfect("t2"))
        assertTrue(store.isTrackFullCombo("t2"))
        assertEquals(setOf("t1", "t2"), store.getFullComboTrackIds())
        assertEquals(setOf("t2"), store.getAllPerfectTrackIds())
        assertEquals(true, backend.data["ap_t2"])
        assertEquals(true, backend.data["fc_t2"])
    }

    @Test
    fun backupRoundTripAndMergeIncludesWave4Fields() {
        val srcBackend = InMemoryKeyValueBackend()
        val src = CommonScoreStore(srcBackend)
        src.setPerspective25D(true)
        src.setSynthTimbreIndex(2)
        src.setLaneKeys(listOf("Z", "X", ".", "/"))
        src.markTrackFullCombo("track_fc")
        src.markTrackAllPerfect("track_ap")

        val json = src.exportBackupJson()

        val dstBackend = InMemoryKeyValueBackend()
        val dst = CommonScoreStore(dstBackend)
        dst.markTrackAllPerfect("track_keep_ap")
        dst.markTrackFullCombo("track_upgrade_ap")

        val res = dst.importBackupJson(json)
        assertTrue(res.ok)
        assertTrue(dst.isPerspective25D())
        assertEquals(2, dst.getSynthTimbreIndex())
        assertEquals(listOf("Z", "X", ".", "/"), dst.getLaneKeys())
        assertTrue(dst.isTrackFullCombo("track_fc"))
        assertFalse(dst.isTrackAllPerfect("track_fc"))
        assertTrue(dst.isTrackAllPerfect("track_ap"))
        assertTrue(dst.isTrackFullCombo("track_ap"))
        assertTrue(dst.isTrackAllPerfect("track_keep_ap"))
        assertTrue(dst.isTrackFullCombo("track_upgrade_ap"))

        // Incoming FC-only payload must never downgrade local AP
        val downgradeSrc = CommonScoreStore(InMemoryKeyValueBackend())
        downgradeSrc.markTrackFullCombo("track_keep_ap")
        downgradeSrc.markTrackAllPerfect("track_upgrade_ap")
        val mergeRes = dst.importBackupJson(downgradeSrc.exportBackupJson())
        assertTrue(mergeRes.ok)
        assertTrue(dst.isTrackAllPerfect("track_keep_ap"))
        assertTrue(dst.isTrackAllPerfect("track_upgrade_ap"))
        assertTrue(dst.isTrackFullCombo("track_upgrade_ap"))
    }

    @Test
    fun importBackupSupportsLegacyV1PayloadAndRejectsCorruptLaneKeys() {
        val backend = InMemoryKeyValueBackend()
        val store = CommonScoreStore(backend)
        store.setLaneKeys(listOf("A", "S", "K", "L"))
        store.setPerspective25D(true)
        store.setSynthTimbreIndex(3)
        store.markTrackAllPerfect("existing_ap")

        val v1Json = """
            {
              "version": 1,
              "exportedAtMs": 1700000000000,
              "bestCombo": 55,
              "bestScores": {"fur_elise": 250},
              "bestRanks": {"fur_elise": "A"},
              "completedTrackIds": ["fur_elise"],
              "settings": {
                "soundEnabled": false,
                "laneKeys": ["D", "D", "J", "K"]
              }
            }
        """.trimIndent()

        val res = store.importBackupJson(v1Json)
        assertTrue(res.ok)
        assertEquals(55, store.getBestCombo())
        assertEquals(250, store.getBestScore("fur_elise"))
        assertEquals(TrackRank.A, store.getBestRank("fur_elise"))
        assertTrue(store.isTrackCompleted("fur_elise"))
        assertFalse(store.isSoundEnabled())
        // Missing fields in v1 payload keep existing values untouched
        assertTrue(store.isPerspective25D())
        assertEquals(3, store.getSynthTimbreIndex())
        assertTrue(store.isTrackAllPerfect("existing_ap"))
        // Corrupt duplicate laneKeys in backup must not clobber local mapping
        assertEquals(listOf("A", "S", "K", "L"), store.getLaneKeys())
    }

    @Test
    fun importBackupRejectsOversizedPayloadAndHugeLaneKeyTokens() {
        val backend = InMemoryKeyValueBackend()
        val store = CommonScoreStore(backend)
        store.setLaneKeys(listOf("A", "S", "K", "L"))

        val oversized = " ".repeat(CommonScoreStore.MAX_BACKUP_CHARS + 10)
        val tooBigRes = store.importBackupJson(oversized)
        assertFalse(tooBigRes.ok)

        val hugeKeysJson = """{"version":1,"settings":{"laneKeys":["AAAAAAAAAAAAAAAAA","S","K","L"]}}"""
        val res = store.importBackupJson(hugeKeysJson)
        assertTrue(res.ok)
        assertEquals(listOf("A", "S", "K", "L"), store.getLaneKeys())
    }
}
