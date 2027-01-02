package com.keyfall.app.mir

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Output of Phase A Stage 3 beat-synchronous self-similarity, sectioning, motif discovery,
 * and FEVER gold-tile candidate selection.
 */
data class StructureAnalysisResult(
    val sections: List<StructuralSection>,
    val motifLinks: List<MotifLink>,
    val goldCandidateTimesSec: FloatArray,
)

/**
 * Pure-Kotlin (zero Android deps) beat-synchronous structural analyzer using a diagonal-band
 * Self-Similarity Matrix (SSM) with band width `L = 16` beats (`O(N * L)` time & memory).
 *
 * Pipeline:
 * 1. Build L2-normalized 16-D feature vectors per beat: 12-D beat-chroma + normalized
 *    `visBass`, `visMid`, `visHigh`, and percussive ratio `E_P / (E_H + E_P + 1e-6)`.
 * 2. Compute upper-triangular diagonal-band cosine similarities (`|i - j| <= 16`) and evaluate
 *    the Gaussian-tapered `16x16` Foote checkerboard novelty curve.
 * 3. Pick novelty peaks (minimum spacing 8 beats) snapped to nearest downbeats to form
 *    contiguous half-open sections `[startBeatIdx, endBeatIdx)`.
 * 4. Classify each segment into `INTRO`, `VERSE`, `BREAKDOWN`, `BUILDUP`, or `CHORUS_DROP`.
 * 5. Discover non-overlapping off-diagonal motif pairs (`cos >= 0.85`, tolerant to `±1..2`
 *    semitone key modulation via cyclic chroma shift) with alternating lane
 *    mirroring (`mirrorLanes = (dstOccurrence % 2 == 1)`).
 * 6. Select FEVER gold-tile candidates strictly inside `CHORUS_DROP` (or top-energy fallback
 *    sections) with minimum spacing `>= 2.2 s`.
 */
object StructureSsmAnalyzer {

    private const val HOP_HZ = KfMirData.TARGET_HOP_HZ
    private const val FEAT_DIM = 16
    private const val BAND_WIDTH = 16 // Diagonal band width L = 16 beats
    private const val KERNEL_HALF = 8 // 16x16 Foote checkerboard kernel: u, v in [-8, 7]
    private const val KERNEL_SIZE = KERNEL_HALF * 2
    private const val KERNEL_SIGMA = 4.0
    private const val MIN_SECTION_SPACING_BEATS = 8
    private const val DOWNBEAT_SNAP_RADIUS = 2
    private const val NOVELTY_MIN_FLOOR = 0.08f
    private const val NOVELTY_STD_FACTOR = 0.65f
    private const val MOTIF_SIMILARITY_THRESHOLD = 0.85f
    private const val MIN_GOLD_SPACING_SEC = 2.2f
    private const val BRICKWALL_DRIVE_SPREAD_MIN = 0.12f
    private val MOTIF_CHROMA_SHIFTS = intArrayOf(0, 1, -1, 2, -2)

    // Precomputed Gaussian-tapered 16x16 Foote checkerboard kernel (positive quadrant weights sum to 1.0)
    private val footeKernel: FloatArray by lazy {
        val k = FloatArray(KERNEL_SIZE * KERNEL_SIZE)
        var posSum = 0.0
        val twoSigmaSq = 2.0 * KERNEL_SIGMA * KERNEL_SIGMA
        for (ui in 0 until KERNEL_SIZE) {
            val u = ui - KERNEL_HALF
            val du = u + 0.5
            for (vi in 0 until KERNEL_SIZE) {
                val v = vi - KERNEL_HALF
                val dv = v + 0.5
                val sign = if ((u < 0 && v < 0) || (u >= 0 && v >= 0)) 1.0 else -1.0
                val gauss = exp(-(du * du + dv * dv) / twoSigmaSq)
                val w = sign * gauss
                k[ui * KERNEL_SIZE + vi] = w.toFloat()
                if (w > 0.0) posSum += w
            }
        }
        if (posSum > 1e-9) {
            val inv = (1.0 / posSum).toFloat()
            for (i in k.indices) k[i] *= inv
        }
        k
    }

    /**
     * Analyzes musical structure, repeated motifs, and FEVER gold-tile candidate timestamps.
     *
     * Note: [StructuralSection.endBeatIdx] is exclusive (`[startBeatIdx, endBeatIdx)`).
     */
    fun analyze(
        features: MirDspFrameFeatures,
        beats: List<BeatGridPoint>,
        beatChroma: FloatArray,
    ): StructureAnalysisResult {
        val nFrames = min(features.frameCount, maxFrameCapacity(features))
        val durationSec = if (features.durationSec.isFinite() && features.durationSec > 0f) {
            features.durationSec
        } else {
            nFrames.toFloat() / HOP_HZ
        }
        val beatCount = beats.size
        if (beatCount == 0 || nFrames <= 0 || durationSec <= 0f) {
            return StructureAnalysisResult(emptyList(), emptyList(), FloatArray(0))
        }

        // 1. Per-beat aggregated descriptors & L2-normalized 16-D SSM vectors
        val beatBass = FloatArray(beatCount)
        val beatMid = FloatArray(beatCount)
        val beatHigh = FloatArray(beatCount)
        val beatHarm = FloatArray(beatCount)
        val beatPerc = FloatArray(beatCount)
        val beatKick = FloatArray(beatCount)
        val beatOnset = FloatArray(beatCount)

        aggregateBeatFeatures(
            features = features,
            beats = beats,
            nFrames = nFrames,
            outBass = beatBass,
            outMid = beatMid,
            outHigh = beatHigh,
            outHarm = beatHarm,
            outPerc = beatPerc,
            outKick = beatKick,
            outOnset = beatOnset,
        )

        val bassScale = robustScale(beatBass)
        val midScale = robustScale(beatMid)
        val highScale = robustScale(beatHigh)

        val feat16 = FloatArray(beatCount * FEAT_DIM)
        val hasBeatChroma = beatChroma.size >= 12
        val maxChromaBeats = beatChroma.size / 12

        for (i in 0 until beatCount) {
            val base = i * FEAT_DIM
            if (hasBeatChroma && i < maxChromaBeats) {
                val cBase = i * 12
                for (c in 0 until 12) {
                    val cv = beatChroma[cBase + c]
                    feat16[base + c] = if (cv.isFinite()) cv else 0f
                }
            }
            feat16[base + 12] = if (bassScale > 1e-6f) (beatBass[i] / bassScale).coerceIn(0f, 1.5f) else 0f
            feat16[base + 13] = if (midScale > 1e-6f) (beatMid[i] / midScale).coerceIn(0f, 1.5f) else 0f
            feat16[base + 14] = if (highScale > 1e-6f) (beatHigh[i] / highScale).coerceIn(0f, 1.5f) else 0f
            val h = beatHarm[i].coerceAtLeast(0f)
            val p = beatPerc[i].coerceAtLeast(0f)
            feat16[base + 15] = p / (h + p + 1e-6f)

            // L2-normalize 16-D vector
            var sq = 0f
            for (d in 0 until FEAT_DIM) {
                val v = feat16[base + d]
                sq += v * v
            }
            if (sq > 1e-10f) {
                val inv = 1f / sqrt(sq)
                for (d in 0 until FEAT_DIM) {
                    feat16[base + d] *= inv
                }
            }
        }

        // 2. Diagonal-band SSM (symmetric upper band [i, i + d] for 0 <= d <= 16) + Foote novelty
        val boundaries = if (beatCount >= MIN_SECTION_SPACING_BEATS * 2) {
            val novelty = computeDiagonalBandFooteNovelty(feat16, beatCount)
            pickAndSnapBoundaries(novelty, beats, beatCount)
        } else {
            IntArray(0)
        }

        // 3. Build contiguous half-open section intervals & classify each segment
        val sectionStarts = IntArray(boundaries.size + 1)
        val sectionEnds = IntArray(boundaries.size + 1)
        var prevStart = 0
        for (k in boundaries.indices) {
            sectionStarts[k] = prevStart
            sectionEnds[k] = boundaries[k]
            prevStart = boundaries[k]
        }
        sectionStarts[boundaries.size] = prevStart
        sectionEnds[boundaries.size] = beatCount

        val sections = classifySections(
            sectionStarts = sectionStarts,
            sectionEnds = sectionEnds,
            beats = beats,
            durationSec = durationSec,
            beatBass = beatBass,
            beatMid = beatMid,
            beatHigh = beatHigh,
            beatHarm = beatHarm,
            beatPerc = beatPerc,
            beatKick = beatKick,
            beatOnset = beatOnset,
        )

        // 4. Off-diagonal motif pair discovery (cos >= 0.85)
        val motifLinks = discoverMotifLinks(sections, feat16, beatCount)

        // 5. FEVER gold-tile candidate selection inside CHORUS_DROP (or top-energy fallback)
        val goldCandidates = selectGoldCandidates(
            sections = sections,
            beats = beats,
            durationSec = durationSec,
            beatBass = beatBass,
            beatMid = beatMid,
            beatHigh = beatHigh,
            beatHarm = beatHarm,
            beatPerc = beatPerc,
            beatKick = beatKick,
        )

        return StructureAnalysisResult(
            sections = sections,
            motifLinks = motifLinks,
            goldCandidateTimesSec = goldCandidates,
        )
    }

    // -------------------------------------------------------------------------
    // Stage 1 & 2: Diagonal-Band SSM & Gaussian-Tapered Foote Novelty
    // -------------------------------------------------------------------------

    private fun computeDiagonalBandFooteNovelty(
        feat16: FloatArray,
        beatCount: Int,
    ): FloatArray {
        val stride = BAND_WIDTH + 1
        // Upper band stores cos(i, i + d) for d in 0..16
        val bandSim = FloatArray(beatCount * stride)
        for (i in 0 until beatCount) {
            val aBase = i * FEAT_DIM
            val rowBase = i * stride
            val maxD = min(BAND_WIDTH, beatCount - 1 - i)
            for (d in 0..maxD) {
                val bBase = (i + d) * FEAT_DIM
                var dot = 0f
                for (k in 0 until FEAT_DIM) {
                    dot += feat16[aBase + k] * feat16[bBase + k]
                }
                bandSim[rowBase + d] = dot
            }
        }

        val kernel = footeKernel
        val novelty = FloatArray(beatCount)
        val minT = 4
        val maxT = beatCount - 4
        for (t in minT until maxT) {
            var sum = 0f
            var activePosW = 0f
            val uStart = max(0, KERNEL_HALF - t)
            val uEnd = min(KERNEL_SIZE - 1, KERNEL_HALF + beatCount - 1 - t)
            for (ui in uStart..uEnd) {
                val i = t + ui - KERNEL_HALF
                val kRow = ui * KERNEL_SIZE
                for (vi in uStart..uEnd) {
                    val j = t + vi - KERNEL_HALF
                    val diff = abs(j - i)
                    if (diff > BAND_WIDTH) continue
                    val lo = if (i <= j) i else j
                    val w = kernel[kRow + vi]
                    sum += w * bandSim[lo * stride + diff]
                    if (w > 0f) activePosW += w
                }
            }
            if (activePosW > 0.1f) {
                // Normalize truncated edge kernels so short tracks retain accurate boundary peaks
                novelty[t] = (sum / activePosW).coerceAtLeast(0f)
            }
        }
        return novelty
    }

    private fun pickAndSnapBoundaries(
        novelty: FloatArray,
        beats: List<BeatGridPoint>,
        beatCount: Int,
    ): IntArray {
        val evalStart = max(4, KERNEL_HALF / 2)
        val evalEnd = beatCount - evalStart
        if (evalEnd <= evalStart + 2) return IntArray(0)

        var mean = 0.0
        var count = 0
        for (t in evalStart until evalEnd) {
            mean += novelty[t]
            count++
        }
        if (count == 0) return IntArray(0)
        mean /= count

        var varSum = 0.0
        for (t in evalStart until evalEnd) {
            val d = novelty[t] - mean
            varSum += d * d
        }
        val std = sqrt(varSum / count)
        val threshold = max(NOVELTY_MIN_FLOOR, (mean + NOVELTY_STD_FACTOR * std).toFloat())

        // Collect strict local novelty maxima exceeding adaptive threshold
        val candIdx = IntArray(beatCount)
        val candVal = FloatArray(beatCount)
        var candCount = 0
        for (t in (evalStart + 1) until (evalEnd - 1)) {
            val v = novelty[t]
            if (v >= threshold && v >= novelty[t - 1] && v >= novelty[t + 1] &&
                (v > novelty[t - 1] || v > novelty[t + 1])
            ) {
                candIdx[candCount] = t
                candVal[candCount] = v
                candCount++
            }
        }
        if (candCount == 0) return IntArray(0)

        // Sort candidate indices by descending novelty (insertion sort: tiny candCount)
        for (i in 1 until candCount) {
            val keyIdx = candIdx[i]
            val keyVal = candVal[i]
            var j = i - 1
            while (j >= 0 && candVal[j] < keyVal) {
                candIdx[j + 1] = candIdx[j]
                candVal[j + 1] = candVal[j]
                j--
            }
            candIdx[j + 1] = keyIdx
            candVal[j + 1] = keyVal
        }

        // Greedy NMS with minimum spacing >= 8 beats, snapped to nearest downbeat within +-2 beats
        val selected = IntArray(candCount)
        var selCount = 0
        for (k in 0 until candCount) {
            val rawPeak = candIdx[k]
            val snapped = snapToNearestDownbeat(rawPeak, beats, beatCount)
            if (snapped < 4 || snapped > beatCount - 4) continue

            var tooClose = false
            for (s in 0 until selCount) {
                if (abs(selected[s] - snapped) < MIN_SECTION_SPACING_BEATS) {
                    tooClose = true
                    break
                }
            }
            if (!tooClose) {
                selected[selCount++] = snapped
            }
        }

        val out = selected.copyOf(selCount)
        out.sort()
        return out
    }

    private fun snapToNearestDownbeat(
        beatIdx: Int,
        beats: List<BeatGridPoint>,
        beatCount: Int,
    ): Int {
        if (beats[beatIdx].isDownbeat) return beatIdx
        var best = beatIdx
        var bestDist = Int.MAX_VALUE
        val lo = max(1, beatIdx - DOWNBEAT_SNAP_RADIUS)
        val hi = min(beatCount - 1, beatIdx + DOWNBEAT_SNAP_RADIUS)
        for (b in lo..hi) {
            if (beats[b].isDownbeat) {
                val d = abs(b - beatIdx)
                if (d < bestDist) {
                    bestDist = d
                    best = b
                }
            }
        }
        return best
    }

    // -------------------------------------------------------------------------
    // Stage 3: Section Classification
    // -------------------------------------------------------------------------

    private fun classifySections(
        sectionStarts: IntArray,
        sectionEnds: IntArray,
        beats: List<BeatGridPoint>,
        durationSec: Float,
        beatBass: FloatArray,
        beatMid: FloatArray,
        beatHigh: FloatArray,
        beatHarm: FloatArray,
        beatPerc: FloatArray,
        beatKick: FloatArray,
        beatOnset: FloatArray,
    ): List<StructuralSection> {
        val m = sectionStarts.size
        val rawEnergy = FloatArray(m)
        val rawBass = FloatArray(m)
        val rawHigh = FloatArray(m)
        val rawHarm = FloatArray(m)
        val rawPerc = FloatArray(m)
        val rawKick = FloatArray(m)
        val rawOnset = FloatArray(m)
        val highSlope = FloatArray(m)
        val onsetSlope = FloatArray(m)

        var maxRawEnergy = 0f
        var maxRawBass = 0f
        var maxRawHigh = 0f
        var maxRawHarm = 0f
        var maxRawPerc = 0f
        var maxRawKick = 0f
        var maxRawOnset = 0f

        for (s in 0 until m) {
            val b0 = sectionStarts[s]
            val b1 = sectionEnds[s]
            val len = (b1 - b0).coerceAtLeast(1)

            var eSum = 0f
            var bassSum = 0f
            var highSum = 0f
            var harmSum = 0f
            var percSum = 0f
            var kickSum = 0f
            var onsetSum = 0f

            for (i in b0 until b1) {
                val visE = 0.40f * beatBass[i] + 0.35f * beatMid[i] + 0.25f * beatHigh[i]
                val e = if (visE > 1e-6f) visE else beatHarm[i] + beatPerc[i]
                eSum += e
                bassSum += beatBass[i]
                highSum += beatHigh[i]
                harmSum += beatHarm[i]
                percSum += beatPerc[i]
                kickSum += beatKick[i]
                onsetSum += beatOnset[i]
            }

            rawEnergy[s] = eSum / len
            rawBass[s] = bassSum / len
            rawHigh[s] = highSum / len
            rawHarm[s] = harmSum / len
            rawPerc[s] = percSum / len
            rawKick[s] = kickSum / len
            rawOnset[s] = onsetSum / len

            if (rawEnergy[s] > maxRawEnergy) maxRawEnergy = rawEnergy[s]
            if (rawBass[s] > maxRawBass) maxRawBass = rawBass[s]
            if (rawHigh[s] > maxRawHigh) maxRawHigh = rawHigh[s]
            if (rawHarm[s] > maxRawHarm) maxRawHarm = rawHarm[s]
            if (rawPerc[s] > maxRawPerc) maxRawPerc = rawPerc[s]
            if (rawKick[s] > maxRawKick) maxRawKick = rawKick[s]
            if (rawOnset[s] > maxRawOnset) maxRawOnset = rawOnset[s]
        }

        val energyNorm = FloatArray(m)
        val bassNorm = FloatArray(m)
        val highNorm = FloatArray(m)
        val harmNorm = FloatArray(m)
        val percNorm = FloatArray(m)
        val kickNorm = FloatArray(m)
        val onsetNorm = FloatArray(m)
        val driveNorm = FloatArray(m)

        val invE = if (maxRawEnergy > 1e-6f) 1f / maxRawEnergy else 0f
        val invBass = if (maxRawBass > 1e-6f) 1f / maxRawBass else 0f
        val invHigh = if (maxRawHigh > 1e-6f) 1f / maxRawHigh else 0f
        val invHarm = if (maxRawHarm > 1e-6f) 1f / maxRawHarm else 0f
        val invPerc = if (maxRawPerc > 1e-6f) 1f / maxRawPerc else 0f
        val invKick = if (maxRawKick > 1e-6f) 1f / maxRawKick else 0f
        val invOnset = if (maxRawOnset > 1e-6f) 1f / maxRawOnset else 0f
        val hasPercDrive = maxRawPerc > 1e-6f
        val hasHighDrive = maxRawHigh > 1e-6f
        var maxDrive = 0f

        for (s in 0 until m) {
            energyNorm[s] = (rawEnergy[s] * invE).coerceIn(0f, 1f)
            bassNorm[s] = (rawBass[s] * invBass).coerceIn(0f, 1f)
            highNorm[s] = (rawHigh[s] * invHigh).coerceIn(0f, 1f)
            harmNorm[s] = (rawHarm[s] * invHarm).coerceIn(0f, 1f)
            percNorm[s] = (rawPerc[s] * invPerc).coerceIn(0f, 1f)
            kickNorm[s] = (rawKick[s] * invKick).coerceIn(0f, 1f)
            onsetNorm[s] = (rawOnset[s] * invOnset).coerceIn(0f, 1f)
            highSlope[s] = normalizedLinearSlope(beatHigh, sectionStarts[s], sectionEnds[s])
            onsetSlope[s] = normalizedLinearSlope(beatOnset, sectionStarts[s], sectionEnds[s])
            val drive = when {
                hasPercDrive && hasHighDrive -> 0.5f * percNorm[s] + 0.5f * highNorm[s]
                hasPercDrive -> percNorm[s]
                else -> highNorm[s]
            }
            driveNorm[s] = drive
            if (drive > maxDrive) maxDrive = drive
        }
        if (maxDrive > 1e-6f) {
            val invDrive = 1f / maxDrive
            for (s in 0 until m) {
                driveNorm[s] = (driveNorm[s] * invDrive).coerceIn(0f, 1f)
            }
        }

        val sortedE = energyNorm.copyOf()
        sortedE.sort()
        val minE = sortedE[0]
        val maxE = sortedE[m - 1]
        val medianE = sortedE[m / 2]
        val energySpread = maxE - minE

        val sortedD = driveNorm.copyOf()
        sortedD.sort()
        val minD = sortedD[0]
        val maxD = sortedD[m - 1]
        val medianD = 0.5f * (sortedD[(m - 1) / 2] + sortedD[m / 2])
        val driveSpread = maxD - minD

        val kinds = Array(m) { SectionKind.VERSE }

        if (m >= 2) {
            val dropThresh = max(0.72f * maxE, medianE + 0.12f * max(energySpread, 0.01f))
            val driveDropThresh = max(0.76f * maxD, medianD + 0.10f * max(driveSpread, 0.01f))
            // Pass 1: Identify CHORUS_DROP, INTRO, BREAKDOWN, VERSE
            for (s in 0 until m) {
                val e = energyNorm[s]
                val b = bassNorm[s]
                val k = kickNorm[s]
                val h = harmNorm[s]
                val p = percNorm[s]
                val hi = highNorm[s]
                val d = driveNorm[s]

                val hasEnergyContrast = energySpread >= 0.15f
                val isStrongKick = k >= 0.55f || b >= 0.65f
                val isStandardDrop = hasEnergyContrast && e >= dropThresh && isStrongKick
                val isBrickwallDrop = !hasEnergyContrast &&
                    driveSpread >= BRICKWALL_DRIVE_SPREAD_MIN &&
                    d >= driveDropThresh &&
                    (isStrongKick || (p >= 0.70f && hi >= 0.65f))
                val isDrop = isStandardDrop || isBrickwallDrop

                kinds[s] = when {
                    isDrop -> SectionKind.CHORUS_DROP
                    s == 0 && e < 0.80f * maxE && (e < medianE || e < energyNorm[1] * 0.95f) -> {
                        SectionKind.INTRO
                    }
                    k < 0.42f && b < 0.55f && h >= 0.22f && e < 0.78f -> SectionKind.BREAKDOWN
                    else -> SectionKind.VERSE
                }
            }

            // Pass 2: Identify BUILDUP segments preceding a CHORUS_DROP
            for (s in 0 until m - 1) {
                if (kinds[s + 1] != SectionKind.CHORUS_DROP || kinds[s] == SectionKind.CHORUS_DROP) {
                    continue
                }
                val isRising = highSlope[s] > 0.10f && (onsetSlope[s] > 0.05f || onsetNorm[s] >= 0.45f)
                val isStrongRiser = highSlope[s] > 0.20f && onsetSlope[s] > 0.0f
                if (isRising && (s > 0 || isStrongRiser)) {
                    kinds[s] = SectionKind.BUILDUP
                }
            }
        }

        val out = ArrayList<StructuralSection>(m)
        for (s in 0 until m) {
            val b0 = sectionStarts[s]
            val b1 = sectionEnds[s]
            val startSec = if (s == 0) 0f else beats[b0].timeSec
            val endSec = if (s == m - 1) {
                max(durationSec, beats[b1 - 1].timeSec)
            } else {
                beats[b1].timeSec
            }
            out.add(
                StructuralSection(
                    startSec = startSec,
                    endSec = max(startSec, endSec),
                    startBeatIdx = b0,
                    endBeatIdx = b1,
                    kind = kinds[s],
                    energy = energyNorm[s],
                ),
            )
        }
        return out
    }

    /**
     * OLS slope of `values[from until to]` plotted against normalized section progress `u in [0, 1]`,
     * divided by the track/segment mean so the result represents relative change across the section.
     */
    private fun normalizedLinearSlope(values: FloatArray, from: Int, to: Int): Float {
        val len = to - from
        if (len < 3) return 0f
        var sumY = 0.0
        for (i in from until to) sumY += values[i]
        val meanY = sumY / len
        if (meanY <= 1e-6) return 0f

        val meanU = 0.5
        val invDen = 1.0 / (len - 1)
        var cov = 0.0
        var varU = 0.0
        for (k in 0 until len) {
            val du = k * invDen - meanU
            val dy = values[from + k] - meanY
            cov += du * dy
            varU += du * du
        }
        if (varU <= 1e-9) return 0f
        return ((cov / varU) / meanY).toFloat()
    }

    // -------------------------------------------------------------------------
    // Stage 4: Off-Diagonal Motif Pair Discovery (cos >= 0.85)
    // -------------------------------------------------------------------------

    private fun discoverMotifLinks(
        sections: List<StructuralSection>,
        feat16: FloatArray,
        beatCount: Int,
    ): List<MotifLink> {
        val m = sections.size
        if (m < 2) return emptyList()

        val links = ArrayList<MotifLink>()
        val canonicalRoot = IntArray(m) { it }
        val occurrenceCount = IntArray(m) // counts how many times root r has repeated

        for (dst in 1 until m) {
            val dstSec = sections[dst]
            val dstLen = dstSec.endBeatIdx - dstSec.startBeatIdx
            if (dstLen < 4 || dstSec.endBeatIdx > beatCount) continue

            var bestSrc = -1
            var bestSim = MOTIF_SIMILARITY_THRESHOLD

            // Only compare against canonical roots of non-overlapping earlier sections
            for (src in 0 until dst) {
                if (canonicalRoot[src] != src) continue
                val srcSec = sections[src]
                if (srcSec.endBeatIdx > dstSec.startBeatIdx) continue // strictly non-overlapping
                val srcLen = srcSec.endBeatIdx - srcSec.startBeatIdx
                if (srcLen < 4) continue

                val sim = computeAlignedSectionSimilarity(
                    feat16 = feat16,
                    srcStart = srcSec.startBeatIdx,
                    srcLen = srcLen,
                    dstStart = dstSec.startBeatIdx,
                    dstLen = dstLen,
                )
                if (sim >= MOTIF_SIMILARITY_THRESHOLD && sim >= bestSim) {
                    bestSim = sim
                    bestSrc = src
                }
            }

            if (bestSrc >= 0) {
                canonicalRoot[dst] = bestSrc
                occurrenceCount[bestSrc]++
                val dstOccurrence = occurrenceCount[bestSrc]
                links.add(
                    MotifLink(
                        sourceSectionIdx = bestSrc,
                        targetSectionIdx = dst,
                        similarity = bestSim.coerceIn(0f, 1f),
                        mirrorLanes = (dstOccurrence % 2 == 1),
                    ),
                )
            }
        }
        return links
    }

    private fun computeAlignedSectionSimilarity(
        feat16: FloatArray,
        srcStart: Int,
        srcLen: Int,
        dstStart: Int,
        dstLen: Int,
    ): Float {
        val minLen = min(srcLen, dstLen)
        val maxLen = max(srcLen, dstLen)
        if (minLen < 4) return 0f

        // Direct aligned full-section comparison (including ±1..2 semitone cyclic chroma shifts)
        var bestMeanDot = maxShiftedAlignedMeanCosine(feat16, srcStart, dstStart, minLen)

        // If one section is an extended repeat (e.g., 16 vs 32 beats), test bar-aligned offsets (step 4 beats)
        if (minLen >= 4 && maxLen > minLen) {
            val slack = maxLen - minLen
            val srcIsLonger = srcLen > dstLen
            var off = 4
            while (off <= slack) {
                val cand = if (srcIsLonger) {
                    maxShiftedAlignedMeanCosine(feat16, srcStart + off, dstStart, minLen)
                } else {
                    maxShiftedAlignedMeanCosine(feat16, srcStart, dstStart + off, minLen)
                }
                if (cand > bestMeanDot) bestMeanDot = cand
                off += 4
            }
        }
        return bestMeanDot
    }

    private fun maxShiftedAlignedMeanCosine(
        feat16: FloatArray,
        startA: Int,
        startB: Int,
        len: Int,
    ): Float {
        var best = Float.NEGATIVE_INFINITY
        for (shift in MOTIF_CHROMA_SHIFTS) {
            val cand = alignedMeanCosineShifted(feat16, startA, startB, len, shift)
            if (cand > best) best = cand
        }
        return best
    }

    private fun alignedMeanCosineShifted(
        feat16: FloatArray,
        startA: Int,
        startB: Int,
        len: Int,
        chromaShift: Int,
    ): Float {
        var totalDot = 0f
        val shiftOffset = (chromaShift + 12) % 12
        for (k in 0 until len) {
            val aBase = (startA + k) * FEAT_DIM
            val bBase = (startB + k) * FEAT_DIM
            var dot = 0f
            for (c in 0 until 12) {
                val shiftedC = (c + shiftOffset) % 12
                dot += feat16[aBase + c] * feat16[bBase + shiftedC]
            }
            for (d in 12 until FEAT_DIM) {
                dot += feat16[aBase + d] * feat16[bBase + d]
            }
            totalDot += dot
        }
        return totalDot / len
    }

    // -------------------------------------------------------------------------
    // Stage 5: Gold Tile Candidate Selection (FEVER Economy)
    // -------------------------------------------------------------------------

    private fun selectGoldCandidates(
        sections: List<StructuralSection>,
        beats: List<BeatGridPoint>,
        durationSec: Float,
        beatBass: FloatArray,
        beatMid: FloatArray,
        beatHigh: FloatArray,
        beatHarm: FloatArray,
        beatPerc: FloatArray,
        beatKick: FloatArray,
    ): FloatArray {
        if (sections.isEmpty() || beats.isEmpty()) return FloatArray(0)

        val drops = sections.filter { it.kind == SectionKind.CHORUS_DROP && it.endSec > it.startSec }
        val eligibleSections = if (drops.isNotEmpty()) {
            drops
        } else {
            val maxSecE = sections.maxOfOrNull { it.energy } ?: 0f
            val top = sections.filter { it.energy >= maxSecE * 0.85f && it.endSec > it.startSec }
            top.ifEmpty { listOf(sections.maxBy { it.energy }) }
        }

        // Gather candidate beats strictly inside eligible sections
        val beatCount = beats.size
        val candBeats = IntArray(beatCount)
        val candScores = FloatArray(beatCount)
        var candCount = 0

        val maxE = maxPerBeatEnergy(beatBass, beatMid, beatHigh, beatHarm, beatPerc)
        val invE = if (maxE > 1e-6f) 1f / maxE else 0f
        val maxKick = beatKick.maxOrNull()?.takeIf { it > 1e-6f } ?: 1f
        val invKick = 1f / maxKick

        val maxCandidateTime = durationSec - 0.10f
        for (sec in eligibleSections) {
            val b0 = sec.startBeatIdx.coerceIn(0, beatCount)
            val b1 = sec.endBeatIdx.coerceIn(b0, beatCount)
            for (i in b0 until b1) {
                val t = beats[i].timeSec
                if (t < KfMirData.MIN_FIRST_NOTE_SEC || t >= maxCandidateTime) continue
                if (t < sec.startSec || t >= sec.endSec) continue
                val visE = 0.40f * beatBass[i] + 0.35f * beatMid[i] + 0.25f * beatHigh[i]
                val rawE = if (visE > 1e-6f) visE else beatHarm[i] + beatPerc[i]
                val downbeatBonus = if (beats[i].isDownbeat) 0.60f else 0f
                val score = downbeatBonus + 0.40f * (rawE * invE) + 0.35f * (beatKick[i] * invKick)
                candBeats[candCount] = i
                candScores[candCount] = score
                candCount++
            }
        }
        if (candCount == 0) return FloatArray(0)

        // Sort candidates by descending score (prioritizes downbeats & climax beats)
        val order = IntArray(candCount) { it }
        quickSortIndicesDesc(order, candScores, 0, candCount - 1)

        val chosen = FloatArray(candCount)
        var chosenCount = 0
        for (idx in 0 until candCount) {
            val t = beats[candBeats[order[idx]]].timeSec
            var ok = true
            for (c in 0 until chosenCount) {
                if (abs(chosen[c] - t) < MIN_GOLD_SPACING_SEC) {
                    ok = false
                    break
                }
            }
            if (ok) {
                chosen[chosenCount++] = t
            }
        }

        val out = chosen.copyOf(chosenCount)
        out.sort()
        return out
    }

    private fun quickSortIndicesDesc(order: IntArray, scores: FloatArray, lo: Int, hi: Int) {
        if (lo >= hi) return
        val pivot = scores[order[(lo + hi) ushr 1]]
        var i = lo
        var j = hi
        while (i <= j) {
            while (scores[order[i]] > pivot) i++
            while (scores[order[j]] < pivot) j--
            if (i <= j) {
                val tmp = order[i]
                order[i] = order[j]
                order[j] = tmp
                i++
                j--
            }
        }
        if (lo < j) quickSortIndicesDesc(order, scores, lo, j)
        if (i < hi) quickSortIndicesDesc(order, scores, i, hi)
    }

    // -------------------------------------------------------------------------
    // Feature Aggregation Helpers
    // -------------------------------------------------------------------------

    private fun maxFrameCapacity(f: MirDspFrameFeatures): Int {
        var cap = Int.MAX_VALUE
        if (f.visBass.isNotEmpty()) cap = min(cap, f.visBass.size)
        if (f.visMid.isNotEmpty()) cap = min(cap, f.visMid.size)
        if (f.visHigh.isNotEmpty()) cap = min(cap, f.visHigh.size)
        if (f.harmonicEnergy.isNotEmpty()) cap = min(cap, f.harmonicEnergy.size)
        if (f.percussiveEnergy.isNotEmpty()) cap = min(cap, f.percussiveEnergy.size)
        return if (cap == Int.MAX_VALUE) f.frameCount else cap
    }

    private fun aggregateBeatFeatures(
        features: MirDspFrameFeatures,
        beats: List<BeatGridPoint>,
        nFrames: Int,
        outBass: FloatArray,
        outMid: FloatArray,
        outHigh: FloatArray,
        outHarm: FloatArray,
        outPerc: FloatArray,
        outKick: FloatArray,
        outOnset: FloatArray,
    ) {
        val beatCount = beats.size
        val medianFrames = if (beatCount >= 2) {
            ((beats[1].timeSec - beats[0].timeSec) * HOP_HZ).toInt().coerceIn(20, 120)
        } else {
            50
        }

        val bass = features.visBass
        val mid = features.visMid
        val high = features.visHigh
        val harm = features.harmonicEnergy
        val perc = features.percussiveEnergy
        val kick = features.onsetKick
        val snare = features.onsetSnare
        val hat = features.onsetHat
        val mel = features.onsetMelody

        for (i in 0 until beatCount) {
            val f0 = (beats[i].timeSec * HOP_HZ).toInt().coerceIn(0, nFrames - 1)
            val f1 = if (i + 1 < beatCount) {
                (beats[i + 1].timeSec * HOP_HZ).toInt().coerceIn(f0 + 1, nFrames)
            } else {
                min(nFrames, f0 + medianFrames)
            }
            val span = (f1 - f0).coerceAtLeast(1)

            var bSum = 0f
            var mSum = 0f
            var hSum = 0f
            var eHSum = 0f
            var ePSum = 0f
            var kSum = 0f
            var oSum = 0f
            for (f in f0 until f1) {
                bSum += safePos(bass, f)
                mSum += safePos(mid, f)
                hSum += safePos(high, f)
                eHSum += safePos(harm, f)
                ePSum += safePos(perc, f)
                val kv = safePos(kick, f)
                kSum += kv
                oSum += kv + safePos(snare, f) + safePos(hat, f) + safePos(mel, f)
            }
            val inv = 1f / span
            outBass[i] = bSum * inv
            outMid[i] = mSum * inv
            outHigh[i] = hSum * inv
            outHarm[i] = eHSum * inv
            outPerc[i] = ePSum * inv
            outKick[i] = kSum * inv
            outOnset[i] = oSum * inv
        }
    }

    private fun robustScale(arr: FloatArray): Float {
        if (arr.isEmpty()) return 0f
        var maxVal = 0f
        for (v in arr) if (v > maxVal) maxVal = v
        if (maxVal <= 1e-6f) return 0f
        val copy = arr.copyOf()
        copy.sort()
        val p95 = copy[((copy.size - 1) * 0.95f).toInt()]
        return max(p95, maxVal * 0.25f)
    }

    private fun maxPerBeatEnergy(
        bass: FloatArray,
        mid: FloatArray,
        high: FloatArray,
        harm: FloatArray,
        perc: FloatArray,
    ): Float {
        var best = 0f
        for (i in bass.indices) {
            val visE = 0.40f * bass[i] + 0.35f * mid[i] + 0.25f * high[i]
            val e = if (visE > 1e-6f) visE else harm[i] + perc[i]
            if (e > best) best = e
        }
        return best
    }

    private fun safePos(arr: FloatArray, idx: Int): Float {
        return if (idx in arr.indices && arr[idx].isFinite() && arr[idx] > 0f) arr[idx] else 0f
    }
}
