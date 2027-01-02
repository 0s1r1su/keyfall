package com.keyfall.app.mir

import com.keyfall.app.game.Difficulty
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// -------------------------------------------------------------------------
// Beat Grid & Local Phrase Quantizer Helper
// -------------------------------------------------------------------------

internal class BeatGrid(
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

internal data class BeatLocation(
    val beatIdx: Int,
    val beatStartSec: Float,
    val beatDur: Float,
    val frac: Float,
)

internal class PhraseModels(
    val startSec: FloatArray,
    val endSec: FloatArray,
    val model: Array<GridSubdivisionModel>,
    val swingAlpha: FloatArray,
)

internal fun buildBeatGrid(mir: KfMirData, durationSec: Float): BeatGrid? {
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

internal fun selectPhraseGridModels(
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
    val firstSixteenthEvidence = FloatArray(phraseCount)
    val thirdSixteenthEvidence = FloatArray(phraseCount)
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
        if (abs(frac - 0.25f) < 0.06f) {
            firstSixteenthEvidence[idx] += w
            sixteenthEvidence[idx] += w
        } else if (abs(frac - 0.75f) < 0.06f) {
            thirdSixteenthEvidence[idx] += w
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
        // Exclude third-sixteenth hits near strong swing alphas (0.68..0.72) from cancelling SWING.
        val swingConflict16th = if (bestAlpha >= 0.675f) {
            firstSixteenthEvidence[i] * 2f
        } else {
            sixteenthEvidence[i]
        }
        val swingGain = binE > 0.01f && bestSwingE <= binE * (if (mirHasSwing) 0.88f else 0.76f) &&
            swingCount[i] >= 2 && swingConflict16th < offBeatWeight[i] * 0.35f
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

internal fun nearestSwingGridIdx(alpha: Float): Int {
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

internal fun findPhraseIndex(t: Float, pm: PhraseModels): Int =
    findPhraseIndex(t, pm.startSec, pm.endSec)

internal fun findPhraseIndex(t: Float, starts: FloatArray, ends: FloatArray): Int {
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

internal fun deduplicateLayers(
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
        Difficulty.EXPERT -> {
            wOnset = 0.60f; wMetric = 0.12f; wPitch = 0.20f; wDownbeat = 0.08f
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

        val distinctLayers = layerMask.countOneBits()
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

internal fun rescueMlNoteOnsetEvents(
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
        Difficulty.EXPERT -> 0.50f
    }
    val fast16thMinSec = fast16thMinSecFor(difficulty)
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
                val suppress16ths = difficulty == Difficulty.EASY || 0.25f * beatDur < fast16thMinSec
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

internal fun localMaxRange(arr: FloatArray, from: Int, to: Int, maxValid: Int): Float {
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

internal fun backfillChorusClimaxEvents(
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

internal fun mergeEventBuffers(a: EventBuffer, b: EventBuffer): EventBuffer {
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

internal fun copyEventRow(src: EventBuffer, si: Int, dst: EventBuffer, di: Int) {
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

internal fun minEventGapSec(difficulty: Difficulty): Float = when (difficulty) {
    Difficulty.EASY -> 0.260f
    Difficulty.MEDIUM -> 0.165f
    Difficulty.HARD -> 0.125f
    Difficulty.ENDLESS -> 0.130f
    Difficulty.EXPERT -> 0.080f
}

// -------------------------------------------------------------------------
// Difficulty Filtering + Sliding 2.0 s Density-Spike Limiter
// -------------------------------------------------------------------------

internal fun filterAndLimitDensity(
    events: EventBuffer,
    sections: List<StructuralSection>,
    difficulty: Difficulty,
    gripMode: GripMode,
    endlessLap: Int,
): IntArray {
    val n = events.size
    val eligible = IntArray(n)
    var eligCount = 0
    val buildupProgress = FloatArray(n) { 1f }
    val rankSalience = FloatArray(n)

    for (i in 0 until n) {
        val mask = events.layerMask[i]
        val oRole = events.onsetRole[i]
        val sal = events.salience[i]
        val sec = events.sectionKind[i]
        val is16th = events.isSixteenth[i]
        val isBuildup = sec == SectionKind.BUILDUP.ordinal
        val u = if (isBuildup) {
            val sIdx = events.sectionIdx[i]
            if (sIdx in sections.indices) {
                val sObj = sections[sIdx]
                val dur = sObj.endSec - sObj.startSec
                if (dur.isFinite() && dur > 0.1f) {
                    ((events.timeSec[i] - sObj.startSec) / dur).coerceIn(0f, 1f)
                } else 1f
            } else 0.5f
        } else 1f
        buildupProgress[i] = u
        rankSalience[i] = if (isBuildup && !events.isDownbeat[i]) {
            sal * lerp(0.76f, 1.20f, u)
        } else {
            sal
        }

        val baseKeep = when (difficulty) {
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
            Difficulty.EXPERT -> {
                sal >= 0.12f || oRole >= 0.20f || events.isDownbeat[i]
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
        // In BUILDUP, hold back dense 16th-note subdivisions until the back two-thirds for a clear crescendo
        val keep = baseKeep && !(isBuildup && is16th && u < 0.35f && !events.isDownbeat[i])
        if (keep) {
            eligible[eligCount++] = i
        }
    }

    if (eligCount == 0) return IntArray(0)

    // Sort eligible indices by crescendo-adjusted salience descending (downbeats favored on ties)
    sortBySalienceDesc(eligible, eligCount, events, rankSalience)

    val kept = BooleanArray(n)
    val minGapSec = minEventGapSec(difficulty)
    val windowScratch = FloatArray(64)

    for (k in 0 until eligCount) {
        val idx = eligible[k]
        val t = events.timeSec[idx]
        val maxIn2s = buildupAwareMaxEventsIn2s(difficulty, events.sectionKind[idx], buildupProgress[idx], endlessLap)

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
// Drop-Entry Impact Detection
// -------------------------------------------------------------------------

internal fun markDropEntryImpacts(
    count: Int,
    sections: List<StructuralSection>,
    difficulty: Difficulty,
    gripMode: GripMode,
    evTime: FloatArray,
    evSalience: FloatArray,
    evIsDownbeat: BooleanArray,
    evSectionIdx: IntArray,
    outDropEntryImpact: BooleanArray,
): FloatArray {
    val supportsImpact = difficulty == Difficulty.MEDIUM ||
        difficulty == Difficulty.HARD ||
        difficulty == Difficulty.EXPERT
    if (!supportsImpact || sections.size < 2 || count == 0) return FloatArray(0)

    val isTwoThumb = gripMode == GripMode.TWO_THUMB
    val minJackGap = if (isTwoThumb) JACK_GAP_2T_SEC else JACK_GAP_4F_SEC
    val minPrevGap = when (difficulty) {
        Difficulty.EXPERT -> max(0.075f, CHORD_MIN_PREV_GAP_SEC * 0.72f)
        Difficulty.HARD -> max(if (isTwoThumb) minJackGap else 0.085f, CHORD_MIN_PREV_GAP_SEC)
        else -> max(if (isTwoThumb) minJackGap else 0.105f, CHORD_MIN_PREV_GAP_SEC)
    }
    val minNextGap = when (difficulty) {
        Difficulty.EXPERT -> max(0.075f, rawTileDurationSec(difficulty) * CHORD_NEXT_GAP_TILE_MULT * 0.78f)
        Difficulty.HARD -> max(if (isTwoThumb) minJackGap * 0.85f else 0.085f, rawTileDurationSec(difficulty) * CHORD_NEXT_GAP_TILE_MULT)
        else -> max(if (isTwoThumb) minJackGap else 0.105f, rawTileDurationSec(difficulty) * CHORD_NEXT_GAP_TILE_MULT)
    }

    val hitTimes = FloatArray(sections.size)
    var hitCount = 0
    for (sIdx in 1 until sections.size) {
        val sec = sections[sIdx]
        if (sec.kind != SectionKind.CHORUS_DROP) continue
        if (sections[sIdx - 1].kind == SectionKind.CHORUS_DROP) continue
        val windowEnd = sec.startSec + 2.5f
        for (i in 0 until count) {
            val t = evTime[i]
            if (t < sec.startSec - 0.05f) continue
            if (t > windowEnd) break
            val inDrop = evSectionIdx[i] == sIdx || abs(t - sec.startSec) <= 0.05f
            if (!inDrop) continue
            val strongDownbeat = evIsDownbeat[i] && (evSalience[i] >= 0.40f || t - sec.startSec <= 0.30f)
            if (!strongDownbeat) continue
            val prevGap = if (i > 0) t - evTime[i - 1] else 99f
            val nextGap = if (i + 1 < count) evTime[i + 1] - t else 99f
            if (prevGap >= minPrevGap && nextGap >= minNextGap) {
                outDropEntryImpact[i] = true
                hitTimes[hitCount++] = t
            }
            break
        }
    }
    return if (hitCount == 0) FloatArray(0) else hitTimes.copyOf(hitCount)
}
