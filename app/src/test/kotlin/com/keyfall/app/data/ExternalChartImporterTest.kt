package com.keyfall.app.data

import com.keyfall.app.game.Difficulty
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExternalChartImporterTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun parseOsu_tapsHoldsChordsAndKiaiGold() {
        val osu = """
            osu file format v14

            [General]
            AudioFilename: track.mp3
            Mode: 3

            [Metadata]
            Title: Fallback Title
            TitleUnicode: Звёздный путь
            Artist: Fallback Artist
            ArtistUnicode: Артист
            Version: 4K Hard

            [Difficulty]
            CircleSize:4
            OverallDifficulty:7.5

            [TimingPoints]
            0,500,4,2,0,100,1,0
            1000,500,4,2,0,100,1,1
            7000,500,4,2,0,100,1,0
            8000,250,4,2,0,100,1,0

            [HitObjects]
            64,192,200,1,0,0:0:0:0:
            192,192,1000,1,0,0:0:0:0:
            448,192,1006,1,0,0:0:0:0:
            320,192,1800,128,0,2600:0:0:0:
            64,192,2800,1,0,0:0:0:0:
            192,192,3500,1,0,0:0:0:0:
            448,192,6200,1,0,0:0:0:0:
            192,192,7500,128,0,8500:0:0:0:
            320,192,7504,1,0,0:0:0:0:
        """.trimIndent()

        val chart = ExternalChartImporter.parseOsu(osu)
        assertNotNull(chart)
        chart!!

        assertEquals(ExternalChartFormat.OSU_MANIA, chart.format)
        assertEquals("track.mp3", chart.audioFilename)
        assertEquals("Звёздный путь", chart.title)
        assertEquals("Артист", chart.artist)
        assertEquals("4K Hard", chart.version)
        assertEquals(4, chart.keyCount)
        assertEquals(7.5f, chart.overallDifficulty, 0.001f)
        // 0..8000 ms at 120 BPM dominates over 8000..8500 ms at 240 BPM
        assertEquals(120f, chart.primaryBpm, 0.1f)
        assertEquals(1, chart.kiaiIntervals.size)
        assertEquals(1.0f, chart.kiaiIntervals[0].startSec, 0.001f)
        assertEquals(7.0f, chart.kiaiIntervals[0].endSec, 0.001f)

        // Note 0: tap at 0.2s lane 0 (outside kiai)
        assertEquals(0.2f, chart.notes[0].timeSec, 0.001f)
        assertEquals(0, chart.notes[0].lane)
        assertFalse(chart.notes[0].isLong)
        assertFalse(chart.notes[0].isGold)

        // Note 1: chord grouped within 6ms (<= 8ms) -> lane 1 + chordLane 3, first note in kiai -> gold
        val chord = chart.notes[1]
        assertEquals(1.0f, chord.timeSec, 0.001f)
        assertTrue(chord.isChord)
        assertEquals(1, chord.lane)
        assertEquals(3, chord.chordLane)
        assertTrue(chord.isGold)

        // Note 2: LN hold 1.8s..2.6s -> duration 0.8s on lane 2
        val hold = chart.notes[2]
        assertEquals(1.8f, hold.timeSec, 0.001f)
        assertEquals(2, hold.lane)
        assertTrue(hold.isLong)
        assertEquals(0.8f, hold.durationSec, 0.001f)
        assertFalse(hold.isGold)

        // Note 3 (2.8s) is only 1.8s after gold at 1.0s -> must NOT be gold
        assertFalse(chart.notes[3].isGold)
        // Note 4 (3.5s) is 2.5s after gold at 1.0s -> gold!
        assertTrue(chart.notes[4].isGold)
        // Note 5 (6.2s) is 2.7s after gold at 3.5s -> gold!
        assertTrue(chart.notes[5].isGold)

        // Mixed hold + tap within 4ms at 7.5s: both emitted separately so neither is dropped
        val mixedHold = chart.notes[6]
        val mixedTap = chart.notes[7]
        assertEquals(7.5f, mixedHold.timeSec, 0.001f)
        assertTrue(mixedHold.isLong)
        assertFalse(mixedHold.isChord)
        assertFalse(mixedHold.isAccompaniment)
        assertEquals(7.5f, mixedTap.timeSec, 0.001f)
        assertFalse(mixedTap.isLong)
        assertTrue(mixedTap.isAccompaniment)

        // Verify strict >= 2.2s spacing between all gold notes
        val goldTimes = chart.notes.filter { it.isGold }.map { it.timeSec }
        assertEquals(listOf(1.0f, 3.5f, 6.2f), goldTimes)
        for (i in 1 until goldTimes.size) {
            assertTrue(goldTimes[i] - goldTimes[i - 1] >= 2.2f)
        }
    }

    @Test
    fun parseOsu_autoMapsNon4KToFourLanes() {
        val osu7k = """
            [General]
            AudioFilename: seven.ogg
            Mode: 3
            [Difficulty]
            CircleSize: 7
            [TimingPoints]
            0,400,4,2,0,100,1,0
            [HitObjects]
            36,192,500,1,0,0:0:0:0:
            182,192,1000,1,0,0:0:0:0:
            329,192,1500,1,0,0:0:0:0:
            475,192,2000,1,0,0:0:0:0:
            511,192,2500,1,0,0:0:0:0:
        """.trimIndent()

        val chart = ExternalChartImporter.parseOsu(osu7k)
        assertNotNull(chart)
        chart!!
        assertEquals(7, chart.keyCount)
        assertEquals(listOf(0, 1, 2, 3, 3), chart.notes.map { it.lane })
        assertEquals(150f, chart.primaryBpm, 0.1f)
    }

    @Test
    fun pickBestChartForDifficulty_matchesDensityAndVersionName() {
        val easy = buildFakeOsuChart("Easy", nps = 1.5f)
        val normal = buildFakeOsuChart("Normal", nps = 3.1f)
        val hard = buildFakeOsuChart("Hard", nps = 5.2f)
        val insane = buildFakeOsuChart("Insane", nps = 8.4f)
        val charts = listOf(insane, easy, hard, normal)

        assertEquals(easy, ExternalChartImporter.pickBestChartForDifficulty(charts, Difficulty.EASY))
        assertEquals(normal, ExternalChartImporter.pickBestChartForDifficulty(charts, Difficulty.MEDIUM))
        assertEquals(hard, ExternalChartImporter.pickBestChartForDifficulty(charts, Difficulty.HARD))
        assertEquals(insane, ExternalChartImporter.pickBestChartForDifficulty(charts, Difficulty.EXPERT))

        // Density-only fallback when version names are opaque
        val a = buildFakeOsuChart("Alpha", nps = 1.4f)
        val b = buildFakeOsuChart("Beta", nps = 3.4f)
        val c = buildFakeOsuChart("Gamma", nps = 6.9f)
        assertEquals(a, ExternalChartImporter.pickBestChartForDifficulty(listOf(a, b, c), Difficulty.EASY))
        assertEquals(b, ExternalChartImporter.pickBestChartForDifficulty(listOf(a, b, c), Difficulty.MEDIUM))
        assertEquals(c, ExternalChartImporter.pickBestChartForDifficulty(listOf(a, b, c), Difficulty.EXPERT))
    }

    @Test
    fun parseSm_withBpmChangeOffsetHoldsChordsAndMines() {
        val sm = """
            // Sample StepMania simfile
            #TITLE:Tempo Shift;
            #ARTIST:DJ Step;
            #MUSIC:shift.ogg;
            #OFFSET:-0.500;
            #BPMS:0.000=120.000,4.000=60.000;
            #NOTES:
                 dance-double:
                 ignored:
                 Hard:
                 10:
                 0,0,0,0,0:
            00000000
            ;
            #NOTES:
                 dance-single:
                 Main Chart:
                 Medium:
                 6:
                 0,0,0,0,0:
            1001
            0M00
            2000
            0000
            ,
            3040
            0000
            0030
            0100
            ;
        """.trimIndent()

        val charts = ExternalChartImporter.parseSm(sm)
        assertEquals(1, charts.size)
        val chart = charts.first()

        assertEquals(ExternalChartFormat.STEPMANIA_SM, chart.format)
        assertEquals("Tempo Shift", chart.title)
        assertEquals("DJ Step", chart.artist)
        assertEquals("shift.ogg", chart.audioFilename)
        assertEquals("Medium", chart.version)
        assertEquals(6f, chart.overallDifficulty, 0.001f)
        // Beat 0..4 @ 120 BPM = 2s, Beat 4..7 @ 60 BPM = 3s -> 60 BPM dominates
        assertEquals(60f, chart.primaryBpm, 0.1f)

        // Expected timeline with #OFFSET:-0.500 (beat 0 = 0.5s):
        // Measure 0 (4 rows, beats 0,1,2,3 @ 120 BPM -> 0.5, 1.0, 1.5, 2.0s):
        //   row 0 (beat 0, t=0.5s): jump 0+3 -> chord
        //   row 1 (beat 1, t=1.0s): mine 'M' -> ignored!
        //   row 2 (beat 2, t=1.5s): hold start '2' lane 0
        // Measure 1 (4 rows, beats 4,5,6,7 @ 60 BPM -> 2.5, 3.5, 4.5, 5.5s):
        //   row 0 (beat 4, t=2.5s): hold end '3' lane 0 (duration 1.0s) + roll start '4' lane 2
        //   row 2 (beat 6, t=4.5s): roll end '3' lane 2 (duration 2.0s)
        //   row 3 (beat 7, t=5.5s): tap '1' lane 1
        assertEquals(4, chart.notes.size)

        val jump = chart.notes[0]
        assertEquals(0.5f, jump.timeSec, 0.001f)
        assertTrue(jump.isChord)
        assertEquals(0, jump.lane)
        assertEquals(3, jump.chordLane)

        val hold = chart.notes[1]
        assertEquals(1.5f, hold.timeSec, 0.001f)
        assertEquals(0, hold.lane)
        assertTrue(hold.isLong)
        assertEquals(1.0f, hold.durationSec, 0.001f)

        val roll = chart.notes[2]
        assertEquals(2.5f, roll.timeSec, 0.001f)
        assertEquals(2, roll.lane)
        assertTrue(roll.isLong)
        assertEquals(2.0f, roll.durationSec, 0.001f)

        val tap = chart.notes[3]
        assertEquals(5.5f, tap.timeSec, 0.001f)
        assertEquals(1, tap.lane)
        assertFalse(tap.isLong)
        assertFalse(tap.isChord)
    }

    @Test
    fun parseSsc_respectsPerChartOverrides() {
        val ssc = """
            #TITLE:SSC Track;
            #ARTIST:Author;
            #MUSIC:song.flac;
            #OFFSET:0.0;
            #BPMS:0.0=120.0;
            #NOTEDATA:;
            #STEPSTYPE:dance-single;
            #DIFFICULTY:Challenge;
            #METER:12;
            #OFFSET:-1.0;
            #BPMS:0.0=240.0;
            #NOTES:
            1000
            0100
            0010
            0001
            ;
        """.trimIndent()

        val charts = ExternalChartImporter.parseSsc(ssc)
        assertEquals(1, charts.size)
        val chart = charts[0]
        assertEquals(ExternalChartFormat.STEPMANIA_SSC, chart.format)
        assertEquals("Challenge", chart.version)
        assertEquals(240f, chart.primaryBpm, 0.1f)
        assertEquals(listOf(1.0f, 1.25f, 1.5f, 1.75f), chart.notes.map { it.timeSec })
    }

    @Test
    fun corruptAndEmptyInputs_handledSafely() {
        assertNull(ExternalChartImporter.parseOsu(""))
        assertNull(ExternalChartImporter.parseOsu("not an osu file"))
        assertNull(ExternalChartImporter.parseOsu("[Metadata]\nTitle:No Objects\n"))
        assertNull(
            ExternalChartImporter.parseOsu(
                """
                [TimingPoints]
                bad,line,here
                [HitObjects]
                abc,def,ghi,jkl,mno
                64,192,-500,1,0,0:0:0:0:
                """.trimIndent()
            )
        )
        assertTrue(ExternalChartImporter.parseSm("").isEmpty())
        assertTrue(ExternalChartImporter.parseSm("#TITLE:Broken no semicolon").isEmpty())
        assertTrue(ExternalChartImporter.parseSsc("random garbage").isEmpty())
        assertTrue(ExternalChartImporter.parseChart("notes.txt", "hello").isEmpty())
        assertNull(ExternalChartImporter.pickBestChartForDifficulty(emptyList(), Difficulty.HARD))

        assertTrue(ExternalChartImporter.isZipSignature(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14)))
        assertFalse(ExternalChartImporter.isZipSignature(byteArrayOf(0x49, 0x44, 0x33, 0x04)))
    }

    @Test
    fun extractOszArchive_selectsReferencedAudioAndBlocksZipSlip() {
        val validZip = File(tempFolder.root, "pack.osz")
        val extractDir = tempFolder.newFolder("extract_valid")
        val osuText = """
            [General]
            AudioFilename: song.mp3
            [Metadata]
            Title: Zip Song
            Artist: Zip Artist
            Version: Normal
            [Difficulty]
            CircleSize: 4
            [TimingPoints]
            0,500,4,2,0,100,1,0
            [HitObjects]
            64,192,500,1,0,0:0:0:0:
            192,192,1000,1,0,0:0:0:0:
        """.trimIndent()

        ZipOutputStream(FileOutputStream(validZip)).use { zos ->
            zos.putNextEntry(ZipEntry("hitsound.wav"))
            zos.write(ByteArray(16) { 1 })
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("song.mp3"))
            zos.write(ByteArray(64) { 2 })
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("chart.osu"))
            zos.write(osuText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        val bundle = CustomTrackRepository.extractOszArchive(validZip, extractDir)
        assertEquals("song.mp3", bundle.audioFile.name)
        assertEquals("mp3", bundle.audioExtension)
        assertEquals(1, bundle.parsedCharts.size)
        assertEquals("Zip Song", bundle.parsedCharts[0].title)

        // Zip Slip attempt must fail loudly
        val evilZip = File(tempFolder.root, "evil.osz")
        val evilExtractDir = tempFolder.newFolder("extract_evil")
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("../../escape.osu"))
            zos.write("malicious".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        try {
            CustomTrackRepository.extractOszArchive(evilZip, evilExtractDir)
            fail("Expected IllegalArgumentException for Zip Slip entry")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("Zip Slip") == true)
        }

        // Size & entry count limits must be enforced
        val limitExtractDir = tempFolder.newFolder("extract_limit")
        try {
            CustomTrackRepository.extractOszArchive(validZip, limitExtractDir, maxEntries = 2)
            fail("Expected IllegalArgumentException when archive exceeds maxEntries")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("слишком много файлов") == true)
        }
        val sizeExtractDir = tempFolder.newFolder("extract_size")
        try {
            CustomTrackRepository.extractOszArchive(validZip, sizeExtractDir, maxTotalBytes = 32L)
            fail("Expected IllegalArgumentException when archive exceeds maxTotalBytes")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("допустимый размер") == true)
        }

        // Invalid .osu inside .osz yields empty parsedCharts so importFromUri falls back to auto-synthesis
        val fallbackZip = File(tempFolder.root, "audio_only_bad_chart.osz")
        val fallbackExtractDir = tempFolder.newFolder("extract_fallback")
        ZipOutputStream(FileOutputStream(fallbackZip)).use { zos ->
            zos.putNextEntry(ZipEntry("music.ogg"))
            zos.write(ByteArray(32) { 7 })
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("broken.osu"))
            zos.write("corrupt chart data".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val fallbackBundle = CustomTrackRepository.extractOszArchive(fallbackZip, fallbackExtractDir)
        assertEquals("music.ogg", fallbackBundle.audioFile.name)
        assertTrue(fallbackBundle.parsedCharts.isEmpty())
        assertTrue(fallbackBundle.coverImageFile == null)

        // Cover image inside .osz must be extracted as coverImageFile (ignoring non-image junk)
        val coverZip = File(tempFolder.root, "with_cover.osz")
        val coverExtractDir = tempFolder.newFolder("extract_cover")
        ZipOutputStream(FileOutputStream(coverZip)).use { zos ->
            zos.putNextEntry(ZipEntry("audio.mp3"))
            zos.write(ByteArray(32) { 1 })
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("small.png"))
            zos.write(ByteArray(24) { 2 })
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("bg.jpg"))
            zos.write(ByteArray(128) { 3 })
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("readme.txt"))
            zos.write("ignore me".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        val coverBundle = CustomTrackRepository.extractOszArchive(coverZip, coverExtractDir)
        assertEquals("audio.mp3", coverBundle.audioFile.name)
        assertEquals("bg.jpg", coverBundle.coverImageFile?.name)
    }

    @Test
    fun parseOsu_standardModeSlidersSpinnersAndStreamFlow() {
        val osuStd = """
            osu file format v14
            [General]
            AudioFilename: std.mp3
            Mode: 0
            [Metadata]
            Title: Standard Stream
            Artist: Mapper
            Version: Insane
            [Difficulty]
            CircleSize: 4
            SliderMultiplier: 1.4
            [TimingPoints]
            0,500,4,2,0,100,1,0
            1000,-50,4,2,0,100,0,0
            [HitObjects]
            100,192,500,1,0,0:0:0:0:
            102,192,625,1,0,0:0:0:0:
            104,192,750,1,0,0:0:0:0:
            106,192,875,1,0,0:0:0:0:
            256,192,1500,2,0,L|350:192,1,280
            256,192,3000,12,0,5000
        """.trimIndent()

        val chart = ExternalChartImporter.parseOsu(osuStd)!!
        assertEquals(0, chart.osuMode)
        // Spinner at 3000ms must be ignored -> 4 stream notes + 1 slider = 5
        assertEquals(5, chart.notes.size)
        // Rapid same-X stream notes must flow across lanes instead of piling on lane 0
        val streamLanes = chart.notes.take(4).map { it.lane }
        assertTrue("Expected stream notes to distribute across lanes, got $streamLanes", streamLanes.toSet().size >= 2)
        for (i in 1 until streamLanes.size) {
            assertTrue("Adjacent rapid stream notes should not share lane: $streamLanes", streamLanes[i] != streamLanes[i - 1])
        }
        // Slider at 1500ms with SV=2.0 (beatLength=-50), mult=1.4, len=280, beat=0.5s -> 0.5s hold
        val slider = chart.notes[4]
        assertTrue(slider.isLong)
        assertEquals(0.5f, slider.durationSec, 0.02f)
    }

    @Test
    fun sanitizeForKeyfall_eliminatesVisualOverlapsAcrossAllDifficulties() {
        val denseRaw = ArrayList<com.keyfall.app.audio.TimedBeatNote>()
        // Create heavy chordjacks + overlapping holds + taps inside holds
        for (i in 0 until 60) {
            val t = 0.5f + i * 0.09f
            denseRaw.add(com.keyfall.app.audio.TimedBeatNote(timeSec = t, durationSec = 0f, lane = i % 4, isChord = (i % 2 == 0), chordLane = (i + 2) % 4))
            if (i % 10 == 0) {
                denseRaw.add(com.keyfall.app.audio.TimedBeatNote(timeSec = t + 0.04f, durationSec = 0.9f, lane = (i + 1) % 4))
            }
        }
        assertTrue(ExternalChartImporter.hasVisualOverlaps(denseRaw, Difficulty.MEDIUM))
        assertTrue(ExternalChartImporter.hasVisualOverlaps(denseRaw, Difficulty.EXPERT))

        for (diff in listOf(Difficulty.EASY, Difficulty.MEDIUM, Difficulty.HARD, Difficulty.EXPERT)) {
            val clean = ExternalChartImporter.sanitizeForKeyfall(denseRaw, diff)
            assertTrue("Expected non-empty chart for $diff", clean.isNotEmpty())
            assertFalse("Expected zero visual overlaps for $diff", ExternalChartImporter.hasVisualOverlaps(clean, diff))
        }
    }

    @Test
    fun mapChartsToDifficulties_sanitizesHighDensityChartForMediumAndExpert() {
        val highDensityOsu = buildString {
            appendLine("[General]")
            appendLine("AudioFilename: fast.mp3")
            appendLine("Mode: 3")
            appendLine("[Metadata]")
            appendLine("Title: Speed Test")
            appendLine("Artist: Test")
            appendLine("Version: Expert")
            appendLine("[Difficulty]")
            appendLine("CircleSize: 4")
            appendLine("[TimingPoints]")
            appendLine("0,333.3,4,2,0,100,1,0")
            appendLine("[HitObjects]")
            for (i in 0 until 120) {
                val ms = 500 + i * 85
                val lane = i % 4
                val x = lane * 128 + 64
                appendLine("$x,192,$ms,1,0,0:0:0:0:")
                if (i % 2 == 0) {
                    val x2 = ((lane + 2) % 4) * 128 + 64
                    appendLine("$x2,192,$ms,1,0,0:0:0:0:")
                }
            }
        }
        val parsed = ExternalChartImporter.parseOsu(highDensityOsu)!!
        val mapped = ExternalChartImporter.mapChartsToDifficulties(listOf(parsed), Difficulty.MEDIUM)
        val medium = mapped[Difficulty.MEDIUM]!!
        val expert = mapped[Difficulty.EXPERT]!!

        assertFalse("MEDIUM must have zero visual overlaps", ExternalChartImporter.hasVisualOverlaps(medium.notes, Difficulty.MEDIUM))
        assertFalse("EXPERT must have zero visual overlaps", ExternalChartImporter.hasVisualOverlaps(expert.notes, Difficulty.EXPERT))
        assertTrue("MEDIUM should be calmer than EXPERT (${medium.noteDensityNps} vs ${expert.noteDensityNps})", medium.noteDensityNps < expert.noteDensityNps)
    }

    private fun buildFakeOsuChart(version: String, nps: Float): ParsedExternalChart =
        ParsedExternalChart(
            format = ExternalChartFormat.OSU_MANIA,
            title = "Test",
            artist = "Artist",
            version = version,
            audioFilename = "song.mp3",
            primaryBpm = 120f,
            keyCount = 4,
            overallDifficulty = 5f,
            durationSec = 10f,
            notes = emptyList(),
            noteCount = (nps * 10f).toInt(),
            noteDensityNps = nps,
        )
}
