package com.keyfall.app.game

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

data class Snowflake(
    var x: Float = 0f,
    var y: Float = 0f,
    var baseSpeedY: Float = 0.08f,
    var radiusDp: Float = 2f,
    var alpha: Float = 0.5f,
    var phaseRad: Float = 0f,
    var swayFreq: Float = 1.4f,
    var parallaxLayer: Int = 1,
)

data class JudgmentPopup(
    var judgment: HitJudgment = HitJudgment.PERFECT,
    var offsetMs: Float? = null,
    var progress: Float = 1f,
    var active: Boolean = false,
)

/**
 * Manages gameplay visual effects: pre-allocated 256-slot particle pool, zero-allocation
 * 72-slot parallax snowfall pool, ripples, floating score labels, lane flashes, wrong-tap marker,
 * decaying camera shake, and per-frame plain Float animation values read only in draw phase.
 */
class EffectsSystem {
    companion object {
        const val PARTICLE_POOL_SIZE = 256
        const val SNOW_POOL_SIZE = 72
    }

    val particlePool: Array<Particle> = Array(PARTICLE_POOL_SIZE) { Particle() }
    private var nextParticleCursor = 0

    val snowPool: Array<Snowflake> = Array(SNOW_POOL_SIZE) { idx ->
        val rng = Random(1203L + idx * 97L)
        val layer = idx % 3
        Snowflake(
            x = rng.nextFloat(),
            y = rng.nextFloat(),
            baseSpeedY = 0.045f + layer * 0.028f + rng.nextFloat() * 0.025f,
            radiusDp = 1.5f + layer * 0.9f + rng.nextFloat() * 0.8f,
            alpha = 0.28f + layer * 0.16f + rng.nextFloat() * 0.16f,
            phaseRad = rng.nextFloat() * 6.283f,
            swayFreq = 0.9f + rng.nextFloat() * 1.4f,
            parallaxLayer = layer,
        )
    }

    val ripples = mutableListOf<RippleEffect>()
    val floatingLabels = mutableListOf<FloatingLabel>()
    val laneFlashAlpha = FloatArray(GameEngine.LANE_COUNT)
    val laneFlashError = BooleanArray(GameEngine.LANE_COUNT)
    val activeJudgment = JudgmentPopup()
    var wrongTapMarker: WrongTapMarker? = null
        private set

    // Plain Float vars (not Compose Snapshot State) — read only in graphicsLayer / Canvas draw phase
    var screenShake: Float = 0f
    var cameraShakeOffsetXDp: Float = 0f
    var cameraShakeOffsetYDp: Float = 0f
    private var cameraShakeRemainingSec: Float = 0f
    private var cameraShakeMaxSec: Float = 0.20f
    private var cameraShakeAmplitudeDp: Float = 0f
    private var cameraShakePhaseRad: Float = 0f

    var feverPulse: Float = 0f
    var feverIntensity: Float = 0f
    var speedBannerAlpha: Float = 0f

    // Real-time FFT & dynamic drop modifier visuals (plain Floats, zero recomposition)
    var fftBass: Float = 0f
    var fftMid: Float = 0f
    var fftHigh: Float = 0f
    var dropIntensity: Float = 0f
    var buildupIntensity: Float = 0f
    var highwayTiltDeg: Float = 0f
    var highwayPitchDeg: Float = 0f
    private var tiltPhaseRad: Float = 0f

    var reduceMotion: Boolean = false

    fun clearMotionEffects() {
        screenShake = 0f
        cameraShakeRemainingSec = 0f
        cameraShakeAmplitudeDp = 0f
        cameraShakeOffsetXDp = 0f
        cameraShakeOffsetYDp = 0f
        highwayTiltDeg = 0f
        highwayPitchDeg = 0f
    }

    val reactiveParticleScale: Float
        get() = 1f + fftBass * 0.85f + dropIntensity * 0.35f

    val reactiveColorMix: Float
        get() = (fftMid * 0.65f + fftHigh * 0.35f + dropIntensity * 0.45f).coerceIn(0f, 1f)

    val reactiveBgPulse: Float
        get() = (fftBass * 0.72f + dropIntensity * 0.38f).coerceIn(0f, 1f)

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
        activeJudgment.active = false
        activeJudgment.progress = 1f
        activeJudgment.offsetMs = null
        wrongTapMarker = null
        screenShake = 0f
        cameraShakeRemainingSec = 0f
        cameraShakeAmplitudeDp = 0f
        cameraShakeOffsetXDp = 0f
        cameraShakeOffsetYDp = 0f
        cameraShakePhaseRad = 0f
        feverPulse = 0f
        feverIntensity = 0f
        speedBannerAlpha = 0f
        fftBass = 0f
        fftMid = 0f
        fftHigh = 0f
        dropIntensity = 0f
        buildupIntensity = 0f
        highwayTiltDeg = 0f
        highwayPitchDeg = 0f
        tiltPhaseRad = 0f
    }

    fun triggerCameraShake(amplitudeDp: Float = 3.2f, durationSec: Float = 0.20f) {
        if (reduceMotion) {
            cameraShakeRemainingSec = 0f
            cameraShakeAmplitudeDp = 0f
            cameraShakeOffsetXDp = 0f
            cameraShakeOffsetYDp = 0f
            return
        }
        cameraShakeAmplitudeDp = maxOf(cameraShakeAmplitudeDp, amplitudeDp.coerceIn(1.5f, 4.5f))
        cameraShakeMaxSec = durationSec.coerceIn(0.12f, 0.35f)
        cameraShakeRemainingSec = cameraShakeMaxSec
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

    fun showJudgment(judgment: HitJudgment, offsetMs: Float? = null) {
        activeJudgment.judgment = judgment
        activeJudgment.offsetMs = offsetMs?.takeIf { it.isFinite() }
        activeJudgment.progress = 0f
        activeJudgment.active = true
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
        colorKind: Int = 0,
        centerXOverride: Float? = null,
        random: Random,
    ) {
        val centerX = centerXOverride ?: ((lane + 0.5f) / GameEngine.LANE_COUNT)
        repeat(count) {
            val slot = acquireParticleSlot()
            val angle = random.nextFloat() * (2f * PI.toFloat())
            val speed = 0.14f + random.nextFloat() * 0.28f
            slot.x = centerX + (random.nextFloat() - 0.5f) * 0.10f
            slot.y = centerY + (random.nextFloat() - 0.5f) * 0.03f
            slot.vx = cos(angle) * speed
            slot.vy = sin(angle) * speed - 0.18f
            slot.radiusDp = 2.2f + random.nextFloat() * 2.8f
            slot.life = 1f
            slot.isAccent = accent && !gold && random.nextFloat() < 0.65f
            slot.isGold = gold && random.nextFloat() < 0.80f
            slot.colorKind = if (colorKind != 0) colorKind else random.nextInt(4)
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

    fun update(dt: Float, isFever: Boolean, isPlaying: Boolean, isGameOver: Boolean = false) {
        for (i in 0 until GameEngine.LANE_COUNT) {
            if (laneFlashAlpha[i] > 0f) {
                laneFlashAlpha[i] = (laneFlashAlpha[i] - dt * 3.8f).coerceAtLeast(0f)
            }
        }
        if (reduceMotion) {
            screenShake = 0f
            cameraShakeRemainingSec = 0f
            cameraShakeAmplitudeDp = 0f
            cameraShakeOffsetXDp = 0f
            cameraShakeOffsetYDp = 0f
        } else {
            if (screenShake > 0f) {
                screenShake = (screenShake - dt * 4.5f).coerceAtLeast(0f)
            }
            if (cameraShakeRemainingSec > 0f) {
                cameraShakeRemainingSec = (cameraShakeRemainingSec - dt).coerceAtLeast(0f)
                cameraShakePhaseRad += dt * 48f
                val decay = (cameraShakeRemainingSec / cameraShakeMaxSec).coerceIn(0f, 1f)
                val mag = cameraShakeAmplitudeDp * decay
                cameraShakeOffsetXDp = sin(cameraShakePhaseRad) * mag
                cameraShakeOffsetYDp = cos(cameraShakePhaseRad * 1.37f) * mag * 0.75f
                if (cameraShakeRemainingSec <= 0f) {
                    cameraShakeAmplitudeDp = 0f
                    cameraShakeOffsetXDp = 0f
                    cameraShakeOffsetYDp = 0f
                }
            }
        }
        updateSnowfall(dt, isPlaying)
        if (feverPulse > 0f) {
            feverPulse = (feverPulse - dt * 3.2f).coerceAtLeast(0f)
        }
        val targetFever = if (isFever && isPlaying) 1f else 0f
        feverIntensity += (targetFever - feverIntensity) * (dt * 4.5f).coerceAtMost(1f)

        if (speedBannerAlpha > 0f) {
            speedBannerAlpha = (speedBannerAlpha - dt * 0.52f).coerceAtLeast(0f)
        }
        wrongTapMarker?.let { marker ->
            if (isGameOver) {
                marker.alpha = (marker.alpha - dt * 1.1f).coerceAtLeast(0.35f)
            } else {
                marker.alpha = (marker.alpha - dt * 1.8f).coerceAtLeast(0f)
                if (marker.alpha <= 0.01f) {
                    wrongTapMarker = null
                }
            }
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

        if (activeJudgment.active) {
            activeJudgment.progress += dt * 1.45f
            if (activeJudgment.progress >= 1f) {
                activeJudgment.progress = 1f
                activeJudgment.active = false
            }
        }
    }

    fun updateAudioReactivity(
        rawBass: Float,
        rawMid: Float,
        rawHigh: Float,
        targetDrop: Float,
        dt: Float,
        isPlaying: Boolean,
    ) {
        val bTarget = if (isPlaying) rawBass.coerceIn(0f, 1f) else 0f
        val mTarget = if (isPlaying) rawMid.coerceIn(0f, 1f) else 0f
        val hTarget = if (isPlaying) rawHigh.coerceIn(0f, 1f) else 0f
        val dTarget = if (isPlaying) targetDrop.coerceIn(0f, 1f) else 0f

        fftBass = slewBand(fftBass, bTarget, dt)
        fftMid = slewBand(fftMid, mTarget, dt)
        fftHigh = slewBand(fftHigh, hTarget, dt)

        val dropRate = if (dTarget > dropIntensity) 4.2f else 2.4f
        dropIntensity += (dTarget - dropIntensity) * (dt * dropRate).coerceAtMost(1f)

        if (reduceMotion) {
            highwayTiltDeg = 0f
            highwayPitchDeg = 0f
        } else if (isPlaying && (dropIntensity > 0.02f || fftBass > 0.50f)) {
            tiltPhaseRad += dt * (2.4f + dropIntensity * 2.1f)
            val bassSway = ((fftBass - 0.50f).coerceAtLeast(0f) / 0.50f) * 0.85f
            val targetTilt = sin(tiltPhaseRad) * (dropIntensity * 3.8f + bassSway)
            val targetPitch = dropIntensity * 7.2f + fftBass * 1.2f
            val slew = (dt * 6.0f).coerceAtMost(1f)
            highwayTiltDeg += (targetTilt - highwayTiltDeg) * slew
            highwayPitchDeg += (targetPitch - highwayPitchDeg) * slew
        } else {
            val decay = (dt * 5.5f).coerceAtMost(1f)
            highwayTiltDeg += (0f - highwayTiltDeg) * decay
            highwayPitchDeg += (0f - highwayPitchDeg) * decay
        }
    }

    private fun updateSnowfall(dt: Float, isPlaying: Boolean) {
        val bassBoost = if (isPlaying) fftBass * 1.85f else 0f
        val blizzardFactor = 1f + bassBoost + dropIntensity * 2.25f
        val windX = if (isPlaying) (fftBass * 0.08f + dropIntensity * 0.16f) else 0.015f

        for (i in 0 until SNOW_POOL_SIZE) {
            val s = snowPool[i]
            s.phaseRad += dt * (s.swayFreq + dropIntensity * 3.0f)
            val layerMult = 0.65f + s.parallaxLayer * 0.35f
            s.y += s.baseSpeedY * blizzardFactor * layerMult * dt
            s.x += (sin(s.phaseRad) * (0.032f + bassBoost * 0.04f) + windX) * dt
            if (s.y > 1.04f) {
                s.y = -0.04f
            }
            if (s.x > 1.04f) {
                s.x -= 1.08f
            } else if (s.x < -0.04f) {
                s.x += 1.08f
            }
        }
    }

    private fun slewBand(current: Float, target: Float, dt: Float): Float {
        val rate = if (target > current) 18f else 6.5f
        return (current + (target - current) * (dt * rate).coerceAtMost(1f)).coerceIn(0f, 1f)
    }

    /**
     * Compatibility snapshot for callers not yet migrated to [particlePool].
     * New Canvas draw loops should iterate [particlePool] directly checking `p.active`.
     */
    fun activeParticlesSnapshot(): List<Particle> = particlePool.filter { it.active }
}
