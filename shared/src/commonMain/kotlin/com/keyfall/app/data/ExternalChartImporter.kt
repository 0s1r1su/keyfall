package com.keyfall.app.data

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

enum class ExternalChartFormat {
    OSU_MANIA,
    STEPMANIA_SM,
    STEPMANIA_SSC,
}

data class KiaiInterval(
    val startSec: Float,
    val endSec: Float,
)

data class ParsedExternalChart(
    val format: ExternalChartFormat,
    val title: String,
    val artist: String,
    val version: String,
    val audioFilename: String,
    val primaryBpm: Float,
    val keyCount: Int,
    val overallDifficulty: Float,
    val durationSec: Float,
    val notes: List<TimedBeatNote>,
    val noteCount: Int,
    val noteDensityNps: Float,
    val kiaiIntervals: List<KiaiInterval> = emptyList(),
    val osuMode: Int = 3,
)

/**
 * Pure-Kotlin multiplatform parser for external 4K rhythm charts:
 * - `.osu` (osu!mania 4K + automatic x->4K mapping for any key count / mode)
 * - `.sm` / `.ssc` (StepMania `dance-single` 4-panel charts with piecewise-linear BPM changes)
 */
object ExternalChartImporter {

    const val LANE_COUNT = 4
    const val CHORD_GROUP_TOLERANCE_SEC = 0.008f
    const val MIN_HOLD_DURATION_SEC = 0.38f
    const val MAX_HOLD_DURATION_SEC = 15.0f
    const val GOLD_MIN_SPACING_SEC = 2.2f
    private const val DEFAULT_BPM = 120f
    private const val DEFAULT_SLIDER_MULTIPLIER = 1.4
    private const val MAX_NOTES_PER_CHART = 50_000
    private const val MIN_VALID_BPM = 20.0
    private const val MAX_VALID_BPM = 1000.0
    private const val MAX_VALID_TIME_SEC = 3600.0
    private const val TAP_VISUAL_CLEAR_PAD_SEC = 0.025f
    private const val HOLD_VISUAL_CLEAR_PAD_SEC = 0.025f

    private data class RawExternalNote(
        val timeSec: Float,
        val durationSec: Float,
        val lane: Int,
        val xPos: Double = 0.0,
    ) {
        val isLong: Boolean get() = durationSec >= MIN_HOLD_DURATION_SEC
    }

    private data class OsuTimingPoint(
        val timeSec: Double,
        val beatLengthMs: Double,
        val uninherited: Boolean,
        val effects: Int,
    ) {
        val isKiai: Boolean get() = (effects and 1) != 0
    }

    private data class BpmSegment(
        val beat: Double,
        val bpm: Double,
    )

    fun isZipSignature(header: ByteArray, length: Int = header.size): Boolean =
        length >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()

    fun parseChart(fileName: String, content: String): List<ParsedExternalChart> {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".osu") -> listOfNotNull(parseOsu(content))
            lower.endsWith(".ssc") -> parseSsc(content)
            lower.endsWith(".sm") -> parseSm(content)
            else -> emptyList()
        }
    }

    /**
     * Parses an `.osu` beatmap file into a 4-lane [ParsedExternalChart], or returns `null`
     * if the file is malformed or contains no playable hit objects.
     */
    fun parseOsu(content: String): ParsedExternalChart? {
        if (content.isBlank()) return null

        val cleaned = stripBom(content)
        var currentSection = ""
        var sawHitObjectsSection = false

        var audioFilename = ""
        var title = ""
        var titleUnicode = ""
        var artist = ""
        var artistUnicode = ""
        var version = ""
        var osuMode = 3
        var circleSize = 4f
        var overallDifficulty = 5f
        var sliderMultiplier = DEFAULT_SLIDER_MULTIPLIER

        val timingPoints = ArrayList<OsuTimingPoint>()
        val rawHitLines = ArrayList<String>()

        for (rawLine in cleaned.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("//")) continue

            if (line.startsWith("[") && line.endsWith("]") && line.length > 2) {
                currentSection = line.substring(1, line.length - 1).trim()
                if (currentSection.equals("HitObjects", ignoreCase = true)) {
                    sawHitObjectsSection = true
                }
                continue
            }

            when {
                currentSection.equals("General", ignoreCase = true) -> {
                    val kv = splitKeyValue(line) ?: continue
                    when (kv.first.lowercase()) {
                        "audiofilename" -> audioFilename = kv.second
                        "mode" -> kv.second.toIntOrNull()?.takeIf { it in 0..3 }?.let { osuMode = it }
                    }
                }
                currentSection.equals("Metadata", ignoreCase = true) -> {
                    val kv = splitKeyValue(line) ?: continue
                    when (kv.first.lowercase()) {
                        "title" -> title = kv.second
                        "titleunicode" -> titleUnicode = kv.second
                        "artist" -> artist = kv.second
                        "artistunicode" -> artistUnicode = kv.second
                        "version" -> version = kv.second
                    }
                }
                currentSection.equals("Difficulty", ignoreCase = true) -> {
                    val kv = splitKeyValue(line) ?: continue
                    when (kv.first.lowercase()) {
                        "circlesize" -> kv.second.toFloatOrNull()?.takeIf { it.isFinite() && it >= 1f }?.let {
                            circleSize = it
                        }
                        "overalldifficulty" -> kv.second.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }?.let {
                            overallDifficulty = it
                        }
                        "slidermultiplier" -> kv.second.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.1 }?.let {
                            sliderMultiplier = it.coerceIn(0.4, 3.6)
                        }
                    }
                }
                currentSection.equals("TimingPoints", ignoreCase = true) -> {
                    parseOsuTimingPoint(line)?.let(timingPoints::add)
                }
                currentSection.equals("HitObjects", ignoreCase = true) -> {
                    if (rawHitLines.size < MAX_NOTES_PER_CHART) {
                        rawHitLines.add(line)
                    }
                }
            }
        }

        if (!sawHitObjectsSection || rawHitLines.isEmpty()) return null

        val sortedTiming = timingPoints.sortedBy { it.timeSec }
        val rawNotes = ArrayList<RawExternalNote>(rawHitLines.size)
        for (line in rawHitLines) {
            parseOsuHitObject(
                line = line,
                osuMode = osuMode,
                sliderMultiplier = sliderMultiplier,
                sortedTiming = sortedTiming,
            )?.let(rawNotes::add)
        }
        if (rawNotes.isEmpty()) return null

        val sortedRawInitial = rawNotes.sortedWith(compareBy<RawExternalNote> { it.timeSec }.thenBy { it.lane })
        val sortedRaw = if (osuMode != 3) {
            applyStandardStreamFlow(sortedRawInitial)
        } else {
            sortedRawInitial
        }
        val lastNoteEndSec = sortedRaw.maxOf { it.timeSec + it.durationSec }

        val kiaiIntervals = extractOsuKiaiIntervals(sortedTiming, lastNoteEndSec)
        val primaryBpm = computeOsuPrimaryBpm(sortedTiming, lastNoteEndSec)

        val grouped = groupIntoPlayableNotes(sortedRaw)
        if (grouped.isEmpty()) return null

        val withGold = applyKiaiGoldNotes(grouped, kiaiIntervals)
        val resolvedTitle = titleUnicode.ifBlank { title }
        val resolvedArtist = artistUnicode.ifBlank { artist }
        val keyCount = circleSize.roundToInt().coerceIn(1, 18)

        return buildChart(
            format = ExternalChartFormat.OSU_MANIA,
            title = resolvedTitle,
            artist = resolvedArtist,
            version = version,
            audioFilename = audioFilename,
            primaryBpm = primaryBpm,
            keyCount = keyCount,
            overallDifficulty = overallDifficulty,
            notes = withGold,
            kiaiIntervals = kiaiIntervals,
            osuMode = osuMode,
        )
    }

    /**
     * Parses a StepMania `.sm` file and returns all valid `dance-single` (4-panel) charts.
     */
    fun parseSm(content: String): List<ParsedExternalChart> {
        if (content.isBlank()) return emptyList()
        val tags = parseStepManiaTags(stripStepManiaComments(stripBom(content)))
        if (tags.isEmpty()) return emptyList()

        val title = firstNonBlankTag(tags, "TITLE", "TITLETRANSLIT")
        val artist = firstNonBlankTag(tags, "ARTIST", "ARTISTTRANSLIT")
        val music = firstNonBlankTag(tags, "MUSIC")
        val offsetSec = firstTagValue(tags, "OFFSET")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        val bpmSegments = parseStepManiaBpms(firstTagValue(tags, "BPMS"))

        val charts = ArrayList<ParsedExternalChart>()
        for ((name, rawValue) in tags) {
            if (!name.equals("NOTES", ignoreCase = true)) continue
            val parts = splitUnescapedColons(rawValue, maxParts = 6)
            if (parts.size < 6) continue

            val stepsType = parts[0].trim()
            if (!stepsType.equals("dance-single", ignoreCase = true)) continue

            val description = unescapeStepManiaValue(parts[1].trim())
            val difficultyName = parts[2].trim()
            val meter = parts[3].trim().toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f } ?: 0f
            val noteData = parts[5]

            val version = difficultyName.ifBlank { description }
            parseStepManiaNoteData(
                format = ExternalChartFormat.STEPMANIA_SM,
                title = title,
                artist = artist,
                version = version,
                audioFilename = music,
                meter = meter,
                offsetSec = offsetSec,
                bpmSegments = bpmSegments,
                noteData = noteData,
            )?.let(charts::add)
        }
        return charts
    }

    /**
     * Parses a StepMania `.ssc` file and returns all valid `dance-single` (4-panel) charts,
     * honoring per-chart `#NOTEDATA` overrides for `#OFFSET` and `#BPMS`.
     */
    fun parseSsc(content: String): List<ParsedExternalChart> {
        if (content.isBlank()) return emptyList()
        val tags = parseStepManiaTags(stripStepManiaComments(stripBom(content)))
        if (tags.isEmpty()) return emptyList()

        val globalTitle = firstNonBlankTag(tags, "TITLE", "TITLETRANSLIT")
        val globalArtist = firstNonBlankTag(tags, "ARTIST", "ARTISTTRANSLIT")
        val globalMusic = firstNonBlankTag(tags, "MUSIC")
        val globalOffsetSec = firstTagValue(tags, "OFFSET")?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        val globalBpms = parseStepManiaBpms(firstTagValue(tags, "BPMS"))

        val charts = ArrayList<ParsedExternalChart>()
        var inChart = false
        var stepsType = ""
        var difficultyName = ""
        var chartName = ""
        var description = ""
        var meter = 0f
        var chartOffsetSec: Double? = null
        var chartBpmsRaw: String? = null
        var chartMusic: String? = null

        fun resetChartBlock() {
            stepsType = ""
            difficultyName = ""
            chartName = ""
            description = ""
            meter = 0f
            chartOffsetSec = null
            chartBpmsRaw = null
            chartMusic = null
        }

        for ((rawName, rawValue) in tags) {
            val tag = rawName.uppercase()
            if (tag == "NOTEDATA") {
                inChart = true
                resetChartBlock()
                continue
            }
            if (!inChart) continue

            val trimmed = rawValue.trim()
            when (tag) {
                "STEPSTYPE" -> stepsType = trimmed
                "DIFFICULTY" -> difficultyName = trimmed
                "CHARTNAME" -> chartName = unescapeStepManiaValue(trimmed)
                "DESCRIPTION" -> description = unescapeStepManiaValue(trimmed)
                "METER" -> meter = trimmed.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f } ?: 0f
                "OFFSET" -> chartOffsetSec = trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }
                "BPMS" -> chartBpmsRaw = trimmed
                "MUSIC" -> if (trimmed.isNotEmpty()) chartMusic = unescapeStepManiaValue(trimmed)
                "NOTES", "NOTES2" -> {
                    if (stepsType.equals("dance-single", ignoreCase = true)) {
                        val effectiveOffset = chartOffsetSec ?: globalOffsetSec
                        val effectiveBpms = if (!chartBpmsRaw.isNullOrBlank()) {
                            parseStepManiaBpms(chartBpmsRaw)
                        } else {
                            globalBpms
                        }
                        val version = difficultyName.ifBlank { chartName.ifBlank { description } }
                        parseStepManiaNoteData(
                            format = ExternalChartFormat.STEPMANIA_SSC,
                            title = globalTitle,
                            artist = globalArtist,
                            version = version,
                            audioFilename = chartMusic ?: globalMusic,
                            meter = meter,
                            offsetSec = effectiveOffset,
                            bpmSegments = effectiveBpms,
                            noteData = rawValue,
                        )?.let(charts::add)
                    }
                    inChart = false
                    resetChartBlock()
                }
            }
        }
        return charts
    }

    /**
     * Picks the closest authored chart for [targetDifficulty] using note density (NPS)
     * with a calibrated tie-breaker bonus when the authored difficulty name matches.
     */
    fun pickBestChartForDifficulty(
        charts: List<ParsedExternalChart>,
        targetDifficulty: Difficulty,
    ): ParsedExternalChart? {
        if (charts.isEmpty()) return null
        if (charts.size == 1) return charts.first()

        val targetNps = targetNpsFor(targetDifficulty)
        val targetRank = difficultyRank(targetDifficulty)

        return charts.minByOrNull { chart ->
            val npsDistance = abs(chart.noteDensityNps - targetNps)
            val versionRank = classifyVersionNameRank(chart.version)
            val nameBonus = if (versionRank != null) {
                when (abs(versionRank - targetRank)) {
                    0 -> 1.2f
                    1 -> 0.3f
                    else -> 0f
                }
            } else {
                0f
            }
            npsDistance - nameBonus
        }
    }

    /**
     * Maps each available authored chart into its best-matching Keyfall [Difficulty] slot
     * (`EASY`/`MEDIUM`/`HARD`/`EXPERT`), guaranteeing [requestedDifficulty] is always mapped
     * when [charts] is non-empty.
     */
    fun mapChartsToDifficulties(
        charts: List<ParsedExternalChart>,
        requestedDifficulty: Difficulty,
    ): Map<Difficulty, ParsedExternalChart> {
        if (charts.isEmpty()) return emptyMap()
        val result = LinkedHashMap<Difficulty, ParsedExternalChart>()
        val coreDifficulties = listOf(
            Difficulty.EASY,
            Difficulty.MEDIUM,
            Difficulty.HARD,
            Difficulty.EXPERT,
        )

        val buckets = LinkedHashMap<Difficulty, MutableList<ParsedExternalChart>>()
        for (chart in charts) {
            val rank = classifyVersionNameRank(chart.version)
            val bucket = if (rank != null) {
                coreDifficulties[rank.coerceIn(0, coreDifficulties.lastIndex)]
            } else {
                coreDifficulties.minBy { abs(chart.noteDensityNps - targetNpsFor(it)) }
            }
            buckets.getOrPut(bucket) { ArrayList() }.add(chart)
        }

        for ((diff, candidates) in buckets) {
            val targetNps = targetNpsFor(diff)
            result[diff] = candidates.minBy { abs(it.noteDensityNps - targetNps) }
        }

        if (requestedDifficulty !in result) {
            pickBestChartForDifficulty(charts, requestedDifficulty)?.let { best ->
                result[requestedDifficulty] = best
            }
        }

        val sanitizedResult = LinkedHashMap<Difficulty, ParsedExternalChart>(result.size)
        for ((diff, chart) in result) {
            val cleanNotes = sanitizeForKeyfall(chart.notes, diff)
            if (cleanNotes.isEmpty()) continue
            sanitizedResult[diff] = buildChart(
                format = chart.format,
                title = chart.title,
                artist = chart.artist,
                version = chart.version,
                audioFilename = chart.audioFilename,
                primaryBpm = chart.primaryBpm,
                keyCount = chart.keyCount,
                overallDifficulty = chart.overallDifficulty,
                notes = cleanNotes,
                kiaiIntervals = chart.kiaiIntervals,
                osuMode = chart.osuMode,
            )
        }
        return sanitizedResult
    }

    /**
     * Returns `true` if [notes] contains unsorted timings or visual tile overlaps under Keyfall's
     * rendered tile heights for [difficulty].
     */
    fun hasVisualOverlaps(notes: List<TimedBeatNote>, difficulty: Difficulty): Boolean {
        if (notes.size <= 1) return false
        val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(difficulty).coerceAtLeast(0.4f)
        val tapClearSec = (ChartGenerator.BASE_TILE_HEIGHT / baseSpeed) + TAP_VISUAL_CLEAR_PAD_SEC
        val minHoldVisualSec = (ChartGenerator.BASE_TILE_HEIGHT * 1.35f) / baseSpeed
        val laneAvailableAt = FloatArray(LANE_COUNT) { Float.NEGATIVE_INFINITY }
        var prevTime = Float.NEGATIVE_INFINITY

        for (i in notes.indices) {
            val note = notes[i]
            val t = note.timeSec
            if (!t.isFinite() || t < prevTime - 1e-4f) return true
            prevTime = t

            val l0 = note.lane.coerceIn(0, LANE_COUNT - 1)
            if (t < laneAvailableAt[l0] - 0.005f) return true

            val hasSecondLane = note.isChord && !note.isLong && note.chordLane in 0 until LANE_COUNT && note.chordLane != l0
            if (hasSecondLane && t < laneAvailableAt[note.chordLane] - 0.005f) return true

            val occSec = if (note.isLong) {
                maxOf(note.durationSec.coerceAtLeast(0f), minHoldVisualSec) + HOLD_VISUAL_CLEAR_PAD_SEC
            } else {
                tapClearSec
            }
            val freeAt = t + occSec
            if (freeAt > laneAvailableAt[l0]) laneAvailableAt[l0] = freeAt
            if (hasSecondLane && freeAt > laneAvailableAt[note.chordLane]) {
                laneAvailableAt[note.chordLane] = freeAt
            }
        }
        return false
    }

    /**
     * Sanitizes external chart notes for Keyfall's rendered tile heights and difficulty pacing:
     * - eliminates vertical same-lane overlaps (moving notes to nearest free lane while keeping exact `timeSec`);
     * - drops excess hits when all 4 lanes are visually occupied or closer than `minEventGapSec`;
     * - prevents overlapping holds on the same lane and demotes chords when inappropriate for [difficulty].
     */
    fun sanitizeForKeyfall(notes: List<TimedBeatNote>, difficulty: Difficulty): List<TimedBeatNote> {
        if (notes.isEmpty()) return emptyList()
        val sorted = notes.sortedWith(
            compareBy<TimedBeatNote> { if (it.timeSec.isFinite()) it.timeSec else 0f }
                .thenByDescending { if (it.isLong) 1 else 0 }
                .thenByDescending { if (it.isGold) 1 else 0 }
                .thenBy { it.isAccompaniment },
        )
        val baseSpeed = ChartGenerator.defaultAudioBaseSpeed(difficulty).coerceAtLeast(0.4f)
        val tapClearSec = (ChartGenerator.BASE_TILE_HEIGHT / baseSpeed) + TAP_VISUAL_CLEAR_PAD_SEC
        val minHoldVisualSec = (ChartGenerator.BASE_TILE_HEIGHT * 1.35f) / baseSpeed
        val minEventGapSec = when (difficulty) {
            Difficulty.EASY -> 0.21f
            Difficulty.MEDIUM, Difficulty.ENDLESS -> 0.145f
            Difficulty.HARD -> 0.105f
            Difficulty.EXPERT -> 0.082f
        }
        val minChordGapSec = when (difficulty) {
            Difficulty.EASY -> Float.POSITIVE_INFINITY
            Difficulty.MEDIUM, Difficulty.ENDLESS -> 0.55f
            Difficulty.HARD -> 0.22f
            Difficulty.EXPERT -> 0.16f
        }

        val laneAvailableAt = FloatArray(LANE_COUNT) { Float.NEGATIVE_INFINITY }
        val result = ArrayList<TimedBeatNote>(sorted.size)
        var lastEventTime = Float.NEGATIVE_INFINITY
        var lastChordTime = Float.NEGATIVE_INFINITY

        for (i in sorted.indices) {
            val raw = sorted[i]
            val t = raw.timeSec
            if (!t.isFinite() || t < 0f) continue
            if (t - lastEventTime < minEventGapSec - 1e-4f) continue

            val preferredLane = raw.lane.coerceIn(0, LANE_COUNT - 1)
            val lane0Free = t >= laneAvailableAt[preferredLane] - 1e-4f
            val chosenLane0 = if (lane0Free) {
                preferredLane
            } else {
                var best = -1
                var bestDist = Int.MAX_VALUE
                for (l in 0 until LANE_COUNT) {
                    if (t >= laneAvailableAt[l] - 1e-4f) {
                        val d = abs(l - preferredLane)
                        if (d < bestDist) {
                            bestDist = d
                            best = l
                        }
                    }
                }
                best
            }
            if (chosenLane0 < 0) continue

            var durationSec = if (raw.isLong && raw.durationSec.isFinite()) {
                raw.durationSec.coerceIn(MIN_HOLD_DURATION_SEC, MAX_HOLD_DURATION_SEC)
            } else {
                0f
            }
            val isHold = durationSec >= MIN_HOLD_DURATION_SEC

            var finalChord = false
            var finalChordLane = -1
            if (!isHold && raw.isChord && raw.chordLane in 0 until LANE_COUNT &&
                t - lastChordTime >= minChordGapSec - 1e-4f
            ) {
                val prefChord = raw.chordLane.coerceIn(0, LANE_COUNT - 1)
                val candChord = if (prefChord != chosenLane0 && t >= laneAvailableAt[prefChord] - 1e-4f) {
                    prefChord
                } else {
                    var best = -1
                    var bestDist = Int.MAX_VALUE
                    for (l in 0 until LANE_COUNT) {
                        if (l == chosenLane0) continue
                        if (t >= laneAvailableAt[l] - 1e-4f) {
                            val d = abs(l - prefChord)
                            if (d < bestDist) {
                                bestDist = d
                                best = l
                            }
                        }
                    }
                    best
                }
                if (candChord >= 0) {
                    finalChord = true
                    finalChordLane = candChord
                }
            }

            if (isHold) {
                val occSec = maxOf(durationSec, minHoldVisualSec) + HOLD_VISUAL_CLEAR_PAD_SEC
                laneAvailableAt[chosenLane0] = t + occSec
            } else {
                laneAvailableAt[chosenLane0] = t + tapClearSec
                if (finalChord && finalChordLane >= 0) {
                    laneAvailableAt[finalChordLane] = t + tapClearSec
                    lastChordTime = t
                }
            }
            lastEventTime = t

            val outLane = if (finalChord && finalChordLane < chosenLane0) finalChordLane else chosenLane0
            val outChordLane = if (finalChord) {
                if (finalChordLane < chosenLane0) chosenLane0 else finalChordLane
            } else {
                -1
            }
            result.add(
                TimedBeatNote(
                    timeSec = t,
                    durationSec = if (isHold) durationSec else 0f,
                    lane = outLane,
                    holdPath = emptyList(),
                    isChord = finalChord,
                    chordLane = outChordLane,
                    isAccompaniment = false,
                    isGold = raw.isGold,
                )
            )
        }
        return result
    }

    private fun parseOsuTimingPoint(line: String): OsuTimingPoint? {
        val parts = line.split(',')
        if (parts.size < 2) return null
        val timeMs = parts[0].trim().toDoubleOrNull() ?: return null
        val beatLengthMs = parts[1].trim().toDoubleOrNull() ?: return null
        if (!timeMs.isFinite() || !beatLengthMs.isFinite()) return null

        val uninherited = if (parts.size >= 7) {
            val raw = parts[6].trim().toIntOrNull() ?: if (beatLengthMs > 0.0) 1 else 0
            raw != 0
        } else {
            beatLengthMs > 0.0
        }
        val effects = if (parts.size >= 8) {
            parts[7].trim().toIntOrNull() ?: 0
        } else {
            0
        }
        return OsuTimingPoint(
            timeSec = timeMs / 1000.0,
            beatLengthMs = beatLengthMs,
            uninherited = uninherited,
            effects = effects,
        )
    }

    private fun parseOsuHitObject(
        line: String,
        osuMode: Int,
        sliderMultiplier: Double,
        sortedTiming: List<OsuTimingPoint>,
    ): RawExternalNote? {
        val parts = line.split(',')
        if (parts.size < 5) return null

        val x = parts[0].trim().toDoubleOrNull() ?: return null
        val timeMs = parts[2].trim().toDoubleOrNull() ?: return null
        val type = parts[3].trim().toIntOrNull() ?: return null
        if (!x.isFinite() || !timeMs.isFinite() || timeMs < 0.0) return null
        // Ignore spinners (bit 3 = 8)
        if ((type and 8) != 0) return null

        val timeSecDouble = timeMs / 1000.0
        if (timeSecDouble > MAX_VALID_TIME_SEC) return null

        val lane = mapOsuXToFourLane(x)
        val isManiaHold = (type and 128) != 0
        val isStandardSlider = osuMode != 3 && (type and 2) != 0
        val rawDurationSec = when {
            isManiaHold && parts.size >= 6 -> {
                val endMs = parts[5].substringBefore(':').trim().toDoubleOrNull()
                if (endMs != null && endMs.isFinite() && endMs > timeMs) {
                    ((endMs - timeMs) / 1000.0).coerceAtMost(MAX_HOLD_DURATION_SEC.toDouble()).toFloat()
                } else {
                    0f
                }
            }
            isStandardSlider && parts.size >= 8 -> {
                val slides = parts[6].trim().toIntOrNull()?.coerceIn(1, 32) ?: 1
                val pixelLength = parts[7].trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
                if (pixelLength > 0.0) {
                    val (beatLengthMs, svMult) = activeTimingAt(sortedTiming, timeSecDouble)
                    val sec = (pixelLength / (sliderMultiplier * 100.0 * svMult)) * (beatLengthMs / 1000.0) * slides
                    if (sec.isFinite() && sec > 0.0) sec.coerceAtMost(MAX_HOLD_DURATION_SEC.toDouble()).toFloat() else 0f
                } else {
                    0f
                }
            }
            else -> 0f
        }
        val durationSec = if (rawDurationSec >= MIN_HOLD_DURATION_SEC) rawDurationSec else 0f

        return RawExternalNote(
            timeSec = timeSecDouble.toFloat(),
            durationSec = durationSec,
            lane = lane,
            xPos = x,
        )
    }

    private fun activeTimingAt(sortedTiming: List<OsuTimingPoint>, timeSec: Double): Pair<Double, Double> {
        var beatLengthMs = 60_000.0 / DEFAULT_BPM
        var svMult = 1.0
        var sawUninherited = false
        for (i in sortedTiming.indices) {
            val tp = sortedTiming[i]
            if (tp.timeSec > timeSec + 1e-4) {
                if (!sawUninherited && tp.uninherited && tp.beatLengthMs > 1.0) {
                    beatLengthMs = tp.beatLengthMs
                    sawUninherited = true
                }
                break
            }
            if (tp.uninherited && tp.beatLengthMs > 1.0) {
                beatLengthMs = tp.beatLengthMs
                svMult = 1.0
                sawUninherited = true
            } else if (!tp.uninherited && tp.beatLengthMs < 0.0) {
                svMult = (-100.0 / tp.beatLengthMs).coerceIn(0.1, 10.0)
            }
        }
        return beatLengthMs to svMult
    }

    /**
     * Converts rapid same-lane repeats in non-mania (`osu!standard`) streams into readable
     * 4-lane flow patterns following cursor X direction.
     */
    private fun applyStandardStreamFlow(sortedRaw: List<RawExternalNote>): List<RawExternalNote> {
        if (sortedRaw.size <= 1) return sortedRaw
        val out = ArrayList<RawExternalNote>(sortedRaw.size)
        var prevTimeSec = Float.NEGATIVE_INFINITY
        var prevLane = -1
        var prevX = 256.0
        var flowDir = 1

        for (i in sortedRaw.indices) {
            val note = sortedRaw[i]
            var lane = note.lane
            if (prevLane in 0 until LANE_COUNT && note.timeSec - prevTimeSec < 0.30f && lane == prevLane) {
                val dx = note.xPos - prevX
                flowDir = when {
                    abs(dx) > 4.0 -> if (dx > 0.0) 1 else -1
                    else -> flowDir
                }
                var cand = prevLane + flowDir
                if (cand !in 0 until LANE_COUNT) {
                    flowDir = -flowDir
                    cand = (prevLane + flowDir).coerceIn(0, LANE_COUNT - 1)
                }
                lane = cand
            } else if (prevLane in 0 until LANE_COUNT && lane != prevLane) {
                flowDir = if (lane > prevLane) 1 else -1
            }
            out.add(if (lane == note.lane) note else note.copy(lane = lane))
            prevTimeSec = note.timeSec
            prevLane = lane
            prevX = note.xPos
        }
        return out
    }

    private fun mapOsuXToFourLane(x: Double): Int {
        val clampedX = x.coerceIn(0.0, 511.0)
        return floor(clampedX * LANE_COUNT / 512.0).toInt().coerceIn(0, LANE_COUNT - 1)
    }

    private fun computeOsuPrimaryBpm(
        sortedTiming: List<OsuTimingPoint>,
        lastNoteEndSec: Float,
    ): Float {
        val uninherited = sortedTiming.filter { it.uninherited && it.beatLengthMs > 1.0 }
        if (uninherited.isEmpty()) return DEFAULT_BPM

        val durationByBpm = HashMap<Int, Double>()
        for (i in uninherited.indices) {
            val tp = uninherited[i]
            val bpm = 60_000.0 / tp.beatLengthMs
            if (!bpm.isFinite() || bpm !in MIN_VALID_BPM..MAX_VALID_BPM) continue

            val startSec = tp.timeSec.coerceAtLeast(0.0)
            val endSec = if (i + 1 < uninherited.size) {
                uninherited[i + 1].timeSec.coerceAtLeast(startSec)
            } else {
                maxOf(lastNoteEndSec.toDouble(), startSec + 1.0)
            }
            val span = (endSec - startSec).coerceAtLeast(0.001)
            val bucket = (bpm * 10.0).roundToInt()
            durationByBpm[bucket] = (durationByBpm[bucket] ?: 0.0) + span
        }

        val bestBucket = durationByBpm.maxByOrNull { it.value }?.key ?: return DEFAULT_BPM
        return (bestBucket / 10.0).toFloat()
    }

    private fun extractOsuKiaiIntervals(
        sortedTiming: List<OsuTimingPoint>,
        lastNoteEndSec: Float,
    ): List<KiaiInterval> {
        if (sortedTiming.isEmpty()) return emptyList()
        val intervals = ArrayList<KiaiInterval>()
        var kiaiStart: Double? = null

        var i = 0
        while (i < sortedTiming.size) {
            val t = sortedTiming[i].timeSec
            // Multiple timing points at the same timestamp: last one wins effective kiai flag.
            var lastIdx = i
            while (lastIdx + 1 < sortedTiming.size && abs(sortedTiming[lastIdx + 1].timeSec - t) <= 1e-6) {
                lastIdx++
            }
            val isKiaiNow = sortedTiming[lastIdx].isKiai
            if (isKiaiNow && kiaiStart == null) {
                kiaiStart = t.coerceAtLeast(0.0)
            } else if (!isKiaiNow && kiaiStart != null) {
                val endSec = t.coerceAtLeast(0.0)
                if (endSec > kiaiStart) {
                    intervals.add(KiaiInterval(kiaiStart.toFloat(), endSec.toFloat()))
                }
                kiaiStart = null
            }
            i = lastIdx + 1
        }

        if (kiaiStart != null) {
            val endSec = maxOf(lastNoteEndSec.toDouble(), kiaiStart + 0.001)
            intervals.add(KiaiInterval(kiaiStart.toFloat(), endSec.toFloat()))
        }
        return intervals
    }

    private fun applyKiaiGoldNotes(
        notes: List<TimedBeatNote>,
        kiaiIntervals: List<KiaiInterval>,
    ): List<TimedBeatNote> {
        if (kiaiIntervals.isEmpty() || notes.isEmpty()) return notes
        var lastGoldSec = Float.NEGATIVE_INFINITY
        var intervalIdx = 0

        return notes.map { note ->
            if (note.isAccompaniment) return@map note
            while (intervalIdx < kiaiIntervals.size && kiaiIntervals[intervalIdx].endSec < note.timeSec - 0.005f) {
                intervalIdx++
            }
            if (intervalIdx >= kiaiIntervals.size) return@map note

            val interval = kiaiIntervals[intervalIdx]
            val insideKiai = note.timeSec >= interval.startSec - 0.005f &&
                note.timeSec <= interval.endSec + 0.005f
            if (insideKiai && note.timeSec - lastGoldSec >= GOLD_MIN_SPACING_SEC) {
                lastGoldSec = note.timeSec
                note.copy(isGold = true)
            } else {
                note
            }
        }
    }

    private fun parseStepManiaNoteData(
        format: ExternalChartFormat,
        title: String,
        artist: String,
        version: String,
        audioFilename: String,
        meter: Float,
        offsetSec: Double,
        bpmSegments: List<BpmSegment>,
        noteData: String,
    ): ParsedExternalChart? {
        val measures = noteData.split(',')
        val activeHoldStarts = arrayOfNulls<Double>(LANE_COUNT)
        val rawNotes = ArrayList<RawExternalNote>()
        var lastBeat = 0.0

        for (measureIdx in measures.indices) {
            val rows = measures[measureIdx]
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            if (rows.isEmpty()) continue

            val rowCount = rows.size
            for (rowIdx in 0 until rowCount) {
                val row = rows[rowIdx]
                if (row.length < LANE_COUNT) continue
                val beat = measureIdx * 4.0 + (rowIdx.toDouble() / rowCount.toDouble()) * 4.0
                if (beat > lastBeat) lastBeat = beat
                val timeSec = beatToSeconds(beat, bpmSegments, offsetSec)
                if (!timeSec.isFinite() || timeSec > MAX_VALID_TIME_SEC) continue

                for (lane in 0 until LANE_COUNT) {
                    if (rawNotes.size >= MAX_NOTES_PER_CHART) break
                    when (row[lane]) {
                        '1' -> {
                            if (timeSec >= -0.05) {
                                rawNotes.add(
                                    RawExternalNote(
                                        timeSec = timeSec.coerceAtLeast(0.0).toFloat(),
                                        durationSec = 0f,
                                        lane = lane,
                                    )
                                )
                            }
                        }
                        '2', '4' -> {
                            val previousStart = activeHoldStarts[lane]
                            if (previousStart != null && previousStart >= -0.05) {
                                rawNotes.add(
                                    RawExternalNote(
                                        timeSec = previousStart.coerceAtLeast(0.0).toFloat(),
                                        durationSec = 0f,
                                        lane = lane,
                                    )
                                )
                            }
                            activeHoldStarts[lane] = timeSec
                        }
                        '3' -> {
                            val startSec = activeHoldStarts[lane]
                            activeHoldStarts[lane] = null
                            if (startSec != null && startSec >= -0.05) {
                                val safeStart = startSec.coerceAtLeast(0.0)
                                val rawDuration = (timeSec - safeStart)
                                    .coerceAtLeast(0.0)
                                    .coerceAtMost(MAX_HOLD_DURATION_SEC.toDouble())
                                    .toFloat()
                                val durationSec = if (rawDuration >= MIN_HOLD_DURATION_SEC) rawDuration else 0f
                                rawNotes.add(
                                    RawExternalNote(
                                        timeSec = safeStart.toFloat(),
                                        durationSec = durationSec,
                                        lane = lane,
                                    )
                                )
                            }
                        }
                        // 'M' (mine), 'F' (fake), 'L' (lift), 'K' (keysound), '0' (empty) are ignored
                    }
                }
            }
        }

        // Convert any unclosed hold heads to regular taps rather than silently dropping them.
        for (lane in 0 until LANE_COUNT) {
            val orphanStart = activeHoldStarts[lane] ?: continue
            if (orphanStart >= -0.05 && rawNotes.size < MAX_NOTES_PER_CHART) {
                rawNotes.add(
                    RawExternalNote(
                        timeSec = orphanStart.coerceAtLeast(0.0).toFloat(),
                        durationSec = 0f,
                        lane = lane,
                    )
                )
            }
        }

        if (rawNotes.isEmpty()) return null

        val sortedRaw = rawNotes.sortedWith(compareBy<RawExternalNote> { it.timeSec }.thenBy { it.lane })
        val grouped = groupIntoPlayableNotes(sortedRaw)
        if (grouped.isEmpty()) return null

        val primaryBpm = computeStepManiaPrimaryBpm(bpmSegments, lastBeat)
        return buildChart(
            format = format,
            title = title,
            artist = artist,
            version = version,
            audioFilename = audioFilename,
            primaryBpm = primaryBpm,
            keyCount = LANE_COUNT,
            overallDifficulty = meter,
            notes = grouped,
            kiaiIntervals = emptyList(),
        )
    }

    private fun parseStepManiaBpms(raw: String?): List<BpmSegment> {
        if (raw.isNullOrBlank()) return listOf(BpmSegment(0.0, DEFAULT_BPM.toDouble()))

        val byBeat = LinkedHashMap<Double, Double>()
        for (entry in raw.split(',')) {
            val eqIdx = entry.indexOf('=')
            if (eqIdx <= 0 || eqIdx == entry.lastIndex) continue
            val beat = entry.substring(0, eqIdx).trim().toDoubleOrNull() ?: continue
            val bpm = entry.substring(eqIdx + 1).trim().toDoubleOrNull() ?: continue
            if (!beat.isFinite() || !bpm.isFinite() || beat < 0.0) continue
            if (bpm !in MIN_VALID_BPM..MAX_VALID_BPM) continue
            byBeat[beat] = bpm
        }

        if (byBeat.isEmpty()) return listOf(BpmSegment(0.0, DEFAULT_BPM.toDouble()))
        val sorted = byBeat.entries
            .map { BpmSegment(it.key, it.value) }
            .sortedBy { it.beat }
        return if (sorted.first().beat > 0.0) {
            listOf(BpmSegment(0.0, sorted.first().bpm)) + sorted
        } else {
            sorted
        }
    }

    private fun beatToSeconds(
        beat: Double,
        segments: List<BpmSegment>,
        offsetSec: Double,
    ): Double {
        if (segments.isEmpty()) return -offsetSec + beat * (60.0 / DEFAULT_BPM)
        var elapsedSec = -offsetSec
        var prevBeat = 0.0
        var prevBpm = segments.first().bpm

        for (seg in segments) {
            if (seg.beat <= prevBeat) {
                prevBpm = seg.bpm
                continue
            }
            if (beat <= seg.beat) {
                return elapsedSec + (beat - prevBeat) * (60.0 / prevBpm)
            }
            elapsedSec += (seg.beat - prevBeat) * (60.0 / prevBpm)
            prevBeat = seg.beat
            prevBpm = seg.bpm
        }
        return elapsedSec + (beat - prevBeat) * (60.0 / prevBpm)
    }

    private fun computeStepManiaPrimaryBpm(
        segments: List<BpmSegment>,
        lastBeat: Double,
    ): Float {
        if (segments.isEmpty()) return DEFAULT_BPM
        val durationByBpm = HashMap<Int, Double>()
        for (i in segments.indices) {
            val seg = segments[i]
            val endBeat = if (i + 1 < segments.size) {
                segments[i + 1].beat.coerceAtLeast(seg.beat)
            } else {
                maxOf(lastBeat, seg.beat + 4.0)
            }
            val spanSec = (endBeat - seg.beat) * (60.0 / seg.bpm)
            val bucket = (seg.bpm * 10.0).roundToInt()
            durationByBpm[bucket] = (durationByBpm[bucket] ?: 0.0) + spanSec.coerceAtLeast(0.001)
        }
        val bestBucket = durationByBpm.maxByOrNull { it.value }?.key ?: return DEFAULT_BPM
        return (bestBucket / 10.0).toFloat()
    }

    /**
     * Groups simultaneous notes within [CHORD_GROUP_TOLERANCE_SEC] (<= 8 ms):
     * - Duplicate lane hits in the window keep the longest note.
     * - 2 simultaneous taps merge into a single `TimedBeatNote(isChord = true, chordLane = ...)`.
     * - If 3+ taps collide, keeps the outer 2 lanes for ergonomic 4K playability.
     * - If a hold collides with a tap/hold, emits both separately (second flagged `isAccompaniment = true`)
     *   because `AudioChartFeeder` does not render `chordLane` on `isLong` tiles.
     */
    private fun groupIntoPlayableNotes(sortedRaw: List<RawExternalNote>): List<TimedBeatNote> {
        val result = ArrayList<TimedBeatNote>(sortedRaw.size)
        var i = 0
        while (i < sortedRaw.size) {
            val anchorSec = sortedRaw[i].timeSec
            val byLane = LinkedHashMap<Int, RawExternalNote>()
            var j = i
            while (j < sortedRaw.size && abs(sortedRaw[j].timeSec - anchorSec) <= CHORD_GROUP_TOLERANCE_SEC) {
                val candidate = sortedRaw[j]
                val existing = byLane[candidate.lane]
                if (existing == null || candidate.durationSec > existing.durationSec) {
                    byLane[candidate.lane] = candidate
                }
                j++
            }
            i = j

            val cluster = byLane.values.sortedBy { it.lane }
            if (cluster.size == 1) {
                val n = cluster[0]
                result.add(
                    TimedBeatNote(
                        timeSec = anchorSec,
                        durationSec = n.durationSec,
                        lane = n.lane,
                    )
                )
            } else {
                val holds = cluster.filter { it.isLong }
                val taps = cluster.filter { !it.isLong }
                when {
                    holds.isEmpty() -> {
                        val first = taps.first()
                        val second = taps.last()
                        result.add(
                            TimedBeatNote(
                                timeSec = anchorSec,
                                durationSec = 0f,
                                lane = first.lane,
                                isChord = true,
                                chordLane = second.lane,
                            )
                        )
                    }
                    holds.size == 1 -> {
                        val hold = holds.first()
                        val furthestTap = taps.maxByOrNull { abs(it.lane - hold.lane) }
                        result.add(
                            TimedBeatNote(
                                timeSec = anchorSec,
                                durationSec = hold.durationSec,
                                lane = hold.lane,
                            )
                        )
                        if (furthestTap != null) {
                            result.add(
                                TimedBeatNote(
                                    timeSec = anchorSec,
                                    durationSec = 0f,
                                    lane = furthestTap.lane,
                                    isAccompaniment = true,
                                )
                            )
                        }
                    }
                    else -> {
                        val firstHold = holds.first()
                        val secondHold = holds.last()
                        result.add(
                            TimedBeatNote(
                                timeSec = anchorSec,
                                durationSec = firstHold.durationSec,
                                lane = firstHold.lane,
                            )
                        )
                        if (secondHold.lane != firstHold.lane) {
                            result.add(
                                TimedBeatNote(
                                    timeSec = anchorSec,
                                    durationSec = secondHold.durationSec,
                                    lane = secondHold.lane,
                                    isAccompaniment = true,
                                )
                            )
                        }
                    }
                }
            }
        }
        return result
    }

    private fun buildChart(
        format: ExternalChartFormat,
        title: String,
        artist: String,
        version: String,
        audioFilename: String,
        primaryBpm: Float,
        keyCount: Int,
        overallDifficulty: Float,
        notes: List<TimedBeatNote>,
        kiaiIntervals: List<KiaiInterval>,
        osuMode: Int = 3,
    ): ParsedExternalChart {
        val noteCount = notes.sumOf { if (it.isChord && it.chordLane in 0 until LANE_COUNT) 2 else 1 }
        val firstSec = notes.first().timeSec
        val durationSec = notes.maxOf { it.timeSec + it.durationSec }
        val activeSpanSec = (durationSec - firstSec).coerceAtLeast(1f)
        val nps = noteCount.toFloat() / activeSpanSec

        return ParsedExternalChart(
            format = format,
            title = title,
            artist = artist,
            version = version,
            audioFilename = audioFilename,
            primaryBpm = primaryBpm,
            keyCount = keyCount,
            overallDifficulty = overallDifficulty,
            durationSec = durationSec,
            notes = notes,
            noteCount = noteCount,
            noteDensityNps = nps,
            kiaiIntervals = kiaiIntervals,
            osuMode = osuMode,
        )
    }

    private fun targetNpsFor(difficulty: Difficulty): Float = when (difficulty) {
        Difficulty.EASY -> 1.8f
        Difficulty.MEDIUM, Difficulty.ENDLESS -> 3.2f
        Difficulty.HARD -> 5.0f
        Difficulty.EXPERT -> 7.5f
    }

    private fun difficultyRank(difficulty: Difficulty): Int = when (difficulty) {
        Difficulty.EASY -> 0
        Difficulty.MEDIUM, Difficulty.ENDLESS -> 1
        Difficulty.HARD -> 2
        Difficulty.EXPERT -> 3
    }

    private fun classifyVersionNameRank(version: String): Int? {
        if (version.isBlank()) return null
        val tokens = version.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null

        return when {
            tokens.any { it in EXPERT_KEYWORDS } -> 3
            tokens.any { it in HARD_KEYWORDS } -> 2
            tokens.any { it in MEDIUM_KEYWORDS } -> 1
            tokens.any { it in EASY_KEYWORDS } -> 0
            else -> null
        }
    }

    private val EASY_KEYWORDS = setOf("easy", "beginner", "basic", "light", "novice", "ez", "simple")
    private val MEDIUM_KEYWORDS = setOf("normal", "medium", "standard", "std", "nm", "regular", "intermediate")
    private val HARD_KEYWORDS = setOf("hard", "hyper", "difficult", "hd", "mx", "advanced", "intense")
    private val EXPERT_KEYWORDS = setOf(
        "expert", "insane", "challenge", "oni", "extra", "extreme",
        "master", "sc", "shd", "lunatic", "another", "leggendaria", "overdrive",
    )

    private fun stripBom(text: String): String =
        if (text.startsWith('\uFEFF')) text.substring(1) else text

    private fun splitKeyValue(line: String): Pair<String, String>? {
        val colonIdx = line.indexOf(':')
        if (colonIdx <= 0) return null
        return line.substring(0, colonIdx).trim() to line.substring(colonIdx + 1).trim()
    }

    private fun stripStepManiaComments(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == '/' && i + 1 < text.length && text[i + 1] == '/') {
                while (i < text.length && text[i] != '\n') i++
            } else {
                sb.append(text[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun parseStepManiaTags(text: String): List<Pair<String, String>> {
        val tags = ArrayList<Pair<String, String>>()
        val len = text.length
        var i = 0
        while (i < len) {
            val hashIdx = text.indexOf('#', i)
            if (hashIdx < 0) break
            val colonIdx = text.indexOf(':', hashIdx + 1)
            if (colonIdx < 0) break
            val tagName = text.substring(hashIdx + 1, colonIdx).trim()
            if (tagName.isEmpty() || tagName.any { !it.isLetterOrDigit() && it != '_' }) {
                i = hashIdx + 1
                continue
            }
            val valueStart = colonIdx + 1
            var j = valueStart
            var escaped = false
            var endIdx = -1
            while (j < len) {
                val ch = text[j]
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == ';') {
                    endIdx = j
                    break
                }
                j++
            }
            if (endIdx < 0) break
            tags.add(tagName to text.substring(valueStart, endIdx))
            i = endIdx + 1
        }
        return tags
    }

    private fun splitUnescapedColons(value: String, maxParts: Int): List<String> {
        val parts = ArrayList<String>(maxParts)
        val current = StringBuilder()
        var escaped = false
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (escaped) {
                current.append(ch)
                escaped = false
            } else if (ch == '\\') {
                current.append(ch)
                escaped = true
            } else if (ch == ':' && parts.size < maxParts - 1) {
                parts.add(current.toString())
                current.setLength(0)
            } else {
                current.append(ch)
            }
            i++
        }
        parts.add(current.toString())
        return parts
    }

    private fun unescapeStepManiaValue(value: String): String {
        if (!value.contains('\\')) return value
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) {
                sb.append(value[i + 1])
                i += 2
            } else {
                sb.append(value[i])
                i++
            }
        }
        return sb.toString()
    }

    private fun firstTagValue(tags: List<Pair<String, String>>, key: String): String? =
        tags.firstOrNull { it.first.equals(key, ignoreCase = true) }?.second?.trim()

    private fun firstNonBlankTag(tags: List<Pair<String, String>>, vararg keys: String): String {
        for (key in keys) {
            val value = firstTagValue(tags, key)?.let(::unescapeStepManiaValue)?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return ""
    }
}
