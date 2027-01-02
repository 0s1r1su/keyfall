package com.keyfall.app.mir

import com.keyfall.app.game.Difficulty
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// -------------------------------------------------------------------------
// Exclusive HPSS Harmonic Hold Detector
// -------------------------------------------------------------------------

internal fun computeAdaptiveHarmonicFloor(
    harmonicEnergy: FloatArray,
    maxValidFrame: Int,
): Float {
    val limit = min(maxValidFrame + 1, harmonicEnergy.size)
    if (limit <= 0) return HARMONIC_ABS_FLOOR
    val stride = max(1, limit / 2048)
    val cap = (limit / stride) + 2
    val samples = FloatArray(cap)
    var sampleCount = 0
    var f = 0
    while (f < limit) {
        if (sampleCount < cap) {
            samples[sampleCount++] = sanitizePositive(harmonicEnergy[f])
        }
        f += stride
    }
    val medianHarmonic = if (sampleCount == 0) {
        0f
    } else if (sampleCount % 2 == 1) {
        quickSelectMedian(samples, sampleCount)
    } else {
        val hi = quickSelectMedian(samples, sampleCount)
        var lo = Float.NEGATIVE_INFINITY
        val half = sampleCount ushr 1
        for (k in 0 until half) {
            if (samples[k] > lo) lo = samples[k]
        }
        0.5f * (lo + hi)
    }
    return min(HARMONIC_ABS_FLOOR, max(0.018f, medianHarmonic * 0.45f))
}

internal fun detectHarmonicHolds(
    count: Int,
    mir: KfMirData,
    hopHz: Int,
    maxValidFrame: Int,
    durationSec: Float,
    difficulty: Difficulty,
    adaptiveHarmonicFloor: Float,
    melodyPeakMask: BooleanArray,
    maxMelodyPeak: Float,
    evTime: FloatArray,
    evFrame: IntArray,
    evBeatDur: FloatArray,
    evLayerMask: IntArray,
    evSalience: FloatArray,
    evIsChordCandidate: BooleanArray,
    evDropEntryImpact: BooleanArray,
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
        // Preserve the drop-entry impact downbeat as a crisp chord rather than a sustained hold
        if (evDropEntryImpact[i]) continue
        val f = evFrame[i].coerceIn(0, maxValidFrame)

        // Post-transient consonant/pick/kick attack check: inspect frames [f, f + 10] (0..100 ms)
        // and pick the EARLIEST frame where tonal sustain clears the transient while keeping
        // the Hold anchored at evTime[i]. Strong Keyfall-Net predictions (mlHoldProb >= 0.78f)
        // can also rescue quiet harmonic holds below adaptiveHarmonicFloor.
        val hasMlHold = mir.proMlUsed && mir.mlHoldProb.size > maxValidFrame
        val probeEnd = min(maxValidFrame, f + 10)
        var fSus = -1
        var isMlRescuedOnset = false
        for (k in f..probeEnd) {
            val hk = sanitizePositive(hArr[k])
            val pk = sanitizePositive(pArr[k])
            val flk = sanitizePositive(flatArr[k])
            val standardOk = hk > pk * 0.95f && flk < FLATNESS_MAX_ONSET && hk > adaptiveHarmonicFloor
            val rescueOk = hasMlHold &&
                sanitizePositive(mir.mlHoldProb[k]) >= ML_HOLD_RESCUE_PROB &&
                flk < FLATNESS_MAX_SUSTAIN &&
                hk > ML_HOLD_RESCUE_FLOOR
            if (standardOk || rescueOk) {
                fSus = k
                isMlRescuedOnset = !standardOk && rescueOk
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
        val energyFloor = if (isMlRescuedOnset) {
            max(ML_HOLD_RESCUE_FLOOR, HARMONIC_REL_FLOOR * localPeak)
        } else {
            max(adaptiveHarmonicFloor, HARMONIC_REL_FLOOR * localPeak)
        }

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
            val effEnergyFloor = if (hasMlHold && sanitizePositive(mir.mlHoldProb[k]) >= ML_HOLD_RESCUE_PROB) {
                max(ML_HOLD_RESCUE_FLOOR, HARMONIC_REL_FLOOR * localPeak)
            } else {
                energyFloor
            }
            if (hk < effEnergyFloor) {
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
            val isConflict = isTooClose || evIsChordCandidate[j] || evDropEntryImpact[j] || accCount >= accLimit ||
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

internal fun computeChordAllowances(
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
    evDropEntryImpact: BooleanArray,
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
        val isImpact = evDropEntryImpact[i]
        if (!evIsChordCandidate[i] && !isImpact) continue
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
                (isImpact || strongLayerPair || (evIsDownbeat[i] && evSalience[i] >= 0.65f)) &&
                    (isImpact || evSalience[i] >= 0.56f) &&
                    prevGap >= reqPrev && nextGap >= reqNext
            }
            Difficulty.HARD -> {
                val reqPrev = max(if (isTwoThumb) minJackGap else 0.085f, CHORD_MIN_PREV_GAP_SEC)
                val reqNext = max(if (isTwoThumb) minJackGap * 0.85f else 0.085f, minChordNextGap)
                (isImpact || strongLayerPair || evIsDownbeat[i] || evSalience[i] >= 0.62f) &&
                    prevGap >= reqPrev && nextGap >= reqNext
            }
            Difficulty.EXPERT -> {
                val reqPrev = max(0.075f, CHORD_MIN_PREV_GAP_SEC * 0.72f)
                val reqNext = max(0.075f, minChordNextGap * 0.78f)
                (isImpact || strongLayerPair || evIsDownbeat[i] || evSalience[i] >= 0.52f) &&
                    prevGap >= reqPrev && nextGap >= reqNext
            }
        }
        if (!pairAllowed) continue

        // Check 2.0 s window tile budget before enabling chord upgrade
        if (!canAddTileWeight(i, 1, maxTilesIn2s, count, evTime, tileWeight)) continue
        outAllowPair[i] = true
        tileWeight[i] = 2

        // Triple climax chords enabled exclusively on EXPERT 4-finger profile
        if (difficulty == Difficulty.EXPERT &&
            !isTwoThumb &&
            evSectionKind[i] == SectionKind.CHORUS_DROP.ordinal &&
            evIsDownbeat[i] &&
            mask.countOneBits() >= 3 &&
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

internal fun canAddTileWeight(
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
