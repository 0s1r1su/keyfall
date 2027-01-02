package com.keyfall.app.audio

import kotlin.math.abs

/**
 * Pure-JVM, zero-allocation 2-state Kalman filter for smooth, monotonic audio-clock tracking.
 *
 * State vector: `x = [t_song, r]^T`
 * - `t_song`: estimated song playback position (seconds)
 * - `r`: estimated clock drift rate (clamped to `[0.999, 1.001]` against HAL random walk)
 *
 * Model:
 * - `P_0 = diag(0.01, 1e-4)`
 * - `F   = [[1, dt], [0, 1]]`
 * - `H   = [1, 0]`
 * - `Q   = diag(1e-8, 1e-10)`
 * - `R   = 1.44e-4` (`sigma_HAL = 12 ms`)
 *
 * Outliers with `|y| > 0.040s` (40 ms) are rejected unless [update] is explicitly invoked
 * with `forceSnapIfFar = true` after a sustained playback stall exceeding [HARD_SNAP_THRESHOLD_SEC].
 */
class KalmanAudioClock(startTimeSec: Float = 0f) {

    companion object {
        const val INIT_POS_VAR = 0.01
        const val INIT_RATE_VAR = 1.0e-4
        const val PROCESS_POS_VAR = 1.0e-8
        const val PROCESS_RATE_VAR = 1.0e-10
        const val MEASUREMENT_VAR = 1.44e-4 // (12 ms)^2
        const val OUTLIER_THRESHOLD_SEC = 0.040f
        const val HARD_SNAP_THRESHOLD_SEC = 1.2f
        const val MIN_DRIFT_RATE = 0.999f
        const val MAX_DRIFT_RATE = 1.001f

        private const val MIN_POS_VAR = 1.0e-12
        private const val MIN_RATE_VAR = 1.0e-14
    }

    private var tSong = sanitizeStart(startTimeSec)
    private var rate = 1.0
    private var p00 = INIT_POS_VAR
    private var p01 = 0.0
    private var p11 = INIT_RATE_VAR
    private var lastReturnedTimeSec = tSong.toFloat()
    private var consecutiveOutliers = 0
    private var lastOutlierSign = 0

    var rejectedOutliersCount: Int = 0
        private set

    val estimatedDriftRate: Float
        get() = rate.toFloat()

    val currentTimeSec: Float
        get() = maxOf(lastReturnedTimeSec, tSong.toFloat())

    /**
     * Advances the state prediction by [dtSec] monotonic seconds.
     * Guaranteed strictly monotonic (`>=` previous returned timestamp).
     */
    fun predict(dtSec: Float): Float {
        val dt = if (dtSec.isFinite() && dtSec > 0f) dtSec.toDouble() else 0.0
        if (dt > 0.0) {
            tSong += rate * dt
            val nextP00 = p00 + 2.0 * dt * p01 + dt * dt * p11 + PROCESS_POS_VAR
            val nextP01 = p01 + dt * p11
            val nextP11 = p11 + PROCESS_RATE_VAR
            p00 = nextP00
            p01 = nextP01
            p11 = nextP11
        }
        val out = maxOf(lastReturnedTimeSec, tSong.toFloat())
        lastReturnedTimeSec = out
        return out
    }

    /**
     * Fuses a fresh audio HAL position measurement (seconds).
     *
     * @param measuredPosSec Reported player position in seconds.
     * @param forceSnapIfFar When true, allows a forward-only hard snap if innovation exceeds
     *   [HARD_SNAP_THRESHOLD_SEC] (1.2s) to recover from a sustained stall.
     * @return `true` if the measurement was accepted (or snapped), `false` if rejected as an outlier/invalid.
     */
    fun update(measuredPosSec: Float, forceSnapIfFar: Boolean = false): Boolean {
        if (!measuredPosSec.isFinite() || measuredPosSec < 0f) {
            return false
        }
        val z = measuredPosSec.toDouble()
        val y = z - tSong

        if (forceSnapIfFar && y > HARD_SNAP_THRESHOLD_SEC.toDouble()) {
            tSong = z
            rate = 1.0
            p00 = INIT_POS_VAR
            p01 = 0.0
            p11 = INIT_RATE_VAR
            consecutiveOutliers = 0
            lastOutlierSign = 0
            val snapped = maxOf(lastReturnedTimeSec, tSong.toFloat())
            lastReturnedTimeSec = snapped
            return true
        }

        if (abs(y) > OUTLIER_THRESHOLD_SEC.toDouble()) {
            rejectedOutliersCount++
            val sign = if (y >= 0.0) 1 else -1
            if (sign == lastOutlierSign) {
                consecutiveOutliers++
            } else {
                lastOutlierSign = sign
                consecutiveOutliers = 1
            }
            if (consecutiveOutliers >= 6) {
                // Sustained one-sided offset (e.g. post-freeze or Bluetooth glitch):
                // re-anchor internal state cleanly while keeping external output monotonic.
                tSong = z
                p00 = INIT_POS_VAR
                p01 = 0.0
                p11 = INIT_RATE_VAR
                consecutiveOutliers = 0
                lastOutlierSign = 0
                val resynced = tSong.toFloat()
                if (resynced > lastReturnedTimeSec) {
                    lastReturnedTimeSec = resynced
                }
                return true
            }
            return false
        }
        consecutiveOutliers = 0
        lastOutlierSign = 0

        val s = p00 + MEASUREMENT_VAR
        val k0 = p00 / s
        val k1 = p01 / s

        tSong += k0 * y
        rate = (rate + k1 * y).coerceIn(MIN_DRIFT_RATE.toDouble(), MAX_DRIFT_RATE.toDouble())

        // Joseph-form covariance update preserves symmetry and positive semi-definiteness
        val a = 1.0 - k0
        val newP00 = (a * a * p00 + k0 * k0 * MEASUREMENT_VAR).coerceAtLeast(MIN_POS_VAR)
        val newP01 = a * (p01 - k1 * p00) + k0 * k1 * MEASUREMENT_VAR
        val newP11 = (k1 * k1 * p00 - 2.0 * k1 * p01 + p11 + k1 * k1 * MEASUREMENT_VAR)
            .coerceAtLeast(MIN_RATE_VAR)

        p00 = newP00
        p01 = newP01
        p11 = newP11

        val candidate = tSong.toFloat()
        if (candidate > lastReturnedTimeSec) {
            lastReturnedTimeSec = candidate
        }
        return true
    }

    /**
     * Resets state and covariance for seek, pause/resume, standby swap, or output device change.
     */
    fun reset(startTimeSec: Float = 0f) {
        val safeStart = sanitizeStart(startTimeSec)
        tSong = safeStart
        rate = 1.0
        p00 = INIT_POS_VAR
        p01 = 0.0
        p11 = INIT_RATE_VAR
        lastReturnedTimeSec = safeStart.toFloat()
        rejectedOutliersCount = 0
        consecutiveOutliers = 0
        lastOutlierSign = 0
    }

    private fun sanitizeStart(value: Float): Double =
        if (value.isFinite() && value >= 0f) value.toDouble() else 0.0
}
