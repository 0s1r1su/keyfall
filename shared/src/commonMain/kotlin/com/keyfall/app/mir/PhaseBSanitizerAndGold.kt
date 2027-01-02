package com.keyfall.app.mir

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// -------------------------------------------------------------------------
// Final Strict Ergonomic Sanitizer + Glissando holdPath + Gold Notes
// -------------------------------------------------------------------------

internal fun sanitizeChart(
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
        if (isTwoThumb || (difficulty != Difficulty.HARD && difficulty != Difficulty.EXPERT)) l2 = -1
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
        if (l2 in 0..3 && (blocked and (1 shl l2)) != 0) l2 = -1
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

        // 3rd note of rare EXPERT 4F climax chord
        val emitThird = l2 in 0..3 && !isTwoThumb &&
            (difficulty == Difficulty.HARD || difficulty == Difficulty.EXPERT) && dur < MIN_HOLD_SEC
        if (emitThird) {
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
            if (emitThird && tapClearAt > laneAvailableAt[l2]) {
                laneAvailableAt[l2] = tapClearAt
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

internal fun buildGlissandoHoldPath(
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

    // Must have zero strong new melodic onset attacks inside the hold (ignore subtle vibrato bumps)
    val innerStart = (fStart + 6).coerceAtMost(fEnd)
    val innerEnd = (fEnd - 4).coerceAtLeast(innerStart)
    val melArr = mir.onsetMelody
    val pArr = mir.pitchMidi
    val cArr = mir.pitchConfidence
    var holdMaxMel = 0f
    for (k in fStart..fEnd) {
        val mv = melArr[k]
        if (mv.isFinite() && mv > holdMaxMel) holdMaxMel = mv
    }
    val strongAttackFloor = max(0.08f, melArr[fStart].coerceAtLeast(holdMaxMel) * 0.55f)
    for (k in innerStart..innerEnd) {
        if (melodyPeakMask[k]) {
            val sharpJump = k > 0 &&
                cArr[k] >= PITCH_CONF_MIN &&
                cArr[k - 1] >= PITCH_CONF_MIN &&
                abs(pArr[k] - pArr[k - 1]) >= 1.5f
            if (melArr[k] >= strongAttackFloor || sharpJump) {
                return emptyList()
            }
        }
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

internal fun applyGoldNotes(
    notes: ArrayList<TimedBeatNote>,
    goldCandidates: FloatArray,
    dropEntryTimesSec: FloatArray = FloatArray(0),
): List<TimedBeatNote> {
    if (notes.isEmpty() || (goldCandidates.isEmpty() && dropEntryTimesSec.isEmpty())) return notes

    val maxMarks = goldCandidates.size + dropEntryTimesSec.size
    val markedTimes = FloatArray(maxMarks)
    var markedCount = 0

    fun tryMarkNearestGold(targetTimes: FloatArray) {
        if (targetTimes.isEmpty()) return
        val sorted = if (isSortedNonDecreasing(targetTimes)) {
            targetTimes
        } else {
            targetTimes.copyOf().also { it.sort() }
        }
        var notePtr = 0
        val n = notes.size
        for (gt in sorted) {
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
                val candTime = notes[bestIdx].timeSec
                var spacingOk = true
                for (m in 0 until markedCount) {
                    if (abs(candTime - markedTimes[m]) < GOLD_MIN_SPACING_SEC) {
                        spacingOk = false
                        break
                    }
                }
                if (spacingOk) {
                    notes[bestIdx] = notes[bestIdx].copy(isGold = true)
                    markedTimes[markedCount++] = candTime
                }
            }
        }
    }

    // Prioritize drop-entry impact downbeats first, then fill regular gold candidates respecting >= 2.2s spacing
    tryMarkNearestGold(dropEntryTimesSec)
    tryMarkNearestGold(goldCandidates)
    return notes
}

// -------------------------------------------------------------------------
// Utility Helpers (Zero-Allocation Primitives)
// -------------------------------------------------------------------------

internal fun hasJackConflict(prevMask: Int, curMask: Int, isTwoThumb: Boolean): Boolean {
    if ((prevMask and curMask) != 0) return true
    if (!isTwoThumb) return false
    val prevLeft = (prevMask and 0b0011) != 0
    val prevRight = (prevMask and 0b1100) != 0
    val curLeft = (curMask and 0b0011) != 0
    val curRight = (curMask and 0b1100) != 0
    return (prevLeft && curLeft) || (prevRight && curRight)
}

internal fun eventMaskAt(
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

internal fun findSafeNonJackLane(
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

internal fun pickFreeLaneStrict(preferred: Int, blockedMask: Int): Int {
    if ((blockedMask and (1 shl preferred)) == 0) return preferred
    for (d in 1..3) {
        val lo = preferred - d
        if (lo >= 0 && (blockedMask and (1 shl lo)) == 0) return lo
        val hi = preferred + d
        if (hi < 4 && (blockedMask and (1 shl hi)) == 0) return hi
    }
    return -1
}

internal fun quickSelectMedian(arr: FloatArray, len: Int): Float {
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

internal fun sortQuantPeaks(order: IntArray, qp: QuantPeakBuffer, len: Int) {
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

internal fun sortBySalienceDesc(order: IntArray, len: Int, ev: EventBuffer, rankSalience: FloatArray) {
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
                val kSal = rankSalience[key]
                val kDb = ev.isDownbeat[key]
                val kT = ev.timeSec[key]
                var j = i - 1
                while (j >= lo) {
                    val oj = order[j]
                    val oSal = rankSalience[oj]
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
        val pSal = rankSalience[midIdx]
        val pDb = ev.isDownbeat[midIdx]
        val pT = ev.timeSec[midIdx]
        var i = lo
        var j = hi
        while (i <= j) {
            while (true) {
                val oi = order[i]
                val oSal = rankSalience[oi]
                val oDb = ev.isDownbeat[oi]
                if (oSal > pSal || (oSal == pSal && oDb && !pDb) ||
                    (oSal == pSal && oDb == pDb && ev.timeSec[oi] < pT)
                ) i++ else break
            }
            while (true) {
                val oj = order[j]
                val oSal = rankSalience[oj]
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

internal fun sortHoldByQualityDesc(order: IntArray, len: Int, quality: FloatArray) {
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

internal fun isSortedNonDecreasing(arr: FloatArray): Boolean {
    for (i in 1 until arr.size) {
        if (arr[i] < arr[i - 1]) return false
    }
    return true
}

internal fun sanitizePositive(v: Float): Float = if (v.isFinite() && v > 0f) v else 0f

internal fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
