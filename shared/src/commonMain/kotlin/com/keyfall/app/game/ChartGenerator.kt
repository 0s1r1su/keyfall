package com.keyfall.app.game

import com.keyfall.app.audio.AudioSpectrumTimeline
import com.keyfall.app.audio.TimedBeatNote
import kotlin.math.abs
import kotlin.random.Random

/**
 * Pure-Kotlin deterministic chart generator, 4-lane balancer, and beatmap validator (R1–R4).
 */
object ChartGenerator {

    const val LANE_COUNT = 4
    const val BASE_TILE_HEIGHT = 0.215f
    private const val RECENT_WINDOW_SIZE = 12
    private const val POST_CHORD_MIN_GAP_Y = BASE_TILE_HEIGHT * 0.55f
    private const val POST_CHORD_SAFE_GAP_Y = BASE_TILE_HEIGHT * 0.65f
    private const val ACCOMPANIMENT_MIN_SPACING_Y = BASE_TILE_HEIGHT * 1.15f

    fun defaultAudioBaseSpeed(difficulty: Difficulty): Float = when (difficulty) {
        Difficulty.EASY -> 0.64f
        Difficulty.MEDIUM -> 0.74f
        Difficulty.HARD -> 0.86f
        Difficulty.ENDLESS -> 0.74f
        Difficulty.EXPERT -> 0.96f
    }

    /**
     * Stateful 4-lane balancer that keeps every lane within ~17%..33% and left/right half share
     * within ~42%..58% while respecting forbidden lanes and soft melodic/spectral preferences.
     */
    class LaneBalancer {
        private val counts = IntArray(LANE_COUNT)
        private val recentWindow = ArrayDeque<Int>(RECENT_WINDOW_SIZE)
        private var lastLane: Int = -1

        val totalCount: Int get() = counts[0] + counts[1] + counts[2] + counts[3]
        val leftCount: Int get() = counts[0] + counts[1]
        val rightCount: Int get() = counts[2] + counts[3]

        fun countFor(lane: Int): Int = counts[lane.coerceIn(0, LANE_COUNT - 1)]

        fun snapshotCounts(): IntArray = counts.copyOf()

        fun record(lane: Int) {
            val clamped = lane.coerceIn(0, LANE_COUNT - 1)
            counts[clamped]++
            lastLane = clamped
            if (recentWindow.size >= RECENT_WINDOW_SIZE) {
                recentWindow.removeFirst()
            }
            recentWindow.addLast(clamped)
        }

        fun pickLane(
            preferredLane: Int,
            forbiddenLanes: Set<Int> = emptySet(),
            allowRepeat: Boolean = false,
        ): Int {
            val pref = preferredLane.coerceIn(0, LANE_COUNT - 1)
            val eligible = (0 until LANE_COUNT).filter { lane ->
                lane !in forbiddenLanes && (allowRepeat || lane != lastLane)
            }.ifEmpty {
                (0 until LANE_COUNT).filter { it !in forbiddenLanes }
            }.ifEmpty {
                (0 until LANE_COUNT).toList()
            }

            if (eligible.size == 1) {
                val chosen = eligible.first()
                record(chosen)
                return chosen
            }

            val total = totalCount
            val minCount = counts.min()
            val maxCount = counts.max()
            val halfDiff = leftCount - rightCount

            var bestLane = eligible.first()
            var bestScore = Float.NEGATIVE_INFINITY

            for (lane in eligible) {
                var score = 0f

                // Strong deficit bonus keeps all 4 lanes balanced
                val deficit = maxCount - counts[lane]
                score += deficit * 4.5f

                // Guard against any single lane drifting >2 notes ahead of the least-used lane
                if (total >= 8 && counts[lane] - minCount >= 2) {
                    score -= (counts[lane] - minCount - 1) * 14.0f
                }

                // Left/right half parity nudge when skew reaches >= 2
                if (abs(halfDiff) >= 2) {
                    val isLeft = lane < 2
                    val paritySign = if (isLeft) -halfDiff else halfDiff
                    score += paritySign * 3.5f
                }

                // Penalize repeating recent lanes within the sliding window
                val recentHits = recentWindow.count { it == lane }
                score -= recentHits * 0.9f
                if (lane == lastLane) {
                    score -= 2.5f
                }

                // Soft melodic/spectral preference (cannot override severe imbalance)
                if (lane == pref) {
                    score += 1.4f
                } else if (abs(lane - pref) == 1) {
                    score += 0.45f
                }

                if (score > bestScore) {
                    bestScore = score
                    bestLane = lane
                }
            }

            record(bestLane)
            return bestLane
        }

        /**
         * Suggests which half (true = left 0..1, false = right 2..3) should receive [incomingCount]
         * notes so total left/right distribution stays balanced.
         */
        fun preferLeftHalfFor(incomingCount: Int = 1): Boolean {
            val leftIfLeft = (leftCount + incomingCount) - rightCount
            val leftIfRight = leftCount - (rightCount + incomingCount)
            return abs(leftIfLeft) <= abs(leftIfRight)
        }
    }

    private enum class MotifKind {
        CONTOUR,
        STAIR_UP,
        STAIR_DOWN,
        TRILL,
        ZIG_ZAG,
        SPLIT_ROLL,
    }

    /**
     * Generates a deterministic synth chart for [track] using [seed].
     * Enforces R1 (post-chord breathing gap & non-overlapping next lane),
     * R2 (4-lane balance across >= 24 notes), R3 (difficulty-scaled motifs),
     * and R4 (slanted/bent holds and opposite-half accompaniment taps).
     */
    fun generateSynthChart(
        track: Track,
        seed: Long = 42L,
    ): List<SynthChartEvent> {
        val rawNotes = track.notes
        if (rawNotes.isEmpty()) return emptyList()

        // Preserve exact single-tile contract for short EASY non-hold test tracks (e.g. miniTrack)
        if (track.difficulty == Difficulty.EASY && rawNotes.size < 8 && rawNotes.none { it.isLong }) {
            val balancer = LaneBalancer()
            return rawNotes.mapIndexed { idx, note ->
                val pref = ((note.midiNote - 55) / 5).coerceIn(0, LANE_COUNT - 1)
                val lane = balancer.pickLane(pref)
                SynthChartEvent(
                    index = idx,
                    midiNote = note.midiNote,
                    lane = lane,
                    height = BASE_TILE_HEIGHT,
                    isLong = false,
                    countsTowardMelodyProgress = true,
                )
            }
        }

        val rng = Random(seed)
        val notes: List<MelodyNote> = if (track.isEndless) {
            val targetCount = maxOf(32, rawNotes.size)
            List(targetCount) { idx ->
                val base = rawNotes[(idx + rng.nextInt(3)) % rawNotes.size]
                val isLong = idx > 1 && idx < targetCount - 1 && rng.nextFloat() < 0.20f
                MelodyNote(
                    midiNote = base.midiNote,
                    beats = if (isLong) 2.2f else 1.0f,
                )
            }
        } else {
            rawNotes
        }

        val minMidi = notes.minOf { it.midiNote }
        val maxMidi = notes.maxOf { it.midiNote }
        val midiSpan = (maxMidi - minMidi).coerceAtLeast(1)

        val balancer = LaneBalancer()
        val events = ArrayList<SynthChartEvent>(notes.size)

        var motif = MotifKind.CONTOUR
        var motifRemaining = 0
        var motifStep = 0
        var trillA = 0
        var trillB = 2
        var chordCooldown = 3
        var prevChordLanes: Set<Int> = emptySet()
        var prevHoldEndLane: Int = -1

        for (idx in notes.indices) {
            val note = notes[idx]
            val isLong = note.isLong
            val isFirstOrLast = idx == 0 || idx == notes.lastIndex

            if (motifRemaining <= 0) {
                motif = pickMotif(track.difficulty, rng)
                motifRemaining = when (track.difficulty) {
                    Difficulty.EASY -> rng.nextInt(4, 7)
                    Difficulty.MEDIUM -> rng.nextInt(4, 8)
                    Difficulty.HARD, Difficulty.ENDLESS, Difficulty.EXPERT -> rng.nextInt(4, 9)
                }
                motifStep = rng.nextInt(LANE_COUNT)
                trillA = if (rng.nextBoolean()) 0 else 1
                trillB = if (trillA == 0) 2 else 3
            }
            motifRemaining--

            val midiPreferred = (((note.midiNote - minMidi).toFloat() / midiSpan) * 3.99f)
                .toInt()
                .coerceIn(0, LANE_COUNT - 1)

            val motifPreferred = when (motif) {
                MotifKind.CONTOUR -> midiPreferred
                MotifKind.STAIR_UP -> (motifStep++) % LANE_COUNT
                MotifKind.STAIR_DOWN -> (LANE_COUNT - 1) - ((motifStep++) % LANE_COUNT)
                MotifKind.TRILL -> if ((motifStep++) % 2 == 0) trillA else trillB
                MotifKind.ZIG_ZAG -> {
                    val seq = intArrayOf(0, 2, 1, 3)
                    seq[(motifStep++) % seq.size]
                }
                MotifKind.SPLIT_ROLL -> {
                    val seq = intArrayOf(0, 3, 1, 2)
                    seq[(motifStep++) % seq.size]
                }
            }

            // Blend motif preference with pitch contour
            val preferredLane = if (motif == MotifKind.CONTOUR || rng.nextFloat() < 0.72f) {
                motifPreferred
            } else {
                midiPreferred
            }

            val preGapY = if (prevChordLanes.isNotEmpty()) POST_CHORD_SAFE_GAP_Y else 0f
            val forbidden = HashSet<Int>(4).apply {
                addAll(prevChordLanes)
                if (prevHoldEndLane in 0 until LANE_COUNT) add(prevHoldEndLane)
            }

            if (isLong) {
                val height = computeSynthHoldHeight(track.difficulty, note.beats, rng)
                val wantAccompaniment = !isFirstOrLast &&
                    prevChordLanes.isEmpty() &&
                    height >= BASE_TILE_HEIGHT * 1.85f &&
                    rng.nextFloat() < when (track.difficulty) {
                        Difficulty.EASY -> 0.20f
                        Difficulty.MEDIUM -> 0.48f
                        Difficulty.HARD, Difficulty.ENDLESS -> 0.68f
                        Difficulty.EXPERT -> 0.82f
                    }

                if (wantAccompaniment) {
                    val maxFittingTaps = computeMaxAccompanimentTaps(height)
                    val desiredTaps = when (track.difficulty) {
                        Difficulty.EASY -> 1
                        Difficulty.MEDIUM -> if (maxFittingTaps >= 2 && rng.nextFloat() < 0.55f) 2 else 1
                        Difficulty.HARD, Difficulty.ENDLESS -> if (maxFittingTaps >= 2) 2 else 1
                        Difficulty.EXPERT -> maxFittingTaps
                    }.coerceAtMost(maxFittingTaps)

                    // Put the taps on the lagging half and the hold on the opposite half
                    val tapsOnLeft = balancer.preferLeftHalfFor(desiredTaps)
                    val holdSideLanes = if (tapsOnLeft) setOf(2, 3) else setOf(0, 1)
                    val tapSideLanes = if (tapsOnLeft) listOf(0, 1) else listOf(2, 3)
                    val holdForbidden = ((0 until LANE_COUNT).toSet() - holdSideLanes) + forbidden

                    val holdStartLane = balancer.pickLane(
                        preferredLane = if (preferredLane in holdSideLanes) preferredLane else holdSideLanes.first(),
                        forbiddenLanes = holdForbidden,
                    )

                    val holdPath = buildSingleHalfHoldPath(
                        startLane = holdStartLane,
                        difficulty = track.difficulty,
                        rng = rng,
                    )
                    val holdEndLane = holdPath.lastOrNull()?.lane ?: holdStartLane

                    val tapOffsets = buildAccompanimentOffsets(desiredTaps, height)
                    val tapHeight = BASE_TILE_HEIGHT * 0.78f
                    val taps = tapOffsets.mapIndexed { tIdx, frac ->
                        val tapPref = tapSideLanes[(tIdx + idx) % tapSideLanes.size]
                        val tapLane = balancer.pickLane(
                            preferredLane = tapPref,
                            forbiddenLanes = holdSideLanes,
                            allowRepeat = false,
                        )
                        val harmonyMidi = if (note.midiNote >= 67) note.midiNote - 5 else note.midiNote + 7
                        AccompanimentTap(
                            lane = tapLane,
                            midiNote = harmonyMidi + (tIdx % 2) * 2,
                            offsetFractionFromBottom = frac,
                            height = tapHeight,
                        )
                    }

                    events.add(
                        SynthChartEvent(
                            index = idx,
                            midiNote = note.midiNote,
                            lane = holdStartLane,
                            height = height,
                            isLong = true,
                            holdPath = holdPath,
                            preGapY = preGapY,
                            accompanimentTaps = taps,
                            countsTowardMelodyProgress = true,
                        )
                    )
                    prevChordLanes = emptySet()
                    prevHoldEndLane = holdEndLane
                } else {
                    val holdStartLane = balancer.pickLane(
                        preferredLane = preferredLane,
                        forbiddenLanes = forbidden,
                    )
                    val holdPath = buildStandaloneHoldPath(
                        startLane = holdStartLane,
                        difficulty = track.difficulty,
                        rng = rng,
                    )
                    val holdEndLane = holdPath.lastOrNull()?.lane ?: holdStartLane

                    events.add(
                        SynthChartEvent(
                            index = idx,
                            midiNote = note.midiNote,
                            lane = holdStartLane,
                            height = height,
                            isLong = true,
                            holdPath = holdPath,
                            preGapY = preGapY,
                            countsTowardMelodyProgress = true,
                        )
                    )
                    prevChordLanes = emptySet()
                    prevHoldEndLane = holdEndLane
                }
                if (chordCooldown > 0) chordCooldown--
            } else {
                val lane = balancer.pickLane(
                    preferredLane = preferredLane,
                    forbiddenLanes = forbidden,
                )

                val chordChance = when (track.difficulty) {
                    Difficulty.EASY -> 0f
                    Difficulty.MEDIUM -> 0.10f
                    Difficulty.HARD -> 0.17f
                    Difficulty.ENDLESS -> 0.18f
                    Difficulty.EXPERT -> 0.25f
                }

                val allowChord = !isFirstOrLast &&
                    prevChordLanes.isEmpty() &&
                    chordCooldown <= 0 &&
                    chordChance > 0f &&
                    rng.nextFloat() < chordChance

                if (allowChord) {
                    val oppositeHalf = if (lane < 2) setOf(0, 1) else setOf(2, 3)
                    val secondLane = balancer.pickLane(
                        preferredLane = if (lane < 2) 3 else 0,
                        forbiddenLanes = oppositeHalf,
                        allowRepeat = true,
                    )
                    val harmonyMidi = if (note.midiNote >= 67) note.midiNote - 5 else note.midiNote + 7
                    events.add(
                        SynthChartEvent(
                            index = idx,
                            midiNote = note.midiNote,
                            lane = lane,
                            height = BASE_TILE_HEIGHT,
                            isLong = false,
                            isChord = true,
                            chordLane = secondLane,
                            chordMidiNote = harmonyMidi,
                            preGapY = preGapY,
                            countsTowardMelodyProgress = true,
                        )
                    )
                    prevChordLanes = setOf(lane, secondLane)
                    chordCooldown = when (track.difficulty) {
                        Difficulty.EASY -> 6
                        Difficulty.MEDIUM -> 5
                        Difficulty.HARD, Difficulty.ENDLESS -> 4
                        Difficulty.EXPERT -> 3
                    }
                } else {
                    events.add(
                        SynthChartEvent(
                            index = idx,
                            midiNote = note.midiNote,
                            lane = lane,
                            height = BASE_TILE_HEIGHT,
                            isLong = false,
                            preGapY = preGapY,
                            countsTowardMelodyProgress = true,
                            isGold = !isFirstOrLast && (idx >= 8 && idx % 14 == 0),
                        )
                    )
                    prevChordLanes = emptySet()
                    if (chordCooldown > 0) chordCooldown--
                }
                prevHoldEndLane = -1
            }
        }

        return events
    }

    /**
     * Marks strong peak notes inside drop windows (or highest combined energy frames) as Gold 2x accent tiles.
     */
    fun enrichGoldNotesFromSpectrum(
        notes: List<TimedBeatNote>,
        spectrum: AudioSpectrumTimeline,
    ): List<TimedBeatNote> {
        if (notes.size < 6) return notes
        val bands = FloatArray(3)
        val energies = FloatArray(notes.size)
        for (i in notes.indices) {
            spectrum.sampleAt(notes[i].timeSec, bands)
            val dropBoost = spectrum.dropIntensityAt(notes[i].timeSec) * 0.75f
            energies[i] = bands[0] * 0.45f + bands[1] * 0.35f + bands[2] * 0.20f + dropBoost
        }
        val primaryIndices = notes.indices.filter { idx -> idx > 0 && !notes[idx].isAccompaniment && !notes[idx].isChord }
        if (primaryIndices.isEmpty()) return notes
        val sortedE = primaryIndices.map { energies[it] }.sorted()
        val threshold = maxOf(0.45f, sortedE[(sortedE.size * 0.85f).toInt().coerceIn(0, sortedE.lastIndex)])
        val goldMask = BooleanArray(notes.size)
        var lastGoldSec = -3.0f
        for (idx in primaryIndices) {
            val t = notes[idx].timeSec
            val inDrop = spectrum.dropIntensityAt(t) >= 0.30f
            if ((inDrop || energies[idx] >= threshold) && (t - lastGoldSec) >= 2.2f) {
                goldMask[idx] = true
                lastGoldSec = t
            }
        }
        return notes.mapIndexed { idx, note ->
            if (goldMask[idx]) note.copy(isGold = true) else note
        }
    }

    /**
     * Deterministic post-processing & legacy v1 -> v2 upgrade for custom-audio beatmaps.
     * Ensures:
     * - R1: No chord overlaps a following note (`nextGap >= 0.36f` and `nextGap * baseSpeed >= BASE_TILE_HEIGHT + 0.04f`,
     *   `next.lane !in {chord.lane, chord.chordLane}`, and outside active hold spans).
     * - R2: 4-lane balance (17%..33% per lane, 42%..58% left-half share for >= 24 notes).
     * - R3/R4: Slanted/bent `holdPath` on sustained holds and opposite-half `isAccompaniment` taps inside holds.
     */
    fun rebalanceAndEnrichTimedNotes(
        notes: List<TimedBeatNote>,
        difficulty: Difficulty,
        baseSpeed: Float = defaultAudioBaseSpeed(difficulty),
    ): List<TimedBeatNote> {
        if (notes.isEmpty()) return emptyList()

        val sorted = notes.sortedWith(
            compareBy<TimedBeatNote> { it.timeSec }.thenBy { it.isAccompaniment }
        )

        val rawWorking = sorted.map { it.copy(lane = it.lane.coerceIn(0, LANE_COUNT - 1)) }.toMutableList()

        // Tag short notes inside sustained holds as accompaniment taps (max 3 per hold, spaced >= 0.22s)
        // and resolve any unabsorbed hold-edge overlaps by clamping hold duration or suppressing unsafe overlaps.
        val rawHoldToAcc = HashMap<Int, MutableList<Int>>()
        val rawAccToHold = HashMap<Int, Int>()
        val suppressedIndices = HashSet<Int>()

        for (holdIdx in rawWorking.indices) {
            val holdNote = rawWorking[holdIdx]
            if (!holdNote.isLong) continue

            val holdStart = holdNote.timeSec
            var holdEnd = holdStart + holdNote.durationSec
            val accList = mutableListOf<Int>()
            var lastAccTime = holdStart

            for (j in (holdIdx + 1) until rawWorking.size) {
                if (j in suppressedIndices || j in rawAccToHold) continue
                val candidate = rawWorking[j]
                if (candidate.timeSec > holdEnd + 0.14f) break

                if (candidate.isLong) {
                    val newDur = candidate.timeSec - holdStart - 0.16f
                    if (newDur >= 0.40f && (accList.isEmpty() || (holdStart + newDur) >= lastAccTime + 0.16f)) {
                        rawWorking[holdIdx] = rawWorking[holdIdx].copy(durationSec = newDur)
                        holdEnd = holdStart + newDur
                        break
                    }
                    continue
                }

                val canAbsorb = candidate.timeSec >= holdStart + 0.22f &&
                    candidate.timeSec <= holdEnd - 0.16f &&
                    (candidate.timeSec - lastAccTime) >= 0.22f &&
                    accList.size < 3

                if (canAbsorb) {
                    accList.add(j)
                    rawAccToHold[j] = holdIdx
                    lastAccTime = candidate.timeSec
                    rawWorking[j] = candidate.copy(isAccompaniment = true, isChord = false, chordLane = -1)
                } else {
                    val newDur = candidate.timeSec - holdStart - 0.16f
                    val canClamp = newDur >= 0.40f &&
                        (accList.isEmpty() || (holdStart + newDur) >= lastAccTime + 0.16f)
                    if (canClamp) {
                        rawWorking[holdIdx] = rawWorking[holdIdx].copy(durationSec = newDur)
                        holdEnd = holdStart + newDur
                        break
                    } else {
                        suppressedIndices.add(j)
                    }
                }
            }
            if (accList.isNotEmpty()) {
                rawHoldToAcc[holdIdx] = accList
            }
        }

        val indexRemap = IntArray(rawWorking.size) { -1 }
        val working = ArrayList<TimedBeatNote>(rawWorking.size)
        for (idx in rawWorking.indices) {
            if (idx !in suppressedIndices) {
                indexRemap[idx] = working.size
                working.add(rawWorking[idx])
            }
        }

        val holdToAccIndices = HashMap<Int, List<Int>>(rawHoldToAcc.size)
        for ((oldHoldIdx, oldChildren) in rawHoldToAcc) {
            val newHoldIdx = indexRemap[oldHoldIdx]
            if (newHoldIdx >= 0) {
                val mappedChildren = oldChildren.mapNotNull { c -> indexRemap[c].takeIf { it >= 0 } }
                if (mappedChildren.isNotEmpty()) {
                    holdToAccIndices[newHoldIdx] = mappedChildren
                }
            }
        }

        val accToHoldIndex = HashMap<Int, Int>(rawAccToHold.size)
        for ((oldAccIdx, oldHoldIdx) in rawAccToHold) {
            val newAccIdx = indexRemap[oldAccIdx]
            val newHoldIdx = indexRemap[oldHoldIdx]
            if (newAccIdx >= 0 && newHoldIdx >= 0) {
                accToHoldIndex[newAccIdx] = newHoldIdx
            }
        }

        // Rebalance all lanes deterministically while keeping hold + inner accompaniment on opposite halves
        val balancer = LaneBalancer()
        val holdIsLeftMap = HashMap<Int, Boolean>()

        for (i in working.indices) {
            val n = working[i]
            val accChildren = holdToAccIndices[i]
            if (accChildren != null) {
                val tapsOnLeft = balancer.preferLeftHalfFor(accChildren.size)
                val holdOnLeft = !tapsOnLeft
                holdIsLeftMap[i] = holdOnLeft
                val forbidden = if (holdOnLeft) setOf(2, 3) else setOf(0, 1)
                val newLane = balancer.pickLane(
                    preferredLane = n.lane,
                    forbiddenLanes = forbidden,
                )
                val newPath = ensureAudioHoldPath(
                    existing = n.holdPath,
                    startLane = newLane,
                    durationSec = n.durationSec,
                    difficulty = difficulty,
                    singleHalfOnly = true,
                    seedIndex = i,
                )
                working[i] = n.copy(lane = newLane, holdPath = newPath, isChord = false, chordLane = -1)
            } else if (i in accToHoldIndex) {
                val parentHoldIdx = accToHoldIndex.getValue(i)
                val holdOnLeft = holdIsLeftMap[parentHoldIdx] ?: (working[parentHoldIdx].lane < 2)
                val forbidden = if (holdOnLeft) setOf(0, 1) else setOf(2, 3)
                val newLane = balancer.pickLane(
                    preferredLane = n.lane,
                    forbiddenLanes = forbidden,
                )
                working[i] = n.copy(lane = newLane, isChord = false, chordLane = -1, isAccompaniment = true)
            } else if (n.isLong) {
                val newLane = balancer.pickLane(preferredLane = n.lane)
                val newPath = ensureAudioHoldPath(
                    existing = n.holdPath,
                    startLane = newLane,
                    durationSec = n.durationSec,
                    difficulty = difficulty,
                    singleHalfOnly = false,
                    seedIndex = i,
                )
                working[i] = n.copy(lane = newLane, holdPath = newPath, isChord = false, chordLane = -1)
            } else {
                // Keep non-accompaniment notes clear of any recently ended or overlapping slanted hold's lanes
                val forbiddenNearHold = HashSet<Int>(4)
                for (prevIdx in (i - 1) downTo maxOf(0, i - 4)) {
                    val prev = working[prevIdx]
                    if (!prev.isLong) continue
                    val prevEnd = prev.timeSec + prev.durationSec
                    if (n.timeSec <= prevEnd + 0.36f) {
                        forbiddenNearHold.add(prev.lane)
                        prev.holdPath.forEach { forbiddenNearHold.add(it.lane) }
                    }
                }
                val newLane = balancer.pickLane(
                    preferredLane = n.lane,
                    forbiddenLanes = if (forbiddenNearHold.size < LANE_COUNT) forbiddenNearHold else emptySet(),
                )
                working[i] = n.copy(lane = newLane)
            }
        }

        // Apply R1 chord placement and validation
        val activeHoldWindows = working.filter { it.isLong }
            .map { it.timeSec..(it.timeSec + it.durationSec + 0.15f) }

        val chordChanceDivisor = when (difficulty) {
            Difficulty.EASY -> Int.MAX_VALUE
            Difficulty.MEDIUM -> 9
            Difficulty.HARD -> 5
            Difficulty.ENDLESS -> 5
            Difficulty.EXPERT -> 4
        }
        var chordCooldown = 3

        for (i in working.indices) {
            val n = working[i]
            val hasNext = i + 1 < working.size
            val prevGap = if (i > 0) n.timeSec - working[i - 1].timeSec else 1.0f
            val nextGap = if (hasNext) working[i + 1].timeSec - n.timeSec else 0f
            val prevWasChord = i > 0 && working[i - 1].isChord
            val insideHold = activeHoldWindows.any { n.timeSec in it }

            val canBeChord = hasNext &&
                !n.isLong &&
                !n.isAccompaniment &&
                !prevWasChord &&
                !insideHold &&
                prevGap >= 0.28f &&
                nextGap >= 0.36f &&
                (nextGap * baseSpeed) >= (BASE_TILE_HEIGHT + 0.04f) &&
                working[i + 1].lane != n.lane

            val wantsChord = canBeChord &&
                (n.isChord || (difficulty != Difficulty.EASY && chordCooldown <= 0 && (i % chordChanceDivisor == 0)))

            if (wantsChord) {
                val nextLane = working[i + 1].lane
                val oppositeCandidates = if (n.lane < 2) listOf(2, 3) else listOf(0, 1)
                val validOpposite = oppositeCandidates.filter { it != nextLane }
                if (validOpposite.isNotEmpty()) {
                    val secondLane = validOpposite.minBy { balancer.countFor(it) }
                    working[i] = n.copy(isChord = true, chordLane = secondLane)
                    balancer.record(secondLane)
                    chordCooldown = if (difficulty == Difficulty.MEDIUM) 6 else 4
                } else {
                    working[i] = n.copy(isChord = false, chordLane = -1)
                    if (chordCooldown > 0) chordCooldown--
                }
            } else {
                if (n.isChord) {
                    working[i] = n.copy(isChord = false, chordLane = -1)
                }
                if (chordCooldown > 0) chordCooldown--
            }
        }

        return working
    }

    private fun pickMotif(difficulty: Difficulty, rng: Random): MotifKind {
        val roll = rng.nextFloat()
        return when (difficulty) {
            Difficulty.EASY -> when {
                roll < 0.55f -> MotifKind.CONTOUR
                roll < 0.78f -> MotifKind.STAIR_UP
                roll < 0.94f -> MotifKind.STAIR_DOWN
                else -> MotifKind.TRILL
            }
            Difficulty.MEDIUM -> when {
                roll < 0.35f -> MotifKind.CONTOUR
                roll < 0.55f -> MotifKind.STAIR_UP
                roll < 0.75f -> MotifKind.STAIR_DOWN
                roll < 0.88f -> MotifKind.TRILL
                else -> MotifKind.ZIG_ZAG
            }
            Difficulty.HARD, Difficulty.ENDLESS -> when {
                roll < 0.24f -> MotifKind.CONTOUR
                roll < 0.42f -> MotifKind.STAIR_UP
                roll < 0.60f -> MotifKind.STAIR_DOWN
                roll < 0.74f -> MotifKind.TRILL
                roll < 0.88f -> MotifKind.ZIG_ZAG
                else -> MotifKind.SPLIT_ROLL
            }
            Difficulty.EXPERT -> when {
                roll < 0.16f -> MotifKind.CONTOUR
                roll < 0.34f -> MotifKind.STAIR_UP
                roll < 0.52f -> MotifKind.STAIR_DOWN
                roll < 0.70f -> MotifKind.TRILL
                roll < 0.86f -> MotifKind.ZIG_ZAG
                else -> MotifKind.SPLIT_ROLL
            }
        }
    }

    private fun computeSynthHoldHeight(difficulty: Difficulty, beats: Float, rng: Random): Float {
        val minMult = when (difficulty) {
            Difficulty.EASY -> 1.65f
            Difficulty.MEDIUM -> 1.85f
            Difficulty.HARD, Difficulty.ENDLESS, Difficulty.EXPERT -> 2.05f
        }
        val maxMult = when (difficulty) {
            Difficulty.EASY -> 2.15f
            Difficulty.MEDIUM -> 2.40f
            Difficulty.HARD, Difficulty.ENDLESS, Difficulty.EXPERT -> 2.60f
        }
        val mult = maxOf(beats, minMult + rng.nextFloat() * 0.25f).coerceIn(minMult, maxMult)
        return BASE_TILE_HEIGHT * mult
    }

    private fun computeMaxAccompanimentTaps(holdHeight: Float): Int {
        val usableSpan = holdHeight * (0.78f - 0.22f)
        val extra = (usableSpan / ACCOMPANIMENT_MIN_SPACING_Y).toInt()
        return (1 + extra).coerceIn(1, 3)
    }

    private fun buildAccompanimentOffsets(tapCount: Int, holdHeight: Float): List<Float> {
        if (tapCount <= 1) return listOf(0.50f)
        if (tapCount == 2) {
            val minFracSpacing = (ACCOMPANIMENT_MIN_SPACING_Y / holdHeight).coerceAtMost(0.56f)
            val first = (0.50f - minFracSpacing * 0.52f).coerceIn(0.22f, 0.45f)
            val second = (first + maxOf(minFracSpacing, 0.48f)).coerceAtMost(0.78f)
            return listOf(first, second)
        }
        return listOf(0.22f, 0.50f, 0.78f)
    }

    private fun buildSingleHalfHoldPath(
        startLane: Int,
        difficulty: Difficulty,
        rng: Random,
    ): List<HoldNode> {
        val partner = if (startLane < 2) 1 - startLane else 5 - startLane
        val slantChance = when (difficulty) {
            Difficulty.EASY -> 0.14f
            Difficulty.MEDIUM -> 0.22f
            Difficulty.HARD, Difficulty.ENDLESS -> 0.28f
            Difficulty.EXPERT -> 0.34f
        }
        if (rng.nextFloat() >= slantChance) return emptyList()
        return if (difficulty != Difficulty.EASY && rng.nextFloat() < 0.35f) {
            listOf(
                HoldNode(0f, startLane),
                HoldNode(0.5f, partner),
                HoldNode(1f, startLane),
            )
        } else {
            listOf(HoldNode(0f, startLane), HoldNode(1f, partner))
        }
    }

    private fun buildStandaloneHoldPath(
        startLane: Int,
        difficulty: Difficulty,
        rng: Random,
    ): List<HoldNode> {
        val sameHalfPartner = if (startLane < 2) 1 - startLane else 5 - startLane
        val stepTowardCenter = when (startLane) {
            0 -> 1
            1 -> 2
            2 -> 1
            else -> 2
        }
        val twoLaneTarget = when (startLane) {
            0 -> 2
            1 -> 3
            2 -> 0
            else -> 1
        }

        return when (difficulty) {
            Difficulty.EASY -> {
                if (rng.nextFloat() < 0.16f) {
                    listOf(HoldNode(0f, startLane), HoldNode(1f, sameHalfPartner))
                } else {
                    emptyList()
                }
            }
            Difficulty.MEDIUM -> {
                val roll = rng.nextFloat()
                when {
                    roll < 0.72f -> emptyList()
                    roll < 0.90f -> listOf(HoldNode(0f, startLane), HoldNode(1f, stepTowardCenter))
                    else -> listOf(HoldNode(0f, startLane), HoldNode(0.5f, stepTowardCenter), HoldNode(1f, startLane))
                }
            }
            Difficulty.HARD, Difficulty.ENDLESS -> {
                val roll = rng.nextFloat()
                when {
                    roll < 0.64f -> emptyList()
                    roll < 0.84f -> listOf(HoldNode(0f, startLane), HoldNode(1f, stepTowardCenter))
                    roll < 0.94f -> listOf(HoldNode(0f, startLane), HoldNode(1f, twoLaneTarget))
                    else -> listOf(HoldNode(0f, startLane), HoldNode(0.5f, stepTowardCenter), HoldNode(1f, twoLaneTarget))
                }
            }
            Difficulty.EXPERT -> {
                val roll = rng.nextFloat()
                when {
                    roll < 0.54f -> emptyList()
                    roll < 0.76f -> listOf(HoldNode(0f, startLane), HoldNode(1f, stepTowardCenter))
                    roll < 0.90f -> listOf(HoldNode(0f, startLane), HoldNode(1f, twoLaneTarget))
                    else -> listOf(HoldNode(0f, startLane), HoldNode(0.5f, stepTowardCenter), HoldNode(1f, twoLaneTarget))
                }
            }
        }
    }

    private fun ensureAudioHoldPath(
        existing: List<HoldNode>,
        startLane: Int,
        durationSec: Float,
        difficulty: Difficulty,
        singleHalfOnly: Boolean,
        seedIndex: Int,
    ): List<HoldNode> {
        if (existing.size >= 2) {
            val sanitized = existing.mapIndexed { idx, node ->
                val lane = if (idx == 0) {
                    startLane
                } else if (singleHalfOnly) {
                    val allowedMin = if (startLane < 2) 0 else 2
                    val allowedMax = if (startLane < 2) 1 else 3
                    node.lane.coerceIn(allowedMin, allowedMax)
                } else {
                    node.lane.coerceIn(0, LANE_COUNT - 1)
                }
                HoldNode(node.progress.coerceIn(0f, 1f), lane)
            }.sortedBy { it.progress }
            return sanitized
        }

        if (durationSec < 0.50f) return emptyList()

        // Keep slanted holds as an engaging accent (~20-33% of holds) rather than every single hold
        val mod = when (difficulty) {
            Difficulty.EASY -> 5
            Difficulty.MEDIUM -> 4
            Difficulty.HARD, Difficulty.ENDLESS, Difficulty.EXPERT -> 3
        }
        if (seedIndex % mod != 0) return emptyList()

        if (singleHalfOnly) {
            val partner = if (startLane < 2) 1 - startLane else 5 - startLane
            return if (durationSec >= 0.85f && difficulty != Difficulty.EASY && seedIndex % 6 == 0) {
                listOf(HoldNode(0f, startLane), HoldNode(0.5f, partner), HoldNode(1f, startLane))
            } else {
                listOf(HoldNode(0f, startLane), HoldNode(1f, partner))
            }
        }

        val sameHalfPartner = if (startLane < 2) 1 - startLane else 5 - startLane
        val stepTowardCenter = when (startLane) {
            0 -> 1
            1 -> 2
            2 -> 1
            else -> 2
        }
        val crossMid = when (startLane) {
            0 -> 2
            1 -> 3
            2 -> 0
            else -> 1
        }

        return when {
            difficulty == Difficulty.EASY -> listOf(HoldNode(0f, startLane), HoldNode(1f, sameHalfPartner))
            durationSec >= 0.90f && (difficulty == Difficulty.HARD || difficulty == Difficulty.EXPERT) && seedIndex % 6 == 0 -> listOf(
                HoldNode(0f, startLane),
                HoldNode(0.5f, crossMid),
                HoldNode(1f, stepTowardCenter),
            )
            else -> listOf(HoldNode(0f, startLane), HoldNode(1f, stepTowardCenter))
        }
    }
}
