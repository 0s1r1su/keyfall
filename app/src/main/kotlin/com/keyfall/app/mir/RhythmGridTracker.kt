package com.keyfall.app.mir

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Dominant intra-beat subdivision model and swing ratio estimated for a musical phrase.
 */
data class PhraseGridEstimate(
    val model: GridSubdivisionModel,
    val swingAlpha: Float,
)

/**
 * Output of Phase A Stage 2 rhythm grid, tempo, meter, swing, and beat-chroma analysis.
 */
data class RhythmGridResult(
    val beats: List<BeatGridPoint>,
    val primaryBpm: Float,
    val timeSignature: TimeSignature,
    val swingAlpha: Float,
    val beatChroma: FloatArray,
    val usedProMl: Boolean,
)

/**
 * Pure-Kotlin (zero Android deps) adaptive rhythm grid tracker operating on 100 Hz MIR features.
 *
 * Pipeline:
 * 1. Bass-weighted onset envelope (`0.55*kick + 0.25*snare + 0.15*melody + 0.05*hat`) with
 *    extra low-frequency (< 200 Hz) kick phase emphasis.
 * 2. Weighted autocorrelation base period estimation (`55..220 BPM`) with mild log-Gaussian
 *    tempo prior centered at 120 BPM and 2x sub-harmonic reinforcement.
 * 3. Ellis (2007) dynamic programming beat tracker with log-periodicity penalty.
 * 4. Sliding 6 s Fourier tempogram PLP detector (`30..240 BPM`, hop 0.5 s) that splits persistent
 *    (`>= 4 s`) >12% tempo shifts into independently tracked & seamlessly stitched regimes.
 * 5. Piecewise-linear OLS grid regularization (snapping sections with >= 90% beats within +-15 ms
 *    to constant tempo and rounding within < 0.05 BPM of an integer).
 * 6. Beat-synchronous 12-D chroma, meter (`4/4`, `3/4`, `6/8`), and downbeat phase inference.
 * 7. Per-phrase subdivision (`BINARY`, `TRIPLET`, `SWING`) and swing ratio estimation.
 */
object RhythmGridTracker {

    const val HOP_HZ = KfMirData.TARGET_HOP_HZ
    const val DT_SEC = 1.0f / HOP_HZ

    private const val MIN_BPM = 55f
    private const val MAX_BPM = 220f
    private const val DEFAULT_BPM = 120f
    private const val PRIOR_CENTER_BPM = 120.0
    private const val PRIOR_SIGMA_OCTAVES = 0.85

    // Lag bounds at 100 Hz (6000 / bpm)
    private const val MIN_TEMPO_LAG = 27 // ~222.2 BPM
    private const val MAX_TEMPO_LAG = 109 // ~55.0 BPM

    // Onset combination weights (spec-mandated bass-weighted envelope)
    private const val WEIGHT_KICK = 0.55f
    private const val WEIGHT_SNARE = 0.25f
    private const val WEIGHT_MELODY = 0.15f
    private const val WEIGHT_HAT = 0.05f
    private const val EXTRA_KICK_DP_EMPHASIS = 0.15f

    // Ellis (2007) DP penalty scaled for ~1.0 peak-normalized onset curves
    private const val ELLIS_DP_LAMBDA = 20.0f

    // PLP sliding Fourier tempogram parameters (computed on 2x downsampled 50 Hz envelope)
    private const val PLP_DECIM = 2
    private const val PLP_HZ = HOP_HZ / PLP_DECIM // 50 Hz (Nyquist 1500 BPM)
    private const val PLP_WINDOW_FRAMES = 6 * PLP_HZ // 6.0 s = 300 frames
    private const val PLP_HOP_FRAMES = PLP_HZ / 2 // 0.5 s = 25 frames
    private const val PLP_MIN_BPM = 30
    private const val PLP_MAX_BPM = 240
    private const val PLP_STEP_BPM = 2
    private const val PLP_BIN_COUNT = (PLP_MAX_BPM - PLP_MIN_BPM) / PLP_STEP_BPM + 1 // 106
    private const val PLP_DEVIATION_RATIO = 0.12f
    private const val PLP_MIN_PERSIST_HOPS = 8 // 8 * 0.5 s = 4.0 s
    private const val PLP_MIN_TRACK_FRAMES = 10 * HOP_HZ // 10 s minimum to attempt regime split

    // Piecewise-linear OLS regularization thresholds
    private const val REGULARIZE_INLIER_TOL_SEC = 0.015
    private const val REGULARIZE_MIN_INLIER_RATIO = 0.90f
    private const val REGULARIZE_INT_BPM_TOL = 0.05
    private const val MIN_BEAT_GAP_SEC = 0.15f

    // Hybrid ML + DSP beat grid stabilization thresholds
    private const val ML_MICRO_GAP_SEC = 0.19f
    private const val ML_VALID_IBI_MIN_SEC = 0.22f
    private const val ML_VALID_IBI_MAX_SEC = 1.50f
    private const val ML_FAST_PULSE_IBI_SEC = 0.42f // > ~142.9 BPM
    private const val ML_CANONICAL_MIN_BPM = 76f
    private const val ML_CANONICAL_MAX_BPM = 152f
    private const val ML_OCTAVE_DOUBLE_MIN = 1.80f
    private const val ML_OCTAVE_DOUBLE_MAX = 2.22f
    private const val ML_OCTAVE_HALF_MIN = 0.45f
    private const val ML_OCTAVE_HALF_MAX = 0.555f
    private const val ML_OCTAVE_MIN_INTERVALS = 3 // >= 4 consecutive beats
    private const val ML_PARITY_HALVE_RATIO = 1.12f
    private const val ML_PARITY_HALVE_STRONG_RATIO = 1.22f
    private const val ML_EIGHT_BEAT_BAR_MIN_MEAN = 6.8f
    private const val ML_GAP_INTERP_MIN_RATIO = 1.72f
    private const val ML_GAP_INTERP_MAX_RATIO = 6.5f
    private const val ML_GAP_STEP_MIN_RATIO = 0.78f
    private const val ML_GAP_STEP_MAX_RATIO = 1.25f
    private const val ML_EDGE_GAP_RATIO = 1.75f
    private const val ML_NUDGE_MAX_SEC = 0.022f
    private const val ML_MIN_COVERAGE_RATIO = 0.55f

    // Phrase subdivision & swing thresholds
    private const val SUBDIVISION_SWITCH_PENALTY = 0.012f
    private const val SWING_MIN_PCT = 55
    private const val SWING_MAX_PCT = 72
    private const val TRIPLET_THIRD_MIN_OCCUPANCY = 0.18f
    private const val MIN_PHRASE_ONSETS = 6
    private const val HIST_BINS = 100

    private val GAUSS_5_TAP = floatArrayOf(0.06f, 0.24f, 0.40f, 0.24f, 0.06f)
    private val LN2 = ln(2.0)

    // Precomputed PLP Hann window and trig tables (lazy-initialized once, ~0.25 MB total)
    private val plpHann: FloatArray by lazy {
        FloatArray(PLP_WINDOW_FRAMES) { k ->
            (0.5 * (1.0 - cos(2.0 * PI * k / (PLP_WINDOW_FRAMES - 1)))).toFloat()
        }
    }

    private val plpCosTable: FloatArray by lazy { buildPlpTrigTable(useSin = false) }
    private val plpSinTable: FloatArray by lazy { buildPlpTrigTable(useSin = true) }

    private fun buildPlpTrigTable(useSin: Boolean): FloatArray {
        val table = FloatArray(PLP_BIN_COUNT * PLP_WINDOW_FRAMES)
        val twoPiOverHz = 2.0 * PI / PLP_HZ
        for (b in 0 until PLP_BIN_COUNT) {
            val freqHz = (PLP_MIN_BPM + b * PLP_STEP_BPM) / 60.0
            val omega = twoPiOverHz * freqHz
            val base = b * PLP_WINDOW_FRAMES
            for (k in 0 until PLP_WINDOW_FRAMES) {
                val angle = omega * k
                table[base + k] = (if (useSin) sin(angle) else cos(angle)).toFloat()
            }
        }
        return table
    }

    /**
     * Full rhythm grid analysis orchestrator. Uses [mlOverride] when available (`>= 4` beats),
     * otherwise runs the pure-DSP Ellis DP + PLP multi-regime tracker.
     */
    fun analyze(
        features: MirDspFrameFeatures,
        mlOverride: MlBeatPrediction? = null,
    ): RhythmGridResult {
        val n = effectiveFrameCount(features)
        val durationSec = if (features.durationSec.isFinite() && features.durationSec > 0f) {
            features.durationSec
        } else {
            n * DT_SEC
        }
        if (n <= 0 || durationSec <= 0f) {
            return RhythmGridResult(
                beats = emptyList(),
                primaryBpm = DEFAULT_BPM,
                timeSignature = TimeSignature.FOUR_FOUR,
                swingAlpha = 0.5f,
                beatChroma = FloatArray(0),
                usedProMl = false,
            )
        }

        val envelopes = buildNormalizedOnsetEnvelopes(features, n)
        val rawCombined = envelopes.rawCombined
        val oSmooth = envelopes.smoothed
        val oDp = envelopes.dpReward

        val mlInput = mlOverride?.takeIf { it.beatTimesSec.size >= 4 }
        val stabilizedMlBeats = if (mlInput != null) {
            stabilizeAndFuseMlBeats(
                mlOverride = mlInput,
                oSmooth = oSmooth,
                maxRaw = envelopes.maxRaw,
                durationSec = durationSec,
            )
        } else {
            null
        }
        val usedProMl = stabilizedMlBeats != null
        val ml = if (usedProMl) mlInput else null
        val regularizedBeats: List<BeatGridPoint>

        if (stabilizedMlBeats != null) {
            val mlBounds = detectTempoRegimeBoundsFromBeatTimes(stabilizedMlBeats, durationSec)
            regularizedBeats = regularizeBeats(stabilizedMlBeats, durationSec, mlBounds)
        } else if (envelopes.maxRaw < 1e-5f) {
            // Completely silent track: synthesize steady fallback 120 BPM grid
            regularizedBeats = buildFallbackGrid(durationSec, DEFAULT_BPM)
        } else {
            val globalTau = estimateBasePeriodFrames(oSmooth, 0, n, hintBpm = null)
            val regimes = detectTempoRegimes(oSmooth, globalTau)
            val rawStitchedBeats: FloatArray
            val regimeBoundsSec: FloatArray

            if (regimes.size <= 1) {
                rawStitchedBeats = runEllisDpSlice(oDp, oSmooth, 0, n, globalTau)
                regimeBoundsSec = floatArrayOf()
            } else {
                val stitched = ArrayList<Float>((durationSec * 3f).toInt().coerceAtLeast(16))
                val boundsList = ArrayList<Float>(regimes.size - 1)
                var prevLastBeat = -1f
                var prevTau = globalTau

                for (r in regimes.indices) {
                    val reg = regimes[r]
                    val localTau = estimateBasePeriodFrames(
                        oSmooth,
                        reg.startFrame,
                        reg.endFrame,
                        hintBpm = reg.hintBpm,
                    )
                    val segBeats = runEllisDpSlice(oDp, oSmooth, reg.startFrame, reg.endFrame, localTau)
                    val minGapSec = 0.45f * min(prevTau, localTau) * DT_SEC
                    var addedFirst = false

                    for (bTime in segBeats) {
                        if (prevLastBeat >= 0f && bTime - prevLastBeat < minGapSec) {
                            continue
                        }
                        if (!addedFirst && stitched.isNotEmpty()) {
                            // Midpoint between adjacent regime boundary beats avoids off-by-one misassignment
                            boundsList.add(0.5f * (prevLastBeat + bTime))
                        }
                        stitched.add(bTime)
                        prevLastBeat = bTime
                        addedFirst = true
                    }
                    prevTau = localTau
                }

                rawStitchedBeats = stitched.toFloatArray()
                regimeBoundsSec = boundsList.toFloatArray()
            }

            regularizedBeats = if (rawStitchedBeats.size >= 2) {
                regularizeBeats(rawStitchedBeats, durationSec, regimeBoundsSec)
            } else {
                buildFallbackGrid(durationSec, (60f * HOP_HZ / globalTau).coerceIn(MIN_BPM, MAX_BPM))
            }
        }

        val beatChroma = computeBeatSynchronousChroma(features, regularizedBeats, n)
        val meterAndBeats = if (ml != null && ml.downbeatTimesSec.size >= 2) {
            applyMlDownbeatsAndMeter(regularizedBeats, ml.downbeatTimesSec, features, n)
        } else {
            estimateMeterAndDownbeats(regularizedBeats, beatChroma, features, n)
        }

        val finalBeats = meterAndBeats.first
        val timeSignature = meterAndBeats.second
        val primaryBpm = computePrimaryBpm(finalBeats)
        val swingAlpha = estimateGlobalSwingAlpha(rawCombined, envelopes.maxRaw, finalBeats)

        return RhythmGridResult(
            beats = finalBeats,
            primaryBpm = primaryBpm,
            timeSignature = timeSignature,
            swingAlpha = swingAlpha,
            beatChroma = beatChroma,
            usedProMl = usedProMl,
        )
    }

    /**
     * Piecewise-linear OLS beat regularizer.
     *
     * Inside each section bounded by [sectionBoundsSec], fits `t_k = a + b * k` over detected
     * beats (handling any isolated skipped beat via median-gap index stepping).
     * - If `>= 90%` of beats lie within `+-0.015 s` of the line, snaps the section to constant
     *   tempo and rounds BPM to the nearest integer if within `< 0.05 BPM`.
     * - Otherwise preserves the original flexible spline timestamps with smoothed `localBpm`.
     *
     * Safe to pass raw ML timestamps (e.g., from `OnnxBeatThisBackend`) directly.
     */
    fun regularizeBeats(
        rawBeatTimes: FloatArray,
        durationSec: Float,
        sectionBoundsSec: FloatArray = floatArrayOf(),
    ): List<BeatGridPoint> {
        if (rawBeatTimes.isEmpty()) return emptyList()
        val maxTime = if (durationSec.isFinite() && durationSec > 0f) durationSec + 0.05f else Float.MAX_VALUE

        // Clean, sort, and deduplicate timestamps
        val sorted = rawBeatTimes.copyOf()
        sorted.sort()
        val clean = FloatArray(sorted.size)
        var cleanCount = 0
        for (t in sorted) {
            if (!t.isFinite() || t < 0f || t > maxTime) continue
            if (cleanCount > 0 && t - clean[cleanCount - 1] < MIN_BEAT_GAP_SEC) continue
            clean[cleanCount++] = t
        }
        if (cleanCount == 0) return emptyList()

        // Sanitize interior section boundaries
        val bounds = sanitizeBounds(sectionBoundsSec, clean[cleanCount - 1])
        val resultTimes = ArrayList<Float>(cleanCount + 8)
        val resultBpms = ArrayList<Float>(cleanCount + 8)

        var segStartIdx = 0
        for (bIdx in 0..bounds.size) {
            val upperTime = if (bIdx < bounds.size) bounds[bIdx] else Float.POSITIVE_INFINITY
            var segEndIdx = segStartIdx
            while (segEndIdx < cleanCount && clean[segEndIdx] < upperTime) {
                segEndIdx++
            }
            if (segEndIdx > segStartIdx) {
                regularizeSegment(
                    clean = clean,
                    from = segStartIdx,
                    to = segEndIdx,
                    maxTime = maxTime,
                    outTimes = resultTimes,
                    outBpms = resultBpms,
                )
            }
            segStartIdx = segEndIdx
        }

        // Enforce strictly monotonic beat sequence across section boundaries
        val finalCount = resultTimes.size
        val output = ArrayList<BeatGridPoint>(finalCount)
        var lastT = -1f
        for (i in 0 until finalCount) {
            val t = resultTimes[i]
            if (lastT >= 0f && t - lastT < MIN_BEAT_GAP_SEC) continue
            val idx = output.size
            output.add(
                BeatGridPoint(
                    timeSec = t,
                    beatIndex = idx,
                    isDownbeat = (idx % 4 == 0),
                    localBpm = resultBpms[i].coerceIn(30f, 300f),
                ),
            )
            lastT = t
        }
        return output
    }

    /**
     * Estimates intra-beat subdivision model (`BINARY`, `TRIPLET`, `SWING`) and swing ratio
     * `alpha` for raw sub-frame onset times inside `[phraseStartSec, phraseEndSec)`.
     *
     * Applies a small switching penalty (`0.012`) favoring `BINARY` on straight house/pop tracks
     * so jitter never flips straight 4/4 to spurious triplets or swing.
     */
    fun estimatePhraseSubdivision(
        onsetTimesSec: FloatArray,
        beats: List<BeatGridPoint>,
        phraseStartSec: Float,
        phraseEndSec: Float,
        onsetWeights: FloatArray? = null,
    ): PhraseGridEstimate {
        if (onsetTimesSec.isEmpty() || beats.size < 2 || phraseEndSec <= phraseStartSec) {
            return PhraseGridEstimate(GridSubdivisionModel.BINARY, 0.5f)
        }

        // Collect fractional phases [0, 1) and weights in pre-sized arrays (no boxed lists)
        val cap = onsetTimesSec.size
        val phases = FloatArray(cap)
        val weights = FloatArray(cap)
        val phaseHist = FloatArray(HIST_BINS)
        var count = 0
        var totalWeight = 0f
        var offbeatWeight = 0f
        var thirdOccupancyWeight = 0f

        var beatCursor = lowerBoundBeat(beats, phraseStartSec).coerceAtLeast(0)
        if (beatCursor > 0 && beats[beatCursor].timeSec > phraseStartSec) beatCursor--

        for (i in onsetTimesSec.indices) {
            val t = onsetTimesSec[i]
            if (!t.isFinite() || t < phraseStartSec || t >= phraseEndSec) continue

            while (beatCursor + 1 < beats.size && beats[beatCursor + 1].timeSec <= t) {
                beatCursor++
            }
            if (beatCursor + 1 >= beats.size) break

            val b0 = beats[beatCursor].timeSec
            val b1 = beats[beatCursor + 1].timeSec
            val dt = b1 - b0
            if (dt < 0.20f || dt > 1.30f || t < b0) continue

            val w = if (onsetWeights != null && i < onsetWeights.size) {
                onsetWeights[i].coerceAtLeast(0f)
            } else {
                1f
            }
            if (w <= 1e-6f) continue

            val p = ((t - b0) / dt).coerceIn(0f, 0.99999f)
            phases[count] = p
            weights[count] = w
            count++
            totalWeight += w

            val bin = (p * HIST_BINS).toInt().coerceIn(0, HIST_BINS - 1)
            phaseHist[bin] += w

            // Track off-beat occupancy to distinguish pure swing {0, 2/3} from true triplets {0, 1/3, 2/3}
            val distBeat = circularDist(p, 0f)
            if (distBeat > 0.14f) {
                offbeatWeight += w
                if (circularDist(p, 1f / 3f) < 0.10f) {
                    thirdOccupancyWeight += w
                }
            }
        }

        if (count < MIN_PHRASE_ONSETS || totalWeight <= 1e-6f) {
            return PhraseGridEstimate(GridSubdivisionModel.BINARY, 0.5f)
        }

        // Compute weighted L1 circular quantization residuals
        var errBinary = 0f
        var errTriplet = 0f
        val oneThird = 1f / 3f
        val twoThird = 2f / 3f
        for (i in 0 until count) {
            val p = phases[i]
            val w = weights[i]
            val dBin = min(
                min(circularDist(p, 0f), circularDist(p, 0.25f)),
                min(circularDist(p, 0.5f), circularDist(p, 0.75f)),
            )
            val dTri = min(
                circularDist(p, 0f),
                min(circularDist(p, oneThird), circularDist(p, twoThird)),
            )
            errBinary += w * dBin
            errTriplet += w * dTri
        }
        errBinary /= totalWeight
        errTriplet /= totalWeight

        // Cross-check onset phase histogram circular ACF for lags 0.55..0.72
        var maxAcf = 0f
        val acf = FloatArray(SWING_MAX_PCT - SWING_MIN_PCT + 1)
        for (pct in SWING_MIN_PCT..SWING_MAX_PCT) {
            var corr = 0f
            for (b in 0 until HIST_BINS) {
                val other = (b + pct) % HIST_BINS
                corr += phaseHist[b] * phaseHist[other]
            }
            acf[pct - SWING_MIN_PCT] = corr
            if (corr > maxAcf) maxAcf = corr
        }
        val invMaxAcf = if (maxAcf > 1e-6f) 1f / maxAcf else 0f

        var bestAlpha = 0.67f
        var bestSwingErr = Float.POSITIVE_INFINITY
        var bestSwingScore = Float.POSITIVE_INFINITY
        for (pct in SWING_MIN_PCT..SWING_MAX_PCT) {
            val alpha = pct * 0.01f
            var err = 0f
            for (i in 0 until count) {
                val p = phases[i]
                val d = min(circularDist(p, 0f), circularDist(p, alpha))
                err += weights[i] * d
            }
            err /= totalWeight
            val acfNorm = acf[pct - SWING_MIN_PCT] * invMaxAcf
            // Small ACF tie-breaker sharpens alpha lock without overriding residual error
            val score = err - 0.004f * acfNorm
            if (score < bestSwingScore) {
                bestSwingScore = score
                bestSwingErr = err
                bestAlpha = alpha
            }
        }

        val hasRealTripletThird = offbeatWeight > 1e-5f &&
            (thirdOccupancyWeight / offbeatWeight) >= TRIPLET_THIRD_MIN_OCCUPANCY

        val tripletBeatsBinary = errTriplet + SUBDIVISION_SWITCH_PENALTY < errBinary
        val swingBeatsBinary = bestSwingErr + SUBDIVISION_SWITCH_PENALTY < errBinary

        return when {
            hasRealTripletThird && tripletBeatsBinary && errTriplet <= bestSwingErr + 0.004f -> {
                PhraseGridEstimate(GridSubdivisionModel.TRIPLET, 0.5f)
            }
            swingBeatsBinary && (!hasRealTripletThird || bestSwingErr < errTriplet) -> {
                PhraseGridEstimate(GridSubdivisionModel.SWING, bestAlpha)
            }
            tripletBeatsBinary && hasRealTripletThird -> {
                PhraseGridEstimate(GridSubdivisionModel.TRIPLET, 0.5f)
            }
            else -> {
                PhraseGridEstimate(GridSubdivisionModel.BINARY, 0.5f)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Stage 1: Onset Envelope & Normalization
    // -------------------------------------------------------------------------

    private class OnsetEnvelopes(
        val rawCombined: FloatArray,
        val smoothed: FloatArray,
        val dpReward: FloatArray,
        val maxRaw: Float,
    )

    private fun effectiveFrameCount(f: MirDspFrameFeatures): Int {
        return minOf(
            f.frameCount,
            f.onsetKick.size,
            f.onsetSnare.size,
            f.onsetHat.size,
            f.onsetMelody.size,
        ).coerceAtLeast(0)
    }

    private fun buildNormalizedOnsetEnvelopes(
        features: MirDspFrameFeatures,
        n: Int,
    ): OnsetEnvelopes {
        val kick = features.onsetKick
        val snare = features.onsetSnare
        val hat = features.onsetHat
        val melody = features.onsetMelody

        val raw = FloatArray(n)
        var maxRaw = 0f
        var positiveCount = 0

        for (i in 0 until n) {
            val k = kick[i].let { if (it.isFinite() && it > 0f) it else 0f }
            val s = snare[i].let { if (it.isFinite() && it > 0f) it else 0f }
            val m = melody[i].let { if (it.isFinite() && it > 0f) it else 0f }
            val h = hat[i].let { if (it.isFinite() && it > 0f) it else 0f }
            val v = WEIGHT_KICK * k + WEIGHT_SNARE * s + WEIGHT_MELODY * m + WEIGHT_HAT * h
            raw[i] = v
            if (v > maxRaw) maxRaw = v
            if (v > 1e-5f) positiveCount++
        }

        if (maxRaw < 1e-5f || positiveCount == 0) {
            return OnsetEnvelopes(raw, FloatArray(n), FloatArray(n), maxRaw)
        }

        // Robust 95th percentile of positive frames keeps DP penalty scale-invariant even for sparse click trains
        val robustScale = estimatePositivePercentile(raw, positiveCount, 0.95f, maxRaw)
        val invScale = 1.0f / robustScale.coerceAtLeast(1e-5f)

        val norm = FloatArray(n)
        val kickExtra = FloatArray(n)
        for (i in 0 until n) {
            norm[i] = (raw[i] * invScale).coerceAtMost(2.5f)
            val k = kick[i].let { if (it.isFinite() && it > 0f) it else 0f }
            // Keep kick extra term in the same global scale so silent-kick tracks are unaffected
            kickExtra[i] = (EXTRA_KICK_DP_EMPHASIS * k * invScale).coerceAtMost(0.5f)
        }

        // Symmetric zero-phase 5-tap Gaussian smoothing (bridges non-integer periods like 46.875 frames @ 128 BPM)
        val smoothed = FloatArray(n)
        val dpReward = FloatArray(n)
        for (i in 0 until n) {
            var acc = 0f
            var kAcc = 0f
            for (t in -2..2) {
                val idx = (i + t).coerceIn(0, n - 1)
                val w = GAUSS_5_TAP[t + 2]
                acc += w * norm[idx]
                kAcc += w * kickExtra[idx]
            }
            smoothed[i] = acc
            dpReward[i] = acc + kAcc
        }

        return OnsetEnvelopes(raw, smoothed, dpReward, maxRaw)
    }

    private fun estimatePositivePercentile(
        values: FloatArray,
        positiveCount: Int,
        quantile: Float,
        fallbackMax: Float,
    ): Float {
        if (positiveCount <= 8) return fallbackMax
        // Histogram quantization avoids sorting 120,000 floats on 20-minute tracks
        val bins = 512
        val hist = IntArray(bins)
        val invMax = (bins - 1) / fallbackMax
        for (v in values) {
            if (v > 1e-5f) {
                val idx = (v * invMax).toInt().coerceIn(0, bins - 1)
                hist[idx]++
            }
        }
        val targetRank = (positiveCount * quantile).toInt().coerceIn(1, positiveCount)
        var cum = 0
        for (b in 0 until bins) {
            cum += hist[b]
            if (cum >= targetRank) {
                return ((b + 0.5f) / invMax).coerceAtLeast(fallbackMax * 0.1f)
            }
        }
        return fallbackMax
    }

    // -------------------------------------------------------------------------
    // Stage 2: Autocorrelation Tempo Estimation (55..220 BPM)
    // -------------------------------------------------------------------------

    private fun estimateBasePeriodFrames(
        oSmooth: FloatArray,
        startFrame: Int,
        endFrame: Int,
        hintBpm: Float?,
    ): Float {
        val len = endFrame - startFrame
        val fallbackTau = if (hintBpm != null && hintBpm.isFinite() && hintBpm in MIN_BPM..MAX_BPM) {
            60f * HOP_HZ / hintBpm
        } else {
            60f * HOP_HZ / DEFAULT_BPM
        }
        if (len < MIN_TEMPO_LAG * 2) return fallbackTau

        val minLag = if (hintBpm != null) {
            ((60f * HOP_HZ / (hintBpm * 1.25f)).toInt()).coerceIn(MIN_TEMPO_LAG, MAX_TEMPO_LAG - 2)
        } else {
            MIN_TEMPO_LAG
        }
        val maxLag = if (hintBpm != null) {
            ((60f * HOP_HZ / (hintBpm * 0.78f)).toInt()).coerceIn(minLag + 2, MAX_TEMPO_LAG)
        } else {
            MAX_TEMPO_LAG
        }

        val acfMaxLag = min(len - 2, maxLag * 2 + 2)
        val searchMinLag = max(1, minLag - 1)
        val searchMaxLag = min(acfMaxLag, maxLag + 1)

        // Subtract mean over slice to remove DC bias from sparse or dense envelopes
        var sum = 0.0
        for (i in startFrame until endFrame) {
            sum += oSmooth[i]
        }
        val mean = (sum / len).toFloat()

        // Compute normalized autocorrelation for primary lags and 2x sub-harmonic lags
        val acf = FloatArray(acfMaxLag + 1)
        for (lag in searchMinLag..searchMaxLag) {
            val count = len - lag
            if (count <= 0) continue
            var s = 0.0
            val limit = endFrame - lag
            for (i in startFrame until limit) {
                s += (oSmooth[i] - mean) * (oSmooth[i + lag] - mean)
            }
            acf[lag] = (s / count).toFloat()
        }
        // Also compute 2x harmonic reinforcement lags (skip redundant overlap)
        val dblStart = max(searchMaxLag + 1, searchMinLag * 2)
        for (lag in dblStart..acfMaxLag) {
            val count = len - lag
            if (count <= 0) continue
            var s = 0.0
            val limit = endFrame - lag
            for (i in startFrame until limit) {
                s += (oSmooth[i] - mean) * (oSmooth[i + lag] - mean)
            }
            acf[lag] = (s / count).toFloat()
        }

        val centerBpm = if (hintBpm != null && hintBpm in MIN_BPM..MAX_BPM) {
            hintBpm.toDouble()
        } else {
            PRIOR_CENTER_BPM
        }
        val priorSigma = if (hintBpm != null) 0.45 else PRIOR_SIGMA_OCTAVES

        val scores = FloatArray(searchMaxLag + 1)
        var bestLag = minLag
        var bestScore = Float.NEGATIVE_INFINITY
        for (lag in minLag..maxLag) {
            if (lag > searchMaxLag) break
            val bpm = (60.0 * HOP_HZ) / lag
            val octDiff = ln(bpm / centerBpm) / LN2
            val prior = exp(-0.5 * (octDiff * octDiff) / (priorSigma * priorSigma)).toFloat()
            val a1 = acf[lag].coerceAtLeast(0f)
            val lag2 = lag * 2
            val a2 = if (lag2 <= acfMaxLag) acf[lag2].coerceAtLeast(0f) else 0f
            val sc = prior * (a1 + 0.5f * a2)
            scores[lag] = sc
            if (sc > bestScore) {
                bestScore = sc
                bestLag = lag
            }
        }

        if (bestScore <= 1e-8f) return fallbackTau

        // Parabolic interpolation around bestLag for sub-frame precision
        var refinedTau = bestLag.toFloat()
        if (bestLag in (minLag + 1) until min(maxLag, searchMaxLag)) {
            val yL = scores[bestLag - 1]
            val yC = scores[bestLag]
            val yR = scores[bestLag + 1]
            val denom = yL - 2f * yC + yR
            if (abs(denom) > 1e-7f) {
                val delta = (0.5f * (yL - yR) / denom).coerceIn(-0.5f, 0.5f)
                refinedTau = bestLag + delta
            }
        }

        // Prevent octave-halving on fast tempos (e.g., 174 BPM DnB or 195 BPM mis-scored as 87/97.5 BPM
        // because the half-tempo lag sits closer to the 120 BPM log-Gaussian prior or lands closer to an integer frame)
        if (hintBpm == null) {
            val baseBpm = 60f * HOP_HZ / refinedTau
            val baseAcf = acf[bestLag].coerceAtLeast(0f)
            if (baseBpm <= 108f && baseAcf > 1e-6f) {
                val halfCenter = (refinedTau * 0.5f).roundToInt()
                val hLo = max(minLag, halfCenter - 1)
                val hHi = min(searchMaxLag, halfCenter + 1)
                var bestHalfLag = -1
                var bestHalfAcf = 0f
                for (hl in hLo..hHi) {
                    if (acf[hl] > bestHalfAcf) {
                        bestHalfAcf = acf[hl]
                        bestHalfLag = hl
                    }
                }
                if (bestHalfLag > 0 && bestHalfAcf >= 0.72f * baseAcf) {
                    refinedTau = bestHalfLag.toFloat()
                    if (bestHalfLag in (minLag + 1) until searchMaxLag) {
                        val yL = acf[bestHalfLag - 1]
                        val yC = acf[bestHalfLag]
                        val yR = acf[bestHalfLag + 1]
                        val denom = yL - 2f * yC + yR
                        if (abs(denom) > 1e-7f) {
                            refinedTau = bestHalfLag + (0.5f * (yL - yR) / denom).coerceIn(-0.5f, 0.5f)
                        }
                    }
                }
            }
        }

        val minTau = 60f * HOP_HZ / MAX_BPM
        val maxTau = 60f * HOP_HZ / MIN_BPM
        return refinedTau.coerceIn(minTau, maxTau)
    }

    // -------------------------------------------------------------------------
    // Stage 3: Ellis (2007) Dynamic Programming Beat Tracker
    // -------------------------------------------------------------------------

    private fun runEllisDpSlice(
        oDp: FloatArray,
        oSmooth: FloatArray,
        startFrame: Int,
        endFrame: Int,
        tau0: Float,
    ): FloatArray {
        val len = endFrame - startFrame
        if (len <= 2) return FloatArray(0)

        val safeTau = tau0.coerceIn(60f * HOP_HZ / MAX_BPM, 60f * HOP_HZ / MIN_BPM)
        val minDelta = max(1, (0.5f * safeTau).roundToInt())
        val maxDelta = min(len - 1, (2.0f * safeTau).roundToInt())
        if (minDelta >= len) {
            return floatArrayOf(startFrame * DT_SEC)
        }

        // Precompute log-periodicity penalty table: zero ln() calls inside inner DP loop
        val penalty = FloatArray(maxDelta + 1)
        val invTau = 1.0 / safeTau
        for (d in minDelta..maxDelta) {
            val logRatio = ln(d * invTau)
            penalty[d] = (ELLIS_DP_LAMBDA * logRatio * logRatio).toFloat()
        }

        val cumScore = FloatArray(len)
        val backPtr = IntArray(len) { -1 }

        for (t in 0 until len) {
            val obs = oDp[startFrame + t]
            if (t < minDelta) {
                cumScore[t] = obs
                backPtr[t] = -1
                continue
            }
            val pLo = max(0, t - maxDelta)
            val pHi = t - minDelta
            var bestPrevScore = Float.NEGATIVE_INFINITY
            var bestPrev = -1
            for (prev in pLo..pHi) {
                val cand = cumScore[prev] - penalty[t - prev]
                if (cand > bestPrevScore) {
                    bestPrevScore = cand
                    bestPrev = prev
                }
            }
            cumScore[t] = obs + bestPrevScore
            backPtr[t] = bestPrev
        }

        // Choose best ending frame within final beat window to capture the full song tail
        val tailStart = max(0, len - max(1, safeTau.roundToInt()))
        var bestEnd = len - 1
        var bestEndScore = Float.NEGATIVE_INFINITY
        for (t in tailStart until len) {
            if (cumScore[t] >= bestEndScore) {
                bestEndScore = cumScore[t]
                bestEnd = t
            }
        }

        // Backtrack beat frame indices
        val revFrames = IntArray((len / minDelta) + 4)
        var count = 0
        var cur = bestEnd
        while (cur >= 0 && count < revFrames.size) {
            revFrames[count++] = cur
            cur = backPtr[cur]
        }

        // Reverse and apply 3-point parabolic sub-frame refinement on genuine local peaks
        val beatTimes = FloatArray(count)
        for (i in 0 until count) {
            val relFrame = revFrames[count - 1 - i]
            val absFrame = startFrame + relFrame
            var refinedFrame = absFrame.toFloat()
            if (absFrame in 1 until oSmooth.size - 1) {
                val yL = oSmooth[absFrame - 1]
                val yC = oSmooth[absFrame]
                val yR = oSmooth[absFrame + 1]
                if (yC > 0.15f && yC >= yL && yC >= yR && (yC > yL || yC > yR)) {
                    val denom = yL - 2f * yC + yR
                    if (abs(denom) > 1e-6f) {
                        val delta = (0.5f * (yL - yR) / denom).coerceIn(-0.45f, 0.45f)
                        refinedFrame = absFrame + delta
                    }
                }
            }
            beatTimes[i] = (refinedFrame * DT_SEC).coerceAtLeast(0f)
        }
        return beatTimes
    }

    // -------------------------------------------------------------------------
    // Stage 4: PLP Sliding Fourier Tempogram Tempo-Change Detector
    // -------------------------------------------------------------------------

    private class TempoRegime(
        val startFrame: Int,
        val endFrame: Int,
        val hintBpm: Float,
    )

    private fun detectTempoRegimes(
        oSmooth: FloatArray,
        globalTau: Float,
    ): List<TempoRegime> {
        val n = oSmooth.size
        val globalBpm = (60f * HOP_HZ / globalTau).coerceIn(MIN_BPM, MAX_BPM)
        if (n < PLP_MIN_TRACK_FRAMES) {
            return listOf(TempoRegime(0, n, globalBpm))
        }

        // Downsample 100 Hz -> 50 Hz (Nyquist 1500 BPM >> 240 BPM, 2x faster with zero aliasing)
        val n50 = n / PLP_DECIM
        if (n50 < PLP_WINDOW_FRAMES + PLP_HOP_FRAMES * 2) {
            return listOf(TempoRegime(0, n, globalBpm))
        }
        val env50 = FloatArray(n50)
        for (i in 0 until n50) {
            val j = i * PLP_DECIM
            env50[i] = 0.5f * (oSmooth[j] + oSmooth[min(j + 1, n - 1)])
        }

        val numHops = (n50 - PLP_WINDOW_FRAMES) / PLP_HOP_FRAMES + 1
        if (numHops < PLP_MIN_PERSIST_HOPS + 2) {
            return listOf(TempoRegime(0, n, globalBpm))
        }

        val hopBpms = FloatArray(numHops)
        val hopCenter100 = IntArray(numHops)
        val hopEnergy = FloatArray(numHops)
        val windowed = FloatArray(PLP_WINDOW_FRAMES)
        val mags = FloatArray(PLP_BIN_COUNT)
        val hann = plpHann
        val cosTbl = plpCosTable
        val sinTbl = plpSinTable

        val globalBin = ((globalBpm - PLP_MIN_BPM) / PLP_STEP_BPM).roundToInt()
            .coerceIn(0, PLP_BIN_COUNT - 1)

        var maxEnergy = 0f
        for (h in 0 until numHops) {
            val start50 = h * PLP_HOP_FRAMES
            hopCenter100[h] = (start50 + PLP_WINDOW_FRAMES / 2) * PLP_DECIM

            var sum = 0f
            var absEnergy = 0f
            for (k in 0 until PLP_WINDOW_FRAMES) {
                val v = env50[start50 + k]
                sum += v
                absEnergy += v
            }
            val mean = sum / PLP_WINDOW_FRAMES
            hopEnergy[h] = absEnergy
            if (absEnergy > maxEnergy) maxEnergy = absEnergy

            for (k in 0 until PLP_WINDOW_FRAMES) {
                windowed[k] = (env50[start50 + k] - mean) * hann[k]
            }

            for (b in 0 until PLP_BIN_COUNT) {
                val base = b * PLP_WINDOW_FRAMES
                var re = 0f
                var im = 0f
                for (k in 0 until PLP_WINDOW_FRAMES) {
                    val wk = windowed[k]
                    re += wk * cosTbl[base + k]
                    im += wk * sinTbl[base + k]
                }
                mags[b] = sqrt(re * re + im * im)
            }

            // Pick dominant BPM within [55..220] with 2x harmonic reinforcement to resist half-time dips
            var bestBpm = globalBpm
            var bestBin = globalBin
            var bestScore = -1f
            for (b in 0 until PLP_BIN_COUNT) {
                val bpm = (PLP_MIN_BPM + b * PLP_STEP_BPM).toFloat()
                if (bpm < MIN_BPM || bpm > MAX_BPM) continue
                val subIdx = ((bpm * 0.5f - PLP_MIN_BPM) / PLP_STEP_BPM).roundToInt()
                val dblIdx = ((bpm * 2.0f - PLP_MIN_BPM) / PLP_STEP_BPM).roundToInt()
                val m1 = mags[b]
                val mSub = if (subIdx in 0 until PLP_BIN_COUNT) mags[subIdx] else 0f
                val mDbl = if (dblIdx in 0 until PLP_BIN_COUNT) mags[dblIdx] else 0f
                // Mild Gaussian octave bias around globalBpm prevents spurious octave hops
                val octDiff = ln(bpm / globalBpm.toDouble()) / LN2
                val prior = exp(-0.5 * (octDiff * octDiff) / (1.1 * 1.1)).toFloat()
                val score = prior * (m1 + 0.25f * mDbl + 0.15f * mSub)
                if (score > bestScore) {
                    bestScore = score
                    bestBin = b
                    bestBpm = bpm
                }
            }

            // Guard against half-time breakdown octave switches when global tempo bin remains strong
            if (isOctaveRelated(bestBpm, globalBpm) && mags[globalBin] >= 0.45f * max(mags[bestBin], 1e-6f)) {
                bestBpm = globalBpm
            }
            hopBpms[h] = bestBpm
        }

        val activeEnergyFloor = maxEnergy * 0.12f

        // Detect persistent runs (>= 8 hops = 4 s) deviating > 12% from globalBpm
        val regimes = ArrayList<TempoRegime>()
        var activeBpm = globalBpm
        var runStartHop = -1
        var runMedianAnchor = 0f
        var runCount = 0

        for (h in 0 until numHops) {
            if (hopEnergy[h] < activeEnergyFloor) {
                // Silent breakdown does not confirm or break a tempo shift
                continue
            }
            val bpm = hopBpms[h]
            val devFromActive = abs(bpm - activeBpm) / activeBpm
            val devFromGlobal = abs(bpm - globalBpm) / globalBpm

            if (devFromActive > PLP_DEVIATION_RATIO && !isOctaveRelated(bpm, activeBpm) &&
                (activeBpm != globalBpm || devFromGlobal > PLP_DEVIATION_RATIO)
            ) {
                if (runStartHop < 0 || abs(bpm - runMedianAnchor) / runMedianAnchor > 0.12f) {
                    runStartHop = h
                    runMedianAnchor = bpm
                    runCount = 1
                } else {
                    runCount++
                    runMedianAnchor = runMedianAnchor + (bpm - runMedianAnchor) / runCount
                }

                if (runCount >= PLP_MIN_PERSIST_HOPS) {
                    if (regimes.isEmpty() && hopCenter100[runStartHop] < 5 * HOP_HZ) {
                        // Track opened at a different tempo than global ACF winner; adopt opening tempo without splitting
                        activeBpm = runMedianAnchor.coerceIn(MIN_BPM, MAX_BPM)
                    } else {
                        val splitCenter = refineRegimeBoundaryFrame(
                            oSmooth = oSmooth,
                            approxFrame = hopCenter100[runStartHop],
                            oldBpm = activeBpm,
                            newBpm = runMedianAnchor,
                        )
                        val prevStartFrame = if (regimes.isEmpty()) 0 else regimes.last().endFrame
                        if (splitCenter - prevStartFrame >= 4 * HOP_HZ) {
                            regimes.add(TempoRegime(prevStartFrame, splitCenter, activeBpm))
                            activeBpm = runMedianAnchor.coerceIn(MIN_BPM, MAX_BPM)
                        }
                    }
                    runStartHop = -1
                    runCount = 0
                }
            } else {
                runStartHop = -1
                runCount = 0
            }
        }

        val lastStartFrame = if (regimes.isEmpty()) 0 else regimes.last().endFrame
        if (n - lastStartFrame >= 2 * HOP_HZ || regimes.isEmpty()) {
            regimes.add(TempoRegime(lastStartFrame, n, activeBpm))
        } else {
            val prev = regimes.removeAt(regimes.size - 1)
            regimes.add(TempoRegime(prev.startFrame, n, prev.hintBpm))
        }

        return if (regimes.size == 1) {
            listOf(TempoRegime(0, n, regimes[0].hintBpm))
        } else {
            regimes
        }
    }

    /**
     * Exact prefix-sum Fourier split finder inside +-3.0 s around [approxFrame].
     * Maximizes `|sum_{left} x(t) e^{-i w_old t}| + |sum_{right} x(t) e^{-i w_new t}|`,
     * which peaks sharply at the true tempo transition frame.
     */
    private fun refineRegimeBoundaryFrame(
        oSmooth: FloatArray,
        approxFrame: Int,
        oldBpm: Float,
        newBpm: Float,
    ): Int {
        val searchRadius = 3 * HOP_HZ
        val lo = (approxFrame - searchRadius).coerceAtLeast(2 * HOP_HZ)
        val hi = (approxFrame + searchRadius).coerceAtMost(oSmooth.size - 2 * HOP_HZ)
        if (hi <= lo + HOP_HZ) return approxFrame.coerceIn(0, oSmooth.size)

        val len = hi - lo
        val w1 = 2.0 * PI * (oldBpm / 60.0) / HOP_HZ
        val w2 = 2.0 * PI * (newBpm / 60.0) / HOP_HZ

        val pref1Re = DoubleArray(len + 1)
        val pref1Im = DoubleArray(len + 1)
        val pref2Re = DoubleArray(len + 1)
        val pref2Im = DoubleArray(len + 1)

        for (i in 0 until len) {
            val x = oSmooth[lo + i].toDouble()
            val a1 = w1 * i
            val a2 = w2 * i
            pref1Re[i + 1] = pref1Re[i] + x * cos(a1)
            pref1Im[i + 1] = pref1Im[i] + x * sin(a1)
            pref2Re[i + 1] = pref2Re[i] + x * cos(a2)
            pref2Im[i + 1] = pref2Im[i] + x * sin(a2)
        }

        val tot2Re = pref2Re[len]
        val tot2Im = pref2Im[len]
        var bestSplit = approxFrame.coerceIn(lo, hi)
        var bestObj = -1.0

        for (i in 1 until len) {
            val lRe = pref1Re[i]
            val lIm = pref1Im[i]
            val rRe = tot2Re - pref2Re[i]
            val rIm = tot2Im - pref2Im[i]
            val obj = sqrt(lRe * lRe + lIm * lIm) + sqrt(rRe * rRe + rIm * rIm)
            if (obj > bestObj) {
                bestObj = obj
                bestSplit = lo + i
            }
        }
        return bestSplit
    }

    private fun isOctaveRelated(a: Float, b: Float): Boolean {
        if (a <= 0f || b <= 0f) return false
        val r = a / b
        return abs(r - 2.0f) < 0.10f || abs(r - 0.5f) < 0.05f
    }

    private fun detectTempoRegimeBoundsFromBeatTimes(
        rawBeatTimes: FloatArray,
        durationSec: Float,
    ): FloatArray {
        val sorted = rawBeatTimes.filter { it.isFinite() && it in 0f..durationSec + 0.05f }.sorted()
        if (sorted.size < 16) return floatArrayOf()
        val bounds = ArrayList<Float>()
        val window = 4
        var anchorIbi = medianOfDiffs(sorted, 0, min(8, sorted.size - 1))
        if (anchorIbi <= 0.1f) return floatArrayOf()
        var runCount = 0
        var runStartIdx = -1

        var i = 1
        while (i + window < sorted.size) {
            val localIbi = medianOfDiffs(sorted, i, i + window)
            if (localIbi > 0.15f && abs(localIbi - anchorIbi) / anchorIbi > PLP_DEVIATION_RATIO) {
                if (runStartIdx < 0) {
                    runStartIdx = i
                    runCount = 1
                } else {
                    runCount++
                }
                if (runCount >= 6) {
                    bounds.add(0.5f * (sorted[runStartIdx - 1] + sorted[runStartIdx]))
                    anchorIbi = localIbi
                    runStartIdx = -1
                    runCount = 0
                }
            } else {
                runStartIdx = -1
                runCount = 0
            }
            i++
        }
        return bounds.toFloatArray()
    }

    // -------------------------------------------------------------------------
    // Stage 4b: Hybrid ML + DSP Beat Grid Stabilization
    // -------------------------------------------------------------------------

    /**
     * Cleans and stabilizes raw ML beat predictions (e.g., Beat This! small0) against
     * micro-double-peaks, intra-track 2x/0.5x octave flips, missed-beat gaps, and
     * low-coverage dropouts while preserving genuine non-octave tempo changes.
     *
     * Returns `null` when ML coverage is insufficient so [analyze] falls back seamlessly
     * to the pure-DSP Ellis DP + PLP tracker.
     */
    internal fun stabilizeAndFuseMlBeats(
        mlOverride: MlBeatPrediction,
        oSmooth: FloatArray,
        maxRaw: Float,
        durationSec: Float,
    ): FloatArray? {
        val rawInput = mlOverride.beatTimesSec
        if (rawInput.size < 4 || !durationSec.isFinite() || durationSec <= 0f) return null

        var maxSmooth = 0f
        for (v in oSmooth) {
            if (v > maxSmooth) maxSmooth = v
        }

        // 1. Clean finite in-range timestamps, sort, and deduplicate micro-double-peaks (< 0.19 s)
        val cleaned = cleanAndDeduplicateMlBeats(rawInput, durationSec, oSmooth)
        if (cleaned.size < 4) return null

        // 2. Low-coverage check & initial time-weighted median IBI in [0.22, 1.50] s
        val initialIbi = computeTimeWeightedMedianIbi(cleaned, cleaned.size)
        if (initialIbi <= 0f) return null

        // 3a. Unify mid-song 2x / 0.5x octave-flip sections (>= 4 consecutive beats)
        var working = unifyOctaveFlips(cleaned, initialIbi, oSmooth, maxRaw, maxSmooth)
        if (working.size < 4) return null

        // Fill missed-beat gaps on fast pulses (> 142 BPM) BEFORE parity/octave selection
        // so missing 8th notes never invert even/odd beat parity across the rest of the track.
        val beatProb50 = mlOverride.beatProb50fps
        var workingIbi = computeTimeWeightedMedianIbi(working, working.size)
        if (workingIbi <= 0f) return null
        if (workingIbi < ML_FAST_PULSE_IBI_SEC) {
            working = interpolateMissingBeatGaps(working, workingIbi, oSmooth, maxRaw, maxSmooth, beatProb50)
            workingIbi = computeTimeWeightedMedianIbi(working, working.size)
            if (workingIbi <= 0f || working.size < 4) return null
        }

        // 3b. Choose canonical primary octave in [76, 152] BPM
        working = canonicalizePrimaryOctave(
            beats = working,
            medianIbi = workingIbi,
            mlDownbeats = mlOverride.downbeatTimesSec,
            oSmooth = oSmooth,
            maxRaw = maxRaw,
            maxSmooth = maxSmooth,
        )
        if (working.size < 4) return null

        // 4. Missed-beat gap interpolation after octave unification
        val coreIbiPreInterp = computeTimeWeightedMedianIbi(working, working.size)
        if (coreIbiPreInterp <= 0f) return null
        val interpolated = interpolateMissingBeatGaps(working, coreIbiPreInterp, oSmooth, maxRaw, maxSmooth, beatProb50)
        if (interpolated.size < 4) return null

        val coreIbi = computeTimeWeightedMedianIbi(interpolated, interpolated.size)
        if (coreIbi <= 0f) return null

        // 5a. Verify ML-anchored core coverage before extending leading/trailing edges
        // so severe dropouts cannot be masked by synthetic edge extrapolation.
        val coreMinBeats = ((durationSec / coreIbi) * ML_MIN_COVERAGE_RATIO).toInt().coerceAtLeast(4)
        if (interpolated.size < coreMinBeats) return null

        // Extend active leading / trailing edges beyond 1.75 * local IBI
        val extended = extendLeadingAndTrailingEdges(
            beats = interpolated,
            fallbackIbi = coreIbi,
            durationSec = durationSec,
            oSmooth = oSmooth,
            maxRaw = maxRaw,
            maxSmooth = maxSmooth,
        )
        if (extended.size < 4) return null

        // 5b. Final low-coverage safety check
        val finalMedianIbi = computeTimeWeightedMedianIbi(extended, extended.size)
        if (finalMedianIbi <= 0f) return null
        val expected = durationSec / finalMedianIbi
        if (extended.size < (expected * ML_MIN_COVERAGE_RATIO).toInt().coerceAtLeast(4)) return null

        return extended
    }

    private fun cleanAndDeduplicateMlBeats(
        rawBeatTimes: FloatArray,
        durationSec: Float,
        oSmooth: FloatArray,
    ): FloatArray {
        val maxTime = durationSec + 0.05f
        var validCount = 0
        for (t in rawBeatTimes) {
            if (t.isFinite() && t >= 0f && t <= maxTime) validCount++
        }
        if (validCount < 4) return FloatArray(0)

        val sorted = FloatArray(validCount)
        var w = 0
        for (t in rawBeatTimes) {
            if (t.isFinite() && t >= 0f && t <= maxTime) sorted[w++] = t
        }
        sorted.sort()

        val roughIbi = computeTimeWeightedMedianIbi(sorted, validCount)
        val kept = FloatArray(validCount)
        var keptCount = 0

        for (i in 0 until validCount) {
            val cand = sorted[i]
            if (keptCount == 0) {
                kept[keptCount++] = cand
                continue
            }
            val prevKept = kept[keptCount - 1]
            if (cand - prevKept >= ML_MICRO_GAP_SEC) {
                kept[keptCount++] = cand
                continue
            }

            // Micro-double-peak collision (< 0.19 s): prefer stronger local oSmooth (±1 frame max)
            val sPrev = localOnsetStrength(oSmooth, prevKept)
            val sCand = localOnsetStrength(oSmooth, cand)
            val replacePrev = when {
                sCand > sPrev + 1e-4f -> true
                sPrev > sCand + 1e-4f -> false
                roughIbi > 0f -> {
                    val leftNeighbor = if (keptCount >= 2) kept[keptCount - 2] else -1f
                    var nextIdx = i + 1
                    while (nextIdx < validCount && sorted[nextIdx] - cand < ML_MICRO_GAP_SEC) {
                        nextIdx++
                    }
                    val rightNeighbor = if (nextIdx < validCount) sorted[nextIdx] else -1f
                    val errPrev = neighborSpacingError(prevKept, leftNeighbor, rightNeighbor, roughIbi)
                    val errCand = neighborSpacingError(cand, leftNeighbor, rightNeighbor, roughIbi)
                    errCand < errPrev - 1e-4f
                }
                else -> false
            }
            if (replacePrev) {
                kept[keptCount - 1] = cand
            }
        }
        return kept.copyOf(keptCount)
    }

    private fun neighborSpacingError(
        candidate: Float,
        leftNeighbor: Float,
        rightNeighbor: Float,
        targetIbi: Float,
    ): Float {
        var err = 0f
        var terms = 0
        if (leftNeighbor >= 0f) {
            err += abs((candidate - leftNeighbor) - targetIbi)
            terms++
        }
        if (rightNeighbor >= 0f) {
            err += abs((rightNeighbor - candidate) - targetIbi)
            terms++
        }
        return if (terms > 0) err / terms else Float.POSITIVE_INFINITY
    }

    private fun computeTimeWeightedMedianIbi(beats: FloatArray, count: Int): Float {
        var validCount = 0
        var totalWeight = 0.0
        for (i in 0 until count - 1) {
            val g = beats[i + 1] - beats[i]
            if (g in ML_VALID_IBI_MIN_SEC..ML_VALID_IBI_MAX_SEC) {
                validCount++
                totalWeight += g
            }
        }
        if (validCount == 0 || totalWeight <= 0.0) return -1f

        val gaps = FloatArray(validCount)
        var idx = 0
        for (i in 0 until count - 1) {
            val g = beats[i + 1] - beats[i]
            if (g in ML_VALID_IBI_MIN_SEC..ML_VALID_IBI_MAX_SEC) {
                gaps[idx++] = g
            }
        }
        gaps.sort()

        val half = totalWeight * 0.5
        var acc = 0.0
        for (g in gaps) {
            acc += g
            if (acc >= half) return g
        }
        return gaps[gaps.size - 1]
    }

    private fun unifyOctaveFlips(
        beats: FloatArray,
        targetIbi: Float,
        oSmooth: FloatArray,
        maxRaw: Float,
        maxSmooth: Float,
    ): FloatArray {
        val n = beats.size
        if (n < 4 || targetIbi <= 0f) return beats
        val out = ArrayList<Float>(n + n / 4)
        var p = 0

        while (p < n) {
            if (p < n - 1) {
                val ratio = (beats[p + 1] - beats[p]) / targetIbi
                if (ratio in ML_OCTAVE_DOUBLE_MIN..ML_OCTAVE_DOUBLE_MAX) {
                    var j = p + 1
                    while (j < n - 1) {
                        val nextRatio = (beats[j + 1] - beats[j]) / targetIbi
                        if (nextRatio in ML_OCTAVE_DOUBLE_MIN..ML_OCTAVE_DOUBLE_MAX) j++ else break
                    }
                    if (j - p >= ML_OCTAVE_MIN_INTERVALS) {
                        for (k in p until j) {
                            val b0 = beats[k]
                            val b1 = beats[k + 1]
                            out.add(b0)
                            val midEst = 0.5f * (b0 + b1)
                            val minAllowed = b0 + MIN_BEAT_GAP_SEC
                            val maxAllowed = b1 - MIN_BEAT_GAP_SEC
                            out.add(nudgeToOnsetPeak(midEst, oSmooth, maxRaw, maxSmooth, minAllowed, maxAllowed))
                        }
                    } else {
                        for (k in p until j) out.add(beats[k])
                    }
                    p = j
                    continue
                } else if (ratio in ML_OCTAVE_HALF_MIN..ML_OCTAVE_HALF_MAX) {
                    var j = p + 1
                    while (j < n - 1) {
                        val nextRatio = (beats[j + 1] - beats[j]) / targetIbi
                        if (nextRatio in ML_OCTAVE_HALF_MIN..ML_OCTAVE_HALF_MAX) j++ else break
                    }
                    if (j - p >= ML_OCTAVE_MIN_INTERVALS) {
                        val keepParity = chooseDecimationParityForRun(beats, p, j, oSmooth)
                        for (k in p until j) {
                            if ((k - p) % 2 == keepParity) out.add(beats[k])
                        }
                        // If beats[j] aligns with keepParity, let the next iteration consume it so any
                        // immediately adjacent run keeps its full interval count; otherwise skip beats[j].
                        p = if ((j - p) % 2 == keepParity) j else j + 1
                    } else {
                        for (k in p until j) out.add(beats[k])
                        p = j
                    }
                    continue
                }
            }
            out.add(beats[p])
            p++
        }
        return out.toFloatArray()
    }

    private fun chooseDecimationParityForRun(
        beats: FloatArray,
        startIdx: Int,
        endIdx: Int,
        oSmooth: FloatArray,
    ): Int {
        val atStart = startIdx == 0
        val atEnd = endIdx == beats.size - 1
        val span = endIdx - startIdx
        if (atStart && !atEnd) return span % 2
        if (!atStart && atEnd) return 0
        if (span % 2 == 0) return 0

        // Interior odd-length run: align to left anchor unless opposite parity has clearly stronger onsets
        var sum0 = 0f
        var cnt0 = 0
        var sum1 = 0f
        var cnt1 = 0
        for (k in startIdx..endIdx) {
            val s = localOnsetStrength(oSmooth, beats[k])
            if ((k - startIdx) % 2 == 0) {
                sum0 += s
                cnt0++
            } else {
                sum1 += s
                cnt1++
            }
        }
        val mean0 = if (cnt0 > 0) sum0 / cnt0 else 0f
        val mean1 = if (cnt1 > 0) sum1 / cnt1 else 0f
        return if (mean1 > mean0 * 1.15f && mean1 > 1e-4f) 1 else 0
    }

    private fun canonicalizePrimaryOctave(
        beats: FloatArray,
        medianIbi: Float,
        mlDownbeats: FloatArray,
        oSmooth: FloatArray,
        maxRaw: Float,
        maxSmooth: Float,
    ): FloatArray {
        val bpm = 60f / medianIbi
        if (bpm > ML_CANONICAL_MAX_BPM) {
            // Avoid crushing a genuine 120..135 BPM regime down to 60..67 BPM on multi-tempo tracks
            if (hasSlowNonOctaveRegime(beats, medianIbi)) return beats

            val topEnergy = if (bpm <= 180f) computeLocalEnergyAndTop40Threshold(oSmooth) else null
            var sumEven = 0f
            var weightEven = 0f
            var cntEven = 0
            var sumOdd = 0f
            var weightOdd = 0f
            var cntOdd = 0
            if (topEnergy != null) {
                val (localEnergy, threshold) = topEnergy
                for (i in beats.indices) {
                    val frame = (beats[i] * HOP_HZ).roundToInt().coerceIn(0, localEnergy.size - 1)
                    val w = localEnergy[frame]
                    if (w < threshold || w <= 1e-6f) continue
                    val s = localOnsetStrength(oSmooth, beats[i])
                    if (i % 2 == 0) {
                        sumEven += w * s
                        weightEven += w
                        cntEven++
                    } else {
                        sumOdd += w * s
                        weightOdd += w
                        cntOdd++
                    }
                }
            }
            if (cntEven < 2 || cntOdd < 2 || weightEven <= 1e-6f || weightOdd <= 1e-6f) {
                sumEven = 0f
                weightEven = 0f
                cntEven = 0
                sumOdd = 0f
                weightOdd = 0f
                for (i in beats.indices) {
                    val s = localOnsetStrength(oSmooth, beats[i])
                    if (i % 2 == 0) {
                        sumEven += s
                        weightEven += 1f
                        cntEven++
                    } else {
                        sumOdd += s
                        weightOdd += 1f
                        cntOdd++
                    }
                }
            }
            val meanEven = if (weightEven > 1e-6f) sumEven / weightEven else 0f
            val meanOdd = if (weightOdd > 1e-6f) sumOdd / weightOdd else 0f
            val strongerMean = max(meanEven, meanOdd)
            val weakerMean = min(meanEven, meanOdd)
            val parityThreshold = if (bpm <= 172f) ML_PARITY_HALVE_STRONG_RATIO else ML_PARITY_HALVE_RATIO
            val paritySupportsHalve = cntEven > 0 && cntOdd > 0 && when {
                weakerMean <= 1e-5f -> strongerMean > 1e-4f
                else -> (strongerMean / weakerMean) >= parityThreshold
            }

            val matchedDb = matchDownbeatsToIndices(beats, mlDownbeats, medianIbi)
            var downbeatsIndicateEight = false
            var dbEven = 0
            var dbOdd = 0
            if (matchedDb.isNotEmpty()) {
                for (idx in matchedDb) {
                    if (idx % 2 == 0) dbEven++ else dbOdd++
                }
                if (matchedDb.size >= 2) {
                    val barLens = IntArray(matchedDb.size - 1)
                    var barLenSum = 0L
                    for (k in barLens.indices) {
                        val len = matchedDb[k + 1] - matchedDb[k]
                        barLens[k] = len
                        barLenSum += len
                    }
                    barLens.sort()
                    val medianBarLen = barLens[barLens.size / 2]
                    val meanBarLen = barLenSum.toFloat() / barLens.size
                    downbeatsIndicateEight = if (bpm <= 172f) {
                        medianBarLen in 7..9 && meanBarLen >= ML_EIGHT_BEAT_BAR_MIN_MEAN
                    } else {
                        medianBarLen in 7..9
                    }
                }
            }

            val dspPrefersHalf = bpm > 172f && dspPrefersHalfPeriod(oSmooth, bpm, topEnergy)
            val shouldHalve = when {
                bpm > 210f -> true
                bpm <= 172f -> paritySupportsHalve || downbeatsIndicateEight
                else -> paritySupportsHalve || downbeatsIndicateEight || dspPrefersHalf
            }
            if (!shouldHalve) return beats

            // Choose kept beat parity using full-track onset consensus so a phase-shifted
            // high-energy section does not invert beat alignment across the whole song.
            var allSumEven = 0f
            var allCntEven = 0
            var allSumOdd = 0f
            var allCntOdd = 0
            for (i in beats.indices) {
                val s = localOnsetStrength(oSmooth, beats[i])
                if (i % 2 == 0) {
                    allSumEven += s
                    allCntEven++
                } else {
                    allSumOdd += s
                    allCntOdd++
                }
            }
            val allMeanEven = if (allCntEven > 0) allSumEven / allCntEven else 0f
            val allMeanOdd = if (allCntOdd > 0) allSumOdd / allCntOdd else 0f

            val anchorParity = when {
                matchedDb.isNotEmpty() && dbEven.toFloat() / matchedDb.size >= 0.65f -> 0
                matchedDb.isNotEmpty() && dbOdd.toFloat() / matchedDb.size >= 0.65f -> 1
                allMeanOdd > allMeanEven + 1e-5f -> 1
                allMeanEven > allMeanOdd + 1e-5f -> 0
                allSumOdd > allSumEven -> 1
                else -> 0
            }

            val decimated = ArrayList<Float>((beats.size + 1) / 2)
            var i = anchorParity
            while (i < beats.size) {
                decimated.add(beats[i])
                i += 2
            }
            return decimated.toFloatArray()
        }

        if (bpm < ML_CANONICAL_MIN_BPM) {
            var current = beats
            var curIbi = medianIbi
            var iter = 0
            while (60f / curIbi < ML_CANONICAL_MIN_BPM && iter < 2 && current.size >= 2) {
                val doubled = ArrayList<Float>(current.size * 2)
                for (i in 0 until current.size - 1) {
                    val b0 = current[i]
                    val b1 = current[i + 1]
                    doubled.add(b0)
                    val g = b1 - b0
                    // Double normal single-beat intervals; leave large gaps for Step 4 interpolation
                    // so multi-second dropouts stay visible to the low-coverage check.
                    if (g >= ML_MICRO_GAP_SEC * 2f && g <= ML_GAP_INTERP_MIN_RATIO * curIbi) {
                        val midEst = 0.5f * (b0 + b1)
                        val minAllowed = b0 + MIN_BEAT_GAP_SEC
                        val maxAllowed = b1 - MIN_BEAT_GAP_SEC
                        doubled.add(nudgeToOnsetPeak(midEst, oSmooth, maxRaw, maxSmooth, minAllowed, maxAllowed))
                    }
                }
                doubled.add(current[current.size - 1])
                current = doubled.toFloatArray()
                val nextIbi = computeTimeWeightedMedianIbi(current, current.size)
                if (nextIbi <= 0f) break
                curIbi = nextIbi
                iter++
            }
            return current
        }

        return beats
    }

    private fun hasSlowNonOctaveRegime(beats: FloatArray, fastMedianIbi: Float): Boolean {
        if (beats.size < 12) return false
        var validIntervals = 0
        var slowNonOctave = 0
        val slowThresholdIbi = 60f / 136f
        val octaveCutoffIbi = 1.60f * fastMedianIbi
        for (i in 0 until beats.size - 1) {
            val g = beats[i + 1] - beats[i]
            if (g in ML_VALID_IBI_MIN_SEC..ML_VALID_IBI_MAX_SEC) {
                validIntervals++
                if (g > slowThresholdIbi && g < octaveCutoffIbi) {
                    slowNonOctave++
                }
            }
        }
        return validIntervals >= 8 && slowNonOctave.toFloat() / validIntervals >= 0.15f
    }

    private fun matchDownbeatsToIndices(
        beats: FloatArray,
        downbeats: FloatArray,
        medianIbi: Float,
    ): IntArray {
        if (beats.isEmpty() || downbeats.isEmpty()) return IntArray(0)
        var validCount = 0
        for (t in downbeats) {
            if (t.isFinite() && t >= 0f) validCount++
        }
        if (validCount == 0) return IntArray(0)

        val sortedDb = FloatArray(validCount)
        var w = 0
        for (t in downbeats) {
            if (t.isFinite() && t >= 0f) sortedDb[w++] = t
        }
        sortedDb.sort()

        val tol = (0.28f * medianIbi).coerceAtMost(0.12f)
        val matched = ArrayList<Int>(validCount)
        var dbCursor = 0
        for (i in beats.indices) {
            val bt = beats[i]
            while (dbCursor < validCount && sortedDb[dbCursor] < bt - tol) {
                dbCursor++
            }
            if (dbCursor < validCount && abs(sortedDb[dbCursor] - bt) <= tol) {
                matched.add(i)
                dbCursor++
            }
        }
        return matched.toIntArray()
    }

    /**
     * Computes a ~3.0 s centered local energy envelope from [oSmooth] in O(n) via prefix sums
     * together with the 60th-percentile threshold isolating the top-energy 40% (chorus/drop).
     */
    private fun computeLocalEnergyAndTop40Threshold(oSmooth: FloatArray): Pair<FloatArray, Float>? {
        val n = oSmooth.size
        if (n < 16) return null
        val halfWin = min(150, n / 4).coerceAtLeast(1)
        val prefix = DoubleArray(n + 1)
        for (i in 0 until n) {
            val v = oSmooth[i]
            prefix[i + 1] = prefix[i] + if (v.isFinite() && v > 0f) v.toDouble() else 0.0
        }
        val localEnergy = FloatArray(n)
        var maxE = 0f
        for (i in 0 until n) {
            val lo = max(0, i - halfWin)
            val hi = min(n, i + halfWin + 1)
            val e = ((prefix[hi] - prefix[lo]) / (hi - lo)).toFloat()
            localEnergy[i] = e
            if (e > maxE) maxE = e
        }
        if (maxE <= 1e-6f) return null

        val bins = 512
        val hist = IntArray(bins)
        val invMax = (bins - 1) / maxE
        for (e in localEnergy) {
            val idx = (e * invMax).toInt().coerceIn(0, bins - 1)
            hist[idx]++
        }
        val targetRank = ((n * 0.60f).toInt() + 1).coerceIn(1, n)
        var cum = 0
        var p60 = 0f
        for (b in 0 until bins) {
            cum += hist[b]
            if (cum >= targetRank) {
                p60 = (b.toFloat() / invMax) * 0.999f
                break
            }
        }
        return localEnergy to p60
    }

    private fun dspPrefersHalfPeriod(
        oSmooth: FloatArray,
        fastBpm: Float,
        topEnergy: Pair<FloatArray, Float>? = null,
    ): Boolean {
        if (!fastBpm.isFinite() || fastBpm <= 0f) return false
        val fastCenter = (60f * HOP_HZ / fastBpm).roundToInt()
        val halfCenter = (120f * HOP_HZ / fastBpm).roundToInt()
        val maxLag = halfCenter + 2
        if (fastCenter < 2 || oSmooth.size < maxLag * 2 + 16) return false

        // Analyze up to 180 s centered on the track so 20-minute tracks stay fast
        val maxWin = 180 * HOP_HZ
        val start = if (oSmooth.size > maxWin) (oSmooth.size - maxWin) / 2 else 0
        val end = min(oSmooth.size, start + maxWin)
        val len = end - start

        val localEnergy = topEnergy?.first?.takeIf { it.size == oSmooth.size }
        val energyThreshold = topEnergy?.second ?: 0f

        val mean: Float
        val variance: Double
        if (localEnergy != null) {
            var sum = 0.0
            var wSum = 0.0
            var count = 0
            for (i in start until end) {
                val w = localEnergy[i]
                if (w >= energyThreshold && w > 1e-6f) {
                    val wd = w.toDouble()
                    sum += wd * oSmooth[i]
                    wSum += wd
                    count++
                }
            }
            if (count < maxLag + 16 || wSum <= 1e-6) return false
            mean = (sum / wSum).toFloat()
            var varSum = 0.0
            for (i in start until end) {
                val w = localEnergy[i]
                if (w >= energyThreshold && w > 1e-6f) {
                    val d = oSmooth[i] - mean
                    varSum += w.toDouble() * d * d
                }
            }
            variance = varSum / wSum
        } else {
            var sum = 0.0
            for (i in start until end) sum += oSmooth[i]
            mean = (sum / len).toFloat()
            var varSum = 0.0
            for (i in start until end) {
                val d = oSmooth[i] - mean
                varSum += d * d
            }
            variance = varSum / len
        }
        if (variance <= 1e-6) return false

        var bestFast = -1.0
        val fLo = max(1, fastCenter - 1)
        val fHi = min(len - 2, fastCenter + 1)
        for (lag in fLo..fHi) {
            val r = if (localEnergy != null) {
                weightedNormalizedLagAcf(oSmooth, localEnergy, energyThreshold, start, end, mean, variance, lag)
            } else {
                normalizedLagAcf(oSmooth, start, end, mean, variance, lag)
            }
            if (r > bestFast) bestFast = r
        }

        var bestHalf = -1.0
        val hLo = max(fHi + 1, halfCenter - 2)
        val hHi = min(len - 2, halfCenter + 2)
        for (lag in hLo..hHi) {
            val r = if (localEnergy != null) {
                weightedNormalizedLagAcf(oSmooth, localEnergy, energyThreshold, start, end, mean, variance, lag)
            } else {
                normalizedLagAcf(oSmooth, start, end, mean, variance, lag)
            }
            if (r > bestHalf) bestHalf = r
        }

        return bestHalf > 0.12 && bestHalf >= bestFast.coerceAtLeast(0.0) * ML_PARITY_HALVE_RATIO.toDouble()
    }

    private fun weightedNormalizedLagAcf(
        signal: FloatArray,
        localEnergy: FloatArray,
        energyThreshold: Float,
        start: Int,
        end: Int,
        mean: Float,
        variance: Double,
        lag: Int,
    ): Double {
        if (end - start - lag <= 0 || variance <= 1e-6) return 0.0
        var s = 0.0
        var wSum = 0.0
        var pairCount = 0
        val limit = end - lag
        for (i in start until limit) {
            val w0 = localEnergy[i]
            val w1 = localEnergy[i + lag]
            if (w0 >= energyThreshold && w1 >= energyThreshold && w0 > 1e-6f) {
                val w = w0.toDouble()
                s += w * (signal[i] - mean) * (signal[i + lag] - mean)
                wSum += w
                pairCount++
            }
        }
        return if (pairCount >= 64 && wSum > 1e-6) (s / wSum) / variance else 0.0
    }

    private fun normalizedLagAcf(
        signal: FloatArray,
        start: Int,
        end: Int,
        mean: Float,
        variance: Double,
        lag: Int,
    ): Double {
        val count = end - start - lag
        if (count <= 0) return 0.0
        var s = 0.0
        val limit = end - lag
        for (i in start until limit) {
            s += (signal[i] - mean) * (signal[i + lag] - mean)
        }
        return (s / count) / variance
    }

    private fun interpolateMissingBeatGaps(
        beats: FloatArray,
        fallbackIbi: Float,
        oSmooth: FloatArray,
        maxRaw: Float,
        maxSmooth: Float,
        beatProb50: FloatArray = FloatArray(0),
    ): FloatArray {
        val n = beats.size
        if (n < 2 || fallbackIbi <= 0f) return beats
        val out = ArrayList<Float>(n + n / 4)
        val scratch = FloatArray(6)

        for (i in 0 until n - 1) {
            val b0 = beats[i]
            val b1 = beats[i + 1]
            out.add(b0)

            val gap = b1 - b0
            val localIbi = computeLocalIbi(beats, i, fallbackIbi, scratch)
            if (localIbi <= 0f || gap < ML_GAP_INTERP_MIN_RATIO * localIbi || gap > ML_GAP_INTERP_MAX_RATIO * localIbi) {
                continue
            }
            val k = (gap / localIbi).roundToInt().coerceAtLeast(2)
            val step = gap / k
            if (step < ML_GAP_STEP_MIN_RATIO * localIbi || step > ML_GAP_STEP_MAX_RATIO * localIbi || step < MIN_BEAT_GAP_SEC) {
                continue
            }

            var lastInserted = b0
            for (m in 1 until k) {
                val est = b0 + m * step
                val minAllowed = lastInserted + MIN_BEAT_GAP_SEC
                val maxAllowed = b1 - (k - m) * MIN_BEAT_GAP_SEC
                val placed = nudgeToOnsetPeak(est, oSmooth, maxRaw, maxSmooth, minAllowed, maxAllowed, beatProb50)
                out.add(placed)
                lastInserted = placed
            }
        }
        out.add(beats[n - 1])
        return out.toFloatArray()
    }

    private fun extendLeadingAndTrailingEdges(
        beats: FloatArray,
        fallbackIbi: Float,
        durationSec: Float,
        oSmooth: FloatArray,
        maxRaw: Float,
        maxSmooth: Float,
    ): FloatArray {
        if (beats.isEmpty() || fallbackIbi <= 0f) return beats
        val headIbi = edgeMedianIbi(beats, isHead = true, fallbackIbi = fallbackIbi)
        val tailIbi = edgeMedianIbi(beats, isHead = false, fallbackIbi = fallbackIbi)

        val first = beats[0]
        var leading = ArrayList<Float>(0)
        if (first > ML_EDGE_GAP_RATIO * headIbi) {
            val endCheckFrame = ((first - 0.5f * headIbi) * HOP_HZ).roundToInt()
            if (hasActivityInRange(oSmooth, maxRaw, maxSmooth, 0, endCheckFrame)) {
                leading = ArrayList((first / headIbi).toInt() + 1)
                var m = 1
                while (true) {
                    val cand = first - m * headIbi
                    if (cand < 0f) break
                    leading.add(cand)
                    m++
                }
            }
        }

        val last = beats[beats.size - 1]
        var trailing = ArrayList<Float>(0)
        if (durationSec - last > ML_EDGE_GAP_RATIO * tailIbi) {
            val startCheckFrame = ((last + 0.5f * tailIbi) * HOP_HZ).roundToInt()
            if (hasActivityInRange(oSmooth, maxRaw, maxSmooth, startCheckFrame, oSmooth.size)) {
                trailing = ArrayList(((durationSec - last) / tailIbi).toInt() + 1)
                var m = 1
                while (true) {
                    val cand = last + m * tailIbi
                    if (cand > durationSec) break
                    trailing.add(cand)
                    m++
                }
            }
        }

        if (leading.isEmpty() && trailing.isEmpty()) return beats

        val out = FloatArray(leading.size + beats.size + trailing.size)
        var w = 0
        for (i in leading.size - 1 downTo 0) out[w++] = leading[i]
        beats.copyInto(out, w)
        w += beats.size
        for (i in 0 until trailing.size) out[w++] = trailing[i]
        return out
    }

    private fun edgeMedianIbi(beats: FloatArray, isHead: Boolean, fallbackIbi: Float): Float {
        val maxSamples = min(5, beats.size - 1)
        if (maxSamples <= 0) return fallbackIbi
        val scratch = FloatArray(maxSamples)
        var count = 0
        val start = if (isHead) 0 else beats.size - 1 - maxSamples
        val end = if (isHead) maxSamples else beats.size - 1
        for (i in start until end) {
            val g = beats[i + 1] - beats[i]
            if (g in ML_VALID_IBI_MIN_SEC..ML_VALID_IBI_MAX_SEC) {
                scratch[count++] = g
            }
        }
        if (count == 0) return fallbackIbi
        for (i in 1 until count) {
            val key = scratch[i]
            var j = i - 1
            while (j >= 0 && scratch[j] > key) {
                scratch[j + 1] = scratch[j]
                j--
            }
            scratch[j + 1] = key
        }
        return scratch[count / 2]
    }

    private fun hasActivityInRange(
        oSmooth: FloatArray,
        maxRaw: Float,
        maxSmooth: Float,
        fromFrame: Int,
        toFrameExclusive: Int,
    ): Boolean {
        if (maxRaw < 1e-5f || maxSmooth <= 1e-5f || oSmooth.isEmpty()) return false
        val lo = fromFrame.coerceIn(0, oSmooth.size)
        val hi = toFrameExclusive.coerceIn(lo, oSmooth.size)
        if (hi <= lo) return false
        val threshold = 0.15f * maxSmooth
        for (f in lo until hi) {
            if (oSmooth[f] >= threshold) return true
        }
        return false
    }

    private fun computeLocalIbi(
        beats: FloatArray,
        intervalIdx: Int,
        fallbackIbi: Float,
        scratch: FloatArray,
    ): Float {
        val lastInterval = beats.size - 2
        var count = 0
        val lo = max(0, intervalIdx - 3)
        val hi = min(lastInterval, intervalIdx + 3)
        for (idx in lo..hi) {
            if (idx == intervalIdx) continue
            val g = beats[idx + 1] - beats[idx]
            if (g in ML_VALID_IBI_MIN_SEC..ML_VALID_IBI_MAX_SEC && count < scratch.size) {
                scratch[count++] = g
            }
        }
        if (count == 0) {
            val self = beats[intervalIdx + 1] - beats[intervalIdx]
            return if (self in ML_VALID_IBI_MIN_SEC..ML_VALID_IBI_MAX_SEC) self else fallbackIbi
        }
        for (i in 1 until count) {
            val key = scratch[i]
            var j = i - 1
            while (j >= 0 && scratch[j] > key) {
                scratch[j + 1] = scratch[j]
                j--
            }
            scratch[j + 1] = key
        }
        return scratch[count / 2]
    }

    private fun localOnsetStrength(oSmooth: FloatArray, timeSec: Float): Float {
        if (oSmooth.isEmpty()) return 0f
        val center = (timeSec * HOP_HZ).roundToInt().coerceIn(0, oSmooth.size - 1)
        val lo = max(0, center - 1)
        val hi = min(oSmooth.size - 1, center + 1)
        var best = 0f
        for (f in lo..hi) {
            val v = oSmooth[f]
            if (v > best) best = v
        }
        return best
    }

    private fun nudgeToOnsetPeak(
        estSec: Float,
        oSmooth: FloatArray,
        maxRaw: Float,
        maxSmooth: Float,
        minAllowed: Float,
        maxAllowed: Float,
        beatProb50: FloatArray = FloatArray(0),
    ): Float {
        // When continuous Keyfall-Net beat probabilities are available, prefer a soft local ML peak (>= 0.25)
        if (beatProb50.size >= 3) {
            val c50 = (estSec * 50f).roundToInt().coerceIn(0, beatProb50.lastIndex)
            val lo50 = max(0, c50 - 3)
            val hi50 = min(beatProb50.lastIndex, c50 + 3)
            var bestP = 0.25f
            var bestF50 = -1
            for (f in lo50..hi50) {
                val p = beatProb50[f]
                if (!p.isFinite() || p < bestP) continue
                val pL = if (f > 0) beatProb50[f - 1] else 0f
                val pR = if (f + 1 < beatProb50.size) beatProb50[f + 1] else 0f
                if (p >= pL && p >= pR && (p > pL || p > pR)) {
                    bestP = p
                    bestF50 = f
                }
            }
            if (bestF50 >= 0) {
                var ref50 = bestF50.toFloat()
                if (bestF50 in 1 until beatProb50.lastIndex) {
                    val yL = beatProb50[bestF50 - 1]
                    val yC = beatProb50[bestF50]
                    val yR = beatProb50[bestF50 + 1]
                    val denom = yL - 2f * yC + yR
                    if (abs(denom) > 1e-6f) {
                        ref50 = bestF50 + (0.5f * (yL - yR) / denom).coerceIn(-0.45f, 0.45f)
                    }
                }
                val rawMl = ref50 * 0.02f
                val clamped = estSec + (rawMl - estSec).coerceIn(-ML_NUDGE_MAX_SEC, ML_NUDGE_MAX_SEC)
                if (minAllowed <= maxAllowed) return clamped.coerceIn(minAllowed, maxAllowed)
            }
        }
        if (maxRaw < 1e-5f || maxSmooth <= 1e-5f || oSmooth.isEmpty()) return estSec
        val center = (estSec * HOP_HZ).roundToInt().coerceIn(0, oSmooth.size - 1)
        val lo = max(0, center - 2)
        val hi = min(oSmooth.size - 1, center + 2)
        val threshold = 0.25f * maxSmooth

        var bestFrame = -1
        var bestVal = threshold
        for (f in lo..hi) {
            val v = oSmooth[f]
            val isBetter = if (bestFrame < 0) v >= threshold else v > bestVal
            if (!isBetter) continue
            val yL = if (f > 0) oSmooth[f - 1] else 0f
            val yR = if (f + 1 < oSmooth.size) oSmooth[f + 1] else 0f
            if (v >= yL && v >= yR && (v > yL || v > yR)) {
                bestVal = v
                bestFrame = f
            }
        }
        if (bestFrame < 0) return estSec

        var refinedFrame = bestFrame.toFloat()
        if (bestFrame in 1 until oSmooth.size - 1) {
            val yL = oSmooth[bestFrame - 1]
            val yC = oSmooth[bestFrame]
            val yR = oSmooth[bestFrame + 1]
            val denom = yL - 2f * yC + yR
            if (abs(denom) > 1e-6f) {
                val delta = (0.5f * (yL - yR) / denom).coerceIn(-0.45f, 0.45f)
                refinedFrame = bestFrame + delta
            }
        }

        val rawNudged = refinedFrame * DT_SEC
        val clamped = estSec + (rawNudged - estSec).coerceIn(-ML_NUDGE_MAX_SEC, ML_NUDGE_MAX_SEC)
        return if (minAllowed <= maxAllowed) clamped.coerceIn(minAllowed, maxAllowed) else estSec
    }

    // -------------------------------------------------------------------------
    // Stage 5: Piecewise-Linear OLS Regularizer Helpers
    // -------------------------------------------------------------------------

    private fun sanitizeBounds(raw: FloatArray, maxBeatTime: Float): FloatArray {
        if (raw.isEmpty()) return raw
        val copy = raw.copyOf()
        copy.sort()
        val out = FloatArray(copy.size)
        var count = 0
        for (b in copy) {
            if (!b.isFinite() || b <= 0f || b >= maxBeatTime) continue
            if (count > 0 && b - out[count - 1] < MIN_BEAT_GAP_SEC) continue
            out[count++] = b
        }
        return out.copyOf(count)
    }

    private fun regularizeSegment(
        clean: FloatArray,
        from: Int,
        to: Int,
        maxTime: Float,
        outTimes: ArrayList<Float>,
        outBpms: ArrayList<Float>,
    ) {
        val m = to - from
        if (m == 1) {
            outTimes.add(clean[from])
            outBpms.add(DEFAULT_BPM)
            return
        }
        if (m < 4) {
            appendFlexibleSpline(clean, from, to, outTimes, outBpms)
            return
        }

        // Compute median inter-beat interval to handle isolated missed beats cleanly
        val medianDt = medianGap(clean, from, to).toDouble().coerceAtLeast(0.15)
        val kIdx = IntArray(m)
        kIdx[0] = 0
        for (i in 1 until m) {
            val dt = (clean[from + i] - clean[from + i - 1]).toDouble()
            val step = (dt / medianDt).roundToInt().coerceIn(1, 4)
            kIdx[i] = kIdx[i - 1] + step
        }

        // Double-precision OLS fit: t_k = a + b * k
        var sumK = 0.0
        var sumT = 0.0
        for (i in 0 until m) {
            sumK += kIdx[i]
            sumT += clean[from + i]
        }
        val meanK = sumK / m
        val meanT = sumT / m

        var varK = 0.0
        var covKT = 0.0
        for (i in 0 until m) {
            val dk = kIdx[i] - meanK
            val dt = clean[from + i] - meanT
            varK += dk * dk
            covKT += dk * dt
        }

        if (varK <= 1e-9 || covKT <= 1e-9) {
            appendFlexibleSpline(clean, from, to, outTimes, outBpms)
            return
        }

        val bFit = covKT / varK
        val aFit = meanT - bFit * meanK
        val bpmFit = 60.0 / bFit

        if (!bpmFit.isFinite() || bpmFit !in 30.0..300.0) {
            appendFlexibleSpline(clean, from, to, outTimes, outBpms)
            return
        }

        var inliers = 0
        var inlierSumK = 0.0
        var inlierSumT = 0.0
        for (i in 0 until m) {
            val tObs = clean[from + i].toDouble()
            val tPred = aFit + bFit * kIdx[i]
            if (abs(tObs - tPred) <= REGULARIZE_INLIER_TOL_SEC) {
                inliers++
                inlierSumK += kIdx[i]
                inlierSumT += tObs
            }
        }

        if (inliers.toFloat() / m >= REGULARIZE_MIN_INLIER_RATIO) {
            val nearestInt = bpmFit.roundToInt()
            val finalBpm: Double
            val finalB: Double
            val finalA: Double
            if (abs(bpmFit - nearestInt) < REGULARIZE_INT_BPM_TOL) {
                finalBpm = nearestInt.toDouble()
                finalB = 60.0 / finalBpm
                // Re-center intercept on inlier centroid so integer BPM rounding minimizes max phase error
                finalA = (inlierSumT / inliers) - finalB * (inlierSumK / inliers)
            } else {
                finalBpm = bpmFit
                finalB = bFit
                finalA = aFit
            }

            val bpmFloat = finalBpm.toFloat()
            val firstK = kIdx[0]
            val lastK = kIdx[m - 1]
            for (k in firstK..lastK) {
                val rawT = (finalA + finalB * k).toFloat()
                if (rawT < -0.025f || rawT > maxTime) continue
                val t = rawT.coerceAtLeast(0f)
                outTimes.add(t)
                outBpms.add(bpmFloat)
            }
        } else {
            appendFlexibleSpline(clean, from, to, outTimes, outBpms)
        }
    }

    private fun appendFlexibleSpline(
        clean: FloatArray,
        from: Int,
        to: Int,
        outTimes: ArrayList<Float>,
        outBpms: ArrayList<Float>,
    ) {
        val last = to - 1
        for (i in from..last) {
            val t = clean[i]
            val localDt = when {
                from == last -> 60f / DEFAULT_BPM
                i == from -> clean[i + 1] - t
                i == last -> t - clean[i - 1]
                else -> 0.5f * (clean[i + 1] - clean[i - 1])
            }
            val bpm = if (localDt > 1e-4f) (60f / localDt).coerceIn(30f, 300f) else DEFAULT_BPM
            outTimes.add(t)
            outBpms.add(bpm)
        }
    }

    private fun buildFallbackGrid(durationSec: Float, bpm: Float): List<BeatGridPoint> {
        val safeBpm = bpm.coerceIn(MIN_BPM, MAX_BPM)
        val period = 60f / safeBpm
        val count = ((durationSec / period).toInt() + 1).coerceAtLeast(1)
        val out = ArrayList<BeatGridPoint>(count)
        for (i in 0 until count) {
            val t = i * period
            if (t > durationSec) break
            out.add(BeatGridPoint(t, i, i % 4 == 0, safeBpm))
        }
        return out
    }

    // -------------------------------------------------------------------------
    // Stage 6: Beat-Synchronous Chroma, Meter (4/4, 3/4, 6/8), and Downbeats
    // -------------------------------------------------------------------------

    private fun computeBeatSynchronousChroma(
        features: MirDspFrameFeatures,
        beats: List<BeatGridPoint>,
        frameCount: Int,
    ): FloatArray {
        val beatCount = beats.size
        if (beatCount == 0 || frameCount <= 0) return FloatArray(0)
        val out = FloatArray(beatCount * 12)
        val chroma = features.chroma12
        if (chroma.size < 12) return out
        val maxChromaFrames = min(frameCount, chroma.size / 12)
        val harm = features.harmonicEnergy

        val medianFrames = if (beatCount >= 2) {
            ((beats[1].timeSec - beats[0].timeSec) * HOP_HZ).roundToInt().coerceIn(20, 120)
        } else {
            50
        }

        for (i in 0 until beatCount) {
            val fStart = (beats[i].timeSec * HOP_HZ).roundToInt().coerceIn(0, maxChromaFrames - 1)
            val fEnd = if (i + 1 < beatCount) {
                (beats[i + 1].timeSec * HOP_HZ).roundToInt().coerceIn(fStart + 1, maxChromaFrames)
            } else {
                min(maxChromaFrames, fStart + medianFrames)
            }
            val dstBase = i * 12
            for (f in fStart until fEnd) {
                val w = if (f < harm.size && harm[f].isFinite() && harm[f] > 0f) {
                    harm[f] + 0.10f
                } else {
                    0.10f
                }
                val srcBase = f * 12
                for (c in 0 until 12) {
                    val v = chroma[srcBase + c]
                    if (v.isFinite() && v > 0f) {
                        out[dstBase + c] += w * v
                    }
                }
            }
            // L2-normalize each beat's 12-D chroma vector
            var sq = 0f
            for (c in 0 until 12) {
                val v = out[dstBase + c]
                sq += v * v
            }
            if (sq > 1e-10f) {
                val invNorm = 1f / sqrt(sq)
                for (c in 0 until 12) {
                    out[dstBase + c] *= invNorm
                }
            }
        }
        return out
    }

    private fun estimateMeterAndDownbeats(
        beats: List<BeatGridPoint>,
        beatChroma: FloatArray,
        features: MirDspFrameFeatures,
        frameCount: Int,
    ): Pair<List<BeatGridPoint>, TimeSignature> {
        val beatCount = beats.size
        if (beatCount < 6) {
            val updated = beats.mapIndexed { idx, bp -> bp.copy(beatIndex = idx, isDownbeat = idx % 4 == 0) }
            return updated to TimeSignature.FOUR_FOUR
        }

        // (a) Harmonic change novelty between consecutive beat chroma vectors (cosine distance)
        val hc = FloatArray(beatCount)
        for (i in 1 until beatCount) {
            val aBase = (i - 1) * 12
            val bBase = i * 12
            var dot = 0f
            var normASq = 0f
            var normBSq = 0f
            for (c in 0 until 12) {
                val av = beatChroma[aBase + c]
                val bv = beatChroma[bBase + c]
                dot += av * bv
                normASq += av * av
                normBSq += bv * bv
            }
            if (normASq > 1e-6f && normBSq > 1e-6f) {
                hc[i] = (1f - (dot / sqrt(normASq * normBSq))).coerceIn(0f, 2f)
            }
        }

        // (b) Kick / bass accent strength at each beat frame (+-40 ms window)
        val kick = features.onsetKick
        val bass = features.visBass
        val acc = FloatArray(beatCount)
        for (i in 0 until beatCount) {
            val bf = (beats[i].timeSec * HOP_HZ).roundToInt().coerceIn(0, frameCount - 1)
            val lo = max(0, bf - 4)
            val hi = min(frameCount - 1, bf + 4)
            var peakKick = 0f
            for (f in lo..hi) {
                if (f < kick.size && kick[f].isFinite() && kick[f] > peakKick) {
                    peakKick = kick[f]
                }
            }
            var bassMean = 0f
            var bassCount = 0
            val bEnd = min(frameCount, bf + 12)
            for (f in bf until bEnd) {
                if (f < bass.size && bass[f].isFinite()) {
                    bassMean += max(0f, bass[f])
                    bassCount++
                }
            }
            val bVal = if (bassCount > 0) bassMean / bassCount else 0f
            acc[i] = peakKick + 0.15f * bVal
        }

        // Compare bar lengths 3 vs 4 using bias-free Adjusted R^2 of phase means
        val hcR2_3 = adjustedPhaseR2(hc, 3)
        val hcR2_4 = adjustedPhaseR2(hc, 4)
        val accR2_3 = adjustedPhaseR2(acc, 3)
        val accR2_4 = adjustedPhaseR2(acc, 4)

        val score3 = 0.48f * hcR2_3 + 0.52f * accR2_3
        val score4 = 0.48f * hcR2_4 + 0.52f * accR2_4 + 0.08f // gentle 4/4 prior on ambiguous steady tracks

        // (c) Intra-beat energy ratio at 1/2 (duple) vs 1/3 & 2/3 (triple) to separate 3/4 vs 6/8
        val (dupleEnergy, tripleEnergy) = measureIntraBeatSubdivisionEnergy(beats, features, frameCount)
        val isTripleFeel = tripleEnergy > dupleEnergy * 1.15f && tripleEnergy > 0.005f

        val timeSignature = when {
            score3 > score4 && isTripleFeel -> TimeSignature.SIX_EIGHT
            score3 > score4 -> TimeSignature.THREE_FOUR
            score4 - score3 < 0.08f && tripleEnergy > dupleEnergy * 1.40f && tripleEnergy > 0.005f -> {
                TimeSignature.SIX_EIGHT
            }
            else -> TimeSignature.FOUR_FOUR
        }

        val barBeats = if (timeSignature == TimeSignature.FOUR_FOUR) 4 else 3
        val accPhase = phaseMeans(acc, barBeats)
        val hcPhase = phaseMeans(hc, barBeats)
        normalizePhaseByMax(accPhase)
        normalizePhaseByMax(hcPhase)

        var bestPhase = 0
        var bestPhaseScore = Float.NEGATIVE_INFINITY
        for (p in 0 until barBeats) {
            val s = 0.50f * accPhase[p] + 0.50f * hcPhase[p]
            if (s > bestPhaseScore) {
                bestPhaseScore = s
                bestPhase = p
            }
        }

        val updated = ArrayList<BeatGridPoint>(beatCount)
        for (i in 0 until beatCount) {
            val bp = beats[i]
            updated.add(
                BeatGridPoint(
                    timeSec = bp.timeSec,
                    beatIndex = i,
                    isDownbeat = (i % barBeats == bestPhase),
                    localBpm = bp.localBpm,
                ),
            )
        }
        return updated to timeSignature
    }

    private fun applyMlDownbeatsAndMeter(
        beats: List<BeatGridPoint>,
        downbeatTimesSec: FloatArray,
        features: MirDspFrameFeatures,
        frameCount: Int,
    ): Pair<List<BeatGridPoint>, TimeSignature> {
        val sortedDb = downbeatTimesSec.filter { it.isFinite() && it >= 0f }.sorted()
        val isDb = BooleanArray(beats.size)
        var dbCursor = 0
        val dbBeatIndices = ArrayList<Int>(sortedDb.size)

        for (i in beats.indices) {
            val bt = beats[i].timeSec
            val tol = (0.18f * (60f / beats[i].localBpm.coerceIn(30f, 300f))).coerceAtMost(0.12f)
            while (dbCursor < sortedDb.size && sortedDb[dbCursor] < bt - tol) {
                dbCursor++
            }
            if (dbCursor < sortedDb.size && abs(sortedDb[dbCursor] - bt) <= tol) {
                isDb[i] = true
                dbBeatIndices.add(i)
                dbCursor++
            }
        }

        val timeSignature = if (dbBeatIndices.size >= 2) {
            val counts = IntArray(dbBeatIndices.size - 1)
            for (k in counts.indices) {
                counts[k] = dbBeatIndices[k + 1] - dbBeatIndices[k]
            }
            counts.sort()
            val medianBarBeats = counts[counts.size / 2]
            when (medianBarBeats) {
                3 -> {
                    val (duple, triple) = measureIntraBeatSubdivisionEnergy(beats, features, frameCount)
                    if (triple > duple * 1.15f && triple > 0.005f) {
                        TimeSignature.SIX_EIGHT
                    } else {
                        TimeSignature.THREE_FOUR
                    }
                }
                6 -> TimeSignature.SIX_EIGHT
                else -> TimeSignature.FOUR_FOUR
            }
        } else {
            return estimateMeterAndDownbeats(
                beats,
                computeBeatSynchronousChroma(features, beats, frameCount),
                features,
                frameCount,
            )
        }

        val updated = ArrayList<BeatGridPoint>(beats.size)
        for (i in beats.indices) {
            val bp = beats[i]
            updated.add(BeatGridPoint(bp.timeSec, i, isDb[i], bp.localBpm))
        }
        return updated to timeSignature
    }

    /**
     * Variance-explained Adjusted R^2 of grouping [values] modulo [barLen].
     * Scale-invariant, unbiased between B=3 and B=4, 0 on flat/random signals, ~1 on true meter.
     */
    private fun adjustedPhaseR2(values: FloatArray, barLen: Int): Float {
        val n = values.size
        if (n <= barLen + 1) return 0f
        var mean = 0.0
        for (v in values) mean += v
        mean /= n

        var totalVar = 0.0
        val phaseSum = DoubleArray(barLen)
        val phaseCount = IntArray(barLen)
        for (i in 0 until n) {
            val v = values[i].toDouble()
            val d = v - mean
            totalVar += d * d
            val p = i % barLen
            phaseSum[p] += v
            phaseCount[p]++
        }
        if (totalVar <= 1e-10) return 0f

        var betweenVar = 0.0
        for (p in 0 until barLen) {
            if (phaseCount[p] > 0) {
                val pMean = phaseSum[p] / phaseCount[p]
                val d = pMean - mean
                betweenVar += phaseCount[p] * d * d
            }
        }
        val r2 = (betweenVar / totalVar).coerceIn(0.0, 1.0)
        val chanceBias = (barLen - 1.0) / (n - 1.0)
        return ((r2 - chanceBias) / (1.0 - chanceBias)).toFloat().coerceIn(0f, 1f)
    }

    private fun phaseMeans(values: FloatArray, barLen: Int): FloatArray {
        val sum = FloatArray(barLen)
        val cnt = IntArray(barLen)
        for (i in values.indices) {
            val p = i % barLen
            sum[p] += values[i]
            cnt[p]++
        }
        for (p in 0 until barLen) {
            sum[p] = if (cnt[p] > 0) sum[p] / cnt[p] else 0f
        }
        return sum
    }

    private fun normalizePhaseByMax(phase: FloatArray) {
        var m = 0f
        for (v in phase) if (v > m) m = v
        if (m > 1e-6f) {
            val inv = 1f / m
            for (i in phase.indices) phase[i] *= inv
        }
    }

    private fun measureIntraBeatSubdivisionEnergy(
        beats: List<BeatGridPoint>,
        features: MirDspFrameFeatures,
        frameCount: Int,
    ): Pair<Float, Float> {
        val kick = features.onsetKick
        val snare = features.onsetSnare
        val hat = features.onsetHat
        val mel = features.onsetMelody
        var dupleSum = 0f
        var dupleCnt = 0
        var tripleSum = 0f
        var tripleCnt = 0

        for (i in 0 until beats.size - 1) {
            val t0 = beats[i].timeSec
            val t1 = beats[i + 1].timeSec
            val dt = t1 - t0
            if (dt < 0.25f || dt > 1.25f) continue
            val f0 = (t0 * HOP_HZ).roundToInt().coerceIn(0, frameCount - 1)
            val f1 = (t1 * HOP_HZ).roundToInt().coerceIn(f0 + 1, frameCount)
            val invSpan = 1f / (f1 - f0)
            for (f in f0 until f1) {
                val p = (f - f0) * invSpan
                val e = 0.35f * safeAt(kick, f) + 0.25f * safeAt(snare, f) +
                    0.20f * safeAt(mel, f) + 0.20f * safeAt(hat, f)
                if (p in 0.43f..0.57f) {
                    dupleSum += e
                    dupleCnt++
                } else if (p in 0.26f..0.40f || p in 0.60f..0.74f) {
                    tripleSum += e
                    tripleCnt++
                }
            }
        }
        val dupleMean = if (dupleCnt > 0) dupleSum / dupleCnt else 0f
        val tripleMean = if (tripleCnt > 0) tripleSum / tripleCnt else 0f
        return dupleMean to tripleMean
    }

    // -------------------------------------------------------------------------
    // Stage 7: Global Swing Estimation & Helpers
    // -------------------------------------------------------------------------

    private fun estimateGlobalSwingAlpha(
        rawCombined: FloatArray,
        maxRaw: Float,
        beats: List<BeatGridPoint>,
    ): Float {
        if (maxRaw < 1e-5f || beats.size < 8) return 0.5f

        // Extract sharp sub-frame onset peaks from raw combined envelope
        val threshold = maxRaw * 0.16f
        val peakTimes = ArrayList<Float>(rawCombined.size / 16)
        val peakWeights = ArrayList<Float>(rawCombined.size / 16)
        var lastPeakFrame = -4
        for (f in 1 until rawCombined.size - 1) {
            val v = rawCombined[f]
            if (v < threshold || f - lastPeakFrame < 4) continue
            val yL = rawCombined[f - 1]
            val yR = rawCombined[f + 1]
            if (v >= yL && v >= yR && (v > yL || v > yR)) {
                val denom = yL - 2f * v + yR
                val delta = if (abs(denom) > 1e-6f) (0.5f * (yL - yR) / denom).coerceIn(-0.45f, 0.45f) else 0f
                peakTimes.add((f + delta) * DT_SEC)
                peakWeights.add(v)
                lastPeakFrame = f
            }
        }

        if (peakTimes.size < MIN_PHRASE_ONSETS) return 0.5f
        val timesArr = peakTimes.toFloatArray()
        val weightsArr = peakWeights.toFloatArray()

        // Vote over 16-beat phrases so mixed songs resolve cleanly
        val phraseBeats = 16
        var activePhrases = 0
        var swingPhrases = 0
        var swingAlphaSum = 0f

        var startBeat = 0
        while (startBeat + 4 < beats.size) {
            val endBeat = min(beats.size - 1, startBeat + phraseBeats)
            val est = estimatePhraseSubdivision(
                onsetTimesSec = timesArr,
                beats = beats,
                phraseStartSec = beats[startBeat].timeSec,
                phraseEndSec = beats[endBeat].timeSec,
                onsetWeights = weightsArr,
            )
            activePhrases++
            if (est.model == GridSubdivisionModel.SWING) {
                swingPhrases++
                swingAlphaSum += est.swingAlpha
            }
            startBeat += phraseBeats
        }

        return if (activePhrases > 0 && swingPhrases.toFloat() / activePhrases >= 0.35f) {
            (swingAlphaSum / swingPhrases).coerceIn(0.55f, 0.72f)
        } else {
            0.5f
        }
    }

    private fun computePrimaryBpm(beats: List<BeatGridPoint>): Float {
        if (beats.isEmpty()) return DEFAULT_BPM
        val bpms = FloatArray(beats.size) { beats[it].localBpm }
        bpms.sort()
        return bpms[bpms.size / 2].coerceIn(30f, 300f)
    }

    private fun circularDist(a: Float, b: Float): Float {
        val d = abs(a - b)
        return if (d > 0.5f) 1f - d else d
    }

    private fun lowerBoundBeat(beats: List<BeatGridPoint>, timeSec: Float): Int {
        var lo = 0
        var hi = beats.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (beats[mid].timeSec < timeSec) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun medianGap(arr: FloatArray, from: Int, to: Int): Float {
        val count = (to - from - 1).coerceAtLeast(1)
        val gaps = FloatArray(count)
        for (i in 0 until count) {
            gaps[i] = arr[from + i + 1] - arr[from + i]
        }
        gaps.sort()
        return gaps[count / 2]
    }

    private fun medianOfDiffs(arr: List<Float>, from: Int, toInclusive: Int): Float {
        val count = (toInclusive - from).coerceAtLeast(1)
        val gaps = FloatArray(count)
        for (i in 0 until count) {
            gaps[i] = arr[from + i + 1] - arr[from + i]
        }
        gaps.sort()
        return gaps[count / 2]
    }

    private fun safeAt(arr: FloatArray, idx: Int): Float {
        return if (idx in arr.indices && arr[idx].isFinite() && arr[idx] > 0f) arr[idx] else 0f
    }
}
