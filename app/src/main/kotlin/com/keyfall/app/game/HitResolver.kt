package com.keyfall.app.game

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Zero-allocation single-pass hit detection and duplicate-tap filtering.
 */
object HitResolver {

    fun findHitCandidate(
        tiles: List<Tile>,
        lane: Int,
        normalizedX: Float,
        normalizedY: Float,
        hitPadding: Float,
    ): Tile? {
        var bestExact: Tile? = null
        var bestExactBottom = Float.NEGATIVE_INFINITY
        var bestSlant: Tile? = null
        var bestSlantBottom = Float.NEGATIVE_INFINITY

        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.ACTIVE) continue
            if (normalizedY < tile.topY - hitPadding || normalizedY > tile.bottomY + hitPadding) continue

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

        return bestExact ?: bestSlant
    }

    fun hasAlreadyHitAt(
        tiles: List<Tile>,
        lane: Int,
        normalizedX: Float,
        normalizedY: Float,
        hitPadding: Float,
    ): Boolean {
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state != TileState.HIT && tile.state != TileState.HOLDING) continue
            if (normalizedY < tile.topY - hitPadding || normalizedY > tile.bottomY + hitPadding) continue
            if (tile.lane == lane ||
                (tile.hasSlant && abs(normalizedX - tile.centerXAtY(normalizedY)) <= GameEngine.SLANT_HIT_HALF_WIDTH)
            ) {
                return true
            }
        }
        return false
    }
}
