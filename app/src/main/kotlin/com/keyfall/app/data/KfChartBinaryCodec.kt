package com.keyfall.app.data

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import com.keyfall.app.mir.GripMode
import java.io.File

/**
 * Android `java.io.File` convenience wrapper delegating to multiplatform [CommonKfChartCodec].
 */
object KfChartBinaryCodec {
    const val HEADER_SIZE_BYTES = CommonKfChartCodec.HEADER_SIZE_BYTES

    fun chartFileFor(
        chartsDir: File,
        trackId: String,
        difficulty: Difficulty,
        gripMode: GripMode,
    ): File = File(CommonKfChartCodec.chartPathFor(chartsDir.absolutePath, trackId, difficulty, gripMode))

    fun write(
        file: File,
        notes: List<TimedBeatNote>,
        durationSec: Float,
        difficulty: Difficulty,
        gripMode: GripMode,
    ) = CommonKfChartCodec.writePath(file.absolutePath, notes, durationSec, difficulty, gripMode)

    fun read(
        file: File,
        expectedDifficulty: Difficulty,
        expectedGripMode: GripMode,
    ): List<TimedBeatNote>? = CommonKfChartCodec.readPath(file.absolutePath, expectedDifficulty, expectedGripMode)
}
