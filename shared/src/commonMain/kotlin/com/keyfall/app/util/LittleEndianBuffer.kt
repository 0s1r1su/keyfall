package com.keyfall.app.util

/**
 * Pure-Kotlin little-endian byte buffer replacing `java.nio.ByteBuffer` in multiplatform binary codecs.
 */
class LittleEndianBuffer(
    private val data: ByteArray,
    private var pos: Int = 0,
) {
    val size: Int get() = data.size
    val position: Int get() = pos
    val remaining: Int get() = data.size - pos

    fun setPosition(newPos: Int) {
        pos = newPos
    }

    fun array(): ByteArray = data

    fun putByte(value: Byte) {
        data[pos++] = value
    }

    fun putShort(value: Short) {
        val v = value.toInt()
        data[pos++] = (v and 0xFF).toByte()
        data[pos++] = ((v ushr 8) and 0xFF).toByte()
    }

    fun putInt(value: Int) {
        data[pos++] = (value and 0xFF).toByte()
        data[pos++] = ((value ushr 8) and 0xFF).toByte()
        data[pos++] = ((value ushr 16) and 0xFF).toByte()
        data[pos++] = ((value ushr 24) and 0xFF).toByte()
    }

    fun putFloat(value: Float) {
        putInt(value.toRawBits())
    }

    fun getByte(): Byte = data[pos++]

    fun getShort(): Short {
        val b0 = data[pos++].toInt() and 0xFF
        val b1 = data[pos++].toInt() and 0xFF
        return (b0 or (b1 shl 8)).toShort()
    }

    fun getInt(): Int {
        val b0 = data[pos++].toInt() and 0xFF
        val b1 = data[pos++].toInt() and 0xFF
        val b2 = data[pos++].toInt() and 0xFF
        val b3 = data[pos++].toInt() and 0xFF
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    fun getFloat(): Float = Float.fromBits(getInt())
}
