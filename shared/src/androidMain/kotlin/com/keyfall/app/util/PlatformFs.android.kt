package com.keyfall.app.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

actual object PlatformFs {
    private const val IO_BUFFER_BYTES = 16 * 1024
    private const val TAG = "PlatformFs"
    private val tmpCounter = AtomicLong(0L)

    actual fun exists(path: String): Boolean = File(path).exists()

    actual fun isFile(path: String): Boolean = File(path).isFile

    actual fun fileLength(path: String): Long = File(path).length()

    actual fun mkdirs(dirPath: String) {
        File(dirPath).mkdirs()
    }

    actual fun readBytes(path: String): ByteArray? {
        val f = File(path)
        if (!f.exists() || !f.isFile) return null
        return try {
            f.readBytes()
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read bytes from $path", e)
            null
        }
    }

    actual fun readTextUtf8(path: String): String? {
        val f = File(path)
        if (!f.exists() || !f.isFile) return null
        return f.readText(Charsets.UTF_8)
    }

    actual fun writeBytesAtomic(path: String, bytes: ByteArray) {
        val absFile = File(path).absoluteFile
        val parent = absFile.parentFile
        parent?.mkdirs()
        val tmpFile = File(parent, "${absFile.name}.${tmpCounter.incrementAndGet()}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    absFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                AppLog.w(TAG, "ATOMIC_MOVE unsupported for ${absFile.name}; falling back to REPLACE_EXISTING", e)
                Files.move(
                    tmpFile.toPath(),
                    absFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            val legacyTmp = File(parent, "${absFile.name}.tmp")
            if (legacyTmp.exists()) {
                legacyTmp.delete()
            }
        } catch (e: Exception) {
            if (tmpFile.exists() && !tmpFile.delete()) {
                AppLog.w(TAG, "Failed to delete temp file ${tmpFile.name}")
            }
            throw e
        }
    }

    actual fun writeTextAtomic(path: String, text: String) {
        writeBytesAtomic(path, text.encodeToByteArray())
    }

    actual fun moveReplace(srcPath: String, dstPath: String): Boolean {
        val src = File(srcPath)
        val dst = File(dstPath)
        dst.parentFile?.mkdirs()
        return try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (e: Exception) {
            AppLog.w(TAG, "Files.move failed while moving $srcPath -> $dstPath, trying renameTo", e)
            src.renameTo(dst)
        }
    }

    actual fun delete(path: String): Boolean = File(path).delete()

    actual fun listFiles(dirPath: String): List<String> =
        File(dirPath).listFiles()?.map { it.absolutePath } ?: emptyList()

    actual fun parentDir(path: String): String? = File(path).parentFile?.absolutePath

    actual fun fileName(path: String): String = File(path).name

    actual fun gzipCompress(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(raw.size / 2 + 64)
        GZIPOutputStream(out, IO_BUFFER_BYTES).use { gz ->
            gz.write(raw)
            gz.finish()
        }
        return out.toByteArray()
    }

    actual fun gunzipDecompress(compressed: ByteArray, maxBytes: Int): ByteArray? {
        return try {
            GZIPInputStream(ByteArrayInputStream(compressed), IO_BUFFER_BYTES).use { inp ->
                val out = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024).coerceAtLeast(1024))
                val chunk = ByteArray(IO_BUFFER_BYTES)
                var total = 0
                while (true) {
                    val n = inp.read(chunk)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(chunk, 0, n)
                }
                out.toByteArray()
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "GZIP decompress failed", e)
            null
        }
    }
}
