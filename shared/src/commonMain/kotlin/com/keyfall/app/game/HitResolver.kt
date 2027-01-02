package com.keyfall.app.game

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Zero-allocation single-pass hit detection, soft grace margins, timing-window matching,
 * and duplicate-tap filtering.
 */
object HitResolver {

    fun findHitCandidate(
        tiles: List<Tile>,
        lane: Int,
        normalizedX: Float,
        normalizedY: Float,
        topPadding: Float,
        bottomGrace: Float = topPadding,
        effectiveClockSec: Float? = null,
        timingWindowSec: Float = 0f,
    ): Tile? {
        var bestExact: Tile? = null
        var bestExactBottom = Float.NEGATIVE_INFINITY
        var bestSlant: Tile? = null
        var bestSlantBottom = Float.NEGATIVE_INFINITY

        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.ACTIVE) continue
            if (normalizedY < tile.topY - topPadding || normalizedY > tile.bottomY + bottomGrace) continue

            val isExact = if (tile.hasSlant) {
                tile.laneFAtY(normalizedY).roundToInt().coerceIn(0, GameEngine.LANE_COUNT - 1) == lane
            } else {
                tile.lane == lane
            }

            if (isExact) {
                if (tile.bottomY > bestExactBottom) {
                    bestExactBottom = tile.bottomY
                    bestExact = tile
                }
            } else if (tile.hasSlant) {
                if (abs(normalizedX - tile.centerXAtY(normalizedY)) <= GameEngine.SLANT_HIT_HALF_WIDTH) {
                    if (tile.bottomY > bestSlantBottom) {
                        bestSlantBottom = tile.bottomY
                        bestSlant = tile
                    }
                }
            }
        }

        val spatialMatch = bestExact ?: bestSlant
        if (spatialMatch != null) return spatialMatch

        // Timing-window fallback for audio-clocked notes when tap falls in the lower play zone
        // slightly early/late relative to the visual edge (e.g. high HighwaySpeed).
        if (effectiveClockSec != null && timingWindowSec > 0f && normalizedY >= GameEngine.HIT_ZONE_Y - 0.24f) {
            var bestTimed: Tile? = null
            var bestDelta = Float.POSITIVE_INFINITY
            for (i in tiles.indices) {
                val tile = tiles[i]
                if (tile.state != TileState.ACTIVE || tile.isStartTile) continue
                val matchesLane = if (tile.hasSlant) {
                    tile.laneFAtProgress(0f).roundToInt().coerceIn(0, GameEngine.LANE_COUNT - 1) == lane ||
                        abs(normalizedX - tile.centerXAtProgress(0f)) <= GameEngine.SLANT_HIT_HALF_WIDTH
                } else {
                    tile.lane == lane
                }
                if (!matchesLane) continue
                val delta = abs(effectiveClockSec - tile.beatTimeSec)
                if (delta <= timingWindowSec && delta < bestDelta) {
                    bestDelta = delta
                    bestTimed = tile
                }
            }
            return bestTimed
        }

        return null
    }

    fun hasAlreadyHitAt(
        tiles: List<Tile>,
        lane: Int,
        normalizedX: Float,
        normalizedY: Float,
        topPadding: Float,
        bottomGrace: Float = topPadding,
    ): Boolean {
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HIT && tile.state != TileState.HOLDING) continue
            if (normalizedY < tile.topY - topPadding || normalizedY > tile.bottomY + bottomGrace) continue
            val matchesHitLane = if (tile.hasSlant) {
                tile.laneFAtY(normalizedY).roundToInt().coerceIn(0, GameEngine.LANE_COUNT - 1) == lane ||
                    abs(normalizedX - tile.centerXAtY(normalizedY)) <= GameEngine.SLANT_HIT_HALF_WIDTH
            } else {
                tile.lane == lane
            }
            if (matchesHitLane) {
                return true
            }
        }
        return false
    }
}
