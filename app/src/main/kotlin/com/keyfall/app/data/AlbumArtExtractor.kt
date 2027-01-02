package com.keyfall.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.keyfall.app.util.AppLog
import java.io.File
import java.io.FileOutputStream

/**
 * Android ID3 embedded album art extractor delegating pixel quantization & blur to [AlbumArtMath].
 */
object AlbumArtExtractor {
    private const val TAG = "AlbumArtExtractor"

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
        return cacheFromImageBytes(audioFile, embeddedBytes)
    }

    fun cacheFromImageBytes(audioFile: File, imageBytes: ByteArray): ExtractedAlbumArt? {
        if (imageBytes.size < 16) return null
        val artFile = artCacheFileFor(audioFile.absolutePath)
        val palFile = paletteCacheFileFor(audioFile.absolutePath)
        val bitmap = decodeScaledBitmap(imageBytes, AlbumArtMath.MAX_THUMB_PX) ?: return null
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

    fun decodeBlurredBackdropBitmap(artPath: String): Bitmap? =
        PlatformAlbumArt.decodeBlurredBackdropBitmap(artPath)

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

    internal fun extractDominantColorsFromPixels(pixels: IntArray): AlbumPalette =
        AlbumArtMath.extractDominantColorsFromPixels(pixels)
}
