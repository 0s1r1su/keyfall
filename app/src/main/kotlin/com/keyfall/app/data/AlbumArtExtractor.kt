package com.keyfall.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.compose.runtime.Immutable
import com.keyfall.app.util.AppLog
import java.io.File
import java.io.FileOutputStream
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
 * Pure-Kotlin pixel color quantizer + Android ID3 embedded album art extractor.
 * Extracts embedded artwork from MP3/FLAC/M4A files, writes a compact 384px JPEG cache,
 * and computes vibrant accent colors for [com.keyfall.app.ui.theme.GameTheme.ALBUM_ADAPTIVE].
 */
object AlbumArtExtractor {
    private const val TAG = "AlbumArtExtractor"
    private const val MAX_THUMB_PX = 384
    private const val BACKDROP_SIZE_PX = 64
    private const val BACKDROP_BLUR_RADIUS = 6
    private const val BACKDROP_BLUR_PASSES = 3

    fun artCacheFileFor(audioFilePath: String): File = File("$audioFilePath.art.jpg")
    fun paletteCacheFileFor(audioFilePath: String): File = File("$audioFilePath.pal")

    fun extractAndCache(audioFile: File): ExtractedAlbumArt? {
        val artFile = artCacheFileFor(audioFile.absolutePath)
        val palFile = paletteCacheFileFor(audioFile.absolutePath)
        if (artFile.exists() && palFile.exists()) {
            readPaletteFile(palFile)?.let { cachedPal ->
                return ExtractedAlbumArt(artFile.absolutePath, cachedPal)
            }
        }

        val embeddedBytes = readEmbeddedPictureBytes(audioFile) ?: return null
        val bitmap = decodeScaledBitmap(embeddedBytes, MAX_THUMB_PX) ?: return null
        return try {
            artFile.parentFile?.mkdirs()
            FileOutputStream(artFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos)
            }
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val palette = extractDominantColorsFromPixels(pixels)
            writePaletteFile(palFile, palette)
            ExtractedAlbumArt(artFile.absolutePath, palette)
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to cache album art for ${audioFile.name}", e)
            null
        } finally {
            bitmap.recycle()
        }
    }

    fun loadCachedPalette(audioFilePath: String): AlbumPalette? =
        readPaletteFile(paletteCacheFileFor(audioFilePath))

    /**
     * Decodes [artPath] safely into a smooth 64x64 ARGB_8888 bitmap blurred with 3 passes of
     * separable horizontal + vertical box blur (`radius = 6`), using zero RenderScript and
     * reusing scratch buffers across passes. Returns `null` if blank, missing, or corrupt.
     */
    fun decodeBlurredBackdropBitmap(artPath: String): Bitmap? {
        if (artPath.isBlank()) return null
        val file = File(artPath)
        if (!file.exists() || !file.isFile) return null

        val size = BACKDROP_SIZE_PX
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        var result: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample > size * 2 || bounds.outHeight / sample > size * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            if (decoded.width <= 0 || decoded.height <= 0) return null

            scaled = if (decoded.width == size && decoded.height == size) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, size, size, true)
            }
            val pixels = IntArray(size * size)
            scaled.getPixels(pixels, 0, size, 0, 0, size, size)

            if (scaled !== decoded) {
                scaled.recycle()
                scaled = null
            }
            decoded.recycle()
            decoded = null

            val scratch = IntArray(size * size)
            repeat(BACKDROP_BLUR_PASSES) {
                boxBlurHorizontal(pixels, scratch, size, BACKDROP_BLUR_RADIUS)
                boxBlurVertical(scratch, pixels, size, BACKDROP_BLUR_RADIUS)
            }

            result = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            result.setPixels(pixels, 0, size, 0, 0, size, size)
            val completed = result
            result = null
            completed
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to decode blurred backdrop for ${file.name}", e)
            result?.recycle()
            null
        } finally {
            if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (decoded != null && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, size: Int, radius: Int) {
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

    private fun boxBlurVertical(src: IntArray, dst: IntArray, size: Int, radius: Int) {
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

    private fun readEmbeddedPictureBytes(audioFile: File): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(audioFile.absolutePath)
            retriever.embeddedPicture
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read embedded art from ${audioFile.name}", e)
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun decodeScaledBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        if (decoded.width <= maxDim && decoded.height <= maxDim) return decoded
        val scale = maxDim.toFloat() / maxOf(decoded.width, decoded.height)
        val w = (decoded.width * scale).toInt().coerceAtLeast(1)
        val h = (decoded.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun writePaletteFile(file: File, palette: AlbumPalette) {
        try {
            file.writeText("${palette.primaryArgb},${palette.secondaryArgb},${palette.backgroundTintArgb}")
        } catch (_: Exception) {
        }
    }

    private fun readPaletteFile(file: File): AlbumPalette? {
        if (!file.exists()) return null
        return try {
            val parts = file.readText().trim().split(',')
            if (parts.size != 3) return null
            AlbumPalette(
                primaryArgb = parts[0].toInt(),
                secondaryArgb = parts[1].toInt(),
                backgroundTintArgb = parts[2].toInt(),
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Pure-Kotlin hue-bucket dominant vibrant color extractor.
     * Prefers saturated, luminous colors over dark/gray backgrounds and produces
     * a primary accent, contrasting secondary accent, and deep background tint.
     */
    internal fun extractDominantColorsFromPixels(pixels: IntArray): AlbumPalette {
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
