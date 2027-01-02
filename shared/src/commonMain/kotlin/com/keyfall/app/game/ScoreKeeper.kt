package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.data.TrackRank
import kotlin.math.abs
import kotlin.math.roundToInt

enum class HitJudgment {
    PERFECT,
    GREAT,
    GOOD,
    MISS,
}

/**
 * Owns gameplay scoring, combo, multiplier, Fever status, hit accuracy, and rank calculation.
 */
class ScoreKeeper {
    companion object {
        const val FEVER_THRESHOLD = 25
        const val MAX_RECORDED_HIT_OFFSETS = 600
        const val PERFECT_THRESHOLD_MS = 45f
        const val PERFECT_THRESHOLD_MS_SNIPER = 28f
        const val GREAT_THRESHOLD_MS = 95f
        const val GREAT_THRESHOLD_MS_SNIPER = 62f
        const val EARLY_LATE_DISPLAY_MS = 18f

        fun classifyHit(
            hitOffsetMs: Float?,
            sniperActive: Boolean,
            isStartTile: Boolean = false,
            synthCenterFallback: Boolean = false,
        ): HitJudgment {
            if (isStartTile || synthCenterFallback) return HitJudgment.PERFECT
            if (hitOffsetMs == null || !hitOffsetMs.isFinite()) return HitJudgment.GOOD
            val absMs = abs(hitOffsetMs)
            val perfectMs = if (sniperActive) PERFECT_THRESHOLD_MS_SNIPER else PERFECT_THRESHOLD_MS
            val greatMs = if (sniperActive) GREAT_THRESHOLD_MS_SNIPER else GREAT_THRESHOLD_MS
            return when {
                absMs <= perfectMs -> HitJudgment.PERFECT
                absMs <= greatMs -> HitJudgment.GREAT
                else -> HitJudgment.GOOD
            }
        }
    }

    var score by mutableIntStateOf(0)
        private set

    var combo by mutableIntStateOf(0)
        private set

    var maxCombo by mutableIntStateOf(0)
        private set

    var perfectHits by mutableIntStateOf(0)
        private set

    var greatHits by mutableIntStateOf(0)
        private set

    var goodHits by mutableIntStateOf(0)
        private set

    var totalHits by mutableIntStateOf(0)
        private set

    var missCount by mutableIntStateOf(0)
        private set

    var feverCharge by mutableIntStateOf(0)
        private set

    var goldHits by mutableIntStateOf(0)
        private set

    var dropRushHits by mutableIntStateOf(0)
        private set

    var primaryHitCount: Int = 0
        private set

    var lastTapEnteredFever: Boolean = false
        private set

    private val _hitOffsetsMs = ArrayList<Float>(MAX_RECORDED_HIT_OFFSETS)
    private var hitOffsetSumMs: Double = 0.0
    private var hitOffsetSampleCount: Int = 0

    val hitOffsetsMs: List<Float> get() = _hitOffsetsMs

    val averageHitOffsetMs: Float
        get() = if (hitOffsetSampleCount > 0) (hitOffsetSumMs / hitOffsetSampleCount).toFloat() else 0f

    val feverBarProgress: Float
        get() = (feverCharge.coerceIn(0, FEVER_THRESHOLD)) / FEVER_THRESHOLD.toFloat()

    val isFullCombo: Boolean
        get() = totalHits > 0 && missCount == 0

    val isAllPerfect: Boolean
        get() = isFullCombo && perfectHits == totalHits

    val multiplier: Int
        get() = when {
            combo >= 50 || feverCharge >= 50 -> 4
            combo >= FEVER_THRESHOLD || feverCharge >= FEVER_THRESHOLD -> 3
            combo >= 10 || feverCharge >= 12 -> 2
            else -> 1
        }

    fun effectiveMultiplier(isDropRush: Boolean): Int =
        multiplier + (if (isDropRush) 1 else 0)

    val isFever: Boolean
        get() = multiplier >= 3

    val accuracyPct: Int
        get() {
            val attempts = totalHits + missCount
            return if (attempts > 0) (perfectHits * 100) / attempts else 0
        }

    fun reset() {
        score = 0
        combo = 0
        maxCombo = 0
        perfectHits = 0
        greatHits = 0
        goodHits = 0
        totalHits = 0
        missCount = 0
        feverCharge = 0
        goldHits = 0
        dropRushHits = 0
        primaryHitCount = 0
        lastTapEnteredFever = false
        _hitOffsetsMs.clear()
        hitOffsetSumMs = 0.0
        hitOffsetSampleCount = 0
    }

    fun resetPrimaryHitCountForNextTrack() {
        primaryHitCount = 0
    }

    fun registerTapHit(
        isPerfect: Boolean,
        countsTowardProgress: Boolean,
        isGold: Boolean = false,
        hitOffsetMs: Float? = null,
        isDropRush: Boolean = false,
        scoreScale: Float = 1f,
        judgment: HitJudgment? = null,
    ): Int {
        val wasFever = isFever
        combo++
        totalHits++
        feverCharge += when {
            isDropRush && isGold -> 3
            isDropRush || isGold -> 2
            else -> 1
        }
        if (isDropRush) dropRushHits++
        if (isGold) goldHits++
        if (countsTowardProgress) {
            primaryHitCount++
        }
        if (combo > maxCombo) maxCombo = combo
        val resolvedJudgment = judgment ?: when {
            isPerfect -> HitJudgment.PERFECT
            hitOffsetMs != null && hitOffsetMs.isFinite() && abs(hitOffsetMs) <= GREAT_THRESHOLD_MS -> HitJudgment.GREAT
            else -> HitJudgment.GOOD
        }
        when (resolvedJudgment) {
            HitJudgment.PERFECT -> perfectHits++
            HitJudgment.GREAT -> greatHits++
            HitJudgment.GOOD -> goodHits++
            HitJudgment.MISS -> Unit
        }

        if (hitOffsetMs != null && hitOffsetMs.isFinite()) {
            val clamped = hitOffsetMs.coerceIn(-165f, 165f)
            hitOffsetSumMs += clamped
            hitOffsetSampleCount++
            if (_hitOffsetsMs.size >= MAX_RECORDED_HIT_OFFSETS) {
                // Reservoir-style thinning only for marathon 10+ minute sessions
                val replaceIdx = hitOffsetSampleCount % MAX_RECORDED_HIT_OFFSETS
                _hitOffsetsMs[replaceIdx] = clamped
            } else {
                _hitOffsetsMs.add(clamped)
            }
        }

        lastTapEnteredFever = !wasFever && isFever
        val basePoints = if (isPerfect) 2 else 1
        val goldMultiplier = if (isGold) 2 else 1
        val rawPoints = basePoints * effectiveMultiplier(isDropRush) * goldMultiplier
        val earned = (rawPoints * scoreScale).roundToInt().coerceAtLeast(1)
        score += earned
        return earned
    }

    fun registerChillMiss() {
        combo = 0
        feverCharge = 0
        missCount++
        lastTapEnteredFever = false
    }

    fun recordFatalMiss() {
        missCount++
        combo = 0
        feverCharge = 0
        lastTapEnteredFever = false
    }

    fun addHoldTickBonus(
        isGold: Boolean = false,
        isDropRush: Boolean = false,
        scoreScale: Float = 1f,
    ): Int {
        val rawPoints = effectiveMultiplier(isDropRush) * (if (isGold) 2 else 1)
        val pts = (rawPoints * scoreScale).roundToInt().coerceAtLeast(1)
        score += pts
        return pts
    }

    fun addHoldCompletionBonus(
        isGold: Boolean = false,
        isDropRush: Boolean = false,
        scoreScale: Float = 1f,
    ): Int {
        val rawPoints = 2 * effectiveMultiplier(isDropRush) * (if (isGold) 2 else 1)
        val pts = (rawPoints * scoreScale).roundToInt().coerceAtLeast(1)
        score += pts
        return pts
    }

    fun computeRank(finishedMelody: Boolean): TrackRank =
        TrackRank.compute(
            score = score,
            accuracyPct = accuracyPct,
            finishedMelody = finishedMelody,
        )
}
