package com.keyfall.app.data

import com.keyfall.app.mir.KfMirData
import java.io.File

/**
 * Android `java.io.File` convenience wrapper delegating to multiplatform [CommonKfMirCodec].
 */
object KfMirBinaryCodec {
    const val HEADER_SIZE_BYTES = CommonKfMirCodec.HEADER_SIZE_BYTES
    const val NUM_TRACKS = CommonKfMirCodec.NUM_TRACKS

    fun sidecarFileFor(audioFilePath: String): File = File(CommonKfMirCodec.sidecarPathFor(audioFilePath))

    fun write(file: File, data: KfMirData) = CommonKfMirCodec.writePath(file.absolutePath, data)

    fun read(file: File): KfMirData? = CommonKfMirCodec.readPath(file.absolutePath)

    fun floatToHalf(value: Float): Short = CommonKfMirCodec.floatToHalf(value)

    fun halfToFloat(half: Short): Float = CommonKfMirCodec.halfToFloat(half)
}
