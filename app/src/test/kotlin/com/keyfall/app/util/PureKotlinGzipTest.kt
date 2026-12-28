package com.keyfall.app.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream

class PureKotlinGzipTest {
    @Test
    fun roundTrip_emptySmallAndMultiBlock() {
        val cases = listOf(
            ByteArray(0),
            "Keyfall v2.0.0 .kfmir payload".encodeToByteArray(),
            ByteArray(200_000) { i -> ((i * 37 + 13) and 0xFF).toByte() },
        )

        for (raw in cases) {
            val gz = PureKotlinGzip.compressStoredGzip(raw)
            val decoded = PureKotlinGzip.decompressStoredGzip(gz, maxBytes = raw.size + 16)
            assertArrayEquals(raw, decoded)

            val jvmDecoded = GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }
            assertArrayEquals(raw, jvmDecoded)
        }
    }

    @Test
    fun decompress_rejectsCorruptAndOversized() {
        val raw = ByteArray(1024) { it.toByte() }
        val gz = PureKotlinGzip.compressStoredGzip(raw)

        // Exceeds maxBytes
        assertNull(PureKotlinGzip.decompressStoredGzip(gz, maxBytes = 512))

        // Corrupted CRC byte
        val badCrc = gz.copyOf()
        badCrc[badCrc.size - 6] = (badCrc[badCrc.size - 6].toInt() xor 0xFF).toByte()
        assertNull(PureKotlinGzip.decompressStoredGzip(badCrc, maxBytes = 4096))
    }
}
