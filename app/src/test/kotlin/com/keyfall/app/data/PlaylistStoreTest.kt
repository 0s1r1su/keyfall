package com.keyfall.app.data

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.Track
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlaylistStoreTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private fun dummyCustomTrack(id: String, title: String): Track = Track(
        id = id,
        title = title,
        composer = "Test Artist",
        difficulty = Difficulty.MEDIUM,
        baseSpeed = 0.74f,
        maxSpeed = 1.50f,
        speedStepPerLap = 0.10f,
        notes = emptyList(),
        audioFilePath = "/tmp/$id.flac",
        durationSec = 12.0f,
        timedNotes = listOf(TimedBeatNote(timeSec = 0.5f, durationSec = 0f, lane = 1)),
    )

    @Test
    fun createLoadUpdateAndDeleteRoundTripsSpecialCharacters() {
        val file = tempFolder.newFile("playlists.json")
        val store = PlaylistStore(file)
        assertTrue(store.loadAll().isEmpty())

        val specialName = "Ночной \"Драйв\" \\ Mix #1\nТест"
        val created1 = store.create(specialName, listOf("t1", "t2", "t3"))
        val created2 = store.create("Второй плейлист", listOf("t3", "t1"))

        assertEquals(specialName, created1.name)
        assertEquals(listOf("t1", "t2", "t3"), created1.trackIds)

        // Fresh store instance reads persisted JSON from disk
        val reloaded = PlaylistStore(file).loadAll()
        assertEquals(2, reloaded.size)
        assertEquals(created1.id, reloaded[0].id)
        assertEquals(specialName, reloaded[0].name)
        assertEquals(listOf("t1", "t2", "t3"), reloaded[0].trackIds)
        assertEquals(created2.id, reloaded[1].id)

        // Reorder trackIds and rename
        store.update(created1.copy(name = "  Обновлённый  ", trackIds = listOf("t3", "t1", "t2")))
        val afterUpdate = PlaylistStore(file).loadAll()
        assertEquals("Обновлённый", afterUpdate[0].name)
        assertEquals(listOf("t3", "t1", "t2"), afterUpdate[0].trackIds)

        // Delete second playlist
        store.delete(created2.id)
        val afterDelete = PlaylistStore(file).loadAll()
        assertEquals(1, afterDelete.size)
        assertEquals(created1.id, afterDelete[0].id)
    }

    @Test
    fun pruneDeletedTracksRemovesDeletedIdsAndEmptyPlaylists() {
        val file = tempFolder.newFile("playlists_prune.json")
        val store = PlaylistStore(file)

        val plKeep = store.create("Keep", listOf("t1", "t2", "t3"))
        store.create("Becomes Empty", listOf("t2"))

        val pruned = store.pruneDeletedTracks(validTrackIds = setOf("t1", "t3"))
        assertEquals(1, pruned.size)
        assertEquals(plKeep.id, pruned[0].id)
        assertEquals(listOf("t1", "t3"), pruned[0].trackIds)

        // Persisted on disk
        val reloaded = PlaylistStore(file).loadAll()
        assertEquals(1, reloaded.size)
        assertEquals(listOf("t1", "t3"), reloaded[0].trackIds)
    }

    @Test
    fun resolveTracksPreservesPlaylistOrderAndSkipsMissingIds() {
        val file = tempFolder.newFile("playlists_resolve.json")
        val store = PlaylistStore(file)

        val t1 = dummyCustomTrack("t1", "Track One")
        val t2 = dummyCustomTrack("t2", "Track Two")
        val t3 = dummyCustomTrack("t3", "Track Three")

        val playlist = store.create("Sequence", listOf("t3", "missing_track", "t1", "t3"))
        val resolved = store.resolveTracks(playlist, listOf(t1, t2, t3))

        assertEquals(listOf("t3", "t1", "t3"), resolved.map { it.id })
        assertTrue(store.resolveTracks(playlist, emptyList()).isEmpty())
    }

    @Test
    fun completionAndSpeedPolicyEnforcesClampingAndUnlockRules() {
        assertEquals(1.0f, CompletionAndSpeedPolicy.clampStartSpeed(0.5f), 0.0001f)
        assertEquals(1.25f, CompletionAndSpeedPolicy.clampStartSpeed(1.25f), 0.0001f)
        assertEquals(1.5f, CompletionAndSpeedPolicy.clampStartSpeed(2.0f), 0.0001f)

        val completed = setOf("fur_elise", "custom_1")
        assertTrue(CompletionAndSpeedPolicy.isSpeedSelectionUnlocked("fur_elise", completed))
        assertFalse(CompletionAndSpeedPolicy.isSpeedSelectionUnlocked("megalovania", completed))

        assertFalse(CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(emptyList(), completed))
        assertFalse(
            CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
                listOf("fur_elise", "uncompleted"),
                completed,
            )
        )
        assertTrue(
            CompletionAndSpeedPolicy.isPlaylistSpeedSelectionUnlocked(
                listOf("fur_elise", "custom_1"),
                completed,
            )
        )
    }

    @Test
    fun loadOutcomeQuarantinesCorruptPayloadsAndPreservesBytes() {
        val corruptPayloads = listOf(
            "empty_obj" to "{}",
            "bad_key" to """{"bad": 1}""",
            "zero_version" to """{"version": 0, "playlists": []}""",
        )

        for ((caseName, payload) in corruptPayloads) {
            val dir = tempFolder.newFolder("playlist_corrupt_$caseName")
            val storageFile = File(dir, "playlists.json")
            val expectedBytes = payload.toByteArray(Charsets.UTF_8)
            storageFile.writeBytes(expectedBytes)

            val result = PlaylistStore(storageFile).loadOutcome()
            assertTrue("Expected LoadResult.Corrupted for $caseName, got $result", result is PlaylistStore.LoadResult.Corrupted)
            val backup = (result as PlaylistStore.LoadResult.Corrupted).backup

            assertTrue("Expected .corrupt- backup for $caseName", backup.name.startsWith("playlists.json.corrupt-"))
            assertTrue(backup.exists())
            assertFalse("Original corrupted playlists.json should be moved to backup for $caseName", storageFile.exists())
            assertArrayEquals("Backup bytes should match original payload for $caseName", expectedBytes, backup.readBytes())
        }
    }
}
