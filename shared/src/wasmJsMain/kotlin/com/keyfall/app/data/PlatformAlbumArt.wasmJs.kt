package com.keyfall.app.data

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect

actual object PlatformAlbumArt {
    private const val TAG = "PlatformAlbumArt"

    actual fun decodeBlurredBackdrop(artPath: String): ImageBitmap? {
        if (artPath.isBlank()) return null
        val bytes = PlatformFs.readBytes(artPath) ?: return null
        if (bytes.isEmpty()) return null
        return try {
            val size = AlbumArtMath.BACKDROP_SIZE_PX
            val src = Image.makeFromEncoded(bytes)
            val info = ImageInfo(size, size, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
            val bmp = Bitmap()
            bmp.allocPixels(info)
            val canvas = Canvas(bmp)
            canvas.drawImageRect(
                image = src,
                src = Rect.makeWH(src.width.toFloat(), src.height.toFloat()),
                dst = Rect.makeWH(size.toFloat(), size.toFloat()),
            )
            val rgba = bmp.readPixels(info, size * 4, 0, 0) ?: return null

            val pixels = IntArray(size * size)
            var j = 0
            for (i in pixels.indices) {
                val r = rgba[j++].toInt() and 0xFF
                val g = rgba[j++].toInt() and 0xFF
                val b = rgba[j++].toInt() and 0xFF
                val a = rgba[j++].toInt() and 0xFF
                pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }

            val scratch = IntArray(size * size)
            repeat(AlbumArtMath.BACKDROP_BLUR_PASSES) {
                AlbumArtMath.boxBlurHorizontal(pixels, scratch, size, AlbumArtMath.BACKDROP_BLUR_RADIUS)
                AlbumArtMath.boxBlurVertical(scratch, pixels, size, AlbumArtMath.BACKDROP_BLUR_RADIUS)
            }

            var out = 0
            for (p in pixels) {
                rgba[out++] = ((p ushr 16) and 0xFF).toByte()
                rgba[out++] = ((p ushr 8) and 0xFF).toByte()
                rgba[out++] = (p and 0xFF).toByte()
                rgba[out++] = 0xFF.toByte()
            }
            Image.makeRaster(info, rgba, size * 4).toComposeImageBitmap()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to decode blurred backdrop for $artPath", e)
            null
        }
    }

    actual fun decodeThumbnail(artPath: String): ImageBitmap? {
        if (artPath.isBlank()) return null
        val bytes = PlatformFs.readBytes(artPath) ?: return null
        if (bytes.isEmpty()) return null
        return try {
            Image.makeFromEncoded(bytes).toComposeImageBitmap()
        } catch (_: Exception) {
            null
        }
    }
}
