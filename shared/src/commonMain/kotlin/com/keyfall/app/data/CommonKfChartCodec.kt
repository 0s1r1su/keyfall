package com.keyfall.app.data

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.Crc32
import com.keyfall.app.util.LittleEndianBuffer
import com.keyfall.app.util.PlatformFs

/**
 * Pure-Kotlin multiplatform little-endian binary codec for `.kfchart` v5 synthesized beatmap caches.
 */
object CommonKfChartCodec {
    private const val TAG = "KfChartBinaryCodec"
    const val HEADER_SIZE_BYTES = 20

    private const val NOTE_FIXED_BYTES = 12
    private const val HOLD_NODE_BYTES = 5
    private const val FLAG_IS_CHORD = 1 shl 0
    private const val FLAG_IS_ACCOMPANIMENT = 1 shl 1
    private const val FLAG_IS_GOLD = 1 shl 2
    private const val MAX_NOTES = 200_000L
    private const val MAX_HOLD_NODES = 255
    private const val MAX_FILE_BYTES = 16L * 1024L * 1024L

    fun chartPathFor(
        chartsDirPath: String,
        trackId: String,
        difficulty: Difficulty,
        gripMode: GripMode,
    ): String {
        val base = chartsDirPath.trimEnd('/')
        return "$base/${trackId}_${difficulty.name}_${gripMode.name}_v2.kfchart"
    }

    fun encode(
        notes: List<TimedBeatNote>,
        durationSec: Float,
        difficulty: Difficulty,
        gripMode: GripMode,
    ): ByteArray {
        val noteCount = notes.size
        require(noteCount.toLong() <= MAX_NOTES) { "noteCount exceeds maximum: $noteCount" }

        var payloadSizeLong = 0L
        for (i in 0 until noteCount) {
            val holdCount = notes[i].holdPath.size.coerceAtMost(MAX_HOLD_NODES)
            payloadSizeLong += NOTE_FIXED_BYTES.toLong() + holdCount.toLong() * HOLD_NODE_BYTES.toLong()
        }
        require(HEADER_SIZE_BYTES.toLong() + payloadSizeLong <= MAX_FILE_BYTES) {
            "Chart payload exceeds maximum size: $payloadSizeLong"
        }

        val payloadSize = payloadSizeLong.toInt()
        val raw = ByteArray(HEADER_SIZE_BYTES + payloadSize)
        val bb = LittleEndianBuffer(raw, HEADER_SIZE_BYTES)

        for (i in 0 until noteCount) {
            val note = notes[i]
            val safeChordLane = if (note.isChord && note.chordLane in 0..3) note.chordLane else -1
            var flags = 0
            if (note.isChord) flags = flags or FLAG_IS_CHORD
            if (note.isAccompaniment) flags = flags or FLAG_IS_ACCOMPANIMENT
            if (note.isGold) flags = flags or FLAG_IS_GOLD

            val holdPath = note.holdPath
            val holdCount = holdPath.size.coerceAtMost(MAX_HOLD_NODES)

            bb.putFloat(if (note.timeSec.isFinite()) note.timeSec else 0f)
            bb.putFloat(if (note.durationSec.isFinite()) note.durationSec else 0f)
            bb.putByte(note.lane.coerceIn(0, 3).toByte())
            bb.putByte(flags.toByte())
            bb.putByte(safeChordLane.toByte())
            bb.putByte(holdCount.toByte())

            for (h in 0 until holdCount) {
                val node = holdPath[h]
                val p = if (node.progress.isFinite()) node.progress.coerceIn(0f, 1f) else 0f
                bb.putFloat(p)
                bb.putByte(node.lane.coerceIn(0, 3).toByte())
            }
        }

        val crcVal = Crc32.compute(raw, HEADER_SIZE_BYTES, payloadSize)
        bb.setPosition(0)
        bb.putInt(KfMirData.KFCHART_MAGIC)
        bb.putShort(KfMirData.CHART_SCHEMA_VERSION.toShort())
        bb.putByte(difficulty.ordinal.toByte())
        bb.putByte(gripMode.ordinal.toByte())
        bb.putInt(noteCount)
        bb.putFloat(if (durationSec.isFinite()) durationSec else 0f)
        bb.putInt(crcVal)
        return raw
    }

    fun decode(
        raw: ByteArray,
        expectedDifficulty: Difficulty,
        expectedGripMode: GripMode,
    ): List<TimedBeatNote>? {
        if (raw.size < HEADER_SIZE_BYTES || raw.size.toLong() > MAX_FILE_BYTES) return null
        return try {
            val bb = LittleEndianBuffer(raw)
            if (bb.getInt() != KfMirData.KFCHART_MAGIC) return null
            val schemaVersion = bb.getShort().toInt() and 0xFFFF
            if (schemaVersion != KfMirData.CHART_SCHEMA_VERSION) return null

            val diffOrdinal = bb.getByte().toInt() and 0xFF
            val gripOrdinal = bb.getByte().toInt() and 0xFF
            if (diffOrdinal != expectedDifficulty.ordinal || gripOrdinal != expectedGripMode.ordinal) {
                return null
            }

            val noteCountU = bb.getInt().toLong() and 0xFFFFFFFFL
            if (noteCountU !in 0L..MAX_NOTES) return null

            val durationSec = bb.getFloat()
            if (!durationSec.isFinite() || durationSec < 0f) return null

            val expectedCrc = bb.getInt()
            val payloadSize = raw.size - HEADER_SIZE_BYTES
            if (payloadSize.toLong() < noteCountU * NOTE_FIXED_BYTES.toLong()) return null
            if (Crc32.compute(raw, HEADER_SIZE_BYTES, payloadSize) != expectedCrc) return null

            val noteCount = noteCountU.toInt()
            val notes = ArrayList<TimedBeatNote>(noteCount)
            for (i in 0 until noteCount) {
                if (bb.remaining < NOTE_FIXED_BYTES) return null
                val timeSec = bb.getFloat()
                val noteDurationSec = bb.getFloat()
                val lane = (bb.getByte().toInt() and 0xFF).coerceIn(0, 3)
                val flags = bb.getByte().toInt() and 0xFF
                val rawChordLane = bb.getByte().toInt()
                val holdNodeCount = bb.getByte().toInt() and 0xFF

                if (!timeSec.isFinite() || !noteDurationSec.isFinite()) return null
                if (bb.remaining < holdNodeCount * HOLD_NODE_BYTES) return null

                val holdPath = if (holdNodeCount > 0) {
                    val nodes = ArrayList<HoldNode>(holdNodeCount)
                    for (h in 0 until holdNodeCount) {
                        val progress = bb.getFloat()
                        val nodeLane = (bb.getByte().toInt() and 0xFF).coerceIn(0, 3)
                        if (!progress.isFinite()) return null
                        nodes.add(HoldNode(progress = progress.coerceIn(0f, 1f), lane = nodeLane))
                    }
                    nodes
                } else {
                    emptyList()
                }

                val isChord = (flags and FLAG_IS_CHORD) != 0
                val isAccompaniment = (flags and FLAG_IS_ACCOMPANIMENT) != 0
                val isGold = (flags and FLAG_IS_GOLD) != 0
                val validChordLane = if (isChord && rawChordLane in 0..3) rawChordLane else -1

                notes.add(
                    TimedBeatNote(
                        timeSec = timeSec,
                        durationSec = noteDurationSec,
                        lane = lane,
                        holdPath = holdPath,
                        isChord = isChord,
                        chordLane = validChordLane,
                        isAccompaniment = isAccompaniment,
                        isGold = isGold,
                    )
                )
            }
            if (bb.remaining != 0) return null
            notes
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to decode .kfchart payload", e)
            null
        }
    }

    fun writePath(
        path: String,
        notes: List<TimedBeatNote>,
        durationSec: Float,
        difficulty: Difficulty,
        gripMode: GripMode,
    ) {
        PlatformFs.writeBytesAtomic(path, encode(notes, durationSec, difficulty, gripMode))
    }

    fun readPath(
        path: String,
        expectedDifficulty: Difficulty,
        expectedGripMode: GripMode,
    ): List<TimedBeatNote>? {
        if (!PlatformFs.isFile(path)) return null
        val len = PlatformFs.fileLength(path)
        if (len < HEADER_SIZE_BYTES.toLong() || len > MAX_FILE_BYTES) return null
        val raw = PlatformFs.readBytes(path) ?: return null
        return decode(raw, expectedDifficulty, expectedGripMode)
    }
}
