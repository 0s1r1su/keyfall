package com.keyfall.app.data

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import kotlin.math.abs

@Immutable
data class AlbumPalette(
    val primaryArgb: Int,
    val secondaryArgb: Int,
    val backgroundTintArgb: Int,
)

data class ExtractedAlbumArt(
    val artPath: String,
    val palette: AlbumPalette,
)

/**
 * Pure-Kotlin pixel color quantizer and separable box blur shared across Android & iOS.
 */
object AlbumArtMath {
    const val MAX_THUMB_PX = 384
    const val BACKDROP_SIZE_PX = 64
    const val BACKDROP_BLUR_RADIUS = 6
    const val BACKDROP_BLUR_PASSES = 3

    fun boxBlurHorizontal(src: IntArray, dst: IntArray, size: Int, radius: Int) {
        val window = radius * 2 + 1
        val maxIdx = size - 1
        for (y in 0 until size) {
            val rowOffset = y * size
            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (k in -radius..radius) {
                val p = src[rowOffset + k.coerceIn(0, maxIdx)]
                sumA += (p ushr 24) and 0xFF
                sumR += (p ushr 16) and 0xFF
                sumG += (p ushr 8) and 0xFF
                sumB += p and 0xFF
            }
            for (x in 0 until size) {
                val a = (sumA + radius) / window
                val r = (sumR + radius) / window
                val g = (sumG + radius) / window
                val b = (sumB + radius) / window
                dst[rowOffset + x] = (a shl 24) or (r shl 16) or (g shl 8) or b

                val addP = src[rowOffset + (x + radius + 1).coerceAtMost(maxIdx)]
                val remP = src[rowOffset + (x - radius).coerceAtLeast(0)]
                sumA += ((addP ushr 24) and 0xFF) - ((remP ushr 24) and 0xFF)
                sumR += ((addP ushr 16) and 0xFF) - ((remP ushr 16) and 0xFF)
                sumG += ((addP ushr 8) and 0xFF) - ((remP ushr 8) and 0xFF)
                sumB += (addP and 0xFF) - (remP and 0xFF)
            }
        }
    }

    fun boxBlurVertical(src: IntArray, dst: IntArray, size: Int, radius: Int) {
        val window = radius * 2 + 1
        val maxIdx = size - 1
        for (x in 0 until size) {
            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (k in -radius..radius) {
                val p = src[k.coerceIn(0, maxIdx) * size + x]
                sumA += (p ushr 24) and 0xFF
                sumR += (p ushr 16) and 0xFF
                sumG += (p ushr 8) and 0xFF
                sumB += p and 0xFF
            }
            for (y in 0 until size) {
                val a = (sumA + radius) / window
                val r = (sumR + radius) / window
                val g = (sumG + radius) / window
                val b = (sumB + radius) / window
                dst[y * size + x] = (a shl 24) or (r shl 16) or (g shl 8) or b

                val addP = src[(y + radius + 1).coerceAtMost(maxIdx) * size + x]
                val remP = src[(y - radius).coerceAtLeast(0) * size + x]
                sumA += ((addP ushr 24) and 0xFF) - ((remP ushr 24) and 0xFF)
                sumR += ((addP ushr 16) and 0xFF) - ((remP ushr 16) and 0xFF)
                sumG += ((addP ushr 8) and 0xFF) - ((remP ushr 8) and 0xFF)
                sumB += (addP and 0xFF) - (remP and 0xFF)
            }
        }
    }

    /**
     * Pure-Kotlin hue-bucket dominant vibrant color extractor.
     */
    fun extractDominantColorsFromPixels(pixels: IntArray): AlbumPalette {
        if (pixels.isEmpty()) {
            return AlbumPalette(
                primaryArgb = 0xFF38BDF8.toInt(),
                secondaryArgb = 0xFFA855F7.toInt(),
                backgroundTintArgb = 0xFF0E1629.toInt(),
            )
        }

        val hueBuckets = 12
        val bucketWeight = FloatArray(hueBuckets)
        val bucketR = FloatArray(hueBuckets)
        val bucketG = FloatArray(hueBuckets)
        val bucketB = FloatArray(hueBuckets)

        var totalR = 0f
        var totalG = 0f
        var totalB = 0f
        var totalCount = 0

        val step = maxOf(1, pixels.size / 4096)
        var idx = 0
        while (idx < pixels.size) {
            val argb = pixels[idx]
            val a = (argb ushr 24) and 0xFF
            if (a >= 128) {
                val r = ((argb ushr 16) and 0xFF) / 255f
                val g = ((argb ushr 8) and 0xFF) / 255f
                val b = (argb and 0xFF) / 255f
                totalR += r
                totalG += g
                totalB += b
                totalCount++

                val maxC = maxOf(r, g, b)
                val minC = minOf(r, g, b)
                val delta = maxC - minC
                val sat = if (maxC > 1e-4f) delta / maxC else 0f
                if (sat > 0.16f && maxC > 0.18f && minC < 0.92f) {
                    val hue = when {
                        delta < 1e-5f -> 0f
                        maxC == r -> (((g - b) / delta) % 6f + 6f) % 6f
                        maxC == g -> ((b - r) / delta) + 2f
                        else -> ((r - g) / delta) + 4f
                    }
                    val bucket = ((hue / 6f) * hueBuckets).toInt().coerceIn(0, hueBuckets - 1)
                    val weight = sat * sat * (0.4f + maxC * 0.6f)
                    bucketWeight[bucket] += weight
                    bucketR[bucket] += r * weight
                    bucketG[bucket] += g * weight
                    bucketB[bucket] += b * weight
                }
            }
            idx += step
        }

        var bestBucket = -1
        var bestW = 0f
        for (b in 0 until hueBuckets) {
            if (bucketWeight[b] > bestW) {
                bestW = bucketWeight[b]
                bestBucket = b
            }
        }

        val primary = if (bestBucket >= 0 && bestW > 0f) {
            boostVibrancy(
                bucketR[bestBucket] / bestW,
                bucketG[bestBucket] / bestW,
                bucketB[bestBucket] / bestW,
            )
        } else if (totalCount > 0) {
            boostVibrancy(totalR / totalCount, totalG / totalCount, totalB / totalCount)
        } else {
            0xFF38BDF8.toInt()
        }

        var secondBucket = -1
        var secondW = 0f
        for (b in 0 until hueBuckets) {
            if (bestBucket >= 0) {
                val dist = minOf(abs(b - bestBucket), hueBuckets - abs(b - bestBucket))
                if (dist < 2) continue
            }
            if (bucketWeight[b] > secondW) {
                secondW = bucketWeight[b]
                secondBucket = b
            }
        }

        val secondary = if (secondBucket >= 0 && secondW > bestW * 0.12f) {
            boostVibrancy(
                bucketR[secondBucket] / secondW,
                bucketG[secondBucket] / secondW,
                bucketB[secondBucket] / secondW,
            )
        } else {
            shiftHueComp(primary)
        }

        val pr = ((primary ushr 16) and 0xFF) * 0.18f
        val pg = ((primary ushr 8) and 0xFF) * 0.18f
        val pb = (primary and 0xFF) * 0.18f
        val bgTint = packRgb(
            (pr + 10f).toInt().coerceIn(8, 52),
            (pg + 12f).toInt().coerceIn(10, 52),
            (pb + 18f).toInt().coerceIn(14, 62),
        )

        return AlbumPalette(
            primaryArgb = primary,
            secondaryArgb = secondary,
            backgroundTintArgb = bgTint,
        )
    }

    private fun boostVibrancy(r0: Float, g0: Float, b0: Float): Int {
        val maxC = maxOf(r0, g0, b0, 0.001f)
        val scale = if (maxC < 0.72f) 0.85f / maxC else 1f
        val r = (r0 * scale).coerceIn(0.10f, 0.98f)
        val g = (g0 * scale).coerceIn(0.10f, 0.98f)
        val b = (b0 * scale).coerceIn(0.10f, 0.98f)
        return packRgb((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
    }

    private fun shiftHueComp(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return packRgb(
            ((b * 0.65f + r * 0.35f).toInt()).coerceIn(35, 245),
            ((r * 0.55f + g * 0.45f).toInt()).coerceIn(35, 245),
            ((g * 0.60f + b * 0.40f).toInt()).coerceIn(45, 250),
        )
    }

    private fun packRgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
}

/**
 * Multiplatform album-art decoder for Compose UI (`GameCanvas` blurred backdrop & `TrackCard` thumbnail).
 */
expect object PlatformAlbumArt {
    fun decodeBlurredBackdrop(artPath: String): ImageBitmap?
    fun decodeThumbnail(artPath: String): ImageBitmap?
}
