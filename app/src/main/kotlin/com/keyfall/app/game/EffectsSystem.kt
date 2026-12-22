package com.keyfall.app.game

import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Manages gameplay visual effects: pre-allocated 256-slot particle pool, ripples,
 * floating score labels, lane flashes, wrong-tap marker, and per-frame plain Float
 * animation values read only in the Canvas/graphicsLayer draw phase.
 */
class EffectsSystem {
    companion object {
        const val PARTICLE_POOL_SIZE = 256
    }

    val particlePool: Array<Particle> = Array(PARTICLE_POOL_SIZE) { Particle() }
    private var nextParticleCursor = 0

    val ripples = mutableListOf<RippleEffect>()
    val floatingLabels = mutableListOf<FloatingLabel>()
    val laneFlashAlpha = FloatArray(GameEngine.LANE_COUNT)
    val laneFlashError = BooleanArray(GameEngine.LANE_COUNT)
    var wrongTapMarker: WrongTapMarker? = null
        private set

    // Plain Float vars (not Compose Snapshot State) — read only in graphicsLayer / Canvas draw phase
    var screenShake: Float = 0f
    var feverPulse: Float = 0f
    var feverIntensity: Float = 0f
    var speedBannerAlpha: Float = 0f

    fun reset() {
        for (i in 0 until PARTICLE_POOL_SIZE) {
            val p = particlePool[i]
            p.active = false
            p.life = 0f
        }
        nextParticleCursor = 0
        ripples.clear()
        floatingLabels.clear()
        laneFlashAlpha.fill(0f)
        laneFlashError.fill(false)
        wrongTapMarker = null
        screenShake = 0f
        feverPulse = 0f
        feverIntensity = 0f
        speedBannerAlpha = 0f
    }

    fun flashLane(lane: Int, alpha: Float, isError: Boolean) {
        val clamped = lane.coerceIn(0, GameEngine.LANE_COUNT - 1)
        laneFlashAlpha[clamped] = alpha
        laneFlashError[clamped] = isError
    }

    fun spawnRipple(
        lane: Int,
        centerY: Float,
        isAccent: Boolean = false,
        isGold: Boolean = false,
        isError: Boolean = false,
    ) {
        ripples.add(
            RippleEffect(
                lane = lane,
                centerY = centerY,
                isAccent = isAccent,
                isGold = isGold,
                isError = isError,
            )
        )
    }

    fun spawnFloatingLabel(
        lane: Int,
        y: Float,
        text: String,
        isAccent: Boolean = false,
        isGold: Boolean = false,
    ) {
        floatingLabels.add(
            FloatingLabel(
                lane = lane,
                y = y,
                text = text,
                isAccent = isAccent,
                isGold = isGold,
            )
        )
    }

    fun showWrongTapMarker(lane: Int, normalizedY: Float, tileHeight: Float) {
        wrongTapMarker = WrongTapMarker(
            lane = lane,
            topY = (normalizedY - tileHeight * 0.5f).coerceIn(0f, 1f - tileHeight),
            height = tileHeight,
        )
    }

    fun spawnParticles(
        lane: Int,
        centerY: Float,
        count: Int,
        accent: Boolean,
        gold: Boolean = false,
        centerXOverride: Float? = null,
        random: Random,
    ) {
        val centerX = centerXOverride ?: ((lane + 0.5f) / GameEngine.LANE_COUNT)
        repeat(count) {
            val slot = acquireParticleSlot()
            val angle = random.nextFloat() * (2f * Math.PI.toFloat())
            val speed = 0.14f + random.nextFloat() * 0.28f
            slot.x = centerX + (random.nextFloat() - 0.5f) * 0.10f
            slot.y = centerY + (random.nextFloat() - 0.5f) * 0.03f
            slot.vx = cos(angle) * speed
            slot.vy = sin(angle) * speed - 0.18f
            slot.radiusDp = 2.2f + random.nextFloat() * 2.8f
            slot.life = 1f
            slot.isAccent = accent && !gold && random.nextFloat() < 0.65f
            slot.isGold = gold && random.nextFloat() < 0.80f
            slot.active = true
        }
    }

    private fun acquireParticleSlot(): Particle {
        var idx = nextParticleCursor
        for (attempt in 0 until PARTICLE_POOL_SIZE) {
            val candidate = particlePool[idx]
            if (!candidate.active) {
                nextParticleCursor = (idx + 1) % PARTICLE_POOL_SIZE
                return candidate
            }
            idx = (idx + 1) % PARTICLE_POOL_SIZE
        }
        // Pool full: overwrite oldest cursor slot (hard cap = PARTICLE_POOL_SIZE)
        val recycled = particlePool[nextParticleCursor]
        nextParticleCursor = (nextParticleCursor + 1) % PARTICLE_POOL_SIZE
        return recycled
    }

    fun update(dt: Float, isFever: Boolean, isPlaying: Boolean) {
        for (i in 0 until GameEngine.LANE_COUNT) {
            if (laneFlashAlpha[i] > 0f) {
                laneFlashAlpha[i] = (laneFlashAlpha[i] - dt * 3.8f).coerceAtLeast(0f)
            }
        }
        if (screenShake > 0f) {
            screenShake = (screenShake - dt * 4.5f).coerceAtLeast(0f)
        }
        if (feverPulse > 0f) {
            feverPulse = (feverPulse - dt * 3.2f).coerceAtLeast(0f)
        }
        val targetFever = if (isFever && isPlaying) 1f else 0f
        feverIntensity += (targetFever - feverIntensity) * (dt * 4.5f).coerceAtMost(1f)

        if (speedBannerAlpha > 0f) {
            speedBannerAlpha = (speedBannerAlpha - dt * 0.52f).coerceAtLeast(0f)
        }
        wrongTapMarker?.let { marker ->
            marker.alpha = (marker.alpha - dt * 1.1f).coerceAtLeast(0.35f)
        }

        val rippleIter = ripples.iterator()
        while (rippleIter.hasNext()) {
            val r = rippleIter.next()
            r.progress += dt * 2.7f
            if (r.progress >= 1f) rippleIter.remove()
        }

        for (i in 0 until PARTICLE_POOL_SIZE) {
            val p = particlePool[i]
            if (!p.active) continue
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.vy += 0.9f * dt
            p.life -= dt * 2.1f
            if (p.life <= 0f) {
                p.active = false
                p.life = 0f
            }
        }

        val labelIter = floatingLabels.iterator()
        while (labelIter.hasNext()) {
            val l = labelIter.next()
            l.y -= dt * 0.14f
            l.progress += dt * 1.75f
            if (l.progress >= 1f) labelIter.remove()
        }
    }

    /**
     * Compatibility snapshot for callers not yet migrated to [particlePool].
     * New Canvas draw loops should iterate [particlePool] directly checking `p.active`.
     */
    fun activeParticlesSnapshot(): List<Particle> = particlePool.filter { it.active }
}
