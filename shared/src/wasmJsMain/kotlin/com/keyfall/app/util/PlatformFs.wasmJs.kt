package com.keyfall.app.util

actual object PlatformFs {
    actual fun exists(path: String): Boolean = WebHost.vfsExists(path)

    actual fun isFile(path: String): Boolean = WebHost.vfsIsFile(path)

    actual fun fileLength(path: String): Long = WebHost.vfsLength(path)

    actual fun mkdirs(dirPath: String) = WebHost.vfsMkdirs(dirPath)

    actual fun readBytes(path: String): ByteArray? = WebHost.vfsReadBytes(path)

    actual fun readTextUtf8(path: String): String? =
        WebHost.vfsReadBytes(path)?.decodeToString()

    actual fun writeBytesAtomic(path: String, bytes: ByteArray) =
        WebHost.vfsWriteBytes(path, bytes)

    actual fun writeTextAtomic(path: String, text: String) =
        WebHost.vfsWriteBytes(path, text.encodeToByteArray())

    actual fun moveReplace(srcPath: String, dstPath: String): Boolean =
        WebHost.vfsMove(srcPath, dstPath)

    actual fun delete(path: String): Boolean = WebHost.vfsDelete(path)

    actual fun listFiles(dirPath: String): List<String> = WebHost.vfsList(dirPath)

    actual fun parentDir(path: String): String? {
        val clean = path.trimEnd('/')
        val idx = clean.lastIndexOf('/')
        return if (idx > 0) clean.substring(0, idx) else null
    }

    actual fun fileName(path: String): String =
        path.trimEnd('/').substringAfterLast('/')

    actual fun gzipCompress(raw: ByteArray): ByteArray =
        PureKotlinGzip.compressStoredGzip(raw)

    actual fun gunzipDecompress(compressed: ByteArray, maxBytes: Int): ByteArray? =
        PureKotlinGzip.decompressStoredGzip(compressed, maxBytes)
}
