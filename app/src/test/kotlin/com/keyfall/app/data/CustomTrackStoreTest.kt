package com.keyfall.app.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CustomTrackStoreTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private fun sampleTrack(id: String, title: String = "Track $id"): StoredTrack = StoredTrack(
        id = id,
        title = title,
        composer = "Composer $id",
        difficulty = "MEDIUM",
        audioFilePath = "/tmp/$id.mp3",
        durationSec = 42.5f,
        beatmapVersion = 3,
        timedNotes = listOf(
            StoredBeatNote(
                timeSec = 1.25f,
                durationSec = 0.6f,
                lane = 2,
                holdPath = listOf(
                    StoredHoldNode(progress = 0f, lane = 2),
                    StoredHoldNode(progress = 1f, lane = 3),
                ),
                isChord = true,
                chordLane = 0,
                isAccompaniment = false,
            ),
            StoredBeatNote(
                timeSec = 2.0f,
                durationSec = 0f,
                lane = 1,
                isAccompaniment = true,
            ),
        ),
    )

    @Test
    fun corruptedIndex_isPreservedNotOverwritten() {
        val dir = tempFolder.newFolder("corrupt_case")
        val indexFile = File(dir, "tracks.json")
        val malformedPayload = """[{"id":"broken","timedNotes":[{"t":1.0, INVALID_JSON"""
        indexFile.writeText(malformedPayload, Charsets.UTF_8)

        val store = CustomTrackStore(dir)
        val result = store.load()
        assertTrue("Expected LoadResult.Corrupted, got $result", result is CustomTrackStore.LoadResult.Corrupted)
        val backup = (result as CustomTrackStore.LoadResult.Corrupted).backup

        assertTrue(backup.name.startsWith("tracks.json.corrupt-"))
        assertTrue(backup.exists())
        assertFalse("Original corrupted tracks.json should be moved to backup", indexFile.exists())
        assertEquals(malformedPayload, backup.readText(Charsets.UTF_8))

        // Attempting mutate while corrupted backup exists? Wait: once quarantined, indexFile no longer exists,
        // so test mutate() rejection directly when indexFile itself is corrupted before load() is called.
        val dir2 = tempFolder.newFolder("corrupt_mutate_case")
        val indexFile2 = File(dir2, "tracks.json")
        val badObjectPayload = """{"bad": 1}"""
        indexFile2.writeText(badObjectPayload, Charsets.UTF_8)
        val store2 = CustomTrackStore(dir2)

        try {
            store2.mutate { list ->
                list.add(sampleTrack("new_track"))
            }
            fail("Expected mutate() on corrupted index to throw IllegalStateException")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message?.contains("tracks.json.corrupt-") == true)
        }

        val backups = dir2.listFiles { _, name -> name.startsWith("tracks.json.corrupt-") } ?: emptyArray()
        assertEquals(1, backups.size)
        assertEquals(badObjectPayload, backups[0].readText(Charsets.UTF_8))
        assertFalse(indexFile2.exists())
    }

    @Test
    fun atomicWrite_survivesInterruptedWrite() {
        val dir = tempFolder.newFolder("atomic_case")
        val store = CustomTrackStore(dir)

        val initial = sampleTrack("track_initial", "Initial Track")
        store.mutate { list -> list.add(initial) }

        // Simulate a crashed prior atomic write leaving a truncated tracks.json.tmp behind
        val tmpFile = File(dir, "tracks.json.tmp")
        tmpFile.writeText("""{"version":2,"tracks":[{"id":"partial_crash""", Charsets.UTF_8)

        val loaded = store.load()
        assertTrue(loaded is CustomTrackStore.LoadResult.Ok)
        val entries = (loaded as CustomTrackStore.LoadResult.Ok).entries
        assertEquals(1, entries.size)
        assertEquals(initial, entries[0])

        val second = sampleTrack("track_second", "Second Track")
        val updated = store.mutate { list -> list.add(second) }
        assertEquals(2, updated.size)

        // Move replaces indexFile cleanly; leftover tmp should no longer remain
        assertFalse(tmpFile.exists())

        val reloaded = CustomTrackStore(dir).load() as CustomTrackStore.LoadResult.Ok
        assertEquals(listOf(initial, second), reloaded.entries)
    }

    @Test
    fun concurrentMutations() {
        val dir = tempFolder.newFolder("concurrent_case")
        val store = CustomTrackStore(dir)

        val startLatch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)

        val threads = (0 until 2).map { workerIdx ->
            Thread {
                try {
                    assertTrue(startLatch.await(5, TimeUnit.SECONDS))
                    for (op in 0 until 100) {
                        val id = "t_${workerIdx}_$op"
                        store.mutate { list ->
                            list.add(sampleTrack(id, "Title $id"))
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }

        threads.forEach { it.start() }
        startLatch.countDown()
        threads.forEach { it.join(30_000) }

        failure.get()?.let { throw AssertionError("Worker thread failed", it) }

        val loaded = store.load() as CustomTrackStore.LoadResult.Ok
        assertEquals(200, loaded.entries.size)
        assertEquals(200, loaded.entries.map { it.id }.toSet().size)
    }

    @Test
    fun legacyV11JsonArrayReadsCleanlyAndUpgradesOnWrite() {
        val dir = tempFolder.newFolder("legacy_v11")
        val indexFile = File(dir, "tracks.json")

        val legacyV11Json = """
            [
              {
                "id": "custom_abc12345",
                "title": "Legacy Song",
                "composer": "Old Artist",
                "difficulty": "HARD",
                "audioFilePath": "/data/user/0/com.keyfall.app/files/custom_tracks/custom_abc12345.mp3",
                "durationSec": 180.5,
                "beatmapVersion": 1,
                "timedNotes": [
                  {
                    "t": 0.5,
                    "d": 0.75,
                    "l": 1,
                    "hp": [{"p": 0.0, "l": 1}, {"p": 1.0, "l": 2}],
                    "c": true,
                    "cl": 3
                  },
                  {
                    "t": 1.5,
                    "d": 0.0,
                    "l": 0,
                    "acc": true
                  }
                ]
              }
            ]
        """.trimIndent()
        indexFile.writeText(legacyV11Json, Charsets.UTF_8)

        val store = CustomTrackStore(dir)
        val loadResult = store.load()
        assertTrue(loadResult is CustomTrackStore.LoadResult.Ok)
        val entries = (loadResult as CustomTrackStore.LoadResult.Ok).entries
        assertEquals(1, entries.size)

        val loadedTrack = entries[0]
        assertEquals("custom_abc12345", loadedTrack.id)
        assertEquals("Legacy Song", loadedTrack.title)
        assertEquals("Old Artist", loadedTrack.composer)
        assertEquals("HARD", loadedTrack.difficulty)
        assertEquals(1, loadedTrack.beatmapVersion)
        assertEquals(2, loadedTrack.timedNotes.size)

        val n0 = loadedTrack.timedNotes[0]
        assertEquals(0.5f, n0.timeSec, 0.0001f)
        assertEquals(0.75f, n0.durationSec, 0.0001f)
        assertEquals(1, n0.lane)
        assertEquals(2, n0.holdPath.size)
        assertEquals(0f, n0.holdPath[0].progress, 0.0001f)
        assertEquals(1, n0.holdPath[0].lane)
        assertEquals(1f, n0.holdPath[1].progress, 0.0001f)
        assertEquals(2, n0.holdPath[1].lane)
        assertTrue(n0.isChord)
        assertEquals(3, n0.chordLane)
        assertFalse(n0.isAccompaniment)

        val n1 = loadedTrack.timedNotes[1]
        assertTrue(n1.isAccompaniment)
        assertFalse(n1.isChord)

        // Subsequent mutate upgrades index on disk to v1.2 TrackIndexEnvelope
        store.mutate { list ->
            list[0] = list[0].copy(beatmapVersion = 3)
        }

        val rawWritten = indexFile.readText(Charsets.UTF_8)
        val rootObj = Json.parseToJsonElement(rawWritten).jsonObject
        assertEquals(CustomTrackStore.CURRENT_INDEX_VERSION, rootObj["version"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, rootObj["tracks"]!!.jsonArray.size)

        val reloaded = store.load() as CustomTrackStore.LoadResult.Ok
        assertEquals(1, reloaded.entries.size)
        assertEquals(3, reloaded.entries[0].beatmapVersion)
        assertEquals(loadedTrack.timedNotes, reloaded.entries[0].timedNotes)
    }

    @Test
    fun malformedEnvelopeVersion_isRejectedAndQuarantined() {
        val dir = tempFolder.newFolder("bad_version")
        val indexFile = File(dir, "tracks.json")
        indexFile.writeText("""{"version": 0, "tracks": []}""", Charsets.UTF_8)

        val result = CustomTrackStore(dir).load()
        assertTrue(result is CustomTrackStore.LoadResult.Corrupted)
        assertFalse(indexFile.exists())
        assertTrue((result as CustomTrackStore.LoadResult.Corrupted).backup.exists())
    }

    @Test
    fun envelopeWithEmptyTracks_roundTripsCleanly() {
        val dir = tempFolder.newFolder("empty_envelope")
        val store = CustomTrackStore(dir)
        store.mutate { it.clear() }

        val raw = File(dir, "tracks.json").readText(Charsets.UTF_8)
        val obj: JsonObject = Json.parseToJsonElement(raw).jsonObject
        assertTrue("tracks" in obj)

        val loaded = store.load()
        assertTrue(loaded is CustomTrackStore.LoadResult.Ok)
        assertTrue((loaded as CustomTrackStore.LoadResult.Ok).entries.isEmpty())
    }

    @Test
    fun edgeCases_emptyObjectNullAndStringVersionAreQuarantined() {
        val corruptPayloads = listOf(
            "empty_file" to "",
            "whitespace_only" to "   \n\t ",
            "empty_obj" to "{}",
            "json_null" to "null",
            "string_version" to """{"version": "2", "tracks": []}""",
        )

        for ((caseName, payload) in corruptPayloads) {
            val dir = tempFolder.newFolder("corrupt_$caseName")
            val indexFile = File(dir, "tracks.json")
            indexFile.writeText(payload, Charsets.UTF_8)

            val result = CustomTrackStore(dir).load()
            assertTrue("Expected LoadResult.Corrupted for $caseName, got $result", result is CustomTrackStore.LoadResult.Corrupted)
            val backup = (result as CustomTrackStore.LoadResult.Corrupted).backup
            assertTrue("Expected .corrupt- backup for $caseName", backup.name.startsWith("tracks.json.corrupt-"))
            assertTrue(backup.exists())
            assertFalse(indexFile.exists())
            assertEquals(payload, backup.readText(Charsets.UTF_8))
        }
    }

    @Test
    fun edgeCases_envelopeWithoutVersionAndLegacyEmptyArrayLoadAsOkEmpty() {
        val dirNoVersion = tempFolder.newFolder("no_version_empty")
        val indexNoVersion = File(dirNoVersion, "tracks.json")
        indexNoVersion.writeText("""{"tracks": []}""", Charsets.UTF_8)

        val noVersionResult = CustomTrackStore(dirNoVersion).load()
        assertTrue(noVersionResult is CustomTrackStore.LoadResult.Ok)
        assertTrue((noVersionResult as CustomTrackStore.LoadResult.Ok).entries.isEmpty())
        assertTrue(indexNoVersion.exists())

        val dirLegacyEmpty = tempFolder.newFolder("legacy_empty_array")
        val indexLegacyEmpty = File(dirLegacyEmpty, "tracks.json")
        indexLegacyEmpty.writeText("[]", Charsets.UTF_8)

        val legacyEmptyResult = CustomTrackStore(dirLegacyEmpty).load()
        assertTrue(legacyEmptyResult is CustomTrackStore.LoadResult.Ok)
        assertTrue((legacyEmptyResult as CustomTrackStore.LoadResult.Ok).entries.isEmpty())
        assertTrue(indexLegacyEmpty.exists())
    }
}
