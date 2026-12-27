package com.keyfall.app.data

import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.game.Difficulty
import com.keyfall.app.game.HoldNode
import com.keyfall.app.mir.GripMode
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.util.AppLog
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * Pure-Kotlin/JVM little-endian binary codec for `.kfchart` v2 synthesized beatmap caches.
 *
 * Header layout (20 bytes, little-endian):
 * - magic: UInt32 (0x3243464B = "KFC2")
 * - schemaVersion: UInt16 (2)
 * - difficultyOrdinal: UInt8
 * - gripModeOrdinal: UInt8
 * - noteCount: UInt32
 * - durationSec: Float32
 * - crc32Payload: UInt32 (CRC32 over all payload bytes after byte 20)
 *
 * Payload: `noteCount` compact records:
 * - timeSec: Float32
 * - durationSec: Float32
 * - lane: UInt8
 * - flags: UInt8 (bit 0 = isChord, bit 1 = isAccompaniment, bit 2 = isGold)
 * - chordLane: Int8
 * - holdNodeCount: UInt8
 * - holdNodes[holdNodeCount]: { progress: Float32, lane: UInt8 }
 */
object KfChartBinaryCodec {

    private const val TAG = "KfChartBinaryCodec"

    const val HEADER_SIZE_BYTES = 20

    private const val NOTE_FIXED_BYTES = 12 // Float32 + Float32 + UInt8 + UInt8 + Int8 + UInt8
    private const val HOLD_NODE_BYTES = 5   // Float32 + UInt8

    private const val FLAG_IS_CHORD = 1 shl 0
    private const val FLAG_IS_ACCOMPANIMENT = 1 shl 1
    private const val FLAG_IS_GOLD = 1 shl 2

    private const val MAX_NOTES = 200_000L
    private const val MAX_HOLD_NODES = 255
    private const val MAX_FILE_BYTES = 16L * 1024L * 1024L
    private val tempFileCounter = AtomicLong(0L)

    fun chartFileFor(
        chartsDir: File,
        trackId: String,
        difficulty: Difficulty,
        gripMode: GripMode,
    ): File = File(chartsDir, "${trackId}_${difficulty.name}_${gripMode.name}_v2.kfchart")

    /**
     * Atomically writes [notes] to [file] using the `.kfchart` v2 little-endian binary format.
     */
    fun write(
        file: File,
        notes: List<TimedBeatNote>,
        durationSec: Float,
        difficulty: Difficulty,
        gripMode: GripMode,
    ) {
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
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(HEADER_SIZE_BYTES)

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
            bb.put(note.lane.coerceIn(0, 3).toByte())
            bb.put(flags.toByte())
            bb.put(safeChordLane.toByte())
            bb.put(holdCount.toByte())

            for (h in 0 until holdCount) {
                val node = holdPath[h]
                val p = if (node.progress.isFinite()) node.progress.coerceIn(0f, 1f) else 0f
                bb.putFloat(p)
                bb.put(node.lane.coerceIn(0, 3).toByte())
            }
        }

        val crc = CRC32()
        crc.update(raw, HEADER_SIZE_BYTES, payloadSize)

        bb.position(0)
        bb.putInt(KfMirData.KFCHART_MAGIC)
        bb.putShort(KfMirData.CHART_SCHEMA_VERSION.toShort())
        bb.put(difficulty.ordinal.toByte())
        bb.put(gripMode.ordinal.toByte())
        bb.putInt(noteCount)
        bb.putFloat(if (durationSec.isFinite()) durationSec else 0f)
        bb.putInt(crc.value.toInt())

        writeAtomically(file, raw)
    }

    /**
     * Reads and validates a `.kfchart` v2 file for [expectedDifficulty] and [expectedGripMode].
     * Returns `null` on missing file, magic/version/mode mismatch, truncation, trailing bytes, or CRC mismatch.
     */
    fun read(
        file: File,
        expectedDifficulty: Difficulty,
        expectedGripMode: GripMode,
    ): List<TimedBeatNote>? {
        if (!file.exists() || !file.isFile) return null
        return try {
            val fileLen = file.length()
            if (fileLen < HEADER_SIZE_BYTES.toLong() || fileLen > MAX_FILE_BYTES) return null

            val raw = file.readBytes()
            if (raw.size < HEADER_SIZE_BYTES) return null

            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val magic = bb.getInt()
            if (magic != KfMirData.KFCHART_MAGIC) return null

            val schemaVersion = bb.getShort().toInt() and 0xFFFF
            if (schemaVersion != KfMirData.CHART_SCHEMA_VERSION) return null

            val diffOrdinal = bb.get().toInt() and 0xFF
            val gripOrdinal = bb.get().toInt() and 0xFF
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

            val crc = CRC32()
            crc.update(raw, HEADER_SIZE_BYTES, payloadSize)
            if (crc.value.toInt() != expectedCrc) return null

            val noteCount = noteCountU.toInt()
            val notes = ArrayList<TimedBeatNote>(noteCount)
            for (i in 0 until noteCount) {
                if (bb.remaining() < NOTE_FIXED_BYTES) return null
                val timeSec = bb.getFloat()
                val noteDurationSec = bb.getFloat()
                val lane = (bb.get().toInt() and 0xFF).coerceIn(0, 3)
                val flags = bb.get().toInt() and 0xFF
                val rawChordLane = bb.get().toInt() // signed Int8
                val holdNodeCount = bb.get().toInt() and 0xFF

                if (!timeSec.isFinite() || !noteDurationSec.isFinite()) return null
                if (bb.remaining() < holdNodeCount * HOLD_NODE_BYTES) return null

                val holdPath = if (holdNodeCount > 0) {
                    val nodes = ArrayList<HoldNode>(holdNodeCount)
                    for (h in 0 until holdNodeCount) {
                        val progress = bb.getFloat()
                        val nodeLane = (bb.get().toInt() and 0xFF).coerceIn(0, 3)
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

            if (bb.remaining() != 0) return null
            notes
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read .kfchart cache ${file.name}", e)
            null
        }
    }

    private fun writeAtomically(file: File, bytes: ByteArray) {
        val absFile = file.absoluteFile
        val parent = absFile.parentFile
        parent?.mkdirs()
        val tmpFile = File(parent, "${absFile.name}.${tempFileCounter.incrementAndGet()}.${System.nanoTime()}.tmp")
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
        } catch (e: Exception) {
            if (tmpFile.exists() && !tmpFile.delete()) {
                AppLog.w(TAG, "Failed to delete temp file ${tmpFile.name}")
            }
            throw e
        }
    }
}
