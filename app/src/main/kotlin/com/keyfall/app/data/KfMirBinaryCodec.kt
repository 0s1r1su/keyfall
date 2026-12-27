package com.keyfall.app.data

import com.keyfall.app.mir.BeatGridPoint
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.MotifLink
import com.keyfall.app.mir.SectionKind
import com.keyfall.app.mir.StructuralSection
import com.keyfall.app.mir.TimeSignature
import com.keyfall.app.util.AppLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Pure-Kotlin/JVM binary codec for `.kfmir` v2 files (GZIP-wrapped little-endian stream).
 *
 * Header layout (14 x 4-byte aligned = 56 bytes total: 52 metadata bytes + 4-byte CRC32):
 * - magic: UInt32 (0x324D464B = "KFM2")
 * - schemaVersion: UInt16 (2)
 * - flags: UInt16 (bit 0 = proMlUsed)
 * - sampleRate: UInt32 (22050)
 * - hopHz: UInt16 (100)
 * - numTracks: UInt16 (12)
 * - frameCount: UInt32
 * - durationSec: Float32
 * - primaryBpm: Float32
 * - timeSigNum: UInt8 (4, 3, 6)
 * - timeSigDen: UInt8 (4, 8)
 * - reserved: UInt16 (0)
 * - swingAlpha: Float32
 * - beatCount: UInt32
 * - sectionCount: UInt32
 * - motifLinkCount: UInt32
 * - goldCount: UInt32
 * - crc32Payload: UInt32 (CRC32 over all uncompressed payload bytes following the header)
 */
object KfMirBinaryCodec {

    private const val TAG = "KfMirBinaryCodec"

    const val HEADER_SIZE_BYTES = 56
    const val NUM_TRACKS = 12

    private const val FLAG_PRO_ML_USED = 1
    private const val FLAG_HAS_ML_GAMEPLAY = 2
    private const val NUM_ML_GAMEPLAY_TRACKS = 3
    private const val BEAT_RECORD_BYTES = 13     // Float32 + Int32 + UInt8 + Float32
    private const val SECTION_RECORD_BYTES = 21  // Float32 + Float32 + Int32 + Int32 + UInt8 + Float32
    private const val MOTIF_RECORD_BYTES = 13    // Int32 + Int32 + Float32 + UInt8
    private const val GOLD_RECORD_BYTES = 4      // Float32

    private const val MAX_HOP_HZ = 1000
    private const val MAX_FRAME_COUNT = 300_000L
    private const val MAX_BEATS = 100_000L
    private const val MAX_SECTIONS = 10_000L
    private const val MAX_MOTIF_LINKS = 50_000L
    private const val MAX_GOLD = 20_000L
    private const val MAX_PAYLOAD_BYTES = 64L * 1024L * 1024L

    private const val IO_BUFFER_BYTES = 16 * 1024
    private val tempFileCounter = AtomicLong(0L)

    fun sidecarFileFor(audioFilePath: String): File = File("$audioFilePath.kfmir")

    /**
     * Atomically writes [data] to [file] as a GZIP-compressed `.kfmir` v2 binary stream.
     */
    fun write(file: File, data: KfMirData) {
        val frameCount = data.frameCount
        require(frameCount >= 0) { "frameCount must be non-negative: $frameCount" }
        require(data.sampleRate > 0) { "sampleRate must be positive: ${data.sampleRate}" }
        require(data.hopHz in 1..MAX_HOP_HZ) { "hopHz out of range: ${data.hopHz}" }

        val tracks = arrayOf(
            data.onsetKick,
            data.onsetSnare,
            data.onsetHat,
            data.onsetMelody,
            data.harmonicEnergy,
            data.percussiveEnergy,
            data.spectralFlatness,
            data.pitchMidi,
            data.pitchConfidence,
            data.visBass,
            data.visMid,
            data.visHigh,
        )
        for (t in 0 until NUM_TRACKS) {
            require(tracks[t].size >= frameCount) {
                "Track $t length ${tracks[t].size} < frameCount $frameCount"
            }
        }

        val beatCount = data.beats.size
        val sectionCount = data.sections.size
        val motifLinkCount = data.motifLinks.size
        val goldCount = data.goldCandidateTimesSec.size
        val hasMlGameplay = data.mlNoteProb.size >= frameCount &&
            data.mlHoldProb.size >= frameCount &&
            data.mlChordProb.size >= frameCount &&
            frameCount > 0

        val payloadSizeLong = computePayloadSize(
            frameCount = frameCount.toLong(),
            beatCount = beatCount.toLong(),
            sectionCount = sectionCount.toLong(),
            motifLinkCount = motifLinkCount.toLong(),
            goldCount = goldCount.toLong(),
            hasMlGameplay = hasMlGameplay,
        )
        require(payloadSizeLong in 0L..MAX_PAYLOAD_BYTES) {
            "Payload size exceeds maximum limit: $payloadSizeLong"
        }

        val payloadSize = payloadSizeLong.toInt()
        val totalSize = HEADER_SIZE_BYTES + payloadSize
        val raw = ByteArray(totalSize)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(HEADER_SIZE_BYTES)

        // 12 frame-rate feature tracks as IEEE-754 float16
        for (t in 0 until NUM_TRACKS) {
            val src = tracks[t]
            for (i in 0 until frameCount) {
                bb.putShort(floatToHalf(src[i]))
            }
        }

        // Beat grid table
        for (i in 0 until beatCount) {
            val beat = data.beats[i]
            bb.putFloat(if (beat.timeSec.isFinite()) beat.timeSec else 0f)
            bb.putInt(beat.beatIndex)
            bb.put(if (beat.isDownbeat) 1 else 0)
            bb.putFloat(if (beat.localBpm.isFinite()) beat.localBpm else 0f)
        }

        // Structural sections table
        for (i in 0 until sectionCount) {
            val sec = data.sections[i]
            bb.putFloat(if (sec.startSec.isFinite()) sec.startSec else 0f)
            bb.putFloat(if (sec.endSec.isFinite()) sec.endSec else 0f)
            bb.putInt(sec.startBeatIdx)
            bb.putInt(sec.endBeatIdx)
            bb.put(sec.kind.ordinal.toByte())
            bb.putFloat(if (sec.energy.isFinite()) sec.energy else 0f)
        }

        // SSM motif links table
        for (i in 0 until motifLinkCount) {
            val link = data.motifLinks[i]
            bb.putInt(link.sourceSectionIdx)
            bb.putInt(link.targetSectionIdx)
            bb.putFloat(if (link.similarity.isFinite()) link.similarity else 0f)
            bb.put(if (link.mirrorLanes) 1 else 0)
        }

        // Gold candidate timestamps
        val goldTimes = data.goldCandidateTimesSec
        for (i in 0 until goldCount) {
            val t = goldTimes[i]
            bb.putFloat(if (t.isFinite()) t else 0f)
        }

        // Optional Keyfall-Net 100 Hz gameplay probability tracks (3 x float16)
        if (hasMlGameplay) {
            val mlTracks = arrayOf(data.mlNoteProb, data.mlHoldProb, data.mlChordProb)
            for (t in 0 until NUM_ML_GAMEPLAY_TRACKS) {
                val src = mlTracks[t]
                for (i in 0 until frameCount) {
                    bb.putShort(floatToHalf(src[i]))
                }
            }
        }

        val crc32 = CRC32()
        crc32.update(raw, HEADER_SIZE_BYTES, payloadSize)
        val payloadCrc = crc32.value.toInt()

        // Fill 56-byte header at offset 0
        val flags = (if (data.proMlUsed) FLAG_PRO_ML_USED else 0) or
            (if (hasMlGameplay) FLAG_HAS_ML_GAMEPLAY else 0)
        bb.position(0)
        bb.putInt(KfMirData.KFMIR_MAGIC)
        bb.putShort(KfMirData.CURRENT_SCHEMA_VERSION.toShort())
        bb.putShort(flags.toShort())
        bb.putInt(data.sampleRate)
        bb.putShort(data.hopHz.toShort())
        bb.putShort(NUM_TRACKS.toShort())
        bb.putInt(frameCount)
        bb.putFloat(if (data.durationSec.isFinite()) data.durationSec else 0f)
        bb.putFloat(if (data.primaryBpm.isFinite()) data.primaryBpm else 0f)
        bb.put(data.timeSignature.numerator.toByte())
        bb.put(data.timeSignature.denominator.toByte())
        bb.putShort(0) // reserved
        bb.putFloat(if (data.swingAlpha.isFinite()) data.swingAlpha else 0.5f)
        bb.putInt(beatCount)
        bb.putInt(sectionCount)
        bb.putInt(motifLinkCount)
        bb.putInt(goldCount)
        bb.putInt(payloadCrc)

        writeGzipAtomically(file, raw)
    }

    /**
     * Reads and validates a `.kfmir` v2 file. Returns `null` on missing file, magic/version
     * mismatch, invalid metadata, truncation, trailing garbage, or CRC32 mismatch.
     */
    fun read(file: File): KfMirData? {
        if (!file.exists() || !file.isFile) return null
        return try {
            GZIPInputStream(FileInputStream(file), IO_BUFFER_BYTES).use { inp ->
                val headerBytes = ByteArray(HEADER_SIZE_BYTES)
                if (!readExact(inp, headerBytes, HEADER_SIZE_BYTES)) return null

                val hb = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
                val magic = hb.getInt()
                if (magic != KfMirData.KFMIR_MAGIC) return null

                val schemaVersion = hb.getShort().toInt() and 0xFFFF
                if (schemaVersion != KfMirData.CURRENT_SCHEMA_VERSION) return null

                val flags = hb.getShort().toInt() and 0xFFFF
                val proMlUsed = (flags and FLAG_PRO_ML_USED) != 0
                val hasMlGameplay = (flags and FLAG_HAS_ML_GAMEPLAY) != 0

                val sampleRateU = hb.getInt().toLong() and 0xFFFFFFFFL
                if (sampleRateU !in 1L..384_000L) return null

                val hopHz = hb.getShort().toInt() and 0xFFFF
                if (hopHz !in 1..MAX_HOP_HZ) return null

                val numTracks = hb.getShort().toInt() and 0xFFFF
                if (numTracks != NUM_TRACKS) return null

                val frameCountU = hb.getInt().toLong() and 0xFFFFFFFFL
                if (frameCountU !in 0L..MAX_FRAME_COUNT) return null

                val durationSec = hb.getFloat()
                val primaryBpm = hb.getFloat()
                if (!durationSec.isFinite() || durationSec < 0f || !primaryBpm.isFinite()) return null

                val timeSigNum = hb.get().toInt() and 0xFF
                val timeSigDen = hb.get().toInt() and 0xFF
                val timeSignature = TimeSignature.entries.firstOrNull {
                    it.numerator == timeSigNum && it.denominator == timeSigDen
                } ?: return null

                hb.getShort() // reserved

                val swingAlpha = hb.getFloat()
                if (!swingAlpha.isFinite()) return null

                val beatCountU = hb.getInt().toLong() and 0xFFFFFFFFL
                val sectionCountU = hb.getInt().toLong() and 0xFFFFFFFFL
                val motifLinkCountU = hb.getInt().toLong() and 0xFFFFFFFFL
                val goldCountU = hb.getInt().toLong() and 0xFFFFFFFFL
                if (
                    beatCountU !in 0L..MAX_BEATS ||
                    sectionCountU !in 0L..MAX_SECTIONS ||
                    motifLinkCountU !in 0L..MAX_MOTIF_LINKS ||
                    goldCountU !in 0L..MAX_GOLD
                ) {
                    return null
                }

                val expectedCrc = hb.getInt()
                val expectedPayloadLong = computePayloadSize(
                    frameCount = frameCountU,
                    beatCount = beatCountU,
                    sectionCount = sectionCountU,
                    motifLinkCount = motifLinkCountU,
                    goldCount = goldCountU,
                    hasMlGameplay = hasMlGameplay,
                )
                if (expectedPayloadLong !in 0L..MAX_PAYLOAD_BYTES) return null

                val expectedPayloadSize = expectedPayloadLong.toInt()
                val payload = readPayloadAndVerifyCrc(inp, expectedPayloadSize, expectedCrc)
                    ?: return null

                val frameCount = frameCountU.toInt()
                val beatCount = beatCountU.toInt()
                val sectionCount = sectionCountU.toInt()
                val motifLinkCount = motifLinkCountU.toInt()
                val goldCount = goldCountU.toInt()

                val pb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)

                val tracks = Array(NUM_TRACKS) { FloatArray(frameCount) }
                for (t in 0 until NUM_TRACKS) {
                    val dst = tracks[t]
                    for (i in 0 until frameCount) {
                        dst[i] = halfToFloat(pb.getShort())
                    }
                }

                val beats = ArrayList<BeatGridPoint>(beatCount)
                for (i in 0 until beatCount) {
                    val timeSec = pb.getFloat()
                    val beatIndex = pb.getInt()
                    val isDownbeat = (pb.get().toInt() and 0xFF) != 0
                    val localBpm = pb.getFloat()
                    if (!timeSec.isFinite() || !localBpm.isFinite()) return null
                    beats.add(
                        BeatGridPoint(
                            timeSec = timeSec,
                            beatIndex = beatIndex,
                            isDownbeat = isDownbeat,
                            localBpm = localBpm,
                        )
                    )
                }

                val sectionKinds = SectionKind.entries
                val sections = ArrayList<StructuralSection>(sectionCount)
                for (i in 0 until sectionCount) {
                    val startSec = pb.getFloat()
                    val endSec = pb.getFloat()
                    val startBeatIdx = pb.getInt()
                    val endBeatIdx = pb.getInt()
                    val kindOrd = pb.get().toInt() and 0xFF
                    val energy = pb.getFloat()
                    if (
                        !startSec.isFinite() ||
                        !endSec.isFinite() ||
                        !energy.isFinite() ||
                        kindOrd >= sectionKinds.size
                    ) {
                        return null
                    }
                    sections.add(
                        StructuralSection(
                            startSec = startSec,
                            endSec = endSec,
                            startBeatIdx = startBeatIdx,
                            endBeatIdx = endBeatIdx,
                            kind = sectionKinds[kindOrd],
                            energy = energy,
                        )
                    )
                }

                val motifLinks = ArrayList<MotifLink>(motifLinkCount)
                for (i in 0 until motifLinkCount) {
                    val srcIdx = pb.getInt()
                    val dstIdx = pb.getInt()
                    val similarity = pb.getFloat()
                    val mirrorLanes = (pb.get().toInt() and 0xFF) != 0
                    if (!similarity.isFinite()) return null
                    motifLinks.add(
                        MotifLink(
                            sourceSectionIdx = srcIdx,
                            targetSectionIdx = dstIdx,
                            similarity = similarity,
                            mirrorLanes = mirrorLanes,
                        )
                    )
                }

                val goldCandidateTimesSec = FloatArray(goldCount)
                for (i in 0 until goldCount) {
                    val t = pb.getFloat()
                    if (!t.isFinite()) return null
                    goldCandidateTimesSec[i] = t
                }

                val mlNoteProb: FloatArray
                val mlHoldProb: FloatArray
                val mlChordProb: FloatArray
                if (hasMlGameplay) {
                    val mlTracks = Array(NUM_ML_GAMEPLAY_TRACKS) { FloatArray(frameCount) }
                    for (t in 0 until NUM_ML_GAMEPLAY_TRACKS) {
                        val dst = mlTracks[t]
                        for (i in 0 until frameCount) {
                            dst[i] = halfToFloat(pb.getShort())
                        }
                    }
                    mlNoteProb = mlTracks[0]
                    mlHoldProb = mlTracks[1]
                    mlChordProb = mlTracks[2]
                } else {
                    mlNoteProb = FloatArray(0)
                    mlHoldProb = FloatArray(0)
                    mlChordProb = FloatArray(0)
                }

                if (pb.remaining() != 0) return null

                KfMirData(
                    schemaVersion = schemaVersion,
                    sampleRate = sampleRateU.toInt(),
                    hopHz = hopHz,
                    frameCount = frameCount,
                    durationSec = durationSec,
                    primaryBpm = primaryBpm,
                    timeSignature = timeSignature,
                    swingAlpha = swingAlpha,
                    proMlUsed = proMlUsed,
                    onsetKick = tracks[0],
                    onsetSnare = tracks[1],
                    onsetHat = tracks[2],
                    onsetMelody = tracks[3],
                    harmonicEnergy = tracks[4],
                    percussiveEnergy = tracks[5],
                    spectralFlatness = tracks[6],
                    pitchMidi = tracks[7],
                    pitchConfidence = tracks[8],
                    visBass = tracks[9],
                    visMid = tracks[10],
                    visHigh = tracks[11],
                    beats = beats,
                    sections = sections,
                    motifLinks = motifLinks,
                    goldCandidateTimesSec = goldCandidateTimesSec,
                    mlNoteProb = mlNoteProb,
                    mlHoldProb = mlHoldProb,
                    mlChordProb = mlChordProb,
                )
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to read .kfmir cache ${file.name}", e)
            null
        }
    }

    /**
     * Converts an IEEE-754 binary32 float to binary16 half-precision bits using round-to-nearest-even.
     * Handles zero, subnormals, normals, overflow to +/-Inf, and clamps NaN to +0.0f.
     */
    fun floatToHalf(value: Float): Short {
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xFF
        val mant = bits and 0x007FFFFF

        if (exp == 0xFF) {
            return if (mant != 0) {
                0 // Clamp NaN to +0.0f
            } else {
                (sign or 0x7C00).toShort() // +/-Infinity
            }
        }

        val halfExp = exp - 112 // exp - 127 + 15
        if (halfExp >= 31) {
            return (sign or 0x7C00).toShort() // Overflow -> +/-Infinity
        }

        if (halfExp <= 0) {
            if (halfExp < -10) {
                return sign.toShort() // Underflow -> +/-0.0f
            }
            val sig = mant or 0x00800000
            val shift = 14 - halfExp // 14..24
            val halfBit = 1 shl (shift - 1)
            val remMask = (1 shl shift) - 1
            val rem = sig and remMask
            var q = sig ushr shift
            if (rem > halfBit || (rem == halfBit && (q and 1) != 0)) {
                q += 1
            }
            return (sign or q).toShort()
        }

        val halfMant = mant ushr 13
        val rem = mant and 0x1FFF
        var result = sign or (halfExp shl 10) or halfMant
        if (rem > 0x1000 || (rem == 0x1000 && (halfMant and 1) != 0)) {
            result += 1
        }
        return result.toShort()
    }

    /**
     * Converts IEEE-754 binary16 half-precision bits back to binary32 float.
     * Handles zero, subnormals, normals, +/-Inf, and clamps NaN to +0.0f.
     */
    fun halfToFloat(half: Short): Float {
        val h = half.toInt() and 0xFFFF
        val sign = (h and 0x8000) shl 16
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x03FF

        if (exp == 0) {
            if (mant == 0) {
                return Float.fromBits(sign) // +/-0.0f
            }
            var m = mant
            var e = 113 // 127 - 15 + 1
            while ((m and 0x0400) == 0) {
                m = m shl 1
                e--
            }
            m = m and 0x03FF
            return Float.fromBits(sign or (e shl 23) or (m shl 13))
        }

        if (exp == 0x1F) {
            return if (mant != 0) {
                0f // Clamp NaN to +0.0f
            } else {
                Float.fromBits(sign or 0x7F800000) // +/-Infinity
            }
        }

        return Float.fromBits(sign or ((exp + 112) shl 23) or (mant shl 13))
    }

    private fun computePayloadSize(
        frameCount: Long,
        beatCount: Long,
        sectionCount: Long,
        motifLinkCount: Long,
        goldCount: Long,
        hasMlGameplay: Boolean,
    ): Long {
        val tracksBytes = NUM_TRACKS.toLong() * frameCount * 2L
        val mlGameplayBytes = if (hasMlGameplay) NUM_ML_GAMEPLAY_TRACKS.toLong() * frameCount * 2L else 0L
        val beatsBytes = beatCount * BEAT_RECORD_BYTES.toLong()
        val sectionsBytes = sectionCount * SECTION_RECORD_BYTES.toLong()
        val motifBytes = motifLinkCount * MOTIF_RECORD_BYTES.toLong()
        val goldBytes = goldCount * GOLD_RECORD_BYTES.toLong()
        return tracksBytes + beatsBytes + sectionsBytes + motifBytes + goldBytes + mlGameplayBytes
    }

    private fun readExact(inp: InputStream, dst: ByteArray, length: Int): Boolean {
        var total = 0
        while (total < length) {
            val n = inp.read(dst, total, length - total)
            if (n < 0) return false
            total += n
        }
        return true
    }

    private fun readPayloadAndVerifyCrc(
        inp: InputStream,
        expectedSize: Int,
        expectedCrc: Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream(minOf(expectedSize, 64 * 1024))
        val chunk = ByteArray(IO_BUFFER_BYTES)
        val crc = CRC32()
        var total = 0

        while (total < expectedSize) {
            val toRead = minOf(chunk.size, expectedSize - total)
            val n = inp.read(chunk, 0, toRead)
            if (n < 0) return null // Truncated payload
            out.write(chunk, 0, n)
            crc.update(chunk, 0, n)
            total += n
        }

        // Reject trailing uncompressed garbage
        if (inp.read() != -1) return null

        if (crc.value.toInt() != expectedCrc) return null
        return out.toByteArray()
    }

    private fun writeGzipAtomically(file: File, uncompressed: ByteArray) {
        val absFile = file.absoluteFile
        val parent = absFile.parentFile
        parent?.mkdirs()
        val tmpFile = File(parent, "${absFile.name}.${tempFileCounter.incrementAndGet()}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                val gzip = GZIPOutputStream(fos, IO_BUFFER_BYTES)
                gzip.write(uncompressed)
                gzip.finish()
                gzip.flush()
                fos.flush()
                fos.fd.sync()
            }
            moveAtomically(tmpFile, absFile)
        } catch (e: Exception) {
            if (tmpFile.exists() && !tmpFile.delete()) {
                AppLog.w(TAG, "Failed to delete temp file ${tmpFile.name}")
            }
            throw e
        }
    }

    private fun moveAtomically(src: File, dst: File) {
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            AppLog.w(TAG, "ATOMIC_MOVE unsupported for ${dst.name}; falling back to REPLACE_EXISTING", e)
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }
}
