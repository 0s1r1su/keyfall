@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.keyfall.app.data

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.PlatformFs
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.AVFoundation.AVMetadataCommonKeyArtist
import platform.AVFoundation.AVMetadataCommonKeyArtwork
import platform.AVFoundation.AVMetadataCommonKeyTitle
import platform.AVFoundation.AVMetadataItem
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.commonKey
import platform.AVFoundation.commonMetadata
import platform.AVFoundation.dataValue
import platform.AVFoundation.stringValue
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.kCGBitmapByteOrder32Big
import platform.Foundation.NSData
import platform.Foundation.NSURL
import platform.Foundation.dataWithBytes
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.posix.memcpy
import kotlin.math.max
import kotlin.math.roundToInt

actual object PlatformAlbumArt {
    private const val TAG = "PlatformAlbumArt"

    actual fun decodeBlurredBackdrop(artPath: String): ImageBitmap? {
        if (artPath.isBlank() || !PlatformFs.isFile(artPath)) return null
        return try {
            val size = AlbumArtMath.BACKDROP_SIZE_PX
            val image = UIImage.imageWithContentsOfFile(artPath) ?: return null
            val pixels = renderImageToArgb(image, size, size) ?: return null
            val scratch = IntArray(size * size)
            repeat(AlbumArtMath.BACKDROP_BLUR_PASSES) {
                AlbumArtMath.boxBlurHorizontal(pixels, scratch, size, AlbumArtMath.BACKDROP_BLUR_RADIUS)
                AlbumArtMath.boxBlurVertical(scratch, pixels, size, AlbumArtMath.BACKDROP_BLUR_RADIUS)
            }
            val rgba = ByteArray(size * size * 4)
            var out = 0
            for (p in pixels) {
                rgba[out++] = ((p ushr 16) and 0xFF).toByte()
                rgba[out++] = ((p ushr 8) and 0xFF).toByte()
                rgba[out++] = (p and 0xFF).toByte()
                rgba[out++] = 0xFF.toByte()
            }
            val info = ImageInfo(size, size, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
            Image.makeRaster(info, rgba, size * 4).toComposeImageBitmap()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to decode blurred backdrop for $artPath", e)
            null
        }
    }

    actual fun decodeThumbnail(artPath: String): ImageBitmap? {
        if (artPath.isBlank() || !PlatformFs.isFile(artPath)) return null
        return try {
            val bytes = PlatformFs.readBytes(artPath) ?: return null
            if (bytes.isEmpty()) return null
            Image.makeFromEncoded(bytes).toComposeImageBitmap()
        } catch (_: Exception) {
            null
        }
    }

    internal fun renderImageToArgb(image: UIImage, targetW: Int, targetH: Int): IntArray? {
        val cgImage = image.CGImage ?: return null
        if (targetW <= 0 || targetH <= 0) return null
        val rgba = ByteArray(targetW * targetH * 4)
        val colorSpace = CGColorSpaceCreateDeviceRGB() ?: return null
        try {
            val ok = rgba.usePinned { pinned ->
                val bitmapInfo = CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big
                val ctx = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = targetW.toULong(),
                    height = targetH.toULong(),
                    bitsPerComponent = 8u,
                    bytesPerRow = (targetW * 4).toULong(),
                    space = colorSpace,
                    bitmapInfo = bitmapInfo,
                ) ?: return@usePinned false
                try {
                    CGContextDrawImage(
                        c = ctx,
                        rect = CGRectMake(0.0, 0.0, targetW.toDouble(), targetH.toDouble()),
                        image = cgImage,
                    )
                    true
                } finally {
                    CGContextRelease(ctx)
                }
            }
            if (!ok) return null
        } finally {
            CGColorSpaceRelease(colorSpace)
        }

        val argb = IntArray(targetW * targetH)
        var i = 0
        var j = 0
        while (i < argb.size) {
            val r = rgba[j++].toInt() and 0xFF
            val g = rgba[j++].toInt() and 0xFF
            val b = rgba[j++].toInt() and 0xFF
            val a = rgba[j++].toInt() and 0xFF
            argb[i++] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return argb
    }

    internal fun scaleImageToJpegBytes(image: UIImage, maxDim: Int): Pair<ByteArray, IntArray>? {
        val cgImage = image.CGImage ?: return null
        val dims = image.size.useContents { Pair(width, height) }
        val srcW = dims.first.coerceAtLeast(1.0)
        val srcH = dims.second.coerceAtLeast(1.0)
        val maxSrc = max(srcW, srcH)
        val scale = if (maxSrc > maxDim.toDouble()) maxDim.toDouble() / maxSrc else 1.0
        val outW = (srcW * scale).roundToInt().coerceAtLeast(1)
        val outH = (srcH * scale).roundToInt().coerceAtLeast(1)

        val rgba = ByteArray(outW * outH * 4)
        val colorSpace = CGColorSpaceCreateDeviceRGB() ?: return null
        val jpegBytes = try {
            rgba.usePinned { pinned ->
                val bitmapInfo = CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value or kCGBitmapByteOrder32Big
                val ctx = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = outW.toULong(),
                    height = outH.toULong(),
                    bitsPerComponent = 8u,
                    bytesPerRow = (outW * 4).toULong(),
                    space = colorSpace,
                    bitmapInfo = bitmapInfo,
                ) ?: return@usePinned null
                try {
                    CGContextDrawImage(
                        c = ctx,
                        rect = CGRectMake(0.0, 0.0, outW.toDouble(), outH.toDouble()),
                        image = cgImage,
                    )
                    val scaledCg = CGBitmapContextCreateImage(ctx) ?: return@usePinned null
                    try {
                        val scaledImg = UIImage.imageWithCGImage(scaledCg)
                        val nsData = UIImageJPEGRepresentation(scaledImg, 0.9) ?: return@usePinned null
                        nsDataToByteArray(nsData)
                    } finally {
                        CGImageRelease(scaledCg)
                    }
                } finally {
                    CGContextRelease(ctx)
                }
            }
        } finally {
            CGColorSpaceRelease(colorSpace)
        } ?: return null

        val argb = IntArray(outW * outH)
        var i = 0
        var j = 0
        while (i < argb.size) {
            val r = rgba[j++].toInt() and 0xFF
            val g = rgba[j++].toInt() and 0xFF
            val b = rgba[j++].toInt() and 0xFF
            val a = rgba[j++].toInt() and 0xFF
            argb[i++] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return jpegBytes to argb
    }

    internal fun nsDataToByteArray(data: NSData): ByteArray {
        val len = data.length.toInt()
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), data.bytes, data.length)
        }
        return out
    }

    internal fun byteArrayToNsData(bytes: ByteArray): NSData =
        if (bytes.isEmpty()) {
            NSData()
        } else {
            bytes.usePinned { pinned ->
                NSData.dataWithBytes(pinned.addressOf(0), bytes.size.toULong())
            }
        }
}

data class IosAudioMetadata(
    val title: String?,
    val artist: String?,
)

/**
 * Extracts embedded ID3/MP4 title, artist, and album artwork on iOS via `AVURLAsset`.
 */
object IosAlbumArtExtractor {
    private const val TAG = "IosAlbumArtExtractor"

    fun artCachePathFor(audioFilePath: String): String = "$audioFilePath.art.jpg"
    fun paletteCachePathFor(audioFilePath: String): String = "$audioFilePath.pal"

    fun readMetadata(audioFilePath: String): IosAudioMetadata {
        return try {
            val url = NSURL.fileURLWithPath(audioFilePath)
            val asset = AVURLAsset.URLAssetWithURL(url, options = null)
            var title: String? = null
            var artist: String? = null
            for (rawItem in asset.commonMetadata) {
                val item = rawItem as? AVMetadataItem ?: continue
                when (item.commonKey) {
                    AVMetadataCommonKeyTitle -> if (title.isNullOrBlank()) title = item.stringValue?.trim()
                    AVMetadataCommonKeyArtist -> if (artist.isNullOrBlank()) artist = item.stringValue?.trim()
                }
            }
            IosAudioMetadata(title = title?.takeIf { it.isNotBlank() }, artist = artist?.takeIf { it.isNotBlank() })
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read metadata for $audioFilePath", e)
            IosAudioMetadata(null, null)
        }
    }

    fun extractAndCache(audioFilePath: String): ExtractedAlbumArt? {
        val artPath = artCachePathFor(audioFilePath)
        val palPath = paletteCachePathFor(audioFilePath)
        if (PlatformFs.isFile(artPath) && PlatformFs.isFile(palPath)) {
            loadCachedPalette(audioFilePath)?.let { cached ->
                return ExtractedAlbumArt(artPath, cached)
            }
        }

        val embedded = readEmbeddedArtworkData(audioFilePath) ?: return null
        val image = UIImage.imageWithData(embedded) ?: return null
        val (jpegBytes, argbPixels) = PlatformAlbumArt.scaleImageToJpegBytes(image, AlbumArtMath.MAX_THUMB_PX)
            ?: return null
        return try {
            PlatformFs.writeBytesAtomic(artPath, jpegBytes)
            val palette = AlbumArtMath.extractDominantColorsFromPixels(argbPixels)
            PlatformFs.writeTextAtomic(
                palPath,
                "${palette.primaryArgb},${palette.secondaryArgb},${palette.backgroundTintArgb}",
            )
            ExtractedAlbumArt(artPath, palette)
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to cache album art for $audioFilePath", e)
            null
        }
    }

    fun loadCachedPalette(audioFilePath: String): AlbumPalette? {
        val raw = PlatformFs.readTextUtf8(paletteCachePathFor(audioFilePath)) ?: return null
        val parts = raw.trim().split(',')
        if (parts.size != 3) return null
        return try {
            AlbumPalette(
                primaryArgb = parts[0].toInt(),
                secondaryArgb = parts[1].toInt(),
                backgroundTintArgb = parts[2].toInt(),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun readEmbeddedArtworkData(audioFilePath: String): NSData? = try {
        val url = NSURL.fileURLWithPath(audioFilePath)
        val asset = AVURLAsset.URLAssetWithURL(url, options = null)
        var result: NSData? = null
        for (rawItem in asset.commonMetadata) {
            val item = rawItem as? AVMetadataItem ?: continue
            if (item.commonKey == AVMetadataCommonKeyArtwork) {
                val data = item.dataValue
                if (data != null && data.length > 0uL) {
                    result = data
                    break
                }
            }
        }
        result
    } catch (e: Exception) {
        AppLog.w(TAG, "Failed to extract embedded artwork from $audioFilePath", e)
        null
    }
}
