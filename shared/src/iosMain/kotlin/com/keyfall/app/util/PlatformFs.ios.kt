@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.keyfall.app.util

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.writeToFile
import platform.posix.memcpy
import platform.zlib.Z_DEFAULT_COMPRESSION
import platform.zlib.Z_DEFAULT_STRATEGY
import platform.zlib.Z_DEFLATED
import platform.zlib.Z_FINISH
import platform.zlib.Z_OK
import platform.zlib.Z_STREAM_END
import platform.zlib.deflate
import platform.zlib.deflateEnd
import platform.zlib.deflateInit2_
import platform.zlib.inflate
import platform.zlib.inflateEnd
import platform.zlib.inflateInit2_
import platform.zlib.z_stream

actual object PlatformFs {
    private const val TAG = "PlatformFs"
    private const val GZIP_WINDOW_BITS = 15 + 16
    private val fm: NSFileManager get() = NSFileManager.defaultManager

    actual fun exists(path: String): Boolean = fm.fileExistsAtPath(path)

    actual fun isFile(path: String): Boolean = memScoped {
        // Check existence via attributes (NSFileTypeRegular)
        val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return false
        val type = attrs["NSFileType"] as? String
        type == "NSFileTypeRegular"
    }

    actual fun fileLength(path: String): Long {
        val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return 0L
        return (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
    }

    actual fun mkdirs(dirPath: String) {
        fm.createDirectoryAtPath(
            path = dirPath,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
    }

    actual fun readBytes(path: String): ByteArray? {
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        val len = data.length.toInt()
        if (len == 0) return ByteArray(0)
        val out = ByteArray(len)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), data.bytes, data.length)
        }
        return out
    }

    actual fun readTextUtf8(path: String): String? {
        val bytes = readBytes(path) ?: return null
        return bytes.decodeToString()
    }

    actual fun writeBytesAtomic(path: String, bytes: ByteArray) {
        parentDir(path)?.let(::mkdirs)
        val nsData = if (bytes.isEmpty()) {
            NSData()
        } else {
            bytes.usePinned { pinned ->
                NSData.dataWithBytes(pinned.addressOf(0), bytes.size.toULong())
            }
        }
        val ok = nsData.writeToFile(path, atomically = true)
        if (!ok) {
            AppLog.w(TAG, "NSData.writeToFile failed for $path")
        }
    }

    actual fun writeTextAtomic(path: String, text: String) {
        writeBytesAtomic(path, text.encodeToByteArray())
    }

    actual fun moveReplace(srcPath: String, dstPath: String): Boolean {
        parentDir(dstPath)?.let(::mkdirs)
        if (fm.fileExistsAtPath(dstPath)) {
            fm.removeItemAtPath(dstPath, error = null)
        }
        return fm.moveItemAtPath(srcPath, toPath = dstPath, error = null)
    }

    actual fun delete(path: String): Boolean =
        fm.removeItemAtPath(path, error = null)

    actual fun listFiles(dirPath: String): List<String> {
        val names = fm.contentsOfDirectoryAtPath(dirPath, error = null) ?: return emptyList()
        val base = dirPath.trimEnd('/')
        return names.mapNotNull { entry ->
            (entry as? String)?.let { "$base/$it" }
        }
    }

    actual fun parentDir(path: String): String? {
        val url = NSURL.fileURLWithPath(path).URLByDeletingLastPathComponent ?: return null
        return url.path
    }

    actual fun fileName(path: String): String =
        NSURL.fileURLWithPath(path).lastPathComponent ?: path.substringAfterLast('/')

    actual fun gzipCompress(raw: ByteArray): ByteArray = memScoped {
        val stream = alloc<z_stream>()
        val initRc = deflateInit2_(
            strm = stream.ptr,
            level = Z_DEFAULT_COMPRESSION,
            method = Z_DEFLATED,
            windowBits = GZIP_WINDOW_BITS,
            memLevel = 8,
            strategy = Z_DEFAULT_STRATEGY,
            version = platform.zlib.ZLIB_VERSION,
            stream_size = kotlinx.cinterop.sizeOf<z_stream>().toInt(),
        )
        if (initRc != Z_OK) {
            error("zlib deflateInit2 failed: $initRc")
        }
        try {
            val outChunks = ArrayList<ByteArray>()
            val outBuf = ByteArray(16 * 1024)
            var totalOut = 0

            val inputPinned = if (raw.isNotEmpty()) raw.usePinned { pinned ->
                stream.next_in = pinned.addressOf(0).reinterpret()
                stream.avail_in = raw.size.toUInt()
                runDeflateLoop(stream, outBuf, outChunks) { totalOut += it }
            } else {
                stream.next_in = null
                stream.avail_in = 0u
                runDeflateLoop(stream, outBuf, outChunks) { totalOut += it }
            }
            if (!inputPinned) error("zlib deflate failed")

            val result = ByteArray(totalOut)
            var offset = 0
            for (chunk in outChunks) {
                chunk.copyInto(result, offset)
                offset += chunk.size
            }
            result
        } finally {
            deflateEnd(stream.ptr)
        }
    }

    private fun runDeflateLoop(
        stream: z_stream,
        outBuf: ByteArray,
        outChunks: MutableList<ByteArray>,
        onBytes: (Int) -> Unit,
    ): Boolean {
        while (true) {
            val status = outBuf.usePinned { pinned ->
                stream.next_out = pinned.addressOf(0).reinterpret()
                stream.avail_out = outBuf.size.toUInt()
                val rc = deflate(stream.ptr, Z_FINISH)
                if (rc != Z_OK && rc != Z_STREAM_END) return@usePinned -1
                val count = outBuf.size - stream.avail_out.toInt()
                if (count > 0) {
                    outChunks.add(outBuf.copyOf(count))
                    onBytes(count)
                }
                if (rc == Z_STREAM_END) -2 else count
            }
            if (status == -1) return false
            if (status == -2) return true
        }
    }

    actual fun gunzipDecompress(compressed: ByteArray, maxBytes: Int): ByteArray? = memScoped {
        if (compressed.isEmpty() || maxBytes <= 0) return null
        val stream = alloc<z_stream>()
        val initRc = inflateInit2_(
            strm = stream.ptr,
            windowBits = GZIP_WINDOW_BITS,
            version = platform.zlib.ZLIB_VERSION,
            stream_size = kotlinx.cinterop.sizeOf<z_stream>().toInt(),
        )
        if (initRc != Z_OK) return null
        try {
            val outChunks = ArrayList<ByteArray>()
            val outBuf = ByteArray(16 * 1024)
            var totalOut = 0
            val ok = compressed.usePinned { inPinned ->
                stream.next_in = inPinned.addressOf(0).reinterpret()
                stream.avail_in = compressed.size.toUInt()
                while (true) {
                    var streamDone = false
                    val produced = outBuf.usePinned { outPinned ->
                        stream.next_out = outPinned.addressOf(0).reinterpret()
                        stream.avail_out = outBuf.size.toUInt()
                        val rc = inflate(stream.ptr, 0)
                        if (rc != Z_OK && rc != Z_STREAM_END) return@usePinned -1
                        val count = outBuf.size - stream.avail_out.toInt()
                        if (count > 0) {
                            totalOut += count
                            if (totalOut > maxBytes) return@usePinned -2
                            outChunks.add(outBuf.copyOf(count))
                        }
                        if (rc == Z_STREAM_END) streamDone = true
                        count
                    }
                    if (produced < 0) return@usePinned false
                    if (streamDone) return@usePinned true
                    if (produced == 0 && stream.avail_in == 0u) return@usePinned false
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
            if (!ok) return null
            val result = ByteArray(totalOut)
            var offset = 0
            for (chunk in outChunks) {
                chunk.copyInto(result, offset)
                offset += chunk.size
            }
            result
        } finally {
            inflateEnd(stream.ptr)
        }
    }
}
