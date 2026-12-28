package com.keyfall.app.util

/**
 * Multiplatform filesystem & GZIP helper used by binary/JSON caches and `GameEngine`.
 */
expect object PlatformFs {
    fun exists(path: String): Boolean
    fun isFile(path: String): Boolean
    fun fileLength(path: String): Long
    fun mkdirs(dirPath: String)
    fun readBytes(path: String): ByteArray?
    fun readTextUtf8(path: String): String?
    fun writeBytesAtomic(path: String, bytes: ByteArray)
    fun writeTextAtomic(path: String, text: String)
    fun moveReplace(srcPath: String, dstPath: String): Boolean
    fun delete(path: String): Boolean
    fun listFiles(dirPath: String): List<String>
    fun parentDir(path: String): String?
    fun fileName(path: String): String
    fun gzipCompress(raw: ByteArray): ByteArray
    fun gunzipDecompress(compressed: ByteArray, maxBytes: Int): ByteArray?
}
