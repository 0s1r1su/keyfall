package com.keyfall.app.mir

import com.keyfall.app.game.Difficulty
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// -------------------------------------------------------------------------
// 24-State Primitive-Array Viterbi Ergonomic Solver (Zero Boxed Allocations)
// -------------------------------------------------------------------------

internal fun computeAdaptivePitchRange(
    mir: KfMirData,
    maxValidFrame: Int,
    adaptiveHarmonicFloor: Float,
): Pair<Float, Float> {
    val pitchArr = mir.pitchMidi
    val confArr = mir.pitchConfidence
    val harmArr = mir.harmonicEnergy
    val melArr = mir.onsetMelody
    val limit = minOf(maxValidFrame + 1, pitchArr.size, confArr.size)
    if (limit < 16) return DEFAULT_PITCH_MIN_MIDI to DEFAULT_PITCH_MAX_MIDI

    val stride = max(1, limit / 2048)
    val cap = (limit / stride) + 2
    val melodicSamples = FloatArray(cap)
    val fallbackSamples = FloatArray(cap)
    var melCount = 0
    var fbCount = 0

    var f = 0
    while (f < limit) {
        val c = confArr[f]
        val p = pitchArr[f]
        if (c.isFinite() && c >= PITCH_CONF_MIN && p.isFinite() && p > 0f) {
            if (fbCount < cap) fallbackSamples[fbCount++] = p
            val isMelodic = (f in harmArr.indices && sanitizePositive(harmArr[f]) >= adaptiveHarmonicFloor) ||
                (f in melArr.indices && sanitizePositive(melArr[f]) > 0.02f)
            if (isMelodic && melCount < cap) {
                melodicSamples[melCount++] = p
            }
        }
        f += stride
    }

    val samples: FloatArray
    val sampleCount: Int
    if (melCount >= 16) {
        samples = melodicSamples
        sampleCount = melCount
    } else if (fbCount >= 16) {
        samples = fallbackSamples
        sampleCount = fbCount
    } else {
        return DEFAULT_PITCH_MIN_MIDI to DEFAULT_PITCH_MAX_MIDI
    }

    samples.sort(0, sampleCount)
    val p10 = samples[((sampleCount - 1) * 0.10f).toInt().coerceIn(0, sampleCount - 1)]
    val p90 = samples[((sampleCount - 1) * 0.90f).toInt().coerceIn(0, sampleCount - 1)]
    return if ((p90 - p10) >= MIN_ADAPTIVE_PITCH_SPAN_ST) {
        p10 to p90
    } else {
        DEFAULT_PITCH_MIN_MIDI to DEFAULT_PITCH_MAX_MIDI
    }
}

internal fun runViterbi24(
    count: Int,
    difficulty: Difficulty,
    gripMode: GripMode,
    pitchMinMidi: Float,
    pitchMaxMidi: Float,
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
    evDropEntryImpact: BooleanArray,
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
    val allowOneHandPairFree = difficulty == Difficulty.HARD || difficulty == Difficulty.EXPERT

    val dpPrev = FloatArray(STATE_COUNT)
    val dpCur = FloatArray(STATE_COUNT)
    val backPtr = IntArray(count * STATE_COUNT)
    val unary = FloatArray(STATE_COUNT)

    // Precompute step-0 unary costs
    computeUnaryCosts(
        step = 0,
        isTwoThumb = isTwoThumb,
        allowOneHandPairFree = allowOneHandPairFree,
        pitchMinMidi = pitchMinMidi,
        pitchMaxMidi = pitchMaxMidi,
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
        evDropEntryImpact = evDropEntryImpact,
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
            pitchMinMidi = pitchMinMidi,
            pitchMaxMidi = pitchMaxMidi,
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
            evDropEntryImpact = evDropEntryImpact,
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
                        val prevCenter = T2_CENTER[prevAct]
                        val absShift = abs(curCenter - prevCenter)
                        if (absShift == 1f) {
                            tr -= 0.45f
                            // Continue melodic sweep naturally when crossing from alternating outer/inner hands
                            if (ppHand != 1 && ppHand != prevHand && curHand != prevHand) {
                                tr -= 0.25f
                            }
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

internal fun computeUnaryCosts(
    step: Int,
    isTwoThumb: Boolean,
    allowOneHandPairFree: Boolean,
    pitchMinMidi: Float,
    pitchMaxMidi: Float,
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
    evDropEntryImpact: BooleanArray,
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
    val isDropImpact = evDropEntryImpact[step]
    val hasMel = (layerMask and LAYER_MELODY) != 0
    val hasKick = (layerMask and LAYER_KICK) != 0
    val hasSnare = (layerMask and LAYER_SNARE) != 0
    val hasHat = (layerMask and LAYER_HAT) != 0
    val hasPitch = evPitchConf[step] >= PITCH_CONF_MIN && evPitchMidi[step] > 0f
    val pitchSpan = (pitchMaxMidi - pitchMinMidi).coerceAtLeast(1f)
    val pitchLaneTarget = if (hasPitch) {
        ((evPitchMidi[step] - pitchMinMidi) / pitchSpan * 3f).coerceIn(0f, 3f)
    } else {
        -1f
    }
    val chordCost = when {
        isDropImpact -> -6.5f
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
                cost += when {
                    isDropImpact -> -7.5f
                    isChorus && evIsDownbeat[step] -> -4.2f
                    else -> -2.2f // Climax 3-note chord reward on EXPERT CHORUS_DROP
                }
            }
            outUnary[s] = cost
        }
    }
}

internal fun roleLaneCost(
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

internal fun pitchTransitionCost(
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

internal fun stateToAction(state: Int, isTwoThumb: Boolean): Int =
    if (isTwoThumb) state / 3 else if (state < 20) state ushr 1 else 10 + (state - 20)

internal fun actionNoteCount(act: Int, isTwoThumb: Boolean): Int =
    if (isTwoThumb) {
        if (T2_IS_CHORD[act]) 2 else 1
    } else {
        F4_NOTE_COUNT[act]
    }

internal fun allInf(arr: FloatArray): Boolean {
    for (v in arr) if (v < INF_COST) return false
    return true
}

internal fun argMin(arr: FloatArray): Int {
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

internal fun applyMotifTransfers(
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
                forbiddenMask[ti] == 0 && (difficulty == Difficulty.HARD || difficulty == Difficulty.EXPERT) && !isTwoThumb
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
            if (difficulty != Difficulty.HARD && difficulty != Difficulty.EXPERT && candL2 >= 0) candL2 = -1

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

internal fun guardRepetitionTypicality(
    count: Int,
    gripMode: GripMode,
    sameLaneClearSec: Float,
    evTime: FloatArray,
    evHoldDur: FloatArray,
    evPitchConf: FloatArray,
    evDeltaPitch: FloatArray,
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
    val candBuf = IntArray(3)
    val oldCodes = IntArray(4)
    val candCodes = IntArray(4)
    // Musically diversify repeated 4-grams via mirror symmetry (3 - lane) and adjacent lane
    // shifts guided by melodic contour direction, monotonically reducing overlapping 4-gram
    // collisions while preserving holds, chords, and ergonomics.
    var prevTyp = typ
    var liveRepCount = repCount
    val targetRepCount = floor(total4Grams * REP_TYPICALITY_TARGET).toInt()
    var pass = 0
    val maxPasses = 6
    while (typ > REP_TYPICALITY_TARGET && pass < maxPasses) {
        seenCount.fill(0)
        for (i in 0 until total4Grams) {
            val code = (lanePrimary[i] shl 6) or (lanePrimary[i + 1] shl 4) or
                (lanePrimary[i + 2] shl 2) or lanePrimary[i + 3]
            seenCount[code]++
        }
        val startIdx = if (pass == 0) 16 else 0
        for (i in startIdx until count) {
            if (liveRepCount <= targetRepCount) break
            if (laneChord[i] >= 0 || laneThird[i] >= 0) continue
            if (evHoldDur[i] >= MIN_HOLD_SEC) continue
            val orig = lanePrimary[i]
            val wLo = max(0, i - 3)
            val wHi = min(total4Grams - 1, i)
            var wCount = 0
            var origFreqSum = 0
            for (w in wLo..wHi) {
                val code = (lanePrimary[w] shl 6) or (lanePrimary[w + 1] shl 4) or
                    (lanePrimary[w + 2] shl 2) or lanePrimary[w + 3]
                oldCodes[wCount++] = code
                origFreqSum += seenCount[code]
                seenCount[code]--
            }
            var origCollisions = 0
            for (k in 0 until wCount) {
                val oc = oldCodes[k]
                var selfDup = false
                for (prevK in 0 until k) {
                    if (oldCodes[prevK] == oc) {
                        selfDup = true
                        break
                    }
                }
                if (seenCount[oc] > 0 || selfDup) origCollisions++
            }
            if (origCollisions == 0) {
                for (k in 0 until wCount) seenCount[oldCodes[k]]++
                continue
            }

            val preferMirrorFirst = pass == 0 || (evPitchConf[i] < PITCH_CONF_MIN)
            val pitchDir = when {
                evPitchConf[i] >= PITCH_CONF_MIN && evDeltaPitch[i] >= 0.5f -> 1
                evPitchConf[i] >= PITCH_CONF_MIN && evDeltaPitch[i] <= -0.5f -> -1
                orig < 2 -> 1
                else -> -1
            }
            val mirror = 3 - orig
            val dirNeighbor = orig + pitchDir
            val oppNeighbor = orig - pitchDir
            var candLen = 0
            fun addCand(lane: Int) {
                if (lane !in 0..3 || lane == orig) return
                for (k in 0 until candLen) if (candBuf[k] == lane) return
                candBuf[candLen++] = lane
            }
            if (preferMirrorFirst) {
                addCand(mirror)
                addCand(dirNeighbor)
                addCand(oppNeighbor)
            } else {
                addCand(dirNeighbor)
                addCand(mirror)
                addCand(oppNeighbor)
            }
            for (l in 0..3) addCand(l)

            var applied = -1
            var bestCollisions = origCollisions
            var bestFreqSum = origFreqSum
            for (attempt in 0 until candLen) {
                val cand = candBuf[attempt]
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

                lanePrimary[i] = cand
                var candCollisions = 0
                var candFreqSum = 0
                for (k in 0 until wCount) {
                    val w = wLo + k
                    val nc = (lanePrimary[w] shl 6) or (lanePrimary[w + 1] shl 4) or
                        (lanePrimary[w + 2] shl 2) or lanePrimary[w + 3]
                    candCodes[k] = nc
                    var selfDup = false
                    for (prevK in 0 until k) {
                        if (candCodes[prevK] == nc) {
                            selfDup = true
                            break
                        }
                    }
                    val cnt = seenCount[nc]
                    if (cnt > 0 || selfDup) candCollisions++
                    candFreqSum += cnt + 1
                }
                lanePrimary[i] = orig

                val improvesCollisions = candCollisions < bestCollisions
                val improvesFreqTie = pass >= 2 && candCollisions == bestCollisions && candFreqSum < bestFreqSum
                if (improvesCollisions || improvesFreqTie) {
                    bestCollisions = candCollisions
                    bestFreqSum = candFreqSum
                    applied = cand
                    if (candCollisions == 0) break
                }
            }
            if (applied >= 0) {
                lanePrimary[i] = applied
                for (k in 0 until wCount) {
                    val w = wLo + k
                    val nc = (lanePrimary[w] shl 6) or (lanePrimary[w + 1] shl 4) or
                        (lanePrimary[w + 2] shl 2) or lanePrimary[w + 3]
                    seenCount[nc]++
                    seen[nc] = true
                }
                liveRepCount -= (origCollisions - bestCollisions)
            } else {
                for (k in 0 until wCount) seenCount[oldCodes[k]]++
            }
        }
        seen.fill(false)
        repCount = 0
        for (i in 0 until total4Grams) {
            val code = (lanePrimary[i] shl 6) or (lanePrimary[i + 1] shl 4) or
                (lanePrimary[i + 2] shl 2) or lanePrimary[i + 3]
            if (seen[code]) repCount++ else seen[code] = true
        }
        liveRepCount = repCount
        typ = repCount.toFloat() / total4Grams.toFloat()
        if (typ >= prevTyp - 0.002f && pass >= 4) break
        prevTyp = typ
        pass++
    }
}
