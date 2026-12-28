package com.keyfall.app.util

/**
 * Pure-Kotlin IEEE 802.3 CRC32 checksum (bit-exact with `java.util.zip.CRC32` and `zlib::crc32`).
 */
object Crc32 {
    private val TABLE: IntArray = IntArray(256) { i ->
        var c = i
        repeat(8) {
            c = if ((c and 1) != 0) (c ushr 1) xor 0xEDB88320.toInt() else (c ushr 1)
        }
        c
    }

    fun compute(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var c = -1 // 0xFFFFFFFF
        val end = offset + length
        for (i in offset until end) {
            val idx = (c xor (bytes[i].toInt() and 0xFF)) and 0xFF
            c = (c ushr 8) xor TABLE[idx]
        }
        return c.inv()
    }
}
