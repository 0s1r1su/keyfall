package com.keyfall.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.keyfall.app.util.AppLog
import java.io.File

actual object PlatformAlbumArt {
    private const val TAG = "PlatformAlbumArt"

    actual fun decodeBlurredBackdrop(artPath: String): ImageBitmap? =
        decodeBlurredBackdropBitmap(artPath)?.asImageBitmap()

    actual fun decodeThumbnail(artPath: String): ImageBitmap? {
        if (artPath.isBlank()) return null
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeFile(artPath, opts)?.asImageBitmap()
        } catch (_: Exception) {
            null
        }
    }

    fun decodeBlurredBackdropBitmap(artPath: String): Bitmap? {
        if (artPath.isBlank()) return null
        val file = File(artPath)
        if (!file.exists() || !file.isFile) return null

        val size = AlbumArtMath.BACKDROP_SIZE_PX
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
            repeat(AlbumArtMath.BACKDROP_BLUR_PASSES) {
                AlbumArtMath.boxBlurHorizontal(pixels, scratch, size, AlbumArtMath.BACKDROP_BLUR_RADIUS)
                AlbumArtMath.boxBlurVertical(scratch, pixels, size, AlbumArtMath.BACKDROP_BLUR_RADIUS)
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
}
