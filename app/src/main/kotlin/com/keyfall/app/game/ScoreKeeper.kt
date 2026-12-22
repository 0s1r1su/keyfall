package com.keyfall.app.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.keyfall.app.data.TrackRank

/**
 * Owns gameplay scoring, combo, multiplier, Fever status, hit accuracy, and rank calculation.
 */
class ScoreKeeper {
    var score by mutableIntStateOf(0)
        private set

    var combo by mutableIntStateOf(0)
        private set

    var maxCombo by mutableIntStateOf(0)
        private set

    var perfectHits by mutableIntStateOf(0)
        private set

    var totalHits by mutableIntStateOf(0)
        private set

    var primaryHitCount: Int = 0
        private set

    var lastTapEnteredFever: Boolean = false
        private set

    val multiplier: Int
        get() = when {
            combo >= 50 -> 4
            combo >= 25 -> 3
            combo >= 10 -> 2
            else -> 1
        }

    val isFever: Boolean
        get() = multiplier >= 3

    val accuracyPct: Int
        get() = if (totalHits > 0) (perfectHits * 100) / totalHits else 0

    fun reset() {
        score = 0
        combo = 0
        maxCombo = 0
        perfectHits = 0
        totalHits = 0
        primaryHitCount = 0
        lastTapEnteredFever = false
    }

    fun resetPrimaryHitCountForNextTrack() {
        primaryHitCount = 0
    }

    fun registerTapHit(isPerfect: Boolean, countsTowardProgress: Boolean): Int {
        val wasFever = isFever
        combo++
        totalHits++
        if (countsTowardProgress) {
            primaryHitCount++
        }
        if (combo > maxCombo) maxCombo = combo
        if (isPerfect) perfectHits++

        lastTapEnteredFever = !wasFever && isFever
        val basePoints = if (isPerfect) 2 else 1
        val earned = basePoints * multiplier
        score += earned
        return earned
    }

    fun addHoldTickBonus(): Int {
        val pts = multiplier
        score += pts
        return pts
    }

    fun addHoldCompletionBonus(): Int {
        val pts = 2 * multiplier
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
