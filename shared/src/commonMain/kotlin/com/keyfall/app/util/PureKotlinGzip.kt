package com.keyfall.app.util

/**
 * Pure-Kotlin RFC 1952 GZIP codec using RFC 1951 stored DEFLATE blocks (`BTYPE=00`).
 * Fully interoperable with `java.util.zip.GZIPInputStream` on Android/JVM and zlib on iOS,
 * enabling binary `.kfmir` cache persistence on Kotlin/Wasm without external JS compression libs.
 */
object PureKotlinGzip {
    private const val MAX_BLOCK_LEN = 65535
    private const val GZIP_HEADER_LEN = 10
    private const val GZIP_TRAILER_LEN = 8

    private const val FLG_FHCRC = 0x02
    private const val FLG_FEXTRA = 0x04
    private const val FLG_FNAME = 0x08
    private const val FLG_FCOMMENT = 0x10

    fun compressStoredGzip(raw: ByteArray): ByteArray {
        val blockCount = if (raw.isEmpty()) 1 else (raw.size + MAX_BLOCK_LEN - 1) / MAX_BLOCK_LEN
        val totalLen = GZIP_HEADER_LEN + blockCount * 5 + raw.size + GZIP_TRAILER_LEN
        val out = ByteArray(totalLen)
        var pos = 0

        // RFC 1952 10-byte header
        out[pos++] = 0x1F.toByte()
        out[pos++] = 0x8B.toByte()
        out[pos++] = 0x08.toByte() // CM = DEFLATE
        out[pos++] = 0x00.toByte() // FLG = none
        out[pos++] = 0x00.toByte() // MTIME
        out[pos++] = 0x00.toByte()
        out[pos++] = 0x00.toByte()
        out[pos++] = 0x00.toByte()
        out[pos++] = 0x00.toByte() // XFL
        out[pos++] = 0xFF.toByte() // OS = unknown

        var srcPos = 0
        for (b in 0 until blockCount) {
            val isLast = b == blockCount - 1
            val len = minOf(MAX_BLOCK_LEN, raw.size - srcPos)
            val nlen = len.inv() and 0xFFFF

            out[pos++] = if (isLast) 0x01.toByte() else 0x00.toByte() // BFINAL | BTYPE=00
            out[pos++] = (len and 0xFF).toByte()
            out[pos++] = ((len ushr 8) and 0xFF).toByte()
            out[pos++] = (nlen and 0xFF).toByte()
            out[pos++] = ((nlen ushr 8) and 0xFF).toByte()

            if (len > 0) {
                raw.copyInto(out, destinationOffset = pos, startIndex = srcPos, endIndex = srcPos + len)
                pos += len
                srcPos += len
            }
        }

        val crc = Crc32.compute(raw, 0, raw.size)
        writeLe32(out, pos, crc)
        writeLe32(out, pos + 4, raw.size)
        return out
    }

    fun decompressStoredGzip(compressed: ByteArray, maxBytes: Int): ByteArray? {
        if (compressed.size < GZIP_HEADER_LEN + GZIP_TRAILER_LEN || maxBytes < 0) return null
        if ((compressed[0].toInt() and 0xFF) != 0x1F ||
            (compressed[1].toInt() and 0xFF) != 0x8B ||
            (compressed[2].toInt() and 0xFF) != 0x08
        ) {
            return null
        }

        val flags = compressed[3].toInt() and 0xFF
        val dataEnd = compressed.size - GZIP_TRAILER_LEN
        var pos = GZIP_HEADER_LEN

        if ((flags and FLG_FEXTRA) != 0) {
            if (pos + 2 > dataEnd) return null
            val xlen = readLe16(compressed, pos)
            pos += 2 + xlen
            if (pos > dataEnd) return null
        }
        if ((flags and FLG_FNAME) != 0) {
            pos = skipNullTerminated(compressed, pos, dataEnd) ?: return null
        }
        if ((flags and FLG_FCOMMENT) != 0) {
            pos = skipNullTerminated(compressed, pos, dataEnd) ?: return null
        }
        if ((flags and FLG_FHCRC) != 0) {
            pos += 2
            if (pos > dataEnd) return null
        }

        val chunks = ArrayList<ByteArray>()
        var totalOut = 0
        var done = false

        while (!done) {
            if (pos + 5 > dataEnd) return null
            val header = compressed[pos++].toInt() and 0xFF
            val bfinal = (header and 0x01) != 0
            val btype = (header ushr 1) and 0x03
            if (btype != 0) return null // Only stored blocks supported

            val len = readLe16(compressed, pos)
            val nlen = readLe16(compressed, pos + 2)
            pos += 4
            if ((len xor 0xFFFF) != nlen) return null
            if (pos + len > dataEnd) return null
            if (totalOut.toLong() + len.toLong() > maxBytes.toLong()) return null

            if (len > 0) {
                chunks.add(compressed.copyOfRange(pos, pos + len))
                pos += len
                totalOut += len
            }
            done = bfinal
        }

        val result = ByteArray(totalOut)
        var off = 0
        for (chunk in chunks) {
            chunk.copyInto(result, off)
            off += chunk.size
        }

        val expectedCrc = readLe32(compressed, dataEnd)
        val expectedSize = readLe32(compressed, dataEnd + 4)
        if (totalOut != expectedSize) return null
        if (Crc32.compute(result, 0, result.size) != expectedCrc) return null
        return result
    }

    private fun skipNullTerminated(buf: ByteArray, start: Int, limit: Int): Int? {
        var p = start
        while (p < limit) {
            if (buf[p++].toInt() == 0) return p
        }
        return null
    }

    private fun readLe16(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun readLe32(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeLe32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
