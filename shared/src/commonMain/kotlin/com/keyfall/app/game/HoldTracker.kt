package com.keyfall.app.game

import com.keyfall.app.audio.PianoSynth
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Shared hold-tile lifecycle used identically by both synth and audio-synced frame updates,
 * plus safe pointer/hold teardown on pause and game over.
 */
object HoldTracker {

    fun checkSlantOffTrackBreak(tile: Tile, dt: Float): Boolean {
        if (!tile.hasSlant || tile.holdingPointerX < 0f) return false
        val expectedX = tile.centerXAtProgress(tile.holdProgress)
        return if (abs(tile.holdingPointerX - expectedX) > GameEngine.SLANT_TRACK_TOLERANCE) {
            tile.offTrackSec += dt
            tile.offTrackSec > GameEngine.SLANT_OFF_TRACK_GRACE_SEC
        } else {
            tile.offTrackSec = 0f
            false
        }
    }

    /**
     * Advances an active [TileState.HOLDING] tile toward [targetProgress].
     * Returns `true` if the hold finished (completed or broke early) on this frame.
     */
    fun updateHoldingTile(
        tile: Tile,
        targetProgress: Float,
        dt: Float,
        scoreKeeper: ScoreKeeper,
        effects: EffectsSystem,
        synth: PianoSynth,
        random: Random,
        onHoldPulse: (() -> Unit)? = null,
        isDropRush: Boolean = false,
        scoreScale: Float = 1f,
    ): Boolean {
        val newProgress = maxOf(tile.holdProgress, targetProgress.coerceIn(0f, 1f))
        val delta = (newProgress - tile.holdProgress).coerceAtLeast(0f)
        tile.holdProgress = newProgress
        tile.holdTickAccum += delta

        if (checkSlantOffTrackBreak(tile, dt)) {
            finishHoldTile(
                tile = tile,
                fullBonus = tile.holdProgress >= 0.82f,
                synth = synth,
                scoreKeeper = scoreKeeper,
                effects = effects,
                random = random,
                isDropRush = isDropRush,
                scoreScale = scoreScale,
                showEarlyReleaseHint = tile.holdProgress < 0.72f,
            )
            return true
        }

        if (tile.holdTickAccum >= 0.25f) {
            tile.holdTickAccum -= 0.25f
            scoreKeeper.addHoldTickBonus(
                isGold = tile.isGold,
                isDropRush = isDropRush,
                scoreScale = scoreScale,
            )
            onHoldPulse?.invoke()
            val sparkLane = tile.laneFAtProgress(tile.holdProgress)
                .roundToInt()
                .coerceIn(0, GameEngine.LANE_COUNT - 1)
            effects.spawnParticles(
                lane = sparkLane,
                centerY = (tile.bottomY - tile.height * tile.holdProgress).coerceIn(0.1f, 0.95f),
                count = if (tile.isGold) 5 else 3,
                accent = !scoreKeeper.isFever && !tile.isGold,
                gold = scoreKeeper.isFever || tile.isGold,
                centerXOverride = tile.centerXAtProgress(tile.holdProgress),
                random = random,
            )
        }

        if (tile.holdProgress >= 0.92f || tile.topY >= GameEngine.HIT_ZONE_Y + 0.04f) {
            tile.holdProgress = 1f
            finishHoldTile(
                tile = tile,
                fullBonus = true,
                synth = synth,
                scoreKeeper = scoreKeeper,
                effects = effects,
                random = random,
                isDropRush = isDropRush,
                scoreScale = scoreScale,
            )
            return true
        }

        return false
    }

    fun finishHoldTile(
        tile: Tile,
        fullBonus: Boolean,
        synth: PianoSynth,
        scoreKeeper: ScoreKeeper,
        effects: EffectsSystem,
        random: Random,
        isDropRush: Boolean = false,
        scoreScale: Float = 1f,
        showEarlyReleaseHint: Boolean = false,
    ) {
        if (tile.voiceId > 0) {
            synth.stopSustainedNote(tile.voiceId)
            tile.voiceId = -1
        }
        tile.holdingPointerId = -1L
        tile.holdingPointerX = -1f
        tile.offTrackSec = 0f
        tile.state = TileState.HIT
        val endLane = tile.laneFAtProgress(tile.holdProgress)
            .roundToInt()
            .coerceIn(0, GameEngine.LANE_COUNT - 1)
        if (fullBonus) {
            val bonus = scoreKeeper.addHoldCompletionBonus(
                isGold = tile.isGold,
                isDropRush = isDropRush,
                scoreScale = scoreScale,
            )
            val useGold = scoreKeeper.isFever || tile.isGold
            effects.spawnFloatingLabel(
                lane = endLane,
                y = tile.topY.coerceIn(0.14f, 0.85f),
                text = if (tile.isGold) "GOLD +$bonus" else "PERFECT +$bonus",
                isAccent = !useGold,
                isGold = useGold,
            )
            effects.spawnParticles(
                lane = endLane,
                centerY = tile.topY.coerceIn(0.1f, 0.9f),
                count = if (tile.isGold) 16 else 12,
                accent = !useGold,
                gold = useGold,
                centerXOverride = tile.centerXAtProgress(tile.holdProgress),
                random = random,
            )
        } else if (showEarlyReleaseHint) {
            val releaseY = (tile.bottomY - tile.height * tile.holdProgress).coerceIn(0.14f, 0.85f)
            effects.spawnFloatingLabel(
                lane = endLane,
                y = releaseY,
                text = "РАНО",
                isAccent = false,
                isGold = false,
            )
        }
    }

    fun finishAllHoldingTiles(
        tiles: List<Tile>,
        synth: PianoSynth,
        scoreKeeper: ScoreKeeper,
        effects: EffectsSystem,
        random: Random,
        isDropRush: Boolean = false,
        scoreScale: Float = 1f,
        allowCompletionBonus: Boolean = true,
    ) {
        for (i in tiles.indices) {
            val tile = tiles[i]
            if (tile.state == TileState.HOLDING) {
                finishHoldTile(
                    tile = tile,
                    fullBonus = allowCompletionBonus && tile.holdProgress >= 0.78f,
                    synth = synth,
                    scoreKeeper = scoreKeeper,
                    effects = effects,
                    random = random,
                    isDropRush = isDropRush,
                    scoreScale = scoreScale,
                )
            }
        }
    }

    fun resetAllPointers(tiles: List<Tile>) {
        for (i in tiles.indices) {
            val tile = tiles[i]
            tile.holdingPointerId = -1L
            tile.holdingPointerX = -1f
            tile.offTrackSec = 0f
        }
    }
}
