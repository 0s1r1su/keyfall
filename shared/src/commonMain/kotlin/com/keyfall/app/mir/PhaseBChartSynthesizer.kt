package com.keyfall.app.mir

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import kotlin.math.abs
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
        // EASY/MEDIUM/HARD/ENDLESS keep the unified 2-thumb-safe ergonomic profile;
        // EXPERT unlocks the full 4-finger profile (one-hand chords, climax triples, 130 ms anti-jack, 2-lane slides).
        val unifiedTwoThumb = difficulty != Difficulty.EXPERT
        val effectiveGripMode = if (unifiedTwoThumb) GripMode.TWO_THUMB else GripMode.FOUR_FINGER
        val fast16thMinSec = fast16thMinSecFor(difficulty)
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
                    val suppress16ths = 0.25f * beatDur < fast16thMinSec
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
                if ((difficulty == Difficulty.HARD || difficulty == Difficulty.EXPERT) &&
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
            sections = sections,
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
        val evDropEntryImpact = BooleanArray(count)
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

        // Identify the first strong downbeat entering each CHORUS_DROP for expressive impact chord + gold
        val dropEntryTimesSec = markDropEntryImpacts(
            count = count,
            sections = sections,
            difficulty = difficulty,
            gripMode = effectiveGripMode,
            evTime = evTime,
            evSalience = evSalience,
            evIsDownbeat = evIsDownbeat,
            evSectionIdx = evSectionIdx,
            outDropEntryImpact = evDropEntryImpact,
        )

        // 5. Exclusive HPSS Harmonic Hold Detector (adaptive track harmonic floor) + release quantization + Hold ratio cap
        val adaptiveHarmonicFloor = computeAdaptiveHarmonicFloor(mir.harmonicEnergy, maxValidFrame)
        detectHarmonicHolds(
            count = count,
            mir = mir,
            hopHz = hopHz,
            maxValidFrame = maxValidFrame,
            durationSec = durationSec,
            difficulty = difficulty,
            adaptiveHarmonicFloor = adaptiveHarmonicFloor,
            melodyPeakMask = melodyPeakMask,
            maxMelodyPeak = channelMax[3],
            evTime = evTime,
            evFrame = evFrame,
            evBeatDur = evBeatDur,
            evLayerMask = evLayerMask,
            evSalience = evSalience,
            evIsChordCandidate = evIsChordCandidate,
            evDropEntryImpact = evDropEntryImpact,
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
            evDropEntryImpact = evDropEntryImpact,
            evSectionKind = evSectionKind,
            evHoldDur = evHoldDur,
            activeHoldEndAt = activeHoldEndAt,
            outAllowPair = evAllowPair,
            outAllowTriple = evAllowTriple,
        )

        // 6. Two-pass 24-state primitive-array Viterbi solver
        val pitchRange = computeAdaptivePitchRange(mir, maxValidFrame, adaptiveHarmonicFloor)
        val pitchMinMidi = pitchRange.first
        val pitchMaxMidi = pitchRange.second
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
            pitchMinMidi = pitchMinMidi,
            pitchMaxMidi = pitchMaxMidi,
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
            evDropEntryImpact = evDropEntryImpact,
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
            pitchMinMidi = pitchMinMidi,
            pitchMaxMidi = pitchMaxMidi,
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
            evDropEntryImpact = evDropEntryImpact,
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
            evPitchConf = evPitchConf,
            evDeltaPitch = evDeltaPitch,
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

        // 9. Gold note placement prioritizing drop-entry impact chords, then mir.goldCandidateTimesSec (<= 0.08s match, >= 2.2s spacing)
        return applyGoldNotes(sanitized, mir.goldCandidateTimesSec, dropEntryTimesSec)
    }
}
