package com.keyfall.app.audio

import kotlin.math.roundToInt

/**
 * Result of paired flash-vs-click latency calibration.
 */
data class CalibrationResult(
    val audioOffsetMs: Int,
    val flashMedianMs: Float,
    val clickMedianMs: Float,
    val spreadMs: Float,
)

/**
 * Pure-Kotlin robust analyzer for dual paired calibration:
 * - "Тап под вспышку" ([flashTapErrorsMs]): motor reaction + display pipeline latency
 * - "Тап под звук" ([clickTapErrorsMs]): motor reaction + audio pipeline latency
 *
 * Uses Tukey IQR outlier rejection (1.5 * IQR) and median difference to cancel
 * human reaction time and isolate audio pipeline latency across [-150, +280] ms.
 */
object CalibrationAnalyzer {
    const val MIN_OFFSET_MS = -150
    const val MAX_OFFSET_MS = 450
    private const val IQR_MULTIPLIER = 1.5f

    fun analyze(
        flashTapErrorsMs: FloatArray,
        clickTapErrorsMs: FloatArray,
    ): CalibrationResult {
        val flashClean = rejectOutliersIqr(filterFiniteSorted(flashTapErrorsMs))
        val clickClean = rejectOutliersIqr(filterFiniteSorted(clickTapErrorsMs))

        val flashMedian = medianSorted(flashClean)
        val clickMedian = medianSorted(clickClean)

        val rawOffset = clickMedian - flashMedian
        val audioOffsetMs = if (rawOffset.isFinite()) {
            rawOffset.roundToInt().coerceIn(MIN_OFFSET_MS, MAX_OFFSET_MS)
        } else {
            0
        }

        val spreadMs = maxOf(iqrSorted(flashClean), iqrSorted(clickClean))

        return CalibrationResult(
            audioOffsetMs = audioOffsetMs,
            flashMedianMs = flashMedian,
            clickMedianMs = clickMedian,
            spreadMs = spreadMs,
        )
    }

    private fun filterFiniteSorted(values: FloatArray): FloatArray {
        if (values.isEmpty()) return FloatArray(0)
        var count = 0
        for (v in values) {
            if (v.isFinite()) count++
        }
        if (count == 0) return FloatArray(0)
        val out = FloatArray(count)
        var idx = 0
        for (v in values) {
            if (v.isFinite()) {
                out[idx++] = v
            }
        }
        out.sort()
        return out
    }

    private fun rejectOutliersIqr(sorted: FloatArray): FloatArray {
        if (sorted.size < 4) return sorted
        val q1 = percentileSorted(sorted, 0.25f)
        val q3 = percentileSorted(sorted, 0.75f)
        val iqr = (q3 - q1).coerceAtLeast(0f)
        val fence = iqr * IQR_MULTIPLIER
        val low = q1 - fence
        val high = q3 + fence

        var count = 0
        for (v in sorted) {
            if (v in low..high) count++
        }
        if (count == 0 || count == sorted.size) return sorted

        val filtered = FloatArray(count)
        var idx = 0
        for (v in sorted) {
            if (v in low..high) {
                filtered[idx++] = v
            }
        }
        return filtered
    }

    private fun medianSorted(sorted: FloatArray): Float {
        val n = sorted.size
        if (n == 0) return 0f
        val mid = n ushr 1
        return if ((n and 1) == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) * 0.5f
        }
    }

    private fun iqrSorted(sorted: FloatArray): Float {
        if (sorted.size < 2) return 0f
        val q1 = percentileSorted(sorted, 0.25f)
        val q3 = percentileSorted(sorted, 0.75f)
        return (q3 - q1).coerceAtLeast(0f)
    }

    private fun percentileSorted(sorted: FloatArray, p: Float): Float {
        val n = sorted.size
        if (n == 0) return 0f
        if (n == 1) return sorted[0]
        val pos = p.coerceIn(0f, 1f) * (n - 1)
        val lo = pos.toInt()
        val hi = (lo + 1).coerceAtMost(n - 1)
        val frac = pos - lo
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }
}
