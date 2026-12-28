package com.keyfall.app.data

import com.keyfall.app.mir.BeatGridPoint
import com.keyfall.app.mir.KfMirData
import com.keyfall.app.mir.MotifLink
import com.keyfall.app.mir.SectionKind
import com.keyfall.app.mir.StructuralSection
import com.keyfall.app.mir.TimeSignature
import com.keyfall.app.util.AppLog
import com.keyfall.app.util.Crc32
import com.keyfall.app.util.LittleEndianBuffer
import com.keyfall.app.util.PlatformFs

/**
 * Pure-Kotlin multiplatform binary codec for `.kfmir` v5 files (GZIP-wrapped little-endian stream).
 */
object CommonKfMirCodec {
    private const val TAG = "KfMirBinaryCodec"
    const val HEADER_SIZE_BYTES = 56
    const val NUM_TRACKS = 12

    private const val FLAG_PRO_ML_USED = 1
    private const val FLAG_HAS_ML_GAMEPLAY = 2
    private const val NUM_ML_GAMEPLAY_TRACKS = 3
    private const val BEAT_RECORD_BYTES = 13
    private const val SECTION_RECORD_BYTES = 21
    private const val MOTIF_RECORD_BYTES = 13
    private const val GOLD_RECORD_BYTES = 4

    private const val MAX_HOP_HZ = 1000
    private const val MAX_FRAME_COUNT = 300_000L
    private const val MAX_BEATS = 100_000L
    private const val MAX_SECTIONS = 10_000L
    private const val MAX_MOTIF_LINKS = 50_000L
    private const val MAX_GOLD = 20_000L
    private const val MAX_PAYLOAD_BYTES = 64L * 1024L * 1024L

    fun sidecarPathFor(audioFilePath: String): String = "$audioFilePath.kfmir"

    fun encodeUncompressed(data: KfMirData): ByteArray {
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
        val raw = ByteArray(HEADER_SIZE_BYTES + payloadSize)
        val bb = LittleEndianBuffer(raw, HEADER_SIZE_BYTES)

        for (t in 0 until NUM_TRACKS) {
            val src = tracks[t]
            for (i in 0 until frameCount) bb.putShort(floatToHalf(src[i]))
        }
        for (i in 0 until beatCount) {
            val beat = data.beats[i]
            bb.putFloat(if (beat.timeSec.isFinite()) beat.timeSec else 0f)
            bb.putInt(beat.beatIndex)
            bb.putByte(if (beat.isDownbeat) 1 else 0)
            bb.putFloat(if (beat.localBpm.isFinite()) beat.localBpm else 0f)
        }
        for (i in 0 until sectionCount) {
            val sec = data.sections[i]
            bb.putFloat(if (sec.startSec.isFinite()) sec.startSec else 0f)
            bb.putFloat(if (sec.endSec.isFinite()) sec.endSec else 0f)
            bb.putInt(sec.startBeatIdx)
            bb.putInt(sec.endBeatIdx)
            bb.putByte(sec.kind.ordinal.toByte())
            bb.putFloat(if (sec.energy.isFinite()) sec.energy else 0f)
        }
        for (i in 0 until motifLinkCount) {
            val link = data.motifLinks[i]
            bb.putInt(link.sourceSectionIdx)
            bb.putInt(link.targetSectionIdx)
            bb.putFloat(if (link.similarity.isFinite()) link.similarity else 0f)
            bb.putByte(if (link.mirrorLanes) 1 else 0)
        }
        val goldTimes = data.goldCandidateTimesSec
        for (i in 0 until goldCount) {
            val t = goldTimes[i]
            bb.putFloat(if (t.isFinite()) t else 0f)
        }
        if (hasMlGameplay) {
            val mlTracks = arrayOf(data.mlNoteProb, data.mlHoldProb, data.mlChordProb)
            for (t in 0 until NUM_ML_GAMEPLAY_TRACKS) {
                val src = mlTracks[t]
                for (i in 0 until frameCount) bb.putShort(floatToHalf(src[i]))
            }
        }

        val payloadCrc = Crc32.compute(raw, HEADER_SIZE_BYTES, payloadSize)
        val flags = (if (data.proMlUsed) FLAG_PRO_ML_USED else 0) or
            (if (hasMlGameplay) FLAG_HAS_ML_GAMEPLAY else 0)
        bb.setPosition(0)
        bb.putInt(KfMirData.KFMIR_MAGIC)
        bb.putShort(KfMirData.CURRENT_SCHEMA_VERSION.toShort())
        bb.putShort(flags.toShort())
        bb.putInt(data.sampleRate)
        bb.putShort(data.hopHz.toShort())
        bb.putShort(NUM_TRACKS.toShort())
        bb.putInt(frameCount)
        bb.putFloat(if (data.durationSec.isFinite()) data.durationSec else 0f)
        bb.putFloat(if (data.primaryBpm.isFinite()) data.primaryBpm else 0f)
        bb.putByte(data.timeSignature.numerator.toByte())
        bb.putByte(data.timeSignature.denominator.toByte())
        bb.putShort(0)
        bb.putFloat(if (data.swingAlpha.isFinite()) data.swingAlpha else 0.5f)
        bb.putInt(beatCount)
        bb.putInt(sectionCount)
        bb.putInt(motifLinkCount)
        bb.putInt(goldCount)
        bb.putInt(payloadCrc)
        return raw
    }

    fun decodeUncompressed(raw: ByteArray): KfMirData? {
        if (raw.size < HEADER_SIZE_BYTES) return null
        return try {
            val hb = LittleEndianBuffer(raw)
            if (hb.getInt() != KfMirData.KFMIR_MAGIC) return null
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

            val timeSigNum = hb.getByte().toInt() and 0xFF
            val timeSigDen = hb.getByte().toInt() and 0xFF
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
            if (beatCountU !in 0L..MAX_BEATS ||
                sectionCountU !in 0L..MAX_SECTIONS ||
                motifLinkCountU !in 0L..MAX_MOTIF_LINKS ||
                goldCountU !in 0L..MAX_GOLD
            ) return null

            val expectedCrc = hb.getInt()
            val expectedPayloadLong = computePayloadSize(
                frameCountU, beatCountU, sectionCountU, motifLinkCountU, goldCountU, hasMlGameplay
            )
            if (expectedPayloadLong !in 0L..MAX_PAYLOAD_BYTES) return null
            val expectedPayloadSize = expectedPayloadLong.toInt()
            if (raw.size - HEADER_SIZE_BYTES != expectedPayloadSize) return null
            if (Crc32.compute(raw, HEADER_SIZE_BYTES, expectedPayloadSize) != expectedCrc) return null

            val frameCount = frameCountU.toInt()
            val beatCount = beatCountU.toInt()
            val sectionCount = sectionCountU.toInt()
            val motifLinkCount = motifLinkCountU.toInt()
            val goldCount = goldCountU.toInt()

            val tracks = Array(NUM_TRACKS) { FloatArray(frameCount) }
            for (t in 0 until NUM_TRACKS) {
                val dst = tracks[t]
                for (i in 0 until frameCount) dst[i] = halfToFloat(hb.getShort())
            }
            val beats = ArrayList<BeatGridPoint>(beatCount)
            for (i in 0 until beatCount) {
                val timeSec = hb.getFloat()
                val beatIndex = hb.getInt()
                val isDownbeat = (hb.getByte().toInt() and 0xFF) != 0
                val localBpm = hb.getFloat()
                if (!timeSec.isFinite() || !localBpm.isFinite()) return null
                beats.add(BeatGridPoint(timeSec, beatIndex, isDownbeat, localBpm))
            }
            val sectionKinds = SectionKind.entries
            val sections = ArrayList<StructuralSection>(sectionCount)
            for (i in 0 until sectionCount) {
                val startSec = hb.getFloat()
                val endSec = hb.getFloat()
                val startBeatIdx = hb.getInt()
                val endBeatIdx = hb.getInt()
                val kindOrd = hb.getByte().toInt() and 0xFF
                val energy = hb.getFloat()
                if (!startSec.isFinite() || !endSec.isFinite() || !energy.isFinite() || kindOrd >= sectionKinds.size) {
                    return null
                }
                sections.add(StructuralSection(startSec, endSec, startBeatIdx, endBeatIdx, sectionKinds[kindOrd], energy))
            }
            val motifLinks = ArrayList<MotifLink>(motifLinkCount)
            for (i in 0 until motifLinkCount) {
                val srcIdx = hb.getInt()
                val dstIdx = hb.getInt()
                val similarity = hb.getFloat()
                val mirrorLanes = (hb.getByte().toInt() and 0xFF) != 0
                if (!similarity.isFinite()) return null
                motifLinks.add(MotifLink(srcIdx, dstIdx, similarity, mirrorLanes))
            }
            val goldCandidateTimesSec = FloatArray(goldCount)
            for (i in 0 until goldCount) {
                val t = hb.getFloat()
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
                    for (i in 0 until frameCount) dst[i] = halfToFloat(hb.getShort())
                }
                mlNoteProb = mlTracks[0]
                mlHoldProb = mlTracks[1]
                mlChordProb = mlTracks[2]
            } else {
                mlNoteProb = FloatArray(0)
                mlHoldProb = FloatArray(0)
                mlChordProb = FloatArray(0)
            }
            if (hb.remaining != 0) return null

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
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to decode .kfmir payload", e)
            null
        }
    }

    fun writePath(path: String, data: KfMirData) {
        val uncompressed = encodeUncompressed(data)
        val compressed = PlatformFs.gzipCompress(uncompressed)
        PlatformFs.writeBytesAtomic(path, compressed)
    }

    fun readPath(path: String): KfMirData? {
        if (!PlatformFs.isFile(path)) return null
        val compressed = PlatformFs.readBytes(path) ?: return null
        val uncompressed = PlatformFs.gunzipDecompress(compressed, (HEADER_SIZE_BYTES + MAX_PAYLOAD_BYTES).toInt())
            ?: return null
        return decodeUncompressed(uncompressed)
    }

    fun floatToHalf(value: Float): Short {
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xFF
        val mant = bits and 0x007FFFFF

        if (exp == 0xFF) {
            return if (mant != 0) 0 else (sign or 0x7C00).toShort()
        }
        val halfExp = exp - 112
        if (halfExp >= 31) return (sign or 0x7C00).toShort()
        if (halfExp <= 0) {
            if (halfExp < -10) return sign.toShort()
            val sig = mant or 0x00800000
            val shift = 14 - halfExp
            val halfBit = 1 shl (shift - 1)
            val remMask = (1 shl shift) - 1
            val rem = sig and remMask
            var q = sig ushr shift
            if (rem > halfBit || (rem == halfBit && (q and 1) != 0)) q += 1
            return (sign or q).toShort()
        }
        val halfMant = mant ushr 13
        val rem = mant and 0x1FFF
        var result = sign or (halfExp shl 10) or halfMant
        if (rem > 0x1000 || (rem == 0x1000 && (halfMant and 1) != 0)) result += 1
        return result.toShort()
    }

    fun halfToFloat(half: Short): Float {
        val h = half.toInt() and 0xFFFF
        val sign = (h and 0x8000) shl 16
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x03FF

        if (exp == 0) {
            if (mant == 0) return Float.fromBits(sign)
            var m = mant
            var e = 113
            while ((m and 0x0400) == 0) {
                m = m shl 1
                e--
            }
            m = m and 0x03FF
            return Float.fromBits(sign or (e shl 23) or (m shl 13))
        }
        if (exp == 0x1F) {
            return if (mant != 0) 0f else Float.fromBits(sign or 0x7F800000)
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
        return tracksBytes +
            beatCount * BEAT_RECORD_BYTES.toLong() +
            sectionCount * SECTION_RECORD_BYTES.toLong() +
            motifLinkCount * MOTIF_RECORD_BYTES.toLong() +
            goldCount * GOLD_RECORD_BYTES.toLong() +
            mlGameplayBytes
    }
}
