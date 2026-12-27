package com.keyfall.app.mir

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.ChartGenerator
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin, zero-Android-dependency Phase B Instant Chart Synthesizer.
 *
 * Converts a pre-extracted [KfMirData] (`.kfmir` v2) cache into a playable,
 * ergonomically optimal [TimedBeatNote] chart for any `(difficulty, gripMode, endlessLap)`
 * combination in < 10 ms for a typical 3-minute track.
 *
 * Pipeline:
 * 1. Adaptive moving-median + 3-point parabolic sub-frame peak extraction per stem layer
 * 2. Local phrase grid model selection (`BINARY`, `TRIPLET`, `SWING`) & exact grid snapping
 * 3. Multi-layer deduplication (<= 25 ms) with `layerMask` & `isChordCandidate`
 * 4. Metric-acoustic salience scoring, difficulty rules & sliding 2.0 s density-spike limiter
 * 5. Exclusive HPSS harmonic Hold detector (H > P, flatness < 0.25, adaptive sustain & pitch stability)
 * 6. Two-pass 24-state primitive-array Viterbi ergonomic solver (zero boxed allocations in DP)
 * 7. Motif transfer across `mir.motifLinks` (similarity >= 0.85) + repetition typicality guard
 * 8. Smooth glissando `holdPath` generator (single hand half in 2T, corridor-verified)
 * 9. Final strict ergonomic sanitizer (guarantees 0 conflicts, 0 illegal chords, 0 illegal jacks)
 * 10. Gold note placement from `mir.goldCandidateTimesSec` (<= 80 ms match, >= 2.2 s spacing)
 */
object PhaseBChartSynthesizer {

    private const val INF_COST = 1e9f
    private const val STATE_COUNT = 24
    private const val LAYER_KICK = 1
    private const val LAYER_SNARE = 2
    private const val LAYER_HAT = 4
    private const val LAYER_MELODY = 8

    private const val DEDUP_WINDOW_SEC = 0.025f
    private const val MIN_HOLD_SEC = 0.38f
    private const val JACK_GAP_2T_SEC = 0.165f
    private const val JACK_GAP_4F_SEC = 0.130f
    private const val DENSITY_WINDOW_SEC = 2.0f
    private const val GOLD_MATCH_TOL_SEC = 0.080f
    private const val GOLD_MIN_SPACING_SEC = 2.200f
    private const val MOTIF_MIN_SIMILARITY = 0.85f
    private const val MOTIF_BEAT_TOL = 0.08f
    private const val MAX_HOLD_RATIO_CAP = 0.25f
    private const val HARD_HOLD_RATIO_LIMIT = 0.30f
    private const val PITCH_CONF_MIN = 0.35f
    private const val HARMONIC_ABS_FLOOR = 0.055f
    private const val HARMONIC_REL_FLOOR = 0.20f
    private const val FLATNESS_MAX_ONSET = 0.30f
    private const val FLATNESS_MAX_SUSTAIN = 0.45f
    private const val PITCH_STEP_JUMP_ST = 2.2f
    private const val GLISS_MIN_SHIFT_ST = 2.0f
    private const val GLISS_MAX_FRAME_DELTA_ST = 0.85f
    private const val REP_TYPICALITY_MAX = 0.82f
    private const val REP_TYPICALITY_TARGET = 0.72f
    private const val FAST_16TH_MIN_SEC = 0.115f
    private const val VISUAL_CLEAR_MULT = 1.12f
    private const val CHORD_MIN_PREV_GAP_SEC = 0.17f
    private const val CHORD_NEXT_GAP_TILE_MULT = 0.68f
    private const val CHORUS_MIN_DURATION_SEC = 3.5f
    private const val CHORUS_MIN_TARGET_NPS = 1.8f
    private const val CHORUS_VERSE_DENSITY_MULT = 1.05f
    private const val CHORUS_MAX_GAP_BEAT_MULT = 1.55f
    private const val CHORUS_HALF_BEAT_MIN_DUR_SEC = 0.48f
    private const val CHORUS_ACTIVE_ENERGY_MIN = 0.22f
    private const val CHORUS_BEAT_SALIENCE = 0.62f
    private const val CHORUS_HALF_BEAT_SALIENCE = 0.48f
    private const val CHORUS_BACKFILL_MIN_DUP_SEC = 0.06f
    private const val MELODY_HOLD_BREAK_REL = 0.55f
    private const val OFFGRID_HARD_MIN_STR = 0.58f
    private const val OFFGRID_MED_MIN_STR = 0.68f
    private const val OFFGRID_MED_SNAP_TOL_SEC = 0.085f
    private const val SNAP_TOL_MAX_SEC = 0.068f

    // 2T action table (8 actions: 4 singles + 4 cross-hand chords; NO one-hand chords {0,1} / {2,3})
    private val T2_MASK = intArrayOf(
        0b0001, 0b0010, 0b0100, 0b1000,
        0b0101, 0b1001, 0b0110, 0b1010,
    )
    private val T2_PRIMARY = intArrayOf(0, 1, 2, 3, 0, 0, 1, 1)
    private val T2_CHORD = intArrayOf(-1, -1, -1, -1, 2, 3, 2, 3)
    private val T2_IS_CHORD = booleanArrayOf(false, false, false, false, true, true, true, true)
    // Hand code: 0=LEFT, 1=BOTH(chord), 2=RIGHT
    private val T2_HAND = intArrayOf(0, 0, 2, 2, 1, 1, 1, 1)
    // Occupied half bitmask: bit0=LEFT({0,1}), bit1=RIGHT({2,3})
    private val T2_HALF_MASK = intArrayOf(0b01, 0b01, 0b10, 0b10, 0b11, 0b11, 0b11, 0b11)
    private val T2_CENTER = floatArrayOf(0f, 1f, 2f, 3f, 1.0f, 1.5f, 1.5f, 2.0f)

    // 4F action table (10 standard: 4 singles + 6 pairs; 4 climax 3-note chords for HARD CHORUS_DROP)
    private val F4_MASK = intArrayOf(
        0b0001, 0b0010, 0b0100, 0b1000,
        0b0011, 0b0101, 0b1001, 0b0110, 0b1010, 0b1100,
        0b0111, 0b1011, 0b1101, 0b1110,
    )
    private val F4_PRIMARY = intArrayOf(0, 1, 2, 3, 0, 0, 0, 1, 1, 2, 0, 0, 0, 1)
    private val F4_CHORD = intArrayOf(-1, -1, -1, -1, 1, 2, 3, 2, 3, 3, 1, 1, 2, 2)
    private val F4_THIRD = intArrayOf(-1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2, 3, 3, 3)
    private val F4_NOTE_COUNT = intArrayOf(1, 1, 1, 1, 2, 2, 2, 2, 2, 2, 3, 3, 3, 3)
    private val F4_ONE_HAND_PAIR = booleanArrayOf(
        false, false, false, false,
        true, false, false, false, false, true,
        false, false, false, false,
    )
    private val F4_CENTER = floatArrayOf(
        0f, 1f, 2f, 3f,
        0.5f, 1.0f, 1.5f, 1.5f, 2.0f, 2.5f,
        1.0f, 1.333f, 1.667f, 2.0f,
    )

    private val BINARY_SUBDIVS = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
    private val BINARY_EIGHTH_SUBDIVS = floatArrayOf(0f, 0.5f, 1f)
    private val MED_OFFGRID_SUBDIVS = floatArrayOf(0f, 1f / 3f, 0.5f, 2f / 3f, 1f)
    private val TRIPLET_SUBDIVS = floatArrayOf(0f, 1f / 3f, 2f / 3f, 1f)
    private val SWING_ALPHA_GRID = floatArrayOf(0.55f, 0.58f, 0.61f, 0.64f, 2f / 3f, 0.69f, 0.72f)

    /**
     * Synthesizes a playable [TimedBeatNote] chart directly from [mir].
     */
    fun synthesize(
        mir: KfMirData,
        difficulty: Difficulty,
        gripMode: GripMode = GripMode.TWO_THUMB,
        endlessLap: Int = 1,
    ): List<TimedBeatNote> {
        val frameCount = minOf(
            mir.frameCount,
            mir.onsetKick.size,
            mir.onsetSnare.size,
            mir.onsetHat.size,
            mir.onsetMelody.size,
            mir.harmonicEnergy.size,
            mir.percussiveEnergy.size,
            mir.spectralFlatness.size,
            mir.pitchMidi.size,
            mir.pitchConfidence.size,
        )
        val hopHz = if (mir.hopHz > 0) mir.hopHz else KfMirData.TARGET_HOP_HZ
        val frameSec = 1f / hopHz.toFloat()
        val rawDur = if (mir.durationSec.isFinite() && mir.durationSec > 0f) {
            mir.durationSec
        } else {
            frameCount * frameSec
        }
        val durationSec = minOf(rawDur, KfMirData.MAX_ANALYZE_SEC)
        if (frameCount < 4 || durationSec <= KfMirData.MIN_FIRST_NOTE_SEC + 0.08f) {
            return emptyList()
        }

        val safeLap = endlessLap.coerceAtLeast(1)
        // Unified universal 4-lane ergonomic profile: both TWO_THUMB and FOUR_FINGER execute the
        // exact same cross-hand 2-thumb-safe path (zero one-hand chords, zero 3/4-note chords,
        // full active-half hold reservation, >= 165 ms anti-jack + smooth staircase flow).
        val unifiedTwoThumb = true
        val effectiveGripMode = if (unifiedTwoThumb) GripMode.TWO_THUMB else gripMode
        val maxAllowedTimeSec = (durationSec - 0.04f).coerceAtLeast(KfMirData.MIN_FIRST_NOTE_SEC)
        val maxValidFrame = minOf(frameCount - 1, (durationSec * hopHz).toInt().coerceAtLeast(0))

        // 1. Sub-frame peak extraction across all 4 stem channels (two-scale sliding envelope gate)
        val rawPeaks = PeakBuffer(initialCapacity = max(64, frameCount / 8))
        val melodyPeakMask = BooleanArray(frameCount)
        val channelMax = FloatArray(4)

        val channels = arrayOf(mir.onsetKick, mir.onsetSnare, mir.onsetHat, mir.onsetMelody)
        val thresholdParams = difficultyThresholdParams(difficulty, safeLap)
        val halfWin = (hopHz * 0.35f).roundToInt().coerceIn(12, 50)
        val medianScratch = FloatArray(halfWin * 2 + 1)
        val prefixSum = DoubleArray(frameCount + 1)
        val blockFrames = max(1, hopHz) // 100 frames (1.0 s) at 100 Hz
        val blockCount = (maxValidFrame / blockFrames) + 1
        val blockMax = FloatArray(blockCount)
        val localMaxArr = FloatArray(blockCount)
        val isHighEnergySection = BooleanArray(maxValidFrame + 1)
        val sections = mir.sections
        for (sIdx in sections.indices) {
            val sec = sections[sIdx]
            if (sec.kind != SectionKind.CHORUS_DROP && sec.kind != SectionKind.BUILDUP) continue
            if (!sec.startSec.isFinite() || !sec.endSec.isFinite() ||
                sec.endSec <= sec.startSec || sec.endSec <= 0f || sec.startSec > durationSec
            ) continue
            val f0 = (sec.startSec * hopHz).roundToInt().coerceIn(0, maxValidFrame)
            val f1 = (sec.endSec * hopHz).roundToInt().coerceIn(0, maxValidFrame)
            for (k in f0..f1) {
                isHighEnergySection[k] = true
            }
        }

        for (chIdx in 0 until 4) {
            val ch = channels[chIdx]
            var gMax = 0f
            prefixSum[0] = 0.0
            blockMax.fill(0f)
            for (i in 0..maxValidFrame) {
                val raw = ch[i]
                val v = if (raw.isFinite() && raw > 0f) raw else 0f
                if (v > gMax) gMax = v
                prefixSum[i + 1] = prefixSum[i] + v
                val b = i / blockFrames
                if (v > blockMax[b]) blockMax[b] = v
            }
            channelMax[chIdx] = gMax
            if (gMax < 0.005f) continue

            for (b in 0 until blockCount) {
                val bStart = max(0, b - 3)
                val bEnd = min(blockCount - 1, b + 3)
                var bm = 0f
                for (bk in bStart..bEnd) {
                    if (blockMax[bk] > bm) bm = blockMax[bk]
                }
                localMaxArr[b] = bm
            }

            val noiseGate = max(0.008f, gMax * 0.018f)
            val relFloor = thresholdParams.relFloor
            val kMed = if (chIdx == 2) thresholdParams.kMedHat else thresholdParams.kMed
            val kMean = thresholdParams.kMean
            val minPeakGapFrames = max(2, (hopHz * 0.030f).roundToInt())
            val startFrame = max(1, ((KfMirData.MIN_FIRST_NOTE_SEC - 0.055f) * hopHz).toInt())
            val endFrame = min(maxValidFrame - 1, frameCount - 2)
            var lastChPeakIdx = -1
            var lastChPeakFrame = -minPeakGapFrames * 2

            for (i in startFrame..endFrame) {
                val cur = sanitizePositive(ch[i])
                val localMax = localMaxArr[i / blockFrames]
                val localFloor = max(noiseGate, max(localMax, gMax * 0.25f) * relFloor)
                if (cur < localFloor) continue
                val prev = sanitizePositive(ch[i - 1])
                val next = sanitizePositive(ch[i + 1])
                if (cur <= prev || cur < next) continue

                val wStart = max(0, i - halfWin)
                val wEnd = min(maxValidFrame, i + halfWin)
                val wLen = wEnd - wStart + 1
                var mIdx = 0
                for (k in wStart..wEnd) {
                    medianScratch[mIdx++] = sanitizePositive(ch[k])
                }
                val localMedian = quickSelectMedian(medianScratch, wLen)
                val localMean = ((prefixSum[wEnd + 1] - prefixSum[wStart]) / wLen).toFloat()
                val kMedLocal = if (isHighEnergySection[i]) kMed * 0.90f else kMed
                val kMeanLocal = if (isHighEnergySection[i]) kMean * 0.88f else kMean
                val threshold = localMedian * kMedLocal + localMean * kMeanLocal + localFloor

                if (cur >= threshold) {
                    // 3-point parabolic interpolation
                    val denom = prev - 2f * cur + next
                    val delta = if (denom < -1e-7f) {
                        (0.5f * (prev - next) / denom).coerceIn(-0.5f, 0.5f)
                    } else {
                        0f
                    }
                    val peakTime = (i + delta) * frameSec
                    if (peakTime > maxAllowedTimeSec + 0.055f) continue
                    val normStr = (cur / max(localMax, gMax * 0.30f)).coerceIn(0f, 1f)

                    if (lastChPeakIdx >= 0 && (i - lastChPeakFrame) < minPeakGapFrames) {
                        if (normStr > rawPeaks.strength[lastChPeakIdx]) {
                            if (chIdx == 3) {
                                melodyPeakMask[rawPeaks.frame[lastChPeakIdx]] = false
                                melodyPeakMask[i] = true
                            }
                            rawPeaks.frame[lastChPeakIdx] = i
                            rawPeaks.timeSec[lastChPeakIdx] = peakTime
                            rawPeaks.strength[lastChPeakIdx] = normStr
                        }
                    } else {
                        lastChPeakIdx = rawPeaks.add(i, peakTime, normStr, chIdx)
                        lastChPeakFrame = i
                        if (chIdx == 3) melodyPeakMask[i] = true
                    }
                }
            }
        }

        if (rawPeaks.size == 0) return emptyList()

        // 2. Build normalized beat grid & run phrase-level quantization model selection
        val beatGrid = buildBeatGrid(mir, durationSec)
        val phraseModels = selectPhraseGridModels(
            rawPeaks = rawPeaks,
            beatGrid = beatGrid,
            mir = mir,
        )

        // Quantize raw peaks to their phrase's best grid model
        val quantPeaks = QuantPeakBuffer(rawPeaks.size)
        val quantOrder = IntArray(rawPeaks.size)
        val isCompound68 = mir.timeSignature == TimeSignature.SIX_EIGHT

        for (p in 0 until rawPeaks.size) {
            val rawTime = rawPeaks.timeSec[p]
            val chIdx = rawPeaks.channel[p]
            val str = rawPeaks.strength[p]
            val frame = rawPeaks.frame[p]

            if (beatGrid == null) {
                if (rawTime in KfMirData.MIN_FIRST_NOTE_SEC..maxAllowedTimeSec) {
                    val idx = quantPeaks.add(
                        timeSec = rawTime,
                        frame = frame,
                        strength = str,
                        channel = chIdx,
                        beatIdx = 0,
                        beatPos = rawTime,
                        beatDur = 0.5f,
                        subdiv = 0f,
                        isDownbeat = false,
                        isSnapped = false,
                    )
                    quantOrder[idx] = idx
                }
                continue
            }

            val loc = beatGrid.locate(rawTime)
            val phraseIdx = findPhraseIndex(rawTime, phraseModels)
            val model = phraseModels.model[phraseIdx]
            val swingAlpha = phraseModels.swingAlpha[phraseIdx]
            val beatDur = loc.beatDur

            var bestSubdiv = 0f
            var bestDistFrac = Float.POSITIVE_INFINITY
            var snapTolSec = SNAP_TOL_MAX_SEC
            var suppressedFast16th = false

            when (model) {
                GridSubdivisionModel.BINARY -> {
                    val suppress16ths = 0.25f * beatDur < FAST_16TH_MIN_SEC
                    val subdivs = if (suppress16ths) BINARY_EIGHTH_SUBDIVS else BINARY_SUBDIVS
                    for (s in subdivs) {
                        val d = abs(loc.frac - s)
                        if (d < bestDistFrac) {
                            bestDistFrac = d
                            bestSubdiv = s
                        }
                    }
                    suppressedFast16th = suppress16ths &&
                        (abs(loc.frac - 0.25f) < 0.065f || abs(loc.frac - 0.75f) < 0.065f)
                    snapTolSec = min(SNAP_TOL_MAX_SEC, beatDur * 0.145f)
                }
                GridSubdivisionModel.TRIPLET -> {
                    for (s in TRIPLET_SUBDIVS) {
                        val d = abs(loc.frac - s)
                        if (d < bestDistFrac) {
                            bestDistFrac = d
                            bestSubdiv = s
                        }
                    }
                    snapTolSec = min(SNAP_TOL_MAX_SEC, beatDur * 0.165f)
                }
                GridSubdivisionModel.SWING -> {
                    val d0 = loc.frac
                    val dA = abs(loc.frac - swingAlpha)
                    val d1 = abs(1f - loc.frac)
                    if (d0 <= dA && d0 <= d1) {
                        bestSubdiv = 0f
                        bestDistFrac = d0
                    } else if (dA <= d1) {
                        bestSubdiv = swingAlpha
                        bestDistFrac = dA
                    } else {
                        bestSubdiv = 1f
                        bestDistFrac = d1
                    }
                    val minSlot = min(swingAlpha, 1f - swingAlpha)
                    snapTolSec = min(SNAP_TOL_MAX_SEC, beatDur * minSlot * 0.48f)
                }
            }

            val snappedTime = loc.beatStartSec + bestSubdiv * beatDur
            val errSec = abs(rawTime - snappedTime)
            val resolvedBeatIdx = if (bestSubdiv >= 0.999f) loc.beatIdx + 1 else loc.beatIdx
            val resolvedSubdiv = if (bestSubdiv >= 0.999f) 0f else bestSubdiv
            val isDownbeat = resolvedSubdiv < 0.01f && beatGrid.isDownbeat(resolvedBeatIdx)
            val resolvedBeatDur = beatGrid.beatDurAt(resolvedBeatIdx)

            // Difficulty subdivision gate
            val is16th = model == GridSubdivisionModel.BINARY &&
                (abs(resolvedSubdiv - 0.25f) < 0.02f || abs(resolvedSubdiv - 0.75f) < 0.02f)

            val acceptSnapped = errSec <= snapTolSec
            if (acceptSnapped) {
                if (difficulty == Difficulty.EASY) {
                    if (is16th) continue
                    // On 6/8 EASY allow beat + 2/3, drop weak 1/3 hat ticks
                    if (isCompound68 && abs(resolvedSubdiv - (1f / 3f)) < 0.03f && chIdx == 2) continue
                }
                if (snappedTime !in KfMirData.MIN_FIRST_NOTE_SEC..maxAllowedTimeSec) continue
                val idx = quantPeaks.add(
                    timeSec = snappedTime,
                    frame = frame,
                    strength = str,
                    channel = chIdx,
                    beatIdx = resolvedBeatIdx,
                    beatPos = resolvedBeatIdx + resolvedSubdiv,
                    beatDur = resolvedBeatDur,
                    subdiv = resolvedSubdiv,
                    isDownbeat = isDownbeat,
                    isSnapped = true,
                )
                quantOrder[idx] = idx
            } else if (!suppressedFast16th && chIdx != 2) {
                // Retain salient non-hat off-grid peaks instead of leaving audible holes:
                // - HARD keeps strong syncopations/fills (str >= 0.58f) at exact onset timing.
                // - MEDIUM rescues strong peaks (str >= 0.68f) within 85 ms of nearest 1/8 or 1/6 slot.
                if (difficulty == Difficulty.HARD &&
                    str >= OFFGRID_HARD_MIN_STR &&
                    rawTime in KfMirData.MIN_FIRST_NOTE_SEC..maxAllowedTimeSec
                ) {
                    val idx = quantPeaks.add(
                        timeSec = rawTime,
                        frame = frame,
                        strength = str,
                        channel = chIdx,
                        beatIdx = loc.beatIdx,
                        beatPos = loc.beatIdx + loc.frac,
                        beatDur = beatDur,
                        subdiv = loc.frac,
                        isDownbeat = false,
                        isSnapped = false,
                    )
                    quantOrder[idx] = idx
                } else if (difficulty == Difficulty.MEDIUM && str >= OFFGRID_MED_MIN_STR) {
                    var medSubdiv = 0f
                    var medDist = Float.POSITIVE_INFINITY
                    for (s in MED_OFFGRID_SUBDIVS) {
                        val d = abs(loc.frac - s)
                        if (d < medDist) {
                            medDist = d
                            medSubdiv = s
                        }
                    }
                    val medTime = loc.beatStartSec + medSubdiv * beatDur
                    if (abs(rawTime - medTime) <= OFFGRID_MED_SNAP_TOL_SEC &&
                        medTime in KfMirData.MIN_FIRST_NOTE_SEC..maxAllowedTimeSec
                    ) {
                        val mBeatIdx = if (medSubdiv >= 0.999f) loc.beatIdx + 1 else loc.beatIdx
                        val mSubdiv = if (medSubdiv >= 0.999f) 0f else medSubdiv
                        val mDownbeat = mSubdiv < 0.01f && beatGrid.isDownbeat(mBeatIdx)
                        val idx = quantPeaks.add(
                            timeSec = medTime,
                            frame = frame,
                            strength = str,
                            channel = chIdx,
                            beatIdx = mBeatIdx,
                            beatPos = mBeatIdx + mSubdiv,
                            beatDur = beatGrid.beatDurAt(mBeatIdx),
                            subdiv = mSubdiv,
                            isDownbeat = mDownbeat,
                            isSnapped = true,
                        )
                        quantOrder[idx] = idx
                    }
                }
            }
        }

        if (quantPeaks.size == 0) return emptyList()

        // Sort quantized peaks by time ascending, strength descending
        sortQuantPeaks(quantOrder, quantPeaks, quantPeaks.size)

        // 3. Multi-layer deduplication within <= 25 ms
        val dedupEvents = deduplicateLayers(
            order = quantOrder,
            qp = quantPeaks,
            mir = mir,
            hopHz = hopHz,
            maxValidFrame = maxValidFrame,
            isCompound68 = isCompound68,
            difficulty = difficulty,
            endlessLap = safeLap,
        )
        if (dedupEvents.size == 0) return emptyList()

        // 3a. Optional Keyfall-Net high-confidence note_onset rescue (snapped to beat grid)
        val mlMergedEvents = rescueMlNoteOnsetEvents(
            events = dedupEvents,
            beatGrid = beatGrid,
            phraseModels = phraseModels,
            mir = mir,
            hopHz = hopHz,
            maxValidFrame = maxValidFrame,
            maxAllowedTimeSec = maxAllowedTimeSec,
            difficulty = difficulty,
            isCompound68 = isCompound68,
        )

        // 3b. Chorus/Drop climax density floor & active-gap beat-grid backfill
        val events = backfillChorusClimaxEvents(
            events = mlMergedEvents,
            beatGrid = beatGrid,
            phraseModels = phraseModels,
            mir = mir,
            hopHz = hopHz,
            maxValidFrame = maxValidFrame,
            maxAllowedTimeSec = maxAllowedTimeSec,
            difficulty = difficulty,
            endlessLap = safeLap,
        )

        // 4. Difficulty filtering + Sliding 2.0 s Local Density-Spike Limiter
        val selectedIndices = filterAndLimitDensity(
            events = events,
            difficulty = difficulty,
            gripMode = effectiveGripMode,
            endlessLap = safeLap,
        )
        if (selectedIndices.isEmpty()) return emptyList()

        // Compact selected events into a clean timeline
        val count = selectedIndices.size
        val evTime = FloatArray(count)
        val evFrame = IntArray(count)
        val evBeatPos = FloatArray(count)
        val evBeatDur = FloatArray(count)
        val evLayerMask = IntArray(count)
        val evSalience = FloatArray(count)
        val evPitchMidi = FloatArray(count)
        val evPitchConf = FloatArray(count)
        val evDeltaPitch = FloatArray(count)
        val evIsDownbeat = BooleanArray(count)
        val evIsChordCandidate = BooleanArray(count)
        val evSectionKind = IntArray(count)
        val evHoldDur = FloatArray(count)
        val evGlissDir = IntArray(count) // -1 down, 0 none, +1 up
        val evHoldQuality = FloatArray(count)
        val evAllowPair = BooleanArray(count)
        val evAllowTriple = BooleanArray(count)
        val evSectionIdx = IntArray(count)

        var lastConfPitch = -1f
        for (i in 0 until count) {
            val s = selectedIndices[i]
            evTime[i] = events.timeSec[s]
            evFrame[i] = events.frame[s]
            evBeatPos[i] = events.beatPos[s]
            evBeatDur[i] = events.beatDur[s]
            evLayerMask[i] = events.layerMask[s]
            evSalience[i] = events.salience[s]
            evPitchMidi[i] = events.pitchMidi[s]
            evPitchConf[i] = events.pitchConf[s]
            evIsDownbeat[i] = events.isDownbeat[s]
            evIsChordCandidate[i] = events.isChordCandidate[s]
            evSectionKind[i] = events.sectionKind[s]
            evSectionIdx[i] = events.sectionIdx[s]

            if (evPitchConf[i] >= PITCH_CONF_MIN && evPitchMidi[i] > 0f) {
                if (lastConfPitch > 0f) {
                    evDeltaPitch[i] = evPitchMidi[i] - lastConfPitch
                }
                lastConfPitch = evPitchMidi[i]
            }
        }

        // 5. Exclusive HPSS Harmonic Hold Detector + release quantization + Hold ratio cap
        detectHarmonicHolds(
            count = count,
            mir = mir,
            hopHz = hopHz,
            maxValidFrame = maxValidFrame,
            durationSec = durationSec,
            difficulty = difficulty,
            melodyPeakMask = melodyPeakMask,
            maxMelodyPeak = channelMax[3],
            evTime = evTime,
            evFrame = evFrame,
            evBeatDur = evBeatDur,
            evLayerMask = evLayerMask,
            evSalience = evSalience,
            evIsChordCandidate = evIsChordCandidate,
            evHoldDur = evHoldDur,
            evHoldQuality = evHoldQuality,
            evGlissDir = evGlissDir,
        )

        // Mark chord allowance respecting hold windows, anti-jack gaps, and 2.0 s tile NPS budget
        val maxTilesIn2s = maxTilesPer2sWindow(difficulty, safeLap)
        val minJackGap = if (effectiveGripMode == GripMode.TWO_THUMB) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC
        val activeHoldEndAt = FloatArray(count) { -1f }
        var curHoldEnd = -1f
        for (i in 0 until count) {
            if (evTime[i] < curHoldEnd - 0.001f) {
                activeHoldEndAt[i] = curHoldEnd
            } else {
                curHoldEnd = -1f
                if (evHoldDur[i] >= MIN_HOLD_SEC) {
                    curHoldEnd = evTime[i] + evHoldDur[i]
                }
            }
        }

        computeChordAllowances(
            count = count,
            difficulty = difficulty,
            gripMode = effectiveGripMode,
            minJackGap = minJackGap,
            maxTilesIn2s = maxTilesIn2s,
            evTime = evTime,
            evLayerMask = evLayerMask,
            evSalience = evSalience,
            evIsDownbeat = evIsDownbeat,
            evIsChordCandidate = evIsChordCandidate,
            evSectionKind = evSectionKind,
            evHoldDur = evHoldDur,
            activeHoldEndAt = activeHoldEndAt,
            outAllowPair = evAllowPair,
            outAllowTriple = evAllowTriple,
        )

        // 6. Two-pass 24-state primitive-array Viterbi solver
        val lanePrimary = IntArray(count)
        val laneChord = IntArray(count) { -1 }
        val laneThird = IntArray(count) { -1 }
        val forbiddenMask = IntArray(count) // Pass 2 active hold conflict mask
        val halfBias = FloatArray(count) // Soft rolling 16-note L/R nudge from Pass 1
        val laneStarveBonus = FloatArray(count * 4) // Mild deficit nudge from Pass 1

        // Pass 1: global ergonomic solve
        runViterbi24(
            count = count,
            difficulty = difficulty,
            gripMode = effectiveGripMode,
            evTime = evTime,
            evLayerMask = evLayerMask,
            evSalience = evSalience,
            evPitchMidi = evPitchMidi,
            evPitchConf = evPitchConf,
            evDeltaPitch = evDeltaPitch,
            evIsDownbeat = evIsDownbeat,
            evSectionKind = evSectionKind,
            evHoldDur = evHoldDur,
            evGlissDir = evGlissDir,
            evAllowPair = evAllowPair,
            evAllowTriple = evAllowTriple,
            forbiddenMask = forbiddenMask,
            lockedSingleLane = null,
            halfBias = halfBias,
            laneStarveBonus = laneStarveBonus,
            outPrimary = lanePrimary,
            outChord = laneChord,
            outThird = laneThird,
        )

        // Lock Pass-1 chosen hold halves/lanes into forbiddenMask for all overlapping accompaniment notes,
        // and compute rolling 16-note L/R half balance bias for Pass 2.
        val lockedSingleLane = IntArray(count) { -1 }
        var runHoldEnd = -1f
        var runHoldMask = 0
        for (i in 0 until count) {
            val t = evTime[i]
            if (t < runHoldEnd - 0.001f) {
                forbiddenMask[i] = forbiddenMask[i] or runHoldMask
            } else {
                runHoldEnd = -1f
                runHoldMask = 0
                if (evHoldDur[i] >= MIN_HOLD_SEC) {
                    val hLane = lanePrimary[i].coerceIn(0, 3)
                    lockedSingleLane[i] = hLane
                    runHoldEnd = t + evHoldDur[i]
                    runHoldMask = if (effectiveGripMode == GripMode.TWO_THUMB) {
                        if (hLane < 2) 0b0011 else 0b1100
                    } else {
                        1 shl hLane
                    }
                }
            }
        }

        // Compute rolling 16-note L/R & per-lane balance nudges
        val winLanes = IntArray(16)
        val laneCounts = IntArray(4)
        var winHead = 0
        var winSize = 0
        for (i in 0 until count) {
            if (winSize >= 8) {
                val left = laneCounts[0] + laneCounts[1]
                val right = laneCounts[2] + laneCounts[3]
                val total = (left + right).coerceAtLeast(1)
                val leftRatio = left.toFloat() / total
                // Positive halfBias pushes toward RIGHT; negative pushes toward LEFT
                halfBias[i] = when {
                    leftRatio > 0.56f -> (leftRatio - 0.56f) * 14f
                    leftRatio < 0.44f -> (leftRatio - 0.44f) * 14f
                    else -> 0f
                }.coerceIn(-3.5f, 3.5f)
                val base = i * 4
                for (l in 0 until 4) {
                    if (laneCounts[l] == 0) {
                        laneStarveBonus[base + l] = -1.6f
                    }
                }
            }
            if (winSize == 16) {
                val old = winLanes[winHead]
                laneCounts[old]--
            } else {
                winSize++
            }
            val curL = lanePrimary[i].coerceIn(0, 3)
            winLanes[winHead] = curL
            laneCounts[curL]++
            winHead = (winHead + 1) and 15
        }

        // Pass 2: exact solve honoring all active hold masks & rolling balance nudges
        runViterbi24(
            count = count,
            difficulty = difficulty,
            gripMode = effectiveGripMode,
            evTime = evTime,
            evLayerMask = evLayerMask,
            evSalience = evSalience,
            evPitchMidi = evPitchMidi,
            evPitchConf = evPitchConf,
            evDeltaPitch = evDeltaPitch,
            evIsDownbeat = evIsDownbeat,
            evSectionKind = evSectionKind,
            evHoldDur = evHoldDur,
            evGlissDir = evGlissDir,
            evAllowPair = evAllowPair,
            evAllowTriple = evAllowTriple,
            forbiddenMask = forbiddenMask,
            lockedSingleLane = lockedSingleLane,
            halfBias = halfBias,
            laneStarveBonus = laneStarveBonus,
            outPrimary = lanePrimary,
            outChord = laneChord,
            outThird = laneThird,
        )

        // 7. Motif transfer across mir.motifLinks (similarity >= 0.85f)
        if (mir.motifLinks.isNotEmpty() && mir.sections.size >= 2) {
            applyMotifTransfers(
                count = count,
                mir = mir,
                difficulty = difficulty,
                gripMode = effectiveGripMode,
                evTime = evTime,
                evBeatPos = evBeatPos,
                evHoldDur = evHoldDur,
                evSectionIdx = evSectionIdx,
                forbiddenMask = forbiddenMask,
                lanePrimary = lanePrimary,
                laneChord = laneChord,
                laneThird = laneThird,
            )
        }

        // Keep 4-gram repetition typicality comfortably <= 0.85 on overly repetitive loops
        guardRepetitionTypicality(
            count = count,
            gripMode = effectiveGripMode,
            sameLaneClearSec = sameLaneVisualClearSec(difficulty),
            evTime = evTime,
            evHoldDur = evHoldDur,
            forbiddenMask = forbiddenMask,
            lanePrimary = lanePrimary,
            laneChord = laneChord,
            laneThird = laneThird,
        )

        // 8. Final strict ergonomic + visual anti-overlap sanitizer
        val sanitized = sanitizeChart(
            count = count,
            mir = mir,
            hopHz = hopHz,
            maxValidFrame = maxValidFrame,
            durationSec = durationSec,
            difficulty = difficulty,
            gripMode = effectiveGripMode,
            melodyPeakMask = melodyPeakMask,
            evTime = evTime,
            evHoldDur = evHoldDur,
            lanePrimary = lanePrimary,
            laneChord = laneChord,
            laneThird = laneThird,
        )

        // 9. Gold note placement from mir.goldCandidateTimesSec (<= 0.08s match, >= 2.2s spacing)
        return applyGoldNotes(sanitized, mir.goldCandidateTimesSec)
    }

    // -------------------------------------------------------------------------
    // Difficulty & Threshold Helpers
    // -------------------------------------------------------------------------

    private data class ThresholdParams(
        val kMed: Float,
        val kMedHat: Float,
        val kMean: Float,
        val relFloor: Float,
    )

    private fun difficultyThresholdParams(difficulty: Difficulty, endlessLap: Int): ThresholdParams {
        return when (difficulty) {
            Difficulty.EASY -> ThresholdParams(kMed = 1.48f, kMedHat = 1.85f, kMean = 0.45f, relFloor = 0.09f)
            Difficulty.MEDIUM -> ThresholdParams(kMed = 1.32f, kMedHat = 1.60f, kMean = 0.36f, relFloor = 0.07f)
            Difficulty.HARD -> ThresholdParams(kMed = 1.18f, kMedHat = 1.40f, kMean = 0.28f, relFloor = 0.055f)
            Difficulty.ENDLESS -> {
                val t = ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f)
                ThresholdParams(
                    kMed = lerp(1.32f, 1.18f, t),
                    kMedHat = lerp(1.60f, 1.40f, t),
                    kMean = lerp(0.36f, 0.28f, t),
                    relFloor = lerp(0.07f, 0.055f, t),
                )
            }
        }
    }

    private fun maxTilesPer2sWindow(difficulty: Difficulty, endlessLap: Int): Int {
        val npsCap = when (difficulty) {
            Difficulty.EASY -> 3.5f
            Difficulty.MEDIUM -> 6.5f
            Difficulty.HARD -> 11.0f
            Difficulty.ENDLESS -> lerp(7.0f, 11.0f, ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f))
        }
        return floor(npsCap * DENSITY_WINDOW_SEC + 1e-4f).toInt().coerceAtLeast(2)
    }

    private fun rawTileDurationSec(difficulty: Difficulty): Float =
        ChartGenerator.BASE_TILE_HEIGHT / ChartGenerator.defaultAudioBaseSpeed(difficulty)

    private fun sameLaneVisualClearSec(difficulty: Difficulty): Float =
        rawTileDurationSec(difficulty) * VISUAL_CLEAR_MULT

    private fun sectionMaxEventsIn2s(
        difficulty: Difficulty,
        sectionKind: Int,
        endlessLap: Int,
    ): Int {
        val baseCap = when (difficulty) {
            Difficulty.EASY -> when (sectionKind) {
                SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 2.5f
                SectionKind.VERSE.ordinal -> 3.0f
                SectionKind.BUILDUP.ordinal -> 3.25f
                else -> 3.5f
            }
            Difficulty.MEDIUM -> when (sectionKind) {
                SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 4.0f
                SectionKind.VERSE.ordinal -> 5.0f
                SectionKind.BUILDUP.ordinal -> 5.75f
                else -> 6.5f
            }
            Difficulty.HARD -> when (sectionKind) {
                SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 6.5f
                SectionKind.VERSE.ordinal -> 8.0f
                SectionKind.BUILDUP.ordinal -> 9.5f
                else -> 11.0f
            }
            Difficulty.ENDLESS -> {
                val t = ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f)
                val med = when (sectionKind) {
                    SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 4.0f
                    SectionKind.VERSE.ordinal -> 5.25f
                    SectionKind.BUILDUP.ordinal -> 6.25f
                    else -> 7.0f
                }
                val hard = when (sectionKind) {
                    SectionKind.INTRO.ordinal, SectionKind.BREAKDOWN.ordinal -> 6.5f
                    SectionKind.VERSE.ordinal -> 8.5f
                    SectionKind.BUILDUP.ordinal -> 9.75f
                    else -> 11.0f
                }
                lerp(med, hard, t)
            }
        }
        return floor(baseCap * DENSITY_WINDOW_SEC + 1e-4f).toInt().coerceAtLeast(2)
    }

    // -------------------------------------------------------------------------
    // Beat Grid & Local Phrase Quantizer Helper
    // -------------------------------------------------------------------------

    private class BeatGrid(
        val times: FloatArray,
        val indices: IntArray,
        val downbeats: BooleanArray,
        val bpms: FloatArray,
    ) {
        val size: Int get() = times.size
        private val firstDur: Float = if (size >= 2) {
            (times[1] - times[0]).coerceIn(0.20f, 1.50f)
        } else {
            (60f / bpms[0].coerceIn(60f, 220f))
        }
        private val lastDur: Float = if (size >= 2) {
            (times[size - 1] - times[size - 2]).coerceIn(0.20f, 1.50f)
        } else {
            firstDur
        }
        private val firstBeatIndex: Int = indices[0]
        private val lastBeatIndex: Int = indices[size - 1]

        fun locate(t: Float): BeatLocation {
            if (t < times[0]) {
                val beatsBefore = ((times[0] - t) / firstDur)
                val step = floor(beatsBefore).toInt() + 1
                val startSec = times[0] - step * firstDur
                val frac = ((t - startSec) / firstDur).coerceIn(0f, 1f)
                return BeatLocation(firstBeatIndex - step, startSec, firstDur, frac)
            }
            if (t >= times[size - 1]) {
                val beatsAfter = ((t - times[size - 1]) / lastDur)
                val step = floor(beatsAfter).toInt()
                val startSec = times[size - 1] + step * lastDur
                val frac = ((t - startSec) / lastDur).coerceIn(0f, 1f)
                return BeatLocation(lastBeatIndex + step, startSec, lastDur, frac)
            }
            // Binary search largest k such that times[k] <= t
            var lo = 0
            var hi = size - 2
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (times[mid] <= t) lo = mid else hi = mid - 1
            }
            val dur = (times[lo + 1] - times[lo]).coerceAtLeast(0.12f)
            val frac = ((t - times[lo]) / dur).coerceIn(0f, 1f)
            return BeatLocation(indices[lo], times[lo], dur, frac)
        }

        fun isDownbeat(beatIdx: Int): Boolean {
            val offset = beatIdx - firstBeatIndex
            if (offset in 0 until size && indices[offset] == beatIdx) {
                return downbeats[offset]
            }
            // Fallback lookup if beat indices are non-contiguous
            if (beatIdx < firstBeatIndex || beatIdx > lastBeatIndex) return false
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val v = indices[mid]
                when {
                    v == beatIdx -> return downbeats[mid]
                    v < beatIdx -> lo = mid + 1
                    else -> hi = mid - 1
                }
            }
            return false
        }

        fun beatDurAt(beatIdx: Int): Float {
            if (beatIdx <= firstBeatIndex) return firstDur
            if (beatIdx >= lastBeatIndex) return lastDur
            val offset = beatIdx - firstBeatIndex
            if (offset in 0 until size - 1 && indices[offset] == beatIdx) {
                return (times[offset + 1] - times[offset]).coerceIn(0.18f, 1.50f)
            }
            return firstDur
        }
    }

    private data class BeatLocation(
        val beatIdx: Int,
        val beatStartSec: Float,
        val beatDur: Float,
        val frac: Float,
    )

    private class PhraseModels(
        val startSec: FloatArray,
        val endSec: FloatArray,
        val model: Array<GridSubdivisionModel>,
        val swingAlpha: FloatArray,
    )

    private fun buildBeatGrid(mir: KfMirData, durationSec: Float): BeatGrid? {
        val beats = mir.beats
        if (beats.size >= 2) {
            var sorted = true
            var validCount = 0
            var prevT = -1f
            for (i in beats.indices) {
                val bt = beats[i].timeSec
                if (!bt.isFinite() || bt < 0f || bt > durationSec + 2f) continue
                validCount++
                if (bt < prevT) sorted = false
                prevT = bt
            }
            if (validCount >= 2) {
                val filtered = if (sorted && validCount == beats.size) {
                    beats
                } else {
                    beats.filter { it.timeSec.isFinite() && it.timeSec >= 0f && it.timeSec <= durationSec + 2f }
                        .sortedBy { it.timeSec }
                }
                val n = filtered.size
                val times = FloatArray(n)
                val indices = IntArray(n)
                val downbeats = BooleanArray(n)
                val bpms = FloatArray(n)
                val defaultBpm = if (mir.primaryBpm.isFinite() && mir.primaryBpm in 40f..260f) {
                    mir.primaryBpm
                } else {
                    120f
                }
                var out = 0
                for (i in 0 until n) {
                    val b = filtered[i]
                    if (out > 0 && b.timeSec - times[out - 1] < 0.08f) continue
                    times[out] = b.timeSec
                    indices[out] = b.beatIndex
                    downbeats[out] = b.isDownbeat
                    bpms[out] = if (b.localBpm.isFinite() && b.localBpm in 40f..260f) b.localBpm else defaultBpm
                    out++
                }
                if (out >= 2) {
                    return BeatGrid(
                        times = if (out == n) times else times.copyOf(out),
                        indices = if (out == n) indices else indices.copyOf(out),
                        downbeats = if (out == n) downbeats else downbeats.copyOf(out),
                        bpms = if (out == n) bpms else bpms.copyOf(out),
                    )
                }
            }
        }

        // Constant-BPM fallback when mir.beats is empty/sparse
        if (!mir.primaryBpm.isFinite() || mir.primaryBpm !in 50f..240f) return null
        val beatDur = 60f / mir.primaryBpm
        val count = (durationSec / beatDur).toInt().coerceAtLeast(2) + 1
        val meterNum = mir.timeSignature.numerator.coerceAtLeast(1)
        val times = FloatArray(count) { it * beatDur }
        val indices = IntArray(count) { it }
        val downbeats = BooleanArray(count) { it % meterNum == 0 }
        val bpms = FloatArray(count) { mir.primaryBpm }
        return BeatGrid(times, indices, downbeats, bpms)
    }

    private fun selectPhraseGridModels(
        rawPeaks: PeakBuffer,
        beatGrid: BeatGrid?,
        mir: KfMirData,
    ): PhraseModels {
        val dur = mir.durationSec.coerceAtLeast(1f)
        if (beatGrid == null) {
            return PhraseModels(
                startSec = floatArrayOf(0f),
                endSec = floatArrayOf(dur + 1f),
                model = arrayOf(GridSubdivisionModel.BINARY),
                swingAlpha = floatArrayOf(0.5f),
            )
        }

        // Use structural sections as phrases when available; otherwise 4-second windows
        val sections = mir.sections
        val useSections = sections.isNotEmpty()
        val phraseCount = if (useSections) {
            sections.size
        } else {
            ((dur / 4.0f).toInt() + 1).coerceAtLeast(1)
        }
        val starts = FloatArray(phraseCount)
        val ends = FloatArray(phraseCount)
        val models = Array(phraseCount) {
            if (mir.timeSignature == TimeSignature.SIX_EIGHT) GridSubdivisionModel.TRIPLET
            else GridSubdivisionModel.BINARY
        }
        val alphas = FloatArray(phraseCount) {
            if (mir.swingAlpha.isFinite() && mir.swingAlpha in 0.55f..0.72f) mir.swingAlpha else 2f / 3f
        }

        if (useSections) {
            for (i in 0 until phraseCount) {
                starts[i] = sections[i].startSec
                ends[i] = sections[i].endSec
            }
        } else {
            for (i in 0 until phraseCount) {
                starts[i] = i * 4.0f
                ends[i] = (i + 1) * 4.0f
            }
        }

        val errBin = FloatArray(phraseCount)
        val errTrip = FloatArray(phraseCount)
        val wSum = FloatArray(phraseCount)
        val offBeatWeight = FloatArray(phraseCount)
        val sixteenthEvidence = FloatArray(phraseCount)
        val tripletEvidence = FloatArray(phraseCount)
        val swingCount = IntArray(phraseCount)
        // Per-phrase errors for candidate swing alphas
        val swingGridCount = SWING_ALPHA_GRID.size
        val errSwing = FloatArray(phraseCount * swingGridCount)

        for (p in 0 until rawPeaks.size) {
            val t = rawPeaks.timeSec[p]
            val w = rawPeaks.strength[p]
            val idx = findPhraseIndex(t, starts, ends)
            val frac = beatGrid.locate(t).frac

            var dBin = Float.POSITIVE_INFINITY
            for (s in BINARY_SUBDIVS) {
                val d = abs(frac - s)
                if (d < dBin) dBin = d
            }
            var dTrip = Float.POSITIVE_INFINITY
            for (s in TRIPLET_SUBDIVS) {
                val d = abs(frac - s)
                if (d < dTrip) dTrip = d
            }

            errBin[idx] += w * dBin
            errTrip[idx] += w * dTrip
            wSum[idx] += w

            if (frac in 0.14f..0.86f) {
                offBeatWeight[idx] += w
            }
            if (abs(frac - 0.25f) < 0.06f || abs(frac - 0.75f) < 0.06f) {
                sixteenthEvidence[idx] += w
            }
            if (abs(frac - (1f / 3f)) < 0.055f || abs(frac - (2f / 3f)) < 0.055f) {
                tripletEvidence[idx] += w
            }
            if (frac in 0.54f..0.73f) {
                swingCount[idx]++
            }
            val base = idx * swingGridCount
            for (aIdx in 0 until swingGridCount) {
                val alpha = SWING_ALPHA_GRID[aIdx]
                val d0 = frac
                val dA = abs(frac - alpha)
                val d1 = abs(1f - frac)
                val dMin = min(d0, min(dA, d1))
                errSwing[base + aIdx] += w * dMin
            }
        }

        val mirHasSwing = mir.swingAlpha.isFinite() && mir.swingAlpha in 0.55f..0.72f
        val isCompound68 = mir.timeSignature == TimeSignature.SIX_EIGHT

        for (i in 0 until phraseCount) {
            if (wSum[i] < 0.5f || offBeatWeight[i] < 0.4f) {
                continue
            }
            val binE = errBin[i]
            val tripE = errTrip[i]

            val base = i * swingGridCount
            var bestAlpha = if (mirHasSwing) mir.swingAlpha else 2f / 3f
            var bestSwingE = errSwing[base]
            var bestAIdx = 0
            for (aIdx in 1 until swingGridCount) {
                if (errSwing[base + aIdx] < bestSwingE) {
                    bestSwingE = errSwing[base + aIdx]
                    bestAIdx = aIdx
                }
            }
            if (!mirHasSwing) {
                bestAlpha = SWING_ALPHA_GRID[bestAIdx]
            } else {
                // Recompute using mir.swingAlpha directly when provided by Phase A
                val nearestIdx = nearestSwingGridIdx(mir.swingAlpha)
                if (errSwing[base + nearestIdx] <= bestSwingE * 1.15f) {
                    bestAlpha = mir.swingAlpha
                    bestSwingE = errSwing[base + nearestIdx]
                }
            }

            if (isCompound68) {
                // 6/8 prefers TRIPLET unless BINARY decisively wins
                if (binE < tripE * 0.72f && sixteenthEvidence[i] > tripletEvidence[i] * 1.3f) {
                    models[i] = GridSubdivisionModel.BINARY
                } else {
                    models[i] = GridSubdivisionModel.TRIPLET
                }
                continue
            }

            // Default BINARY wins ties; TRIPLET or SWING require clear residual improvement
            val swingGain = binE > 0.01f && bestSwingE <= binE * (if (mirHasSwing) 0.88f else 0.76f) &&
                swingCount[i] >= 2 && sixteenthEvidence[i] < offBeatWeight[i] * 0.35f
            val tripGain = binE > 0.01f && tripE <= binE * 0.78f &&
                tripletEvidence[i] > sixteenthEvidence[i] * 1.2f

            when {
                swingGain && bestSwingE <= tripE * 0.96f -> {
                    models[i] = GridSubdivisionModel.SWING
                    alphas[i] = bestAlpha
                }
                tripGain -> {
                    models[i] = GridSubdivisionModel.TRIPLET
                }
                else -> {
                    models[i] = GridSubdivisionModel.BINARY
                }
            }
        }

        return PhraseModels(starts, ends, models, alphas)
    }

    private fun nearestSwingGridIdx(alpha: Float): Int {
        var best = 0
        var bestD = Float.POSITIVE_INFINITY
        for (i in SWING_ALPHA_GRID.indices) {
            val d = abs(alpha - SWING_ALPHA_GRID[i])
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    private fun findPhraseIndex(t: Float, pm: PhraseModels): Int =
        findPhraseIndex(t, pm.startSec, pm.endSec)

    private fun findPhraseIndex(t: Float, starts: FloatArray, ends: FloatArray): Int {
        val n = starts.size
        if (n <= 1) return 0
        var lo = 0
        var hi = n - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                t < starts[mid] -> hi = mid - 1
                t >= ends[mid] -> lo = mid + 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, n - 1)
    }

    // -------------------------------------------------------------------------
    // Multi-Layer Deduplication & Salience Scoring
    // -------------------------------------------------------------------------

    private class EventBuffer(initialCapacity: Int) {
        var size = 0
        var timeSec = FloatArray(initialCapacity)
        var frame = IntArray(initialCapacity)
        var beatPos = FloatArray(initialCapacity)
        var beatDur = FloatArray(initialCapacity)
        var layerMask = IntArray(initialCapacity)
        var salience = FloatArray(initialCapacity)
        var onsetRole = FloatArray(initialCapacity)
        var pitchMidi = FloatArray(initialCapacity)
        var pitchConf = FloatArray(initialCapacity)
        var isDownbeat = BooleanArray(initialCapacity)
        var isChordCandidate = BooleanArray(initialCapacity)
        var sectionKind = IntArray(initialCapacity)
        var sectionIdx = IntArray(initialCapacity)
        var isSixteenth = BooleanArray(initialCapacity)

        fun ensureCapacity(minCap: Int) {
            if (minCap <= timeSec.size) return
            val cap = max(minCap, timeSec.size * 2)
            timeSec = timeSec.copyOf(cap)
            frame = frame.copyOf(cap)
            beatPos = beatPos.copyOf(cap)
            beatDur = beatDur.copyOf(cap)
            layerMask = layerMask.copyOf(cap)
            salience = salience.copyOf(cap)
            onsetRole = onsetRole.copyOf(cap)
            pitchMidi = pitchMidi.copyOf(cap)
            pitchConf = pitchConf.copyOf(cap)
            isDownbeat = isDownbeat.copyOf(cap)
            isChordCandidate = isChordCandidate.copyOf(cap)
            sectionKind = sectionKind.copyOf(cap)
            sectionIdx = sectionIdx.copyOf(cap)
            isSixteenth = isSixteenth.copyOf(cap)
        }
    }

    private fun deduplicateLayers(
        order: IntArray,
        qp: QuantPeakBuffer,
        mir: KfMirData,
        hopHz: Int,
        maxValidFrame: Int,
        isCompound68: Boolean,
        difficulty: Difficulty,
        endlessLap: Int,
    ): EventBuffer {
        val n = qp.size
        val out = EventBuffer(n)
        val sections = mir.sections

        // Salience weights by difficulty
        val wOnset: Float
        val wMetric: Float
        val wPitch: Float
        val wDownbeat: Float
        when (difficulty) {
            Difficulty.EASY -> {
                wOnset = 0.25f; wMetric = 0.45f; wPitch = 0.10f; wDownbeat = 0.20f
            }
            Difficulty.MEDIUM -> {
                wOnset = 0.40f; wMetric = 0.30f; wPitch = 0.15f; wDownbeat = 0.15f
            }
            Difficulty.HARD -> {
                wOnset = 0.55f; wMetric = 0.16f; wPitch = 0.19f; wDownbeat = 0.10f
            }
            Difficulty.ENDLESS -> {
                val t = ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f)
                wOnset = lerp(0.40f, 0.55f, t)
                wMetric = lerp(0.30f, 0.16f, t)
                wPitch = lerp(0.15f, 0.19f, t)
                wDownbeat = lerp(0.15f, 0.10f, t)
            }
        }

        var secCursor = 0
        var i = 0
        while (i < n) {
            val firstIdx = order[i]
            val anchorTime = qp.timeSec[firstIdx]
            var bestTime = anchorTime
            var bestFrame = qp.frame[firstIdx]
            var bestBeatPos = qp.beatPos[firstIdx]
            var bestBeatDur = qp.beatDur[firstIdx]
            var bestSubdiv = qp.subdiv[firstIdx]
            var bestDownbeat = qp.isDownbeat[firstIdx]
            var bestSnapped = qp.isSnapped[firstIdx]
            var bestPrimaryWeight = -1f
            var layerMask = 0
            var maxRoleStrength = 0f

            var j = i
            while (j < n) {
                val idx = order[j]
                if (qp.timeSec[idx] - anchorTime > DEDUP_WINDOW_SEC) break
                val ch = qp.channel[idx]
                val str = qp.strength[idx]
                val bit = 1 shl ch
                layerMask = layerMask or bit

                val roleW = when (ch) {
                    0 -> str * 1.00f
                    1 -> str * 0.95f
                    2 -> str * 0.55f
                    else -> str * 1.05f
                }
                if (roleW > maxRoleStrength) maxRoleStrength = roleW

                // Prefer snapped non-hat anchor for canonical timing
                val timingPriority = roleW + (if (qp.isSnapped[idx]) 0.5f else 0f) +
                    (if (qp.isDownbeat[idx]) 0.4f else 0f) + (if (ch != 2) 0.25f else 0f)
                if (timingPriority > bestPrimaryWeight) {
                    bestPrimaryWeight = timingPriority
                    bestTime = qp.timeSec[idx]
                    bestFrame = qp.frame[idx]
                    bestBeatPos = qp.beatPos[idx]
                    bestBeatDur = qp.beatDur[idx]
                    bestSubdiv = qp.subdiv[idx]
                    bestDownbeat = qp.isDownbeat[idx]
                    bestSnapped = qp.isSnapped[idx]
                }
                j++
            }
            i = j

            val distinctLayers = Integer.bitCount(layerMask)
            val oRole = (maxRoleStrength + 0.12f * (distinctLayers - 1)).coerceIn(0f, 1f)

            val mWeight = if (!bestSnapped) {
                0.15f
            } else {
                when {
                    bestDownbeat && bestSubdiv < 0.02f -> 1.00f
                    bestSubdiv < 0.02f -> 0.85f
                    abs(bestSubdiv - 0.5f) < 0.03f -> 0.58f
                    abs(bestSubdiv - (1f / 3f)) < 0.03f || abs(bestSubdiv - (2f / 3f)) < 0.03f ->
                        if (isCompound68) 0.62f else 0.48f
                    abs(bestSubdiv - 0.25f) < 0.03f -> 0.30f
                    abs(bestSubdiv - 0.75f) < 0.03f -> 0.34f
                    else -> 0.55f // swing off-beat alpha
                }
            }

            val qFrame = (bestTime * hopHz).roundToInt().coerceIn(0, maxValidFrame)
            val rawPitch = mir.pitchMidi[qFrame]
            val rawConf = mir.pitchConfidence[qFrame]
            val pMidi = if (rawPitch.isFinite() && rawPitch > 0f) rawPitch else 0f
            val pConf = if (rawConf.isFinite()) rawConf.coerceIn(0f, 1f) else 0f
            val pNorm = if (pConf >= PITCH_CONF_MIN && pMidi > 0f) {
                (0.40f + 0.60f * ((pMidi - 36f) / 48f).coerceIn(0f, 1f)) * pConf
            } else {
                0f
            }

            val iDownbeat = if (bestDownbeat) 1f else 0f
            val baseSalience = (wOnset * oRole + wMetric * mWeight + wPitch * pNorm + wDownbeat * iDownbeat)
                .coerceIn(0f, 1.2f)
            val hasMlNote = mir.proMlUsed && mir.mlNoteProb.size > maxValidFrame
            val hasMlChord = mir.proMlUsed && mir.mlChordProb.size > maxValidFrame
            val mlNotePeak = if (hasMlNote) localMaxRange(mir.mlNoteProb, qFrame - 3, qFrame + 3, maxValidFrame) else 0f
            val mlChordPeak = if (hasMlChord) localMaxRange(mir.mlChordProb, qFrame - 3, qFrame + 3, maxValidFrame) else 0f
            val salience = if (hasMlNote) {
                (0.55f * baseSalience + 0.45f * mlNotePeak).coerceIn(0f, 1.2f)
            } else {
                baseSalience
            }

            // Resolve structural section with advancing cursor (O(1) amortized)
            var secKind = SectionKind.VERSE.ordinal
            var secIdx = -1
            if (sections.isNotEmpty()) {
                while (secCursor < sections.size - 1 && bestTime >= sections[secCursor].endSec) {
                    secCursor++
                }
                val sec = sections[secCursor]
                if (bestTime >= sec.startSec - 0.05f && bestTime <= sec.endSec + 0.05f) {
                    secKind = sec.kind.ordinal
                    secIdx = secCursor
                }
            }

            val is16th = bestSnapped && (abs(bestSubdiv - 0.25f) < 0.03f || abs(bestSubdiv - 0.75f) < 0.03f)
            val dst = out.size
            out.ensureCapacity(dst + 1)
            out.timeSec[dst] = bestTime
            out.frame[dst] = qFrame
            out.beatPos[dst] = bestBeatPos
            out.beatDur[dst] = bestBeatDur
            out.layerMask[dst] = layerMask
            out.salience[dst] = salience
            out.onsetRole[dst] = oRole
            out.pitchMidi[dst] = pMidi
            out.pitchConf[dst] = pConf
            out.isDownbeat[dst] = bestDownbeat
            out.isChordCandidate[dst] = distinctLayers >= 2 || mlChordPeak >= 0.55f
            out.sectionKind[dst] = secKind
            out.sectionIdx[dst] = secIdx
            out.isSixteenth[dst] = is16th
            out.size = dst + 1
        }
        return out
    }

    // -------------------------------------------------------------------------
    // Keyfall-Net High-Confidence Onset Rescue (Snapped to BeatGrid)
    // -------------------------------------------------------------------------

    private fun rescueMlNoteOnsetEvents(
        events: EventBuffer,
        beatGrid: BeatGrid?,
        phraseModels: PhraseModels,
        mir: KfMirData,
        hopHz: Int,
        maxValidFrame: Int,
        maxAllowedTimeSec: Float,
        difficulty: Difficulty,
        isCompound68: Boolean,
    ): EventBuffer {
        if (!mir.proMlUsed || beatGrid == null || mir.mlNoteProb.size <= maxValidFrame || maxValidFrame < 8) {
            return events
        }
        val mlNote = mir.mlNoteProb
        val mlChord = if (mir.mlChordProb.size > maxValidFrame) mir.mlChordProb else null
        val threshold = when (difficulty) {
            Difficulty.EASY -> 0.72f
            Difficulty.MEDIUM, Difficulty.ENDLESS -> 0.62f
            Difficulty.HARD -> 0.56f
        }
        val dupTolSec = max(0.065f, minEventGapSec(difficulty))
        val minFrame = (KfMirData.MIN_FIRST_NOTE_SEC * hopHz).roundToInt().coerceAtLeast(4)
        val maxFrame = min(maxValidFrame - 4, (maxAllowedTimeSec * hopHz).roundToInt())
        if (maxFrame <= minFrame) return events

        val sections = mir.sections
        var evCursor = 0
        var secCursor = 0
        var lastAddedTime = -10f
        var added: EventBuffer? = null

        var i = minFrame
        while (i <= maxFrame) {
            val p = mlNote[i]
            if (!p.isFinite() || p < threshold) {
                i++
                continue
            }
            var isPeak = true
            for (k in max(0, i - 4)..min(maxValidFrame, i + 4)) {
                val nb = mlNote[k]
                if (nb.isFinite() && (nb > p || (k < i && nb == p))) {
                    isPeak = false
                    break
                }
            }
            if (!isPeak) {
                i++
                continue
            }

            val rawTime = i.toFloat() / hopHz.toFloat()
            val loc = beatGrid.locate(rawTime)
            val phraseIdx = findPhraseIndex(rawTime, phraseModels)
            val model = phraseModels.model[phraseIdx]
            val swingAlpha = phraseModels.swingAlpha[phraseIdx]
            val beatDur = loc.beatDur

            var bestSubdiv = 0f
            var bestDist = Float.POSITIVE_INFINITY
            when (model) {
                GridSubdivisionModel.BINARY -> {
                    val suppress16ths = difficulty == Difficulty.EASY || 0.25f * beatDur < FAST_16TH_MIN_SEC
                    val subdivs = if (suppress16ths) BINARY_EIGHTH_SUBDIVS else BINARY_SUBDIVS
                    for (s in subdivs) {
                        val d = abs(loc.frac - s)
                        if (d < bestDist) {
                            bestDist = d
                            bestSubdiv = s
                        }
                    }
                }
                GridSubdivisionModel.TRIPLET -> {
                    for (s in TRIPLET_SUBDIVS) {
                        val d = abs(loc.frac - s)
                        if (d < bestDist) {
                            bestDist = d
                            bestSubdiv = s
                        }
                    }
                }
                GridSubdivisionModel.SWING -> {
                    val d0 = loc.frac
                    val dA = abs(loc.frac - swingAlpha)
                    val d1 = abs(1f - loc.frac)
                    if (d0 <= dA && d0 <= d1) { bestSubdiv = 0f; bestDist = d0 }
                    else if (dA <= d1) { bestSubdiv = swingAlpha; bestDist = dA }
                    else { bestSubdiv = 1f; bestDist = d1 }
                }
            }

            val snappedTime = loc.beatStartSec + bestSubdiv * beatDur
            val snapErr = abs(rawTime - snappedTime)
            val snapTol = min(SNAP_TOL_MAX_SEC, beatDur * 0.16f)
            if (snapErr <= snapTol &&
                snappedTime in KfMirData.MIN_FIRST_NOTE_SEC..maxAllowedTimeSec &&
                snappedTime - lastAddedTime >= dupTolSec
            ) {
                val resBeatIdx = if (bestSubdiv >= 0.999f) loc.beatIdx + 1 else loc.beatIdx
                val resSubdiv = if (bestSubdiv >= 0.999f) 0f else bestSubdiv
                if (!(difficulty == Difficulty.EASY && isCompound68 && abs(resSubdiv - (1f / 3f)) < 0.03f)) {
                    while (evCursor < events.size && events.timeSec[evCursor] < snappedTime - dupTolSec) {
                        evCursor++
                    }
                    var isDup = false
                    var c = evCursor
                    while (c < events.size && events.timeSec[c] <= snappedTime + dupTolSec) {
                        if (abs(events.timeSec[c] - snappedTime) < dupTolSec) {
                            isDup = true
                            break
                        }
                        c++
                    }
                    if (!isDup) {
                        var secKind = SectionKind.VERSE.ordinal
                        var secIdx = -1
                        if (sections.isNotEmpty()) {
                            while (secCursor < sections.size - 1 && snappedTime >= sections[secCursor].endSec) {
                                secCursor++
                            }
                            val sec = sections[secCursor]
                            if (snappedTime >= sec.startSec - 0.05f && snappedTime <= sec.endSec + 0.05f) {
                                secKind = sec.kind.ordinal
                                secIdx = secCursor
                            }
                        }
                        val qFrame = (snappedTime * hopHz).roundToInt().coerceIn(0, maxValidFrame)
                        val visBass = if (qFrame in mir.visBass.indices) sanitizePositive(mir.visBass[qFrame]) else 0f
                        val visMid = if (qFrame in mir.visMid.indices) sanitizePositive(mir.visMid[qFrame]) else 0f
                        val rawPitch = if (qFrame in mir.pitchMidi.indices) mir.pitchMidi[qFrame] else 0f
                        val rawConf = if (qFrame in mir.pitchConfidence.indices) mir.pitchConfidence[qFrame] else 0f
                        val mlChordPeak = if (mlChord != null) localMaxRange(mlChord, qFrame - 3, qFrame + 3, maxValidFrame) else 0f

                        val dstBuf = added ?: EventBuffer(64).also { added = it }
                        val dst = dstBuf.size
                        dstBuf.ensureCapacity(dst + 1)
                        dstBuf.timeSec[dst] = snappedTime
                        dstBuf.frame[dst] = qFrame
                        dstBuf.beatPos[dst] = resBeatIdx + resSubdiv
                        dstBuf.beatDur[dst] = beatGrid.beatDurAt(resBeatIdx)
                        dstBuf.layerMask[dst] = if (visBass >= visMid) LAYER_KICK else LAYER_MELODY
                        dstBuf.salience[dst] = p.coerceIn(0.45f, 1.0f)
                        dstBuf.onsetRole[dst] = p.coerceIn(0.45f, 1.0f)
                        dstBuf.pitchMidi[dst] = if (rawPitch.isFinite() && rawPitch > 0f) rawPitch else 0f
                        dstBuf.pitchConf[dst] = if (rawConf.isFinite()) rawConf.coerceIn(0f, 1f) else 0f
                        dstBuf.isDownbeat[dst] = resSubdiv < 0.01f && beatGrid.isDownbeat(resBeatIdx)
                        dstBuf.isChordCandidate[dst] = mlChordPeak >= 0.55f
                        dstBuf.sectionKind[dst] = secKind
                        dstBuf.sectionIdx[dst] = secIdx
                        dstBuf.isSixteenth[dst] = model == GridSubdivisionModel.BINARY &&
                            (abs(resSubdiv - 0.25f) < 0.02f || abs(resSubdiv - 0.75f) < 0.02f)
                        dstBuf.size = dst + 1
                        lastAddedTime = snappedTime
                    }
                }
            }
            i += 5
        }

        val addedBuf = added ?: return events
        if (addedBuf.size == 0) return events
        return mergeEventBuffers(events, addedBuf)
    }

    private fun localMaxRange(arr: FloatArray, from: Int, to: Int, maxValid: Int): Float {
        val lo = max(0, from)
        val hi = min(maxValid, to)
        var best = 0f
        for (k in lo..hi) {
            val v = arr[k]
            if (v.isFinite() && v > best) best = v
        }
        return best
    }

    // -------------------------------------------------------------------------
    // Chorus/Drop Climax Density Floor & Beat-Grid Gap Backfill
    // -------------------------------------------------------------------------

    private fun backfillChorusClimaxEvents(
        events: EventBuffer,
        beatGrid: BeatGrid?,
        phraseModels: PhraseModels,
        mir: KfMirData,
        hopHz: Int,
        maxValidFrame: Int,
        maxAllowedTimeSec: Float,
        difficulty: Difficulty,
        endlessLap: Int,
    ): EventBuffer {
        val sections = mir.sections
        if (beatGrid == null || sections.isEmpty() || events.size == 0) return events

        val n = events.size
        val secEventCounts = IntArray(sections.size)
        for (i in 0 until n) {
            val sIdx = events.sectionIdx[i]
            if (sIdx in sections.indices) {
                secEventCounts[sIdx]++
            }
        }

        // Median VERSE event density (events/sec); 0f when no valid VERSE exists
        val verseRates = FloatArray(sections.size)
        var verseCount = 0
        for (sIdx in sections.indices) {
            val sec = sections[sIdx]
            if (sec.kind != SectionKind.VERSE) continue
            val dur = sec.endSec - sec.startSec
            if (!dur.isFinite() || dur < 0.5f) continue
            verseRates[verseCount++] = secEventCounts[sIdx].toFloat() / dur
        }
        val rawVerseNps = if (verseCount > 0) {
            if (verseCount % 2 == 1) {
                quickSelectMedian(verseRates, verseCount)
            } else {
                val hi = quickSelectMedian(verseRates, verseCount)
                var lo = Float.NEGATIVE_INFINITY
                val half = verseCount ushr 1
                for (k in 0 until half) {
                    if (verseRates[k] > lo) lo = verseRates[k]
                }
                0.5f * (lo + hi)
            }
        } else {
            0f
        }
        val maxVerseNps = sectionMaxEventsIn2s(difficulty, SectionKind.VERSE.ordinal, endlessLap).toFloat() /
            DENSITY_WINDOW_SEC
        val maxChorusNps = sectionMaxEventsIn2s(difficulty, SectionKind.CHORUS_DROP.ordinal, endlessLap).toFloat() /
            DENSITY_WINDOW_SEC
        val verseNps = min(rawVerseNps, maxVerseNps)
        val targetChorusNps = min(maxChorusNps, max(CHORUS_MIN_TARGET_NPS, verseNps * CHORUS_VERSE_DENSITY_MULT))

        val dupTolSec = max(CHORUS_BACKFILL_MIN_DUP_SEC, minEventGapSec(difficulty))
        val allowHalfBeats = difficulty != Difficulty.EASY
        val gridTimes = beatGrid.times
        val gridIndices = beatGrid.indices
        val gridDownbeats = beatGrid.downbeats
        val gridSize = beatGrid.size

        var added: EventBuffer? = null
        var lastAddedTime = -10f
        var prevSecEnd = Float.NEGATIVE_INFINITY
        var bCursor = 0
        var evCursor = 0

        for (sIdx in sections.indices) {
            val sec = sections[sIdx]
            if (sec.kind != SectionKind.CHORUS_DROP) continue
            val rawDur = sec.endSec - sec.startSec
            if (!rawDur.isFinite() || rawDur < CHORUS_MIN_DURATION_SEC) continue
            val secStart = max(max(sec.startSec, KfMirData.MIN_FIRST_NOTE_SEC), prevSecEnd)
            val secEnd = min(sec.endSec, maxAllowedTimeSec)
            if (secEnd <= secStart) continue
            prevSecEnd = max(prevSecEnd, secEnd)

            val chorusNps = secEventCounts[sIdx].toFloat() / rawDur
            val needsDensityFill = chorusNps < targetChorusNps

            while (evCursor < n && events.timeSec[evCursor] < secStart) {
                evCursor++
            }
            var hasGap = false
            var prevT = secStart
            var scan = evCursor
            var eventsInSecWindow = 0
            while (scan < n && events.timeSec[scan] <= secEnd) {
                val et = events.timeSec[scan]
                val localBd = events.beatDur[scan].coerceIn(0.18f, 1.50f)
                if (et - prevT > CHORUS_MAX_GAP_BEAT_MULT * localBd) {
                    hasGap = true
                }
                prevT = et
                eventsInSecWindow++
                scan++
            }
            val tailBd = if (eventsInSecWindow > 0) {
                events.beatDur[scan - 1].coerceIn(0.18f, 1.50f)
            } else {
                beatGrid.locate(secStart).beatDur
            }
            if (secEnd - prevT > CHORUS_MAX_GAP_BEAT_MULT * tailBd) {
                hasGap = true
            }
            if (!needsDensityFill && !hasGap) continue

            while (bCursor < gridSize && gridTimes[bCursor] < secStart - 1.5f) {
                bCursor++
            }
            var localBCursor = bCursor
            var localEvCursor = evCursor
            while (localBCursor < gridSize) {
                val beatT = gridTimes[localBCursor]
                if (beatT > secEnd) break
                val slotBeatDur = if (localBCursor + 1 < gridSize) {
                    (gridTimes[localBCursor + 1] - beatT).coerceAtLeast(0.12f)
                } else {
                    beatGrid.beatDurAt(gridIndices[localBCursor])
                }
                val canAddHalf = allowHalfBeats &&
                    localBCursor + 1 < gridSize &&
                    slotBeatDur >= CHORUS_HALF_BEAT_MIN_DUR_SEC

                val subdivCount = if (canAddHalf) 2 else 1
                for (subIdx in 0 until subdivCount) {
                    val subdiv = if (subIdx == 0) 0f else 0.5f
                    val candTime = if (subIdx == 0) beatT else beatT + 0.5f * slotBeatDur
                    if (candTime < secStart || candTime > secEnd) continue
                    // Only emit 0.5 half-beats inside BINARY phrases so TRIPLET/SWING TCR stays 100%
                    if (subIdx == 1) {
                        val phraseIdx = findPhraseIndex(candTime, phraseModels)
                        if (phraseModels.model[phraseIdx] != GridSubdivisionModel.BINARY) continue
                    }

                    while (localEvCursor < n && events.timeSec[localEvCursor] < candTime) {
                        localEvCursor++
                    }
                    val prevEv = if (localEvCursor > 0) events.timeSec[localEvCursor - 1] else -10f
                    val nextEv = if (localEvCursor < n) events.timeSec[localEvCursor] else maxAllowedTimeSec + 10f
                    if (candTime - prevEv < dupTolSec || nextEv - candTime < dupTolSec) continue
                    if (candTime >= lastAddedTime - dupTolSec && candTime - lastAddedTime < dupTolSec) continue

                    // When overall chorus density already meets target, only fill empty gaps > 1.55 * beatDur
                    if (!needsDensityFill) {
                        val gapLeft = if (localEvCursor > 0 && prevEv >= secStart - slotBeatDur) prevEv else secStart
                        val gapRight = if (localEvCursor < n && nextEv <= secEnd + slotBeatDur) nextEv else secEnd
                        if (gapRight - gapLeft <= CHORUS_MAX_GAP_BEAT_MULT * slotBeatDur) continue
                    }

                    val f = (candTime * hopHz).roundToInt().coerceIn(0, maxValidFrame)
                    val visBass = if (f in mir.visBass.indices) sanitizePositive(mir.visBass[f]) else 0f
                    val visMid = if (f in mir.visMid.indices) sanitizePositive(mir.visMid[f]) else 0f
                    val harmE = if (f in mir.harmonicEnergy.indices) sanitizePositive(mir.harmonicEnergy[f]) else 0f
                    val energy = visBass * 0.45f + visMid * 0.40f + harmE * 0.35f
                    if (energy < CHORUS_ACTIVE_ENERGY_MIN) continue

                    val dstBuf = added ?: EventBuffer(max(16, (rawDur * 2f).toInt())).also { added = it }
                    val dst = dstBuf.size
                    dstBuf.ensureCapacity(dst + 1)
                    val rawPitch = if (f in mir.pitchMidi.indices) mir.pitchMidi[f] else 0f
                    val rawConf = if (f in mir.pitchConfidence.indices) mir.pitchConfidence[f] else 0f
                    val sal = if (subIdx == 0) CHORUS_BEAT_SALIENCE else CHORUS_HALF_BEAT_SALIENCE

                    dstBuf.timeSec[dst] = candTime
                    dstBuf.frame[dst] = f
                    dstBuf.beatPos[dst] = gridIndices[localBCursor] + subdiv
                    dstBuf.beatDur[dst] = slotBeatDur
                    dstBuf.layerMask[dst] = if (visBass >= visMid) LAYER_KICK else LAYER_MELODY
                    dstBuf.salience[dst] = sal
                    dstBuf.onsetRole[dst] = sal
                    dstBuf.pitchMidi[dst] = if (rawPitch.isFinite() && rawPitch > 0f) rawPitch else 0f
                    dstBuf.pitchConf[dst] = if (rawConf.isFinite()) rawConf.coerceIn(0f, 1f) else 0f
                    dstBuf.isDownbeat[dst] = subIdx == 0 && gridDownbeats[localBCursor]
                    dstBuf.isChordCandidate[dst] = false
                    dstBuf.sectionKind[dst] = SectionKind.CHORUS_DROP.ordinal
                    dstBuf.sectionIdx[dst] = sIdx
                    dstBuf.isSixteenth[dst] = false
                    dstBuf.size = dst + 1
                    lastAddedTime = candTime
                }
                localBCursor++
            }
            if (localBCursor > bCursor) {
                bCursor = max(0, localBCursor - 1)
            }
        }

        val addedBuf = added ?: return events
        if (addedBuf.size == 0) return events
        return mergeEventBuffers(events, addedBuf)
    }

    private fun mergeEventBuffers(a: EventBuffer, b: EventBuffer): EventBuffer {
        val total = a.size + b.size
        val out = EventBuffer(total)
        var ia = 0
        var ib = 0
        var dst = 0
        while (ia < a.size && ib < b.size) {
            if (a.timeSec[ia] <= b.timeSec[ib]) {
                copyEventRow(a, ia++, out, dst++)
            } else {
                copyEventRow(b, ib++, out, dst++)
            }
        }
        while (ia < a.size) copyEventRow(a, ia++, out, dst++)
        while (ib < b.size) copyEventRow(b, ib++, out, dst++)
        out.size = dst
        return out
    }

    private fun copyEventRow(src: EventBuffer, si: Int, dst: EventBuffer, di: Int) {
        dst.timeSec[di] = src.timeSec[si]
        dst.frame[di] = src.frame[si]
        dst.beatPos[di] = src.beatPos[si]
        dst.beatDur[di] = src.beatDur[si]
        dst.layerMask[di] = src.layerMask[si]
        dst.salience[di] = src.salience[si]
        dst.onsetRole[di] = src.onsetRole[si]
        dst.pitchMidi[di] = src.pitchMidi[si]
        dst.pitchConf[di] = src.pitchConf[si]
        dst.isDownbeat[di] = src.isDownbeat[si]
        dst.isChordCandidate[di] = src.isChordCandidate[si]
        dst.sectionKind[di] = src.sectionKind[si]
        dst.sectionIdx[di] = src.sectionIdx[si]
        dst.isSixteenth[di] = src.isSixteenth[si]
    }

    private fun minEventGapSec(difficulty: Difficulty): Float = when (difficulty) {
        Difficulty.EASY -> 0.260f
        Difficulty.MEDIUM -> 0.165f
        Difficulty.HARD -> 0.125f
        Difficulty.ENDLESS -> 0.130f
    }

    // -------------------------------------------------------------------------
    // Difficulty Filtering + Sliding 2.0 s Density-Spike Limiter
    // -------------------------------------------------------------------------

    private fun filterAndLimitDensity(
        events: EventBuffer,
        difficulty: Difficulty,
        gripMode: GripMode,
        endlessLap: Int,
    ): IntArray {
        val n = events.size
        val eligible = IntArray(n)
        var eligCount = 0

        for (i in 0 until n) {
            val mask = events.layerMask[i]
            val oRole = events.onsetRole[i]
            val sal = events.salience[i]
            val sec = events.sectionKind[i]
            val is16th = events.isSixteenth[i]

            val keep = when (difficulty) {
                Difficulty.EASY -> {
                    !is16th && (events.isDownbeat[i] || mask != LAYER_HAT || sal >= 0.55f) &&
                        (sal >= 0.30f || events.isDownbeat[i])
                }
                Difficulty.MEDIUM -> {
                    if (is16th) {
                        val strongSection = sec == SectionKind.CHORUS_DROP.ordinal || sec == SectionKind.BUILDUP.ordinal
                        oRole >= 0.48f && (strongSection || sal >= 0.48f) && mask != LAYER_HAT
                    } else {
                        mask != LAYER_HAT || sal >= 0.44f || oRole >= 0.42f
                    }
                }
                Difficulty.HARD -> {
                    sal >= 0.16f || oRole >= 0.25f || events.isDownbeat[i]
                }
                Difficulty.ENDLESS -> {
                    val t = ((endlessLap - 1) * 0.25f).coerceIn(0f, 1f)
                    if (is16th) {
                        val minO = lerp(0.45f, 0.25f, t)
                        oRole >= minO && (mask != LAYER_HAT || t >= 0.5f)
                    } else {
                        sal >= lerp(0.24f, 0.16f, t) || events.isDownbeat[i]
                    }
                }
            }
            if (keep) {
                eligible[eligCount++] = i
            }
        }

        if (eligCount == 0) return IntArray(0)

        // Sort eligible indices by salience descending (downbeats favored on ties)
        sortBySalienceDesc(eligible, eligCount, events)

        val kept = BooleanArray(n)
        val minGapSec = minEventGapSec(difficulty)
        val windowScratch = FloatArray(64)

        for (k in 0 until eligCount) {
            val idx = eligible[k]
            val t = events.timeSec[idx]
            val maxIn2s = sectionMaxEventsIn2s(difficulty, events.sectionKind[idx], endlessLap)

            // Collect kept neighbors within [t - 2.0, t + 2.0] and check minGapSec
            var tooClose = false
            var wCount = 0
            // Scan left
            var l = idx - 1
            while (l >= 0 && t - events.timeSec[l] <= DENSITY_WINDOW_SEC) {
                if (kept[l]) {
                    if (t - events.timeSec[l] < minGapSec) {
                        tooClose = true
                        break
                    }
                    if (wCount < windowScratch.size) windowScratch[wCount++] = events.timeSec[l]
                }
                l--
            }
            if (tooClose) continue

            // Reverse left half to ascending order
            var a = 0
            var b = wCount - 1
            while (a < b) {
                val tmp = windowScratch[a]
                windowScratch[a] = windowScratch[b]
                windowScratch[b] = tmp
                a++
                b--
            }

            if (wCount < windowScratch.size) windowScratch[wCount++] = t

            // Scan right
            var r = idx + 1
            while (r < n && events.timeSec[r] - t <= DENSITY_WINDOW_SEC) {
                if (kept[r]) {
                    if (events.timeSec[r] - t < minGapSec) {
                        tooClose = true
                        break
                    }
                    if (wCount < windowScratch.size) windowScratch[wCount++] = events.timeSec[r]
                }
                r++
            }
            if (tooClose) continue

            // Verify NO 2.0 s sliding window across [t - 2.0, t + 2.0] exceeds maxIn2s
            var overloaded = false
            var leftPtr = 0
            for (rightPtr in 0 until wCount) {
                val rt = windowScratch[rightPtr]
                while (rt - windowScratch[leftPtr] > DENSITY_WINDOW_SEC) {
                    leftPtr++
                }
                if (rightPtr - leftPtr + 1 > maxIn2s) {
                    overloaded = true
                    break
                }
            }
            if (!overloaded) {
                kept[idx] = true
            }
        }

        // Gather kept indices in chronological order
        var outCount = 0
        for (i in 0 until n) if (kept[i]) outCount++
        val result = IntArray(outCount)
        var dst = 0
        for (i in 0 until n) if (kept[i]) result[dst++] = i
        return result
    }

    // -------------------------------------------------------------------------
    // Exclusive HPSS Harmonic Hold Detector
    // -------------------------------------------------------------------------

    private fun detectHarmonicHolds(
        count: Int,
        mir: KfMirData,
        hopHz: Int,
        maxValidFrame: Int,
        durationSec: Float,
        difficulty: Difficulty,
        melodyPeakMask: BooleanArray,
        maxMelodyPeak: Float,
        evTime: FloatArray,
        evFrame: IntArray,
        evBeatDur: FloatArray,
        evLayerMask: IntArray,
        evSalience: FloatArray,
        evIsChordCandidate: BooleanArray,
        evHoldDur: FloatArray,
        evHoldQuality: FloatArray,
        evGlissDir: IntArray,
    ) {
        val maxHoldBeats = if (difficulty == Difficulty.EASY) 2.0f else 4.0f
        val hArr = mir.harmonicEnergy
        val pArr = mir.percussiveEnergy
        val flatArr = mir.spectralFlatness
        val pitchArr = mir.pitchMidi
        val confArr = mir.pitchConfidence
        val releaseSubdiv = if (difficulty == Difficulty.EASY) 0.5f else 0.25f
        val melodyBreakFloor = MELODY_HOLD_BREAK_REL * maxMelodyPeak
        val accLimit = when (difficulty) {
            Difficulty.EASY -> 0
            Difficulty.MEDIUM -> 2
            else -> 3
        }

        var candidateHoldCount = 0
        val holdOrder = IntArray(count)

        for (i in 0 until count) {
            val f = evFrame[i].coerceIn(0, maxValidFrame)

            // Post-transient consonant/pick/kick attack check: inspect frames [f, f + 10] (0..100 ms)
            // and pick the EARLIEST frame where tonal sustain clears the transient while keeping
            // the Hold anchored at evTime[i]. (On beat-aligned vocals/synths, HPSS median blur over
            // a co-occurring kick/snare keeps P >= H for ~50-80 ms before pure sustain emerges.)
            val probeEnd = min(maxValidFrame, f + 10)
            var fSus = -1
            for (k in f..probeEnd) {
                val hk = sanitizePositive(hArr[k])
                val pk = sanitizePositive(pArr[k])
                val flk = sanitizePositive(flatArr[k])
                if (hk > pk * 0.95f && flk < FLATNESS_MAX_ONSET && hk > HARMONIC_ABS_FLOOR) {
                    fSus = k
                    break
                }
            }
            if (fSus < 0) continue
            val hSus = sanitizePositive(hArr[fSus])
            val pSus = sanitizePositive(pArr[fSus])
            val flSus = sanitizePositive(flatArr[fSus])

            val beatDur = evBeatDur[i].coerceIn(0.18f, 1.50f)
            val maxSec = minOf(maxHoldBeats * beatDur, 4.0f, durationSec - 0.08f - evTime[i])
            if (maxSec < MIN_HOLD_SEC) continue

            val maxFrames = (maxSec * hopHz).toInt().coerceAtLeast(1)
            val endLimit = min(maxValidFrame, f + maxFrames)
            if (fSus >= endLimit) continue

            // Adaptive peak over attack window [fSus, fSus + 5]
            var localPeak = hSus
            val peakEnd = min(endLimit, fSus + 5)
            for (k in fSus..peakEnd) {
                val hk = sanitizePositive(hArr[k])
                if (hk > localPeak) localPeak = hk
            }
            val energyFloor = max(HARMONIC_ABS_FLOOR, HARMONIC_REL_FLOOR * localPeak)

            var refPitch = if (confArr[fSus] >= PITCH_CONF_MIN && pitchArr[fSus] > 0f && pitchArr[fSus].isFinite()) {
                pitchArr[fSus]
            } else {
                -1f
            }
            var prevConfPitch = refPitch
            var endFrame = fSus
            var lowEnergyStreak = 0
            var highFlatStreak = 0
            var pitchJumpStreak = 0
            var pitchJumpStartFrame = -1
            var firstConfPitch = refPitch
            var lastConfPitch = refPitch
            var confFrames = if (refPitch > 0f) 1 else 0
            var maxFrameJump = 0f

            for (k in (fSus + 1)..endLimit) {
                // Stop only on a strong new melodic attack (ignore soft vibrato ripples)
                if (k - f >= 8 && melodyPeakMask[k] && sanitizePositive(mir.onsetMelody[k]) >= melodyBreakFloor) {
                    endFrame = k - 2
                    break
                }

                val hk = sanitizePositive(hArr[k])
                if (hk < energyFloor) {
                    lowEnergyStreak++
                    if (lowEnergyStreak >= 2) {
                        endFrame = k - 2
                        break
                    }
                } else {
                    lowEnergyStreak = 0
                }

                val flk = sanitizePositive(flatArr[k])
                if (flk > FLATNESS_MAX_SUSTAIN) {
                    highFlatStreak++
                    if (highFlatStreak >= 3) {
                        endFrame = k - 3
                        break
                    }
                } else {
                    highFlatStreak = 0
                }

                val pk = pitchArr[k]
                val ck = confArr[k]
                if (ck >= PITCH_CONF_MIN && pk.isFinite() && pk > 0f) {
                    if (firstConfPitch < 0f) firstConfPitch = pk
                    if (prevConfPitch > 0f) {
                        val stepDelta = abs(pk - prevConfPitch)
                        if (stepDelta >= PITCH_STEP_JUMP_ST) {
                            if (pitchJumpStreak == 0) pitchJumpStartFrame = k
                            pitchJumpStreak++
                            if (pitchJumpStreak >= 3) {
                                endFrame = pitchJumpStartFrame - 1
                                break
                            }
                        } else {
                            pitchJumpStreak = 0
                            pitchJumpStartFrame = -1
                            if (stepDelta > maxFrameJump) {
                                maxFrameJump = stepDelta
                            }
                            prevConfPitch = pk
                            lastConfPitch = pk
                            if (refPitch < 0f) refPitch = pk
                            confFrames++
                        }
                    } else {
                        prevConfPitch = pk
                        lastConfPitch = pk
                        if (refPitch < 0f) refPitch = pk
                        confFrames++
                    }
                }
                endFrame = k
            }
            if (pitchJumpStreak > 0 && pitchJumpStartFrame > fSus) {
                endFrame = pitchJumpStartFrame - 1
            }

            val rawDur = (endFrame - f).toFloat() / hopHz.toFloat()
            if (rawDur < MIN_HOLD_SEC) continue

            // Quantize hold release tail to 1/4 or 1/8 beat grid, stopping before conflicting next note
            val releaseStepSec = beatDur * releaseSubdiv
            val minConflictGapSec = max(0.16f, releaseStepSec)
            var maxEndTime = evTime[i] + rawDur

            // Allow well-spaced single accompaniment taps on the opposite half while Hold is active
            var accCount = 0
            for (j in (i + 1) until count) {
                val nt = evTime[j]
                if (nt >= maxEndTime) break
                val isTooClose = (nt - evTime[i]) < 0.14f
                val isConflict = isTooClose || evIsChordCandidate[j] || accCount >= accLimit ||
                    (difficulty == Difficulty.EASY && accCount >= 0)
                if (isConflict) {
                    maxEndTime = min(maxEndTime, nt - minConflictGapSec)
                    break
                } else {
                    accCount++
                }
            }

            // Snap release tail to clean beat subdivision (allow tiny +15ms rounding when no conflict blocks it)
            val rawRel = maxEndTime - evTime[i]
            val hadConflictTrim = maxEndTime < evTime[i] + rawDur - 1e-4f
            val roundSlack = if (hadConflictTrim) 0.008f else min(0.020f, releaseStepSec * 0.20f)
            val snappedSteps = floor((rawRel + roundSlack) / releaseStepSec).toInt()
            val snappedDur = (snappedSteps * releaseStepSec).coerceAtMost(maxSec)
            if (snappedDur < MIN_HOLD_SEC) continue

            // Quality metric favors pure harmonic sustains on salient non-noisy onsets,
            // modulated gently by Keyfall-Net hold_sustain confidence when available.
            val harmRatio = hSus / (hSus + pSus + 1e-4f)
            val tonalPurity = (1f - flSus).coerceIn(0f, 1f)
            val durScore = (snappedDur / 1.0f).coerceIn(0.38f, 1.0f)
            var mlHoldBoost = 1f
            if (mir.proMlUsed && mir.mlHoldProb.size > maxValidFrame && endFrame > fSus) {
                var sumHp = 0f
                var cntHp = 0
                for (k in fSus..endFrame) {
                    val hv = mir.mlHoldProb[k]
                    if (hv.isFinite()) {
                        sumHp += hv.coerceIn(0f, 1f)
                        cntHp++
                    }
                }
                if (cntHp > 0) {
                    mlHoldBoost = 0.75f + 0.55f * (sumHp / cntHp)
                }
            }
            evHoldDur[i] = snappedDur
            evHoldQuality[i] = harmRatio * tonalPurity * durScore * (0.5f + 0.5f * evSalience[i]) * mlHoldBoost

            val totalSpan = max(1, endFrame - fSus)
            if (confFrames >= (totalSpan * 0.55f).toInt() &&
                firstConfPitch > 0f && lastConfPitch > 0f &&
                maxFrameJump < GLISS_MAX_FRAME_DELTA_ST
            ) {
                val netShift = lastConfPitch - firstConfPitch
                if (abs(netShift) >= GLISS_MIN_SHIFT_ST) {
                    evGlissDir[i] = if (netShift > 0f) 1 else -1
                }
            }

            holdOrder[candidateHoldCount++] = i
        }

        if (candidateHoldCount == 0) return

        // Enforce strict Hold Ratio ceiling (<= 25%, strictly <= 30% even on short charts)
        val maxHolds = if (count >= 8) {
            floor(count * MAX_HOLD_RATIO_CAP).toInt().coerceAtLeast(1)
        } else {
            floor(count * HARD_HOLD_RATIO_LIMIT).toInt()
        }
        if (candidateHoldCount > maxHolds) {
            sortHoldByQualityDesc(holdOrder, candidateHoldCount, evHoldQuality)
            for (k in maxHolds until candidateHoldCount) {
                val idx = holdOrder[k]
                evHoldDur[idx] = 0f
                evGlissDir[idx] = 0
            }
        }

        // Ensure at most 1 active Hold at any time so opposite half/lanes stay free
        var activeEnd = -1f
        for (i in 0 until count) {
            if (evHoldDur[i] < MIN_HOLD_SEC) continue
            if (evTime[i] < activeEnd - 0.001f) {
                evHoldDur[i] = 0f
                evGlissDir[i] = 0
                continue
            }
            // Trim prior hold cleanly if this new hold starts right after
            activeEnd = evTime[i] + evHoldDur[i]
        }
    }

    // -------------------------------------------------------------------------
    // Chord Allowance Check (Respects NPS Window & Anti-Jack Gaps)
    // -------------------------------------------------------------------------

    private fun computeChordAllowances(
        count: Int,
        difficulty: Difficulty,
        gripMode: GripMode,
        minJackGap: Float,
        maxTilesIn2s: Int,
        evTime: FloatArray,
        evLayerMask: IntArray,
        evSalience: FloatArray,
        evIsDownbeat: BooleanArray,
        evIsChordCandidate: BooleanArray,
        evSectionKind: IntArray,
        evHoldDur: FloatArray,
        activeHoldEndAt: FloatArray,
        outAllowPair: BooleanArray,
        outAllowTriple: BooleanArray,
    ) {
        val lastTripleTimeInit = -10f
        var lastTripleTime = lastTripleTimeInit
        val minChordNextGap = rawTileDurationSec(difficulty) * CHORD_NEXT_GAP_TILE_MULT

        // Sliding window tracking projected tile weight (1 per tap/hold, 2 per pair, 3 per triple)
        val tileWeight = IntArray(count) { 1 }

        for (i in 0 until count) {
            if (!evIsChordCandidate[i]) continue
            if (evHoldDur[i] >= MIN_HOLD_SEC) continue
            if (activeHoldEndAt[i] > 0f) continue

            val t = evTime[i]
            val mask = evLayerMask[i]
            val hasKick = (mask and LAYER_KICK) != 0
            val hasSnare = (mask and LAYER_SNARE) != 0
            val hasMel = (mask and LAYER_MELODY) != 0
            val strongLayerPair = (hasKick && (hasSnare || hasMel)) || (hasSnare && hasMel)
            val prevGap = if (i > 0) t - evTime[i - 1] else 99f
            val nextGap = if (i + 1 < count) evTime[i + 1] - t else 99f

            val isTwoThumb = gripMode == GripMode.TWO_THUMB
            val pairAllowed = when (difficulty) {
                Difficulty.EASY -> {
                    evIsDownbeat[i] && strongLayerPair && evSalience[i] >= 0.78f &&
                        prevGap >= max(0.35f, CHORD_MIN_PREV_GAP_SEC) &&
                        nextGap >= max(0.35f, minChordNextGap)
                }
                Difficulty.MEDIUM, Difficulty.ENDLESS -> {
                    val reqPrev = max(if (isTwoThumb) minJackGap else 0.105f, CHORD_MIN_PREV_GAP_SEC)
                    val reqNext = max(if (isTwoThumb) minJackGap else 0.105f, minChordNextGap)
                    (strongLayerPair || (evIsDownbeat[i] && evSalience[i] >= 0.65f)) &&
                        evSalience[i] >= 0.56f &&
                        prevGap >= reqPrev && nextGap >= reqNext
                }
                Difficulty.HARD -> {
                    val reqPrev = max(if (isTwoThumb) minJackGap else 0.085f, CHORD_MIN_PREV_GAP_SEC)
                    val reqNext = max(if (isTwoThumb) minJackGap * 0.85f else 0.085f, minChordNextGap)
                    (strongLayerPair || evIsDownbeat[i] || evSalience[i] >= 0.62f) &&
                        prevGap >= reqPrev && nextGap >= reqNext
                }
            }
            if (!pairAllowed) continue

            // Check 2.0 s window tile budget before enabling chord upgrade
            if (!canAddTileWeight(i, 1, maxTilesIn2s, count, evTime, tileWeight)) continue
            outAllowPair[i] = true
            tileWeight[i] = 2

            // Triple chords are disabled in unified universal 4-lane profile (!isTwoThumb is always false)
            if (false && difficulty == Difficulty.HARD &&
                !isTwoThumb &&
                evSectionKind[i] == SectionKind.CHORUS_DROP.ordinal &&
                evIsDownbeat[i] &&
                Integer.bitCount(mask) >= 3 &&
                evSalience[i] >= 0.72f &&
                t - lastTripleTime >= 2.0f &&
                prevGap >= 0.10f && nextGap >= 0.10f &&
                canAddTileWeight(i, 1, maxTilesIn2s, count, evTime, tileWeight)
            ) {
                outAllowTriple[i] = true
                tileWeight[i] = 3
                lastTripleTime = t
            }
        }
    }

    private fun canAddTileWeight(
        idx: Int,
        extra: Int,
        maxTilesIn2s: Int,
        count: Int,
        evTime: FloatArray,
        tileWeight: IntArray,
    ): Boolean {
        val t = evTime[idx]
        var left = idx
        while (left > 0 && t - evTime[left - 1] <= DENSITY_WINDOW_SEC) left--
        var right = idx
        while (right + 1 < count && evTime[right + 1] - t <= DENSITY_WINDOW_SEC) right++

        var l = left
        var sum = 0
        for (r in left..right) {
            sum += tileWeight[r] + if (r == idx) extra else 0
            while (evTime[r] - evTime[l] > DENSITY_WINDOW_SEC) {
                sum -= tileWeight[l] + if (l == idx) extra else 0
                l++
            }
            if (sum > maxTilesIn2s) return false
        }
        return true
    }

    // -------------------------------------------------------------------------
    // 24-State Primitive-Array Viterbi Ergonomic Solver (Zero Boxed Allocations)
    // -------------------------------------------------------------------------

    private fun runViterbi24(
        count: Int,
        difficulty: Difficulty,
        gripMode: GripMode,
        evTime: FloatArray,
        evLayerMask: IntArray,
        evSalience: FloatArray,
        evPitchMidi: FloatArray,
        evPitchConf: FloatArray,
        evDeltaPitch: FloatArray,
        evIsDownbeat: BooleanArray,
        evSectionKind: IntArray,
        evHoldDur: FloatArray,
        evGlissDir: IntArray,
        evAllowPair: BooleanArray,
        evAllowTriple: BooleanArray,
        forbiddenMask: IntArray,
        lockedSingleLane: IntArray?,
        halfBias: FloatArray,
        laneStarveBonus: FloatArray,
        outPrimary: IntArray,
        outChord: IntArray,
        outThird: IntArray,
    ) {
        if (count == 0) return
        val isTwoThumb = gripMode == GripMode.TWO_THUMB
        val isStrictJack = difficulty == Difficulty.EASY || difficulty == Difficulty.MEDIUM
        val jackGap = if (isTwoThumb) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC
        val allowOneHandPairFree = difficulty == Difficulty.HARD

        val dpPrev = FloatArray(STATE_COUNT)
        val dpCur = FloatArray(STATE_COUNT)
        val backPtr = IntArray(count * STATE_COUNT)
        val unary = FloatArray(STATE_COUNT)

        // Precompute step-0 unary costs
        computeUnaryCosts(
            step = 0,
            isTwoThumb = isTwoThumb,
            allowOneHandPairFree = allowOneHandPairFree,
            evLayerMask = evLayerMask,
            evSalience = evSalience,
            evPitchMidi = evPitchMidi,
            evPitchConf = evPitchConf,
            evIsDownbeat = evIsDownbeat,
            evSectionKind = evSectionKind,
            evHoldDur = evHoldDur,
            evGlissDir = evGlissDir,
            evAllowPair = evAllowPair,
            evAllowTriple = evAllowTriple,
            forbiddenMask = forbiddenMask,
            lockedSingleLane = lockedSingleLane,
            halfBias = halfBias,
            laneStarveBonus = laneStarveBonus,
            outUnary = unary,
        )
        for (s in 0 until STATE_COUNT) {
            dpPrev[s] = unary[s]
            backPtr[s] = -1
        }
        // If step 0 had all states banned (degenerate), relax forbiddenMask fallback
        if (allInf(dpPrev)) {
            for (s in 0 until STATE_COUNT) {
                val act = stateToAction(s, isTwoThumb)
                val noteCnt = actionNoteCount(act, isTwoThumb)
                dpPrev[s] = if (noteCnt == 1) 0f else INF_COST
            }
        }

        // Forward pass
        for (i in 1 until count) {
            val dt = evTime[i] - evTime[i - 1]
            val dPitch = evDeltaPitch[i]
            val hasPitchStep = evPitchConf[i] >= PITCH_CONF_MIN && evPitchMidi[i] > 0f &&
                evPitchConf[i - 1] >= PITCH_CONF_MIN && evPitchMidi[i - 1] > 0f
            val prevIsHold = evHoldDur[i - 1] >= MIN_HOLD_SEC
            val prevHoldActive = prevIsHold && evTime[i] < evTime[i - 1] + evHoldDur[i - 1] - 0.001f

            computeUnaryCosts(
                step = i,
                isTwoThumb = isTwoThumb,
                allowOneHandPairFree = allowOneHandPairFree,
                evLayerMask = evLayerMask,
                evSalience = evSalience,
                evPitchMidi = evPitchMidi,
                evPitchConf = evPitchConf,
                evIsDownbeat = evIsDownbeat,
                evSectionKind = evSectionKind,
                evHoldDur = evHoldDur,
                evGlissDir = evGlissDir,
                evAllowPair = evAllowPair,
                evAllowTriple = evAllowTriple,
                forbiddenMask = forbiddenMask,
                lockedSingleLane = lockedSingleLane,
                halfBias = halfBias,
                laneStarveBonus = laneStarveBonus,
                outUnary = unary,
            )

            for (ns in 0 until STATE_COUNT) {
                dpCur[ns] = INF_COST
                backPtr[i * STATE_COUNT + ns] = -1
            }

            if (isTwoThumb) {
                for (ns in 0 until STATE_COUNT) {
                    val uCost = unary[ns]
                    if (uCost >= INF_COST) continue
                    val curAct = ns / 3
                    val reqPrevHand = ns % 3
                    val curMask = T2_MASK[curAct]
                    val curHalf = T2_HALF_MASK[curAct]
                    val curHand = T2_HAND[curAct]
                    val curCenter = T2_CENTER[curAct]
                    val curIsChord = T2_IS_CHORD[curAct]

                    var best = INF_COST
                    var bestPs = -1

                    for (ps in 0 until STATE_COUNT) {
                        val pCost = dpPrev[ps]
                        if (pCost >= INF_COST) continue
                        val prevAct = ps / 3
                        val prevHand = T2_HAND[prevAct]
                        if (prevHand != reqPrevHand) continue

                        val prevMask = T2_MASK[prevAct]
                        val prevHalf = T2_HALF_MASK[prevAct]
                        val ppHand = ps % 3

                        // Immediate hold conflict hard ban
                        if (prevHoldActive && (prevHalf and curHalf) != 0) continue

                        var tr = 0f

                        // Anti-jack: < 165 ms bans same lane OR same hand
                        if (dt < jackGap) {
                            val sameLane = (prevMask and curMask) != 0
                            val sameHand = (prevHalf and curHalf) != 0
                            if (sameLane || sameHand) {
                                if (isStrictJack) continue
                                tr += if (sameLane) 45f else 22f
                            }
                        } else if (dt < 0.28f) {
                            if ((prevMask and curMask) != 0) tr += 5.5f
                            else if (curHand != 1 && curHand == prevHand) tr += 2.2f
                        }

                        // Ergonomic hand alternation & 3-in-a-row fatigue penalty
                        if (curHand != 1 && prevHand != 1) {
                            if (curHand != prevHand) {
                                tr -= 1.25f // Natural alternating hands
                            } else {
                                tr += 1.55f // Same-hand repeat
                                if (ppHand == prevHand) tr += 3.2f // 3-in-a-row same hand!
                            }
                        }

                        // Smooth 4-lane staircase / adjacent-step flow when spacing allows comfortable travel
                        if (dt >= 0.17f && !curIsChord && !T2_IS_CHORD[prevAct]) {
                            val absShift = abs(curCenter - T2_CENTER[prevAct])
                            if (absShift == 1f) {
                                tr -= 0.45f
                            } else if (absShift == 3f && dt < 0.22f) {
                                tr += 0.50f
                            }
                        }

                        // Slight post-chord breathing comfort
                        if (T2_IS_CHORD[prevAct] && dt < 0.22f && !curIsChord) {
                            tr += 0.9f
                        }

                        // Pitch contour relevance
                        if (hasPitchStep) {
                            val prevCenter = T2_CENTER[prevAct]
                            tr += pitchTransitionCost(dPitch, curCenter - prevCenter, sameLane = (prevMask and curMask) != 0, isTwoThumb = true)
                        }

                        val total = pCost + tr + uCost
                        if (total < best) {
                            best = total
                            bestPs = ps
                        }
                    }

                    dpCur[ns] = best
                    backPtr[i * STATE_COUNT + ns] = bestPs
                }
            } else {
                // FOUR_FINGER: states 0..19 are (10 standard actions * 2 directions); states 20..23 are 4 climax 3-note chords
                for (ns in 0 until STATE_COUNT) {
                    val uCost = unary[ns]
                    if (uCost >= INF_COST) continue
                    val curAct = if (ns < 20) ns ushr 1 else 10 + (ns - 20)
                    val reqDir = if (ns < 20) ns and 1 else 0
                    val curMask = F4_MASK[curAct]
                    val curCenter = F4_CENTER[curAct]

                    var best = INF_COST
                    var bestPs = -1

                    for (ps in 0 until STATE_COUNT) {
                        val pCost = dpPrev[ps]
                        if (pCost >= INF_COST) continue
                        val prevAct = if (ps < 20) ps ushr 1 else 10 + (ps - 20)
                        val prevDir = if (ps < 20) ps and 1 else -1
                        val prevMask = F4_MASK[prevAct]

                        if (prevHoldActive && (prevMask and curMask) != 0) continue

                        val prevCenter = F4_CENTER[prevAct]
                        val laneShift = curCenter - prevCenter
                        val curDir = if (laneShift > 0.05f) 1 else 0
                        if (ns < 20 && curDir != reqDir) continue

                        var tr = 0f
                        val sameLane = (prevMask and curMask) != 0

                        // Anti-jack: < 130 ms bans repeating same lane
                        if (dt < jackGap && sameLane) {
                            if (isStrictJack) continue
                            tr += 42f
                        } else if (dt < 0.24f && sameLane) {
                            tr += 4.5f
                        }

                        // Reward adjacent finger rolls & continuous staircases (0->1->2->3 / 3->2->1->0)
                        val absShift = abs(laneShift)
                        if (F4_NOTE_COUNT[curAct] == 1 && F4_NOTE_COUNT[prevAct] == 1) {
                            if (absShift == 1f) {
                                tr -= if (dt < 0.26f) 0.90f else 0.45f
                                if (prevDir == curDir) {
                                    tr -= 0.60f // Continuous staircase bonus
                                }
                            } else if (absShift == 3f && dt < 0.20f) {
                                tr += 0.8f
                            }
                        }

                        // Pitch contour relevance
                        if (hasPitchStep) {
                            tr += pitchTransitionCost(dPitch, laneShift, sameLane = sameLane, isTwoThumb = false)
                        }

                        val total = pCost + tr + uCost
                        if (total < best) {
                            best = total
                            bestPs = ps
                        }
                    }

                    dpCur[ns] = best
                    backPtr[i * STATE_COUNT + ns] = bestPs
                }
            }

            // Guaranteed fallback if strict anti-jack/hold constraints dead-ended every state
            if (allInf(dpCur)) {
                val fbMask = forbiddenMask[i]
                var bestPrevS = argMin(dpPrev)
                if (bestPrevS < 0) bestPrevS = 0
                val prevAct = stateToAction(bestPrevS, isTwoThumb)
                val prevBlock = if (isTwoThumb) T2_HALF_MASK[prevAct] else F4_MASK[prevAct]
                val prevCost = if (dpPrev[bestPrevS] < INF_COST) dpPrev[bestPrevS] else 0f

                for (l in 0 until 4) {
                    val bit = 1 shl l
                    if ((fbMask and bit) != 0) continue
                    val targetState = if (isTwoThumb) {
                        l * 3 + T2_HAND[prevAct]
                    } else {
                        val dir = if (l > F4_CENTER[prevAct]) 1 else 0
                        (l shl 1) or dir
                    }
                    val conflictPenalty = if (isTwoThumb) {
                        val hBit = if (l < 2) 0b01 else 0b10
                        if ((prevBlock and hBit) != 0) 20f else 0f
                    } else {
                        if ((prevBlock and bit) != 0) 20f else 0f
                    }
                    dpCur[targetState] = prevCost + 50f + conflictPenalty + unary[targetState].coerceAtMost(20f)
                    backPtr[i * STATE_COUNT + targetState] = bestPrevS
                }
                if (allInf(dpCur)) {
                    dpCur[0] = prevCost + 100f
                    backPtr[i * STATE_COUNT + 0] = bestPrevS
                }
            }

            // Swap dpPrev and dpCur (zero allocation!)
            for (s in 0 until STATE_COUNT) {
                dpPrev[s] = dpCur[s]
            }
        }

        // Backtrack optimal path
        var endState = argMin(dpPrev)
        if (endState < 0) endState = 0
        var s = endState
        for (i in (count - 1) downTo 0) {
            val act = stateToAction(s, isTwoThumb)
            if (isTwoThumb) {
                outPrimary[i] = T2_PRIMARY[act]
                outChord[i] = T2_CHORD[act]
                outThird[i] = -1
            } else {
                outPrimary[i] = F4_PRIMARY[act]
                outChord[i] = F4_CHORD[act]
                outThird[i] = F4_THIRD[act]
            }
            val p = backPtr[i * STATE_COUNT + s]
            s = if (p >= 0) p else 0
        }
    }

    private fun computeUnaryCosts(
        step: Int,
        isTwoThumb: Boolean,
        allowOneHandPairFree: Boolean,
        evLayerMask: IntArray,
        evSalience: FloatArray,
        evPitchMidi: FloatArray,
        evPitchConf: FloatArray,
        evIsDownbeat: BooleanArray,
        evSectionKind: IntArray,
        evHoldDur: FloatArray,
        evGlissDir: IntArray,
        evAllowPair: BooleanArray,
        evAllowTriple: BooleanArray,
        forbiddenMask: IntArray,
        lockedSingleLane: IntArray?,
        halfBias: FloatArray,
        laneStarveBonus: FloatArray,
        outUnary: FloatArray,
    ) {
        val fbMask = forbiddenMask[step]
        val layerMask = evLayerMask[step]
        val isHold = evHoldDur[step] >= MIN_HOLD_SEC
        val glissDir = evGlissDir[step]
        val allowPair = evAllowPair[step] && !isHold && fbMask == 0
        val allowTriple = evAllowTriple[step] && !isHold && fbMask == 0
        val lockedLane = lockedSingleLane?.get(step) ?: -1
        val hBias = halfBias[step]
        val starveBase = step * 4
        val sal = evSalience[step]
        val isChorus = evSectionKind[step] == SectionKind.CHORUS_DROP.ordinal
        val hasMel = (layerMask and LAYER_MELODY) != 0
        val hasKick = (layerMask and LAYER_KICK) != 0
        val hasSnare = (layerMask and LAYER_SNARE) != 0
        val hasHat = (layerMask and LAYER_HAT) != 0
        val hasPitch = evPitchConf[step] >= PITCH_CONF_MIN && evPitchMidi[step] > 0f
        val pitchLaneTarget = if (hasPitch) {
            ((evPitchMidi[step] - 42f) / 36f * 3f).coerceIn(0f, 3f)
        } else {
            -1f
        }
        val chordCost = when {
            isChorus && evIsDownbeat[step] -> -2.8f
            isChorus && sal >= 0.65f -> -1.4f
            sal >= 0.80f -> -0.8f
            else -> 0.6f
        }

        if (isTwoThumb) {
            for (s in 0 until STATE_COUNT) {
                val act = s / 3
                val mask = T2_MASK[act]
                if ((mask and fbMask) != 0) {
                    outUnary[s] = INF_COST
                    continue
                }
                val isChord = T2_IS_CHORD[act]
                if (isChord && !allowPair) {
                    outUnary[s] = INF_COST
                    continue
                }
                if (lockedLane >= 0 && (isChord || T2_PRIMARY[act] != lockedLane)) {
                    outUnary[s] = INF_COST
                    continue
                }

                var cost = 0f
                val l0 = T2_PRIMARY[act]
                val l1 = T2_CHORD[act]

                if (isChord) {
                    cost += chordCost
                } else {
                    cost += roleLaneCost(l0, hasKick, hasSnare, hasHat, hasMel, pitchLaneTarget)
                    // Soft L/R balance nudge from Pass 1 rolling 16-note window
                    cost += if (l0 < 2) hBias else -hBias
                    cost += laneStarveBonus[starveBase + l0]
                    // Room for glissando inside same hand half in 2T: rising prefers 0/2, falling prefers 1/3
                    if (isHold && glissDir > 0 && (l0 == 1 || l0 == 3)) cost += 2.2f
                    if (isHold && glissDir < 0 && (l0 == 0 || l0 == 2)) cost += 2.2f
                }
                if (l1 >= 0) {
                    cost += roleLaneCost(l1, hasKick, hasSnare, hasHat, hasMel, pitchLaneTarget) * 0.35f
                }
                outUnary[s] = cost
            }
        } else {
            for (s in 0 until STATE_COUNT) {
                val act = if (s < 20) s ushr 1 else 10 + (s - 20)
                val mask = F4_MASK[act]
                if ((mask and fbMask) != 0) {
                    outUnary[s] = INF_COST
                    continue
                }
                val noteCnt = F4_NOTE_COUNT[act]
                if (noteCnt == 2 && !allowPair) {
                    outUnary[s] = INF_COST
                    continue
                }
                if (noteCnt == 3 && !allowTriple) {
                    outUnary[s] = INF_COST
                    continue
                }
                if (lockedLane >= 0 && (noteCnt != 1 || F4_PRIMARY[act] != lockedLane)) {
                    outUnary[s] = INF_COST
                    continue
                }

                var cost = 0f
                val l0 = F4_PRIMARY[act]
                if (noteCnt == 1) {
                    cost += roleLaneCost(l0, hasKick, hasSnare, hasHat, hasMel, pitchLaneTarget)
                    cost += if (l0 < 2) hBias else -hBias
                    cost += laneStarveBonus[starveBase + l0]
                    if (isHold && glissDir > 0 && l0 == 3) cost += 2.5f
                    if (isHold && glissDir < 0 && l0 == 0) cost += 2.5f
                } else if (noteCnt == 2) {
                    cost += chordCost
                    if (!allowOneHandPairFree && F4_ONE_HAND_PAIR[act]) {
                        cost += 2.6f
                    }
                    cost += (roleLaneCost(l0, hasKick, hasSnare, hasHat, hasMel, pitchLaneTarget) +
                        roleLaneCost(F4_CHORD[act], hasKick, hasSnare, hasHat, hasMel, pitchLaneTarget)) * 0.25f
                } else {
                    cost += if (isChorus && evIsDownbeat[step]) -4.2f else -2.2f // Climax 3-note chord reward on HARD CHORUS_DROP
                }
                outUnary[s] = cost
            }
        }
    }

    private fun roleLaneCost(
        lane: Int,
        hasKick: Boolean,
        hasSnare: Boolean,
        hasHat: Boolean,
        hasMel: Boolean,
        pitchLaneTarget: Float,
    ): Float {
        var c = 0f
        if (hasKick && !hasMel) {
            c += when (lane) {
                0 -> -0.75f
                1 -> -0.50f
                2 -> 0.20f
                else -> 0.45f
            }
        }
        if (hasSnare && !hasKick) {
            c += when (lane) {
                1, 2 -> -0.45f
                else -> 0.15f
            }
        }
        if (hasHat && !hasKick && !hasMel) {
            c += when (lane) {
                3 -> -0.50f
                2 -> -0.35f
                else -> 0.25f
            }
        }
        if (hasMel) {
            if (pitchLaneTarget >= 0f) {
                c += abs(lane - pitchLaneTarget) * 0.42f
            } else {
                c += when (lane) {
                    2, 3 -> -0.45f
                    else -> 0.15f
                }
            }
        }
        return c
    }

    private fun pitchTransitionCost(
        dPitch: Float,
        laneShift: Float,
        sameLane: Boolean,
        isTwoThumb: Boolean,
    ): Float {
        return when {
            dPitch >= 1.5f -> when {
                laneShift > 0.25f -> -3.2f
                laneShift < -0.25f -> 2.4f
                else -> 1.1f
            }
            dPitch <= -1.5f -> when {
                laneShift < -0.25f -> -3.2f
                laneShift > 0.25f -> 2.4f
                else -> 1.1f
            }
            abs(dPitch) < 1.0f -> {
                if (sameLane && !isTwoThumb) -0.45f else 0f
            }
            else -> 0f
        }
    }

    private fun stateToAction(state: Int, isTwoThumb: Boolean): Int =
        if (isTwoThumb) state / 3 else if (state < 20) state ushr 1 else 10 + (state - 20)

    private fun actionNoteCount(act: Int, isTwoThumb: Boolean): Int =
        if (isTwoThumb) {
            if (T2_IS_CHORD[act]) 2 else 1
        } else {
            F4_NOTE_COUNT[act]
        }

    private fun allInf(arr: FloatArray): Boolean {
        for (v in arr) if (v < INF_COST) return false
        return true
    }

    private fun argMin(arr: FloatArray): Int {
        var bestIdx = -1
        var bestVal = INF_COST
        for (i in arr.indices) {
            if (arr[i] < bestVal) {
                bestVal = arr[i]
                bestIdx = i
            }
        }
        return bestIdx
    }

    // -------------------------------------------------------------------------
    // Motif Transfer Across mir.motifLinks & Repetition Typicality Guard
    // -------------------------------------------------------------------------

    private fun applyMotifTransfers(
        count: Int,
        mir: KfMirData,
        difficulty: Difficulty,
        gripMode: GripMode,
        evTime: FloatArray,
        evBeatPos: FloatArray,
        evHoldDur: FloatArray,
        evSectionIdx: IntArray,
        forbiddenMask: IntArray,
        lanePrimary: IntArray,
        laneChord: IntArray,
        laneThird: IntArray,
    ) {
        val sections = mir.sections
        val validLinks = mir.motifLinks
            .filter {
                it.similarity >= MOTIF_MIN_SIMILARITY &&
                    it.sourceSectionIdx in sections.indices &&
                    it.targetSectionIdx in sections.indices &&
                    it.sourceSectionIdx != it.targetSectionIdx
            }
            .sortedWith(compareBy<MotifLink> { it.targetSectionIdx }.thenByDescending { it.similarity })

        if (validLinks.isEmpty()) return

        val isTwoThumb = gripMode == GripMode.TWO_THUMB
        val jackGap = if (isTwoThumb) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC
        val appliedTarget = BooleanArray(sections.size)

        // Pre-index event ranges per section
        val secStartIdx = IntArray(sections.size) { -1 }
        val secEndIdx = IntArray(sections.size) { -1 }
        for (i in 0 until count) {
            val sIdx = evSectionIdx[i]
            if (sIdx in sections.indices) {
                if (secStartIdx[sIdx] < 0) secStartIdx[sIdx] = i
                secEndIdx[sIdx] = i
            }
        }

        for (link in validLinks) {
            val sSecIdx = link.sourceSectionIdx
            val tSecIdx = link.targetSectionIdx
            if (appliedTarget[tSecIdx]) continue
            val sStart = secStartIdx[sSecIdx]
            val sEnd = secEndIdx[sSecIdx]
            val tStart = secStartIdx[tSecIdx]
            val tEnd = secEndIdx[tSecIdx]
            if (sStart < 0 || tStart < 0) continue

            val sBaseBeat = sections[sSecIdx].startBeatIdx.toFloat()
            val tBaseBeat = sections[tSecIdx].startBeatIdx.toFloat()
            val mirror = link.mirrorLanes

            var sCursor = sStart
            for (ti in tStart..tEnd) {
                val tRel = evBeatPos[ti] - tBaseBeat
                while (sCursor < sEnd && (evBeatPos[sCursor] - sBaseBeat) < tRel - MOTIF_BEAT_TOL) {
                    sCursor++
                }
                val sRel = evBeatPos[sCursor] - sBaseBeat
                if (abs(sRel - tRel) > MOTIF_BEAT_TOL) continue

                val isTargetHold = evHoldDur[ti] >= MIN_HOLD_SEC
                var candL0 = if (mirror) 3 - lanePrimary[sCursor] else lanePrimary[sCursor]
                var candL1 = if (laneChord[sCursor] >= 0 && !isTargetHold && forbiddenMask[ti] == 0) {
                    if (mirror) 3 - laneChord[sCursor] else laneChord[sCursor]
                } else {
                    -1
                }
                var candL2 = if (laneThird[sCursor] >= 0 && !isTargetHold &&
                    forbiddenMask[ti] == 0 && difficulty == Difficulty.HARD && !isTwoThumb
                ) {
                    if (mirror) 3 - laneThird[sCursor] else laneThird[sCursor]
                } else {
                    -1
                }

                candL0 = candL0.coerceIn(0, 3)
                if (candL1 == candL0) candL1 = -1
                if (candL2 == candL0 || candL2 == candL1) candL2 = -1

                // Canonicalize pair ordering
                if (candL1 in 0..3 && candL2 < 0 && candL1 < candL0) {
                    val tmp = candL0
                    candL0 = candL1
                    candL1 = tmp
                }

                // Re-check chord rules
                if (isTwoThumb && candL1 >= 0 && ((candL0 < 2) == (candL1 < 2))) continue
                if (difficulty != Difficulty.HARD && candL2 >= 0) candL2 = -1

                val candMask = (1 shl candL0) or
                    (if (candL1 >= 0) 1 shl candL1 else 0) or
                    (if (candL2 >= 0) 1 shl candL2 else 0)

                // If target is a Hold, verify candidate lane/half does not collide with any overlapping accompaniment
                if (isTargetHold) {
                    val holdEnd = evTime[ti] + evHoldDur[ti]
                    val holdBlockMask = if (isTwoThumb) {
                        if (candL0 < 2) 0b0011 else 0b1100
                    } else {
                        1 shl candL0
                    }
                    var holdOverlap = false
                    var k = ti + 1
                    while (k < count && evTime[k] < holdEnd - 0.001f) {
                        if ((eventMaskAt(k, lanePrimary, laneChord, laneThird) and holdBlockMask) != 0) {
                            holdOverlap = true
                            break
                        }
                        k++
                    }
                    if (holdOverlap) continue
                }

                // Re-check active Hold safety
                if ((candMask and forbiddenMask[ti]) != 0) continue

                // Re-check anti-jack safety against immediate neighbors
                var safe = true
                if (ti > 0 && evTime[ti] - evTime[ti - 1] < jackGap) {
                    val prevMask = eventMaskAt(ti - 1, lanePrimary, laneChord, laneThird)
                    if (hasJackConflict(prevMask, candMask, isTwoThumb)) safe = false
                }
                if (safe && ti + 1 < count && evTime[ti + 1] - evTime[ti] < jackGap) {
                    val nextMask = eventMaskAt(ti + 1, lanePrimary, laneChord, laneThird)
                    if (hasJackConflict(candMask, nextMask, isTwoThumb)) safe = false
                }

                if (safe) {
                    lanePrimary[ti] = candL0
                    laneChord[ti] = candL1
                    laneThird[ti] = candL2
                }
            }
            appliedTarget[tSecIdx] = true
        }
    }

    private fun guardRepetitionTypicality(
        count: Int,
        gripMode: GripMode,
        sameLaneClearSec: Float,
        evTime: FloatArray,
        evHoldDur: FloatArray,
        forbiddenMask: IntArray,
        lanePrimary: IntArray,
        laneChord: IntArray,
        laneThird: IntArray,
    ) {
        if (count < 24) return
        val total4Grams = count - 3
        val seen = BooleanArray(256)
        var repCount = 0
        for (i in 0 until total4Grams) {
            val code = (lanePrimary[i] shl 6) or (lanePrimary[i + 1] shl 4) or
                (lanePrimary[i + 2] shl 2) or lanePrimary[i + 3]
            if (seen[code]) repCount++ else seen[code] = true
        }
        var typ = repCount.toFloat() / total4Grams.toFloat()
        if (typ <= REP_TYPICALITY_MAX) return

        val isTwoThumb = gripMode == GripMode.TWO_THUMB
        val jackGap = if (isTwoThumb) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC
        val seenCount = IntArray(256)
        // Deterministically diversify safe non-chord notes so rigid loops spread evenly across
        // all legal ergonomic 4-grams (without breaking holds, chords, or anti-jack ergonomics).
        var prevTyp = typ
        var pass = 0
        val maxPasses = 6
        while (typ > REP_TYPICALITY_TARGET && pass < maxPasses) {
            seenCount.fill(0)
            for (i in 0 until total4Grams) {
                val code = (lanePrimary[i] shl 6) or (lanePrimary[i + 1] shl 4) or
                    (lanePrimary[i + 2] shl 2) or lanePrimary[i + 3]
                seenCount[code]++
            }
            for (i in 0 until count) {
                if (laneChord[i] >= 0 || laneThird[i] >= 0) continue
                if (evHoldDur[i] >= MIN_HOLD_SEC) continue
                // Preserve first 16 notes on pass 0 for musical framing
                if (pass == 0 && i < 16) continue
                var h = (i * -1640531527) xor (pass * 1013904223)
                h = h xor (h ushr 15)
                if ((h and 7) >= 3 && pass < 2) continue
                val orig = lanePrimary[i]
                val curWindowFreq = if (i >= 3) {
                    seenCount[(lanePrimary[i - 3] shl 6) or (lanePrimary[i - 2] shl 4) or
                        (lanePrimary[i - 1] shl 2) or orig]
                } else {
                    1
                }
                val offset = 1 + ((h ushr 3) and 3) % 3
                var applied = -1
                var bestFreq = if (pass >= 2) curWindowFreq else Int.MAX_VALUE
                for (attempt in 0 until 3) {
                    val cand = (orig + offset + attempt) and 3
                    if (cand == orig) continue
                    val candMask = 1 shl cand
                    if ((candMask and forbiddenMask[i]) != 0) continue
                    val prevOk = i == 0 || evTime[i] - evTime[i - 1] >= jackGap ||
                        !hasJackConflict(eventMaskAt(i - 1, lanePrimary, laneChord, laneThird), candMask, isTwoThumb)
                    val nextOk = i + 1 >= count || evTime[i + 1] - evTime[i] >= jackGap ||
                        !hasJackConflict(candMask, eventMaskAt(i + 1, lanePrimary, laneChord, laneThird), isTwoThumb)
                    if (!prevOk || !nextOk) continue
                    // Respect visual same-lane clearance so sanitizer won't undo our diversification
                    var laneClear = true
                    var p = i - 1
                    while (p >= 0 && evTime[i] - evTime[p] < sameLaneClearSec) {
                        if ((eventMaskAt(p, lanePrimary, laneChord, laneThird) and candMask) != 0) {
                            laneClear = false
                            break
                        }
                        p--
                    }
                    if (laneClear) {
                        var q = i + 1
                        while (q < count && evTime[q] - evTime[i] < sameLaneClearSec) {
                            if ((eventMaskAt(q, lanePrimary, laneChord, laneThird) and candMask) != 0) {
                                laneClear = false
                                break
                            }
                            q++
                        }
                    }
                    if (!laneClear) continue
                    if (i >= 3) {
                        val newCode = (lanePrimary[i - 3] shl 6) or (lanePrimary[i - 2] shl 4) or
                            (lanePrimary[i - 1] shl 2) or cand
                        val newFreq = seenCount[newCode]
                        if (pass < 2 && seen[newCode]) continue
                        if (pass >= 2 && newFreq >= bestFreq) continue
                        bestFreq = newFreq
                        applied = cand
                        if (newFreq == 0) break
                    } else {
                        applied = cand
                        break
                    }
                }
                if (applied >= 0) {
                    if (i >= 3) {
                        val oldCode = (lanePrimary[i - 3] shl 6) or (lanePrimary[i - 2] shl 4) or
                            (lanePrimary[i - 1] shl 2) or orig
                        val newCode = (lanePrimary[i - 3] shl 6) or (lanePrimary[i - 2] shl 4) or
                            (lanePrimary[i - 1] shl 2) or applied
                        if (seenCount[oldCode] > 0) seenCount[oldCode]--
                        seenCount[newCode]++
                        seen[newCode] = true
                    }
                    lanePrimary[i] = applied
                }
            }
            seen.fill(false)
            repCount = 0
            for (i in 0 until total4Grams) {
                val code = (lanePrimary[i] shl 6) or (lanePrimary[i + 1] shl 4) or
                    (lanePrimary[i + 2] shl 2) or lanePrimary[i + 3]
                if (seen[code]) repCount++ else seen[code] = true
            }
            typ = repCount.toFloat() / total4Grams.toFloat()
            if (typ >= prevTyp - 0.002f && pass >= 4) break
            prevTyp = typ
            pass++
        }
    }

    // -------------------------------------------------------------------------
    // Final Strict Ergonomic Sanitizer + Glissando holdPath + Gold Notes
    // -------------------------------------------------------------------------

    private fun sanitizeChart(
        count: Int,
        mir: KfMirData,
        hopHz: Int,
        maxValidFrame: Int,
        durationSec: Float,
        difficulty: Difficulty,
        gripMode: GripMode,
        melodyPeakMask: BooleanArray,
        evTime: FloatArray,
        evHoldDur: FloatArray,
        lanePrimary: IntArray,
        laneChord: IntArray,
        laneThird: IntArray,
    ): ArrayList<TimedBeatNote> {
        val isTwoThumb = gripMode == GripMode.TWO_THUMB
        val jackGap = if (isTwoThumb) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC
        val sameLaneClearSec = sameLaneVisualClearSec(difficulty)
        val laneAvailableAt = FloatArray(4) { -10f }
        val prevLaneAvailBefore = FloatArray(4) { -10f }
        val activeHoldStartLaneAvail = FloatArray(4) { -10f }
        val out = ArrayList<TimedBeatNote>(count + 4)

        // Track committed events for exact hold-corridor, visual clearance, and anti-jack verification
        var activeHoldEnd = -1f
        var activeHoldHalf = -1
        var activeHoldLane = -1
        var activeHoldNoteIdx = -1
        var activeHoldAccMask = 0 // bitmask of lanes hit by accompaniment during active hold

        var prevTime = -10f
        var prevMask = 0
        var prevOutIdx = -1

        // Helper to finalize previous hold's glissando holdPath once its window has passed
        fun finalizeActiveHoldPath() {
            if (activeHoldNoteIdx < 0 || activeHoldNoteIdx >= out.size) {
                activeHoldNoteIdx = -1
                return
            }
            val hn = out[activeHoldNoteIdx]
            if (hn.isLong) {
                var startBlockMask = 0
                for (l in 0 until 4) {
                    if (l != hn.lane && activeHoldStartLaneAvail[l] > hn.timeSec + 1e-4f) {
                        startBlockMask = startBlockMask or (1 shl l)
                    }
                }
                val path = buildGlissandoHoldPath(
                    note = hn,
                    mir = mir,
                    hopHz = hopHz,
                    maxValidFrame = maxValidFrame,
                    isTwoThumb = isTwoThumb,
                    corridorBlockedMask = activeHoldAccMask or startBlockMask,
                    melodyPeakMask = melodyPeakMask,
                )
                if (path.isNotEmpty()) {
                    out[activeHoldNoteIdx] = hn.copy(holdPath = path)
                    val releaseClearAt = hn.timeSec + hn.durationSec + sameLaneClearSec
                    for (node in path) {
                        val nl = node.lane.coerceIn(0, 3)
                        if (releaseClearAt > laneAvailableAt[nl]) {
                            laneAvailableAt[nl] = releaseClearAt
                        }
                    }
                }
            }
            activeHoldNoteIdx = -1
            activeHoldAccMask = 0
        }

        for (i in 0 until count) {
            val t = evTime[i]
            if (!t.isFinite() || t < KfMirData.MIN_FIRST_NOTE_SEC || t > durationSec - 0.03f) continue

            // Close active hold once we pass its end time (updates laneAvailableAt for glissando lanes)
            if (activeHoldEnd > 0f && t >= activeHoldEnd - 0.001f) {
                finalizeActiveHoldPath()
                activeHoldEnd = -1f
                activeHoldHalf = -1
                activeHoldLane = -1
            }

            // Build multi-step visual clearance mask across ALL previously committed notes
            var visualBlockedMask = 0
            for (l in 0 until 4) {
                if (t + 1e-4f < laneAvailableAt[l]) {
                    visualBlockedMask = visualBlockedMask or (1 shl l)
                }
            }

            var dur = evHoldDur[i]
            if (!dur.isFinite() || dur < MIN_HOLD_SEC) dur = 0f
            if (dur > 0f && t + dur > durationSec - 0.03f) {
                dur = (durationSec - 0.03f - t).let { if (it >= MIN_HOLD_SEC) it else 0f }
            }

            var l0 = lanePrimary[i].coerceIn(0, 3)
            var l1 = laneChord[i]
            var l2 = laneThird[i]
            if (l1 !in 0..3 || l1 == l0) l1 = -1
            if (l2 !in 0..3 || l2 == l0 || l2 == l1) l2 = -1
            if (isTwoThumb || difficulty != Difficulty.HARD) l2 = -1
            if (dur >= MIN_HOLD_SEC) {
                l1 = -1
                l2 = -1
            }
            if (isTwoThumb && l1 in 0..3 && ((l0 < 2) == (l1 < 2))) {
                // Force cross-hand chord in unified profile
                l1 = if (l0 < 2) 2 else 1
            }
            if (l1 in 0..3 && l2 < 0 && l1 < l0) {
                val tmp = l0
                l0 = l1
                l1 = tmp
            }
            val origL0 = l0

            var isAcc = false
            var holdBlockMask = 0

            // Enforce active hold conflict ban
            if (activeHoldEnd > 0f) {
                // Cannot start a second overlapping hold
                dur = 0f
                l1 = -1
                l2 = -1
                isAcc = true
                holdBlockMask = if (isTwoThumb) {
                    if (activeHoldHalf == 0) 0b0011 else 0b1100
                } else {
                    1 shl activeHoldLane
                }
            }

            val blocked = holdBlockMask or visualBlockedMask
            val dt = t - prevTime

            // Enforce hard visual anti-overlap + hold half reservation BEFORE committing
            if (l1 in 0..3) {
                if ((blocked and (1 shl l0)) != 0 || (blocked and (1 shl l1)) != 0) {
                    // Try finding another free cross-hand chord outside blocked
                    var foundLeft = -1
                    var foundRight = -1
                    if (isTwoThumb) {
                        val freeLeft = if ((blocked and (1 shl l0)) == 0 && l0 < 2) l0
                        else if ((blocked and 0b0001) == 0) 0
                        else if ((blocked and 0b0010) == 0) 1
                        else -1
                        val freeRight = if ((blocked and (1 shl l1)) == 0 && l1 >= 2) l1
                        else if ((blocked and 0b0100) == 0) 2
                        else if ((blocked and 0b1000) == 0) 3
                        else -1
                        if (freeLeft >= 0 && freeRight >= 0) {
                            foundLeft = freeLeft
                            foundRight = freeRight
                        }
                    } else {
                        for (a in 0 until 4) {
                            if ((blocked and (1 shl a)) != 0) continue
                            if (foundLeft < 0) foundLeft = a else if (foundRight < 0) foundRight = a
                        }
                    }
                    if (foundLeft >= 0 && foundRight >= 0) {
                        l0 = foundLeft
                        l1 = foundRight
                    } else {
                        // Demote to single note on best free lane outside blocked
                        val keepCand = when {
                            (blocked and (1 shl l0)) == 0 -> l0
                            (blocked and (1 shl l1)) == 0 -> l1
                            else -> pickFreeLaneStrict(l0, blocked)
                        }
                        if (keepCand < 0) continue
                        l0 = keepCand
                        l1 = -1
                        l2 = -1
                    }
                }
            } else if ((blocked and (1 shl l0)) != 0) {
                val remapped = if (prevMask != 0 && dt < jackGap) {
                    findSafeNonJackLane(l0, prevMask, blocked, isTwoThumb)
                } else {
                    pickFreeLaneStrict(l0, blocked)
                }
                if (remapped < 0) {
                    // Only chance if blocked purely by prevNote being a chord and we can demote it below
                    val canTryDemotePrev = !isAcc && prevOutIdx >= 0 && out[prevOutIdx].isChord &&
                        out[prevOutIdx].chordLane in 0..3 && activeHoldEnd <= 0f &&
                        (holdBlockMask and (1 shl origL0)) == 0 && t + 1e-4f >= prevLaneAvailBefore[origL0]
                    if (!canTryDemotePrev) continue
                } else {
                    l0 = remapped
                }
            }

            // Enforce anti-jack against previous committed event (never shifting timeSec!)
            if (prevMask != 0 && dt < jackGap) {
                var curMask = (1 shl l0) or (if (l1 >= 0) 1 shl l1 else 0) or (if (l2 >= 0) 1 shl l2 else 0)
                val needsDemoteOrFix = (blocked and (1 shl l0)) != 0 || hasJackConflict(prevMask, curMask, isTwoThumb)
                if (needsDemoteOrFix) {
                    val remapped = findSafeNonJackLane(
                        preferred = origL0,
                        prevMask = prevMask,
                        blockedMask = blocked,
                        isTwoThumb = isTwoThumb,
                    )
                    if (remapped >= 0) {
                        l0 = remapped
                        l1 = -1
                        l2 = -1
                        curMask = 1 shl l0
                    } else if (!isAcc && prevOutIdx >= 0 && out[prevOutIdx].isChord &&
                        out[prevOutIdx].chordLane in 0..3 && activeHoldEnd <= 0f
                    ) {
                        // Demote prior chord to the opposite half from candL0 so both timings stay playable
                        val prevNote = out[prevOutIdx]
                        val candL0 = if ((holdBlockMask and (1 shl origL0)) == 0 &&
                            t + 1e-4f >= prevLaneAvailBefore[origL0]
                        ) {
                            origL0
                        } else if ((blocked and (1 shl l0)) == 0) {
                            l0
                        } else {
                            -1
                        }
                        val oppHalfPrev = if (candL0 < 0) -1 else if (candL0 < 2) {
                            if (prevNote.lane >= 2) prevNote.lane else prevNote.chordLane
                        } else {
                            if (prevNote.lane < 2) prevNote.lane else prevNote.chordLane
                        }
                        val demotedPrevOk = if (candL0 >= 0 && prevOutIdx > 0) {
                            val pp = out[prevOutIdx - 1]
                            val ppMask = (1 shl pp.lane) or
                                (if (pp.isChord && pp.chordLane in 0..3) 1 shl pp.chordLane else 0)
                            prevNote.timeSec - pp.timeSec >= jackGap ||
                                !hasJackConflict(ppMask, 1 shl oppHalfPrev, isTwoThumb)
                        } else {
                            candL0 >= 0
                        }
                        if (candL0 in 0..3 && oppHalfPrev in 0..3 &&
                            ((candL0 < 2) != (oppHalfPrev < 2)) && demotedPrevOk
                        ) {
                            val removedLane = if (prevNote.lane == oppHalfPrev) prevNote.chordLane else prevNote.lane
                            if (removedLane in 0..3) {
                                laneAvailableAt[removedLane] = prevLaneAvailBefore[removedLane]
                            }
                            out[prevOutIdx] = prevNote.copy(lane = oppHalfPrev, isChord = false, chordLane = -1)
                            prevMask = 1 shl oppHalfPrev
                            l0 = candL0
                            l1 = -1
                            l2 = -1
                        } else {
                            continue
                        }
                    } else {
                        continue
                    }
                }
            } else if ((blocked and (1 shl l0)) != 0) {
                continue
            }

            if (isAcc && activeHoldEnd > 0f) {
                activeHoldAccMask = activeHoldAccMask or (1 shl l0)
            }

            // Canonicalize chord lanes
            if (l1 in 0..3 && l2 < 0 && l1 < l0) {
                val tmp = l0
                l0 = l1
                l1 = tmp
            }

            val isChord = l1 in 0..3
            val safeChordLane = if (isChord) l1 else -1
            val noteTime = if (out.isNotEmpty() && t < out.last().timeSec) out.last().timeSec else t

            // Snapshot lane cooldowns before commit (supports exact rollback if this chord is later demoted)
            for (l in 0 until 4) prevLaneAvailBefore[l] = laneAvailableAt[l]

            prevOutIdx = out.size
            out.add(
                TimedBeatNote(
                    timeSec = noteTime,
                    durationSec = if (dur >= MIN_HOLD_SEC) dur else 0f,
                    lane = l0,
                    holdPath = emptyList(),
                    isChord = isChord,
                    chordLane = safeChordLane,
                    isAccompaniment = isAcc,
                    isGold = false,
                )
            )

            // 3rd note of rare HARD 4F climax chord (disabled in unified universal profile)
            if (l2 in 0..3 && !isTwoThumb && difficulty == Difficulty.HARD && dur < MIN_HOLD_SEC) {
                out.add(
                    TimedBeatNote(
                        timeSec = noteTime,
                        durationSec = 0f,
                        lane = l2,
                        holdPath = emptyList(),
                        isChord = true,
                        chordLane = -1,
                        isAccompaniment = false,
                        isGold = false,
                    )
                )
            }

            if (dur >= MIN_HOLD_SEC) {
                for (l in 0 until 4) activeHoldStartLaneAvail[l] = prevLaneAvailBefore[l]
                val holdClearAt = noteTime + dur + sameLaneClearSec
                if (holdClearAt > laneAvailableAt[l0]) laneAvailableAt[l0] = holdClearAt
                activeHoldEnd = noteTime + dur
                activeHoldHalf = if (l0 < 2) 0 else 1
                activeHoldLane = l0
                activeHoldNoteIdx = prevOutIdx
                activeHoldAccMask = 0
            } else {
                val tapClearAt = noteTime + sameLaneClearSec
                if (tapClearAt > laneAvailableAt[l0]) laneAvailableAt[l0] = tapClearAt
                if (safeChordLane in 0..3 && tapClearAt > laneAvailableAt[safeChordLane]) {
                    laneAvailableAt[safeChordLane] = tapClearAt
                }
            }

            prevTime = noteTime
            prevMask = (1 shl l0) or
                (if (l1 in 0..3) 1 shl l1 else 0) or
                (if (l2 in 0..3) 1 shl l2 else 0)
        }

        // Finalize last active hold's glissando path
        finalizeActiveHoldPath()
        return out
    }

    private fun buildGlissandoHoldPath(
        note: TimedBeatNote,
        mir: KfMirData,
        hopHz: Int,
        maxValidFrame: Int,
        isTwoThumb: Boolean,
        corridorBlockedMask: Int,
        melodyPeakMask: BooleanArray,
    ): List<HoldNode> {
        val fStart = (note.timeSec * hopHz).roundToInt().coerceIn(0, maxValidFrame)
        val fEnd = ((note.timeSec + note.durationSec) * hopHz).roundToInt().coerceIn(0, maxValidFrame)
        val span = fEnd - fStart
        if (span < 18) return emptyList()

        // Must have zero new melodic onset attacks inside the hold
        val innerStart = (fStart + 6).coerceAtMost(fEnd)
        val innerEnd = (fEnd - 4).coerceAtLeast(innerStart)
        for (k in innerStart..innerEnd) {
            if (melodyPeakMask[k]) return emptyList()
        }

        val pitchArr = mir.pitchMidi
        val confArr = mir.pitchConfidence
        var firstSum = 0f
        var firstCnt = 0
        var lastSum = 0f
        var lastCnt = 0
        var confCnt = 0
        var prevP = -1f
        var maxStep = 0f
        val edgeWin = max(3, span / 10)

        for (k in fStart..fEnd) {
            val ck = confArr[k]
            val pk = pitchArr[k]
            if (ck >= PITCH_CONF_MIN && pk.isFinite() && pk > 0f) {
                confCnt++
                if (k <= fStart + edgeWin) {
                    firstSum += pk
                    firstCnt++
                }
                if (k >= fEnd - edgeWin) {
                    lastSum += pk
                    lastCnt++
                }
                if (prevP > 0f) {
                    val d = abs(pk - prevP)
                    if (d > maxStep) maxStep = d
                }
                prevP = pk
            }
        }

        if (confCnt < (span * 0.60f).toInt() || firstCnt == 0 || lastCnt == 0) return emptyList()
        if (maxStep >= GLISS_MAX_FRAME_DELTA_ST) return emptyList()

        val startPitch = firstSum / firstCnt
        val endPitch = lastSum / lastCnt
        val netShift = endPitch - startPitch
        if (abs(netShift) < GLISS_MIN_SHIFT_ST) return emptyList()

        val sign = if (netShift > 0f) 1 else -1
        val startLane = note.lane.coerceIn(0, 3)
        val endLane: Int
        if (isTwoThumb) {
            val halfLo = if (startLane < 2) 0 else 2
            val halfHi = halfLo + 1
            val target = startLane + sign
            if (target !in halfLo..halfHi || (corridorBlockedMask and (1 shl target)) != 0) {
                return emptyList()
            }
            endLane = target
        } else {
            val shiftLanes = if (abs(netShift) >= 5.0f) 2 else 1
            val target = (startLane + sign * shiftLanes).coerceIn(0, 3)
            if (target == startLane) return emptyList()
            // Verify clear corridor along every traversed lane
            val lo = min(startLane, target)
            val hi = max(startLane, target)
            var clear = true
            for (l in lo..hi) {
                if (l != startLane && (corridorBlockedMask and (1 shl l)) != 0) {
                    clear = false
                    break
                }
            }
            if (!clear) {
                val singleStep = (startLane + sign).coerceIn(0, 3)
                if (singleStep == startLane || (corridorBlockedMask and (1 shl singleStep)) != 0) {
                    return emptyList()
                }
                endLane = singleStep
            } else {
                endLane = target
            }
        }

        if (endLane == startLane) return emptyList()

        return if (abs(endLane - startLane) == 2) {
            val midLane = (startLane + endLane) / 2
            listOf(
                HoldNode(progress = 0f, lane = startLane),
                HoldNode(progress = 0.5f, lane = midLane),
                HoldNode(progress = 1f, lane = endLane),
            )
        } else {
            listOf(
                HoldNode(progress = 0f, lane = startLane),
                HoldNode(progress = 1f, lane = endLane),
            )
        }
    }

    private fun applyGoldNotes(
        notes: ArrayList<TimedBeatNote>,
        goldCandidates: FloatArray,
    ): List<TimedBeatNote> {
        if (notes.isEmpty() || goldCandidates.isEmpty()) return notes

        val sortedGold = if (isSortedNonDecreasing(goldCandidates)) {
            goldCandidates
        } else {
            goldCandidates.copyOf().also { it.sort() }
        }

        var lastGoldTime = -GOLD_MIN_SPACING_SEC - 1f
        var notePtr = 0
        val n = notes.size

        for (gt in sortedGold) {
            if (!gt.isFinite() || gt < KfMirData.MIN_FIRST_NOTE_SEC) continue
            while (notePtr < n && notes[notePtr].timeSec < gt - GOLD_MATCH_TOL_SEC) {
                notePtr++
            }
            var bestIdx = -1
            var bestDist = GOLD_MATCH_TOL_SEC + 1e-5f
            var k = notePtr
            while (k < n && notes[k].timeSec <= gt + GOLD_MATCH_TOL_SEC) {
                val cand = notes[k]
                val eligible = !cand.isAccompaniment && !cand.isGold && !(cand.isChord && cand.chordLane < 0)
                if (eligible) {
                    val d = abs(cand.timeSec - gt)
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = k
                    }
                }
                k++
            }
            if (bestIdx >= 0) {
                val cand = notes[bestIdx]
                if (cand.timeSec - lastGoldTime >= GOLD_MIN_SPACING_SEC) {
                    notes[bestIdx] = cand.copy(isGold = true)
                    lastGoldTime = cand.timeSec
                }
            }
        }
        return notes
    }

    // -------------------------------------------------------------------------
    // Utility Helpers (Zero-Allocation Primitives)
    // -------------------------------------------------------------------------

    private class PeakBuffer(initialCapacity: Int) {
        var size = 0
        var frame = IntArray(initialCapacity)
        var timeSec = FloatArray(initialCapacity)
        var strength = FloatArray(initialCapacity)
        var channel = IntArray(initialCapacity)

        fun add(f: Int, t: Float, s: Float, ch: Int): Int {
            val idx = size
            if (idx >= frame.size) {
                val cap = frame.size * 2
                frame = frame.copyOf(cap)
                timeSec = timeSec.copyOf(cap)
                strength = strength.copyOf(cap)
                channel = channel.copyOf(cap)
            }
            frame[idx] = f
            timeSec[idx] = t
            strength[idx] = s
            channel[idx] = ch
            size = idx + 1
            return idx
        }
    }

    private class QuantPeakBuffer(initialCapacity: Int) {
        var size = 0
        val timeSec = FloatArray(initialCapacity)
        val frame = IntArray(initialCapacity)
        val strength = FloatArray(initialCapacity)
        val channel = IntArray(initialCapacity)
        val beatIdx = IntArray(initialCapacity)
        val beatPos = FloatArray(initialCapacity)
        val beatDur = FloatArray(initialCapacity)
        val subdiv = FloatArray(initialCapacity)
        val isDownbeat = BooleanArray(initialCapacity)
        val isSnapped = BooleanArray(initialCapacity)

        fun add(
            timeSec: Float,
            frame: Int,
            strength: Float,
            channel: Int,
            beatIdx: Int,
            beatPos: Float,
            beatDur: Float,
            subdiv: Float,
            isDownbeat: Boolean,
            isSnapped: Boolean,
        ): Int {
            val idx = size
            this.timeSec[idx] = timeSec
            this.frame[idx] = frame
            this.strength[idx] = strength
            this.channel[idx] = channel
            this.beatIdx[idx] = beatIdx
            this.beatPos[idx] = beatPos
            this.beatDur[idx] = beatDur
            this.subdiv[idx] = subdiv
            this.isDownbeat[idx] = isDownbeat
            this.isSnapped[idx] = isSnapped
            size = idx + 1
            return idx
        }
    }

    private fun hasJackConflict(prevMask: Int, curMask: Int, isTwoThumb: Boolean): Boolean {
        if ((prevMask and curMask) != 0) return true
        if (!isTwoThumb) return false
        val prevLeft = (prevMask and 0b0011) != 0
        val prevRight = (prevMask and 0b1100) != 0
        val curLeft = (curMask and 0b0011) != 0
        val curRight = (curMask and 0b1100) != 0
        return (prevLeft && curLeft) || (prevRight && curRight)
    }

    private fun eventMaskAt(
        idx: Int,
        lanePrimary: IntArray,
        laneChord: IntArray,
        laneThird: IntArray,
    ): Int {
        var m = 1 shl lanePrimary[idx]
        if (laneChord[idx] in 0..3) m = m or (1 shl laneChord[idx])
        if (laneThird[idx] in 0..3) m = m or (1 shl laneThird[idx])
        return m
    }

    private fun findSafeNonJackLane(
        preferred: Int,
        prevMask: Int,
        blockedMask: Int,
        isTwoThumb: Boolean,
    ): Int {
        // Prefer lane closest to original choice
        var best = -1
        var bestDist = 99
        for (l in 0 until 4) {
            val bit = 1 shl l
            if ((bit and blockedMask) != 0) continue
            if (hasJackConflict(prevMask, bit, isTwoThumb)) continue
            val d = abs(l - preferred)
            if (d < bestDist) {
                bestDist = d
                best = l
            }
        }
        return best
    }

    private fun pickFreeLaneStrict(preferred: Int, blockedMask: Int): Int {
        if ((blockedMask and (1 shl preferred)) == 0) return preferred
        for (d in 1..3) {
            val lo = preferred - d
            if (lo >= 0 && (blockedMask and (1 shl lo)) == 0) return lo
            val hi = preferred + d
            if (hi < 4 && (blockedMask and (1 shl hi)) == 0) return hi
        }
        return -1
    }

    private fun pickFreeLane(preferred: Int, blockedMask: Int): Int {
        if ((blockedMask and (1 shl preferred)) == 0) return preferred
        for (d in 1..3) {
            val lo = preferred - d
            if (lo >= 0 && (blockedMask and (1 shl lo)) == 0) return lo
            val hi = preferred + d
            if (hi < 4 && (blockedMask and (1 shl hi)) == 0) return hi
        }
        return preferred
    }

    private fun quickSelectMedian(arr: FloatArray, len: Int): Float {
        if (len <= 0) return 0f
        if (len == 1) return arr[0]
        val target = len ushr 1
        var left = 0
        var right = len - 1
        while (left < right) {
            val mid = (left + right) ushr 1
            // Median-of-three pivot
            val a = arr[left]
            val b = arr[mid]
            val c = arr[right]
            val pivot = when {
                (a <= b && b <= c) || (c <= b && b <= a) -> b
                (b <= a && a <= c) || (c <= a && a <= b) -> a
                else -> c
            }
            var i = left
            var j = right
            while (i <= j) {
                while (arr[i] < pivot) i++
                while (arr[j] > pivot) j--
                if (i <= j) {
                    val tmp = arr[i]
                    arr[i] = arr[j]
                    arr[j] = tmp
                    i++
                    j--
                }
            }
            if (j < target) left = i
            if (target < i) right = j
        }
        return arr[target]
    }

    private fun sortQuantPeaks(order: IntArray, qp: QuantPeakBuffer, len: Int) {
        if (len <= 1) return
        val stackLo = IntArray(64)
        val stackHi = IntArray(64)
        var sp = 0
        stackLo[sp] = 0
        stackHi[sp] = len - 1
        sp++
        while (sp > 0) {
            sp--
            val lo = stackLo[sp]
            val hi = stackHi[sp]
            if (hi - lo < 16) {
                for (i in (lo + 1)..hi) {
                    val key = order[i]
                    val kt = qp.timeSec[key]
                    val ks = qp.strength[key]
                    var j = i - 1
                    while (j >= lo) {
                        val oj = order[j]
                        val ot = qp.timeSec[oj]
                        if (ot > kt || (ot == kt && qp.strength[oj] < ks)) {
                            order[j + 1] = oj
                            j--
                        } else {
                            break
                        }
                    }
                    order[j + 1] = key
                }
                continue
            }
            val midIdx = order[(lo + hi) ushr 1]
            val pt = qp.timeSec[midIdx]
            val ps = qp.strength[midIdx]
            var i = lo
            var j = hi
            while (i <= j) {
                while (true) {
                    val oi = order[i]
                    val ot = qp.timeSec[oi]
                    if (ot < pt || (ot == pt && qp.strength[oi] > ps)) i++ else break
                }
                while (true) {
                    val oj = order[j]
                    val ot = qp.timeSec[oj]
                    if (ot > pt || (ot == pt && qp.strength[oj] < ps)) j-- else break
                }
                if (i <= j) {
                    val tmp = order[i]
                    order[i] = order[j]
                    order[j] = tmp
                    i++
                    j--
                }
            }
            val leftSize = j - lo
            val rightSize = hi - i
            if (leftSize > rightSize) {
                if (lo < j && sp < stackLo.size) { stackLo[sp] = lo; stackHi[sp] = j; sp++ }
                if (i < hi && sp < stackLo.size) { stackLo[sp] = i; stackHi[sp] = hi; sp++ }
            } else {
                if (i < hi && sp < stackLo.size) { stackLo[sp] = i; stackHi[sp] = hi; sp++ }
                if (lo < j && sp < stackLo.size) { stackLo[sp] = lo; stackHi[sp] = j; sp++ }
            }
        }
    }

    private fun sortBySalienceDesc(order: IntArray, len: Int, ev: EventBuffer) {
        if (len <= 1) return
        val stackLo = IntArray(64)
        val stackHi = IntArray(64)
        var sp = 0
        stackLo[sp] = 0
        stackHi[sp] = len - 1
        sp++
        while (sp > 0) {
            sp--
            val lo = stackLo[sp]
            val hi = stackHi[sp]
            if (hi - lo < 16) {
                for (i in (lo + 1)..hi) {
                    val key = order[i]
                    val kSal = ev.salience[key]
                    val kDb = ev.isDownbeat[key]
                    val kT = ev.timeSec[key]
                    var j = i - 1
                    while (j >= lo) {
                        val oj = order[j]
                        val oSal = ev.salience[oj]
                        val oDb = ev.isDownbeat[oj]
                        val less = oSal < kSal || (oSal == kSal && !oDb && kDb) ||
                            (oSal == kSal && oDb == kDb && ev.timeSec[oj] > kT)
                        if (less) {
                            order[j + 1] = oj
                            j--
                        } else {
                            break
                        }
                    }
                    order[j + 1] = key
                }
                continue
            }
            val midIdx = order[(lo + hi) ushr 1]
            val pSal = ev.salience[midIdx]
            val pDb = ev.isDownbeat[midIdx]
            val pT = ev.timeSec[midIdx]
            var i = lo
            var j = hi
            while (i <= j) {
                while (true) {
                    val oi = order[i]
                    val oSal = ev.salience[oi]
                    val oDb = ev.isDownbeat[oi]
                    if (oSal > pSal || (oSal == pSal && oDb && !pDb) ||
                        (oSal == pSal && oDb == pDb && ev.timeSec[oi] < pT)
                    ) i++ else break
                }
                while (true) {
                    val oj = order[j]
                    val oSal = ev.salience[oj]
                    val oDb = ev.isDownbeat[oj]
                    if (oSal < pSal || (oSal == pSal && !oDb && pDb) ||
                        (oSal == pSal && oDb == pDb && ev.timeSec[oj] > pT)
                    ) j-- else break
                }
                if (i <= j) {
                    val tmp = order[i]
                    order[i] = order[j]
                    order[j] = tmp
                    i++
                    j--
                }
            }
            val leftSize = j - lo
            val rightSize = hi - i
            if (leftSize > rightSize) {
                if (lo < j && sp < stackLo.size) { stackLo[sp] = lo; stackHi[sp] = j; sp++ }
                if (i < hi && sp < stackLo.size) { stackLo[sp] = i; stackHi[sp] = hi; sp++ }
            } else {
                if (i < hi && sp < stackLo.size) { stackLo[sp] = i; stackHi[sp] = hi; sp++ }
                if (lo < j && sp < stackLo.size) { stackLo[sp] = lo; stackHi[sp] = j; sp++ }
            }
        }
    }

    private fun sortHoldByQualityDesc(order: IntArray, len: Int, quality: FloatArray) {
        if (len <= 1) return
        val stackLo = IntArray(64)
        val stackHi = IntArray(64)
        var sp = 0
        stackLo[sp] = 0
        stackHi[sp] = len - 1
        sp++
        while (sp > 0) {
            sp--
            val lo = stackLo[sp]
            val hi = stackHi[sp]
            if (hi - lo < 16) {
                for (i in (lo + 1)..hi) {
                    val key = order[i]
                    val kq = quality[key]
                    var j = i - 1
                    while (j >= lo && quality[order[j]] < kq) {
                        order[j + 1] = order[j]
                        j--
                    }
                    order[j + 1] = key
                }
                continue
            }
            val pq = quality[order[(lo + hi) ushr 1]]
            var i = lo
            var j = hi
            while (i <= j) {
                while (quality[order[i]] > pq) i++
                while (quality[order[j]] < pq) j--
                if (i <= j) {
                    val tmp = order[i]
                    order[i] = order[j]
                    order[j] = tmp
                    i++
                    j--
                }
            }
            if (j - lo > hi - i) {
                if (lo < j && sp < stackLo.size) { stackLo[sp] = lo; stackHi[sp] = j; sp++ }
                if (i < hi && sp < stackLo.size) { stackLo[sp] = i; stackHi[sp] = hi; sp++ }
            } else {
                if (i < hi && sp < stackLo.size) { stackLo[sp] = i; stackHi[sp] = hi; sp++ }
                if (lo < j && sp < stackLo.size) { stackLo[sp] = lo; stackHi[sp] = j; sp++ }
            }
        }
    }

    private fun isSortedNonDecreasing(arr: FloatArray): Boolean {
        for (i in 1 until arr.size) {
            if (arr[i] < arr[i - 1]) return false
        }
        return true
    }

    private fun sanitizePositive(v: Float): Float = if (v.isFinite() && v > 0f) v else 0f

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}
