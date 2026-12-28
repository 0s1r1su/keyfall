package com.keyfall.app.audio

import com.keyfall.app.util.LittleEndianBuffer
import com.keyfall.app.util.PlatformFs
import kotlin.math.max

data class DropWindow(
    val startSec: Float,
    val endSec: Float,
    val intensity: Float = 1.0f,
)

/**
 * Compact, zero-allocation timeline of 3-band FFT energies (bass / mid / high) and detected peak
 * drop windows for audio-reactive visuals and dynamic highway modifiers.
 */
class AudioSpectrumTimeline(
    val frameMs: Int,
    val bass: FloatArray,
    val mid: FloatArray,
    val high: FloatArray,
    val drops: List<DropWindow>,
) {
    val frameCount: Int get() = minOf(bass.size, mid.size, high.size)
    val durationSec: Float get() = frameCount * (frameMs.coerceAtLeast(1) / 1000f)

    fun sampleAt(timeSec: Float, outBands: FloatArray) {
        val n = frameCount
        if (n == 0 || timeSec < 0f) {
            outBands[0] = 0f
            outBands[1] = 0f
            outBands[2] = 0f
            return
        }
        val framePos = timeSec * 1000f / frameMs.coerceAtLeast(1)
        val idx0 = framePos.toInt().coerceIn(0, n - 1)
        val idx1 = (idx0 + 1).coerceAtMost(n - 1)
        val frac = (framePos - idx0).coerceIn(0f, 1f)

        outBands[0] = bass[idx0] + (bass[idx1] - bass[idx0]) * frac
        outBands[1] = mid[idx0] + (mid[idx1] - mid[idx0]) * frac
        outBands[2] = high[idx0] + (high[idx1] - high[idx0]) * frac
    }

    fun dropIntensityAt(timeSec: Float): Float {
        if (timeSec < 0f || drops.isEmpty()) return 0f
        for (i in drops.indices) {
            val d = drops[i]
            if (timeSec >= d.startSec && timeSec <= d.endSec) {
                val elapsed = timeSec - d.startSec
                val remaining = d.endSec - timeSec
                val easeIn = (elapsed / 0.45f).coerceIn(0f, 1f)
                val easeOut = (remaining / 0.70f).coerceIn(0f, 1f)
                return (minOf(easeIn, easeOut) * d.intensity).coerceIn(0f, 1f)
            }
        }
        return 0f
    }

    fun encodeBytes(): ByteArray {
        val n = frameCount
        val totalBytes = 16 + n * 3 + 4 + drops.size * 12
        val raw = ByteArray(totalBytes)
        val bb = LittleEndianBuffer(raw)
        bb.putInt(MAGIC)
        bb.putInt(VERSION)
        bb.putInt(frameMs)
        bb.putInt(n)
        for (i in 0 until n) bb.putByte((bass[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
        for (i in 0 until n) bb.putByte((mid[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
        for (i in 0 until n) bb.putByte((high[i].coerceIn(0f, 1f) * 255f).toInt().toByte())
        bb.putInt(drops.size)
        for (d in drops) {
            bb.putFloat(d.startSec)
            bb.putFloat(d.endSec)
            bb.putFloat(d.intensity)
        }
        return raw
    }

    fun writeToPath(path: String) {
        PlatformFs.writeBytesAtomic(path, encodeBytes())
    }

    companion object {
        private const val MAGIC = 0x4B465350 // "KFSP"
        private const val VERSION = 1

        fun sidecarPathFor(audioFilePath: String): String = "$audioFilePath.kfspec"

        fun decodeBytes(raw: ByteArray): AudioSpectrumTimeline? {
            if (raw.size < 20) return null
            return try {
                // Auto-detect big-endian (legacy DataOutputStream) vs little-endian
                val bbBeMagic = ((raw[0].toInt() and 0xFF) shl 24) or
                    ((raw[1].toInt() and 0xFF) shl 16) or
                    ((raw[2].toInt() and 0xFF) shl 8) or
                    (raw[3].toInt() and 0xFF)
                if (bbBeMagic == MAGIC) {
                    decodeBigEndian(raw)
                } else {
                    decodeLittleEndian(raw)
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun decodeLittleEndian(raw: ByteArray): AudioSpectrumTimeline? {
            val bb = LittleEndianBuffer(raw)
            if (bb.getInt() != MAGIC) return null
            if (bb.getInt() != VERSION) return null
            val frameMs = bb.getInt().coerceIn(5, 200)
            val n = bb.getInt()
            if (n < 0 || n > 200_000) return null
            if (bb.remaining < n * 3 + 4) return null
            val bass = FloatArray(n) { (bb.getByte().toInt() and 0xFF) / 255f }
            val mid = FloatArray(n) { (bb.getByte().toInt() and 0xFF) / 255f }
            val high = FloatArray(n) { (bb.getByte().toInt() and 0xFF) / 255f }
            val dropCount = bb.getInt()
            if (dropCount < 0 || dropCount > 256 || bb.remaining < dropCount * 12) return null
            val drops = ArrayList<DropWindow>(dropCount)
            repeat(dropCount) {
                drops.add(
                    DropWindow(
                        startSec = bb.getFloat(),
                        endSec = bb.getFloat(),
                        intensity = bb.getFloat().coerceIn(0f, 1f),
                    )
                )
            }
            return AudioSpectrumTimeline(frameMs, bass, mid, high, drops)
        }

        private fun decodeBigEndian(raw: ByteArray): AudioSpectrumTimeline? {
            var pos = 0
            fun getInt(): Int {
                val v = ((raw[pos].toInt() and 0xFF) shl 24) or
                    ((raw[pos + 1].toInt() and 0xFF) shl 16) or
                    ((raw[pos + 2].toInt() and 0xFF) shl 8) or
                    (raw[pos + 3].toInt() and 0xFF)
                pos += 4
                return v
            }
            fun getFloat(): Float = Float.fromBits(getInt())
            if (getInt() != MAGIC) return null
            if (getInt() != VERSION) return null
            val frameMs = getInt().coerceIn(5, 200)
            val n = getInt()
            if (n < 0 || n > 200_000 || raw.size - pos < n * 3 + 4) return null
            val bass = FloatArray(n) { (raw[pos++].toInt() and 0xFF) / 255f }
            val mid = FloatArray(n) { (raw[pos++].toInt() and 0xFF) / 255f }
            val high = FloatArray(n) { (raw[pos++].toInt() and 0xFF) / 255f }
            val dropCount = getInt()
            if (dropCount < 0 || dropCount > 256 || raw.size - pos < dropCount * 12) return null
            val drops = ArrayList<DropWindow>(dropCount)
            repeat(dropCount) {
                drops.add(
                    DropWindow(
                        startSec = getFloat(),
                        endSec = getFloat(),
                        intensity = getFloat().coerceIn(0f, 1f),
                    )
                )
            }
            return AudioSpectrumTimeline(frameMs, bass, mid, high, drops)
        }

        fun readFromPath(path: String): AudioSpectrumTimeline? {
            if (!PlatformFs.isFile(path)) return null
            val raw = PlatformFs.readBytes(path) ?: return null
            return decodeBytes(raw)
        }

        fun fromRawBandEnergies(
            rawBass: List<Float>,
            rawMid: List<Float>,
            rawHigh: List<Float>,
            frameMs: Int = 20,
        ): AudioSpectrumTimeline {
            val n = minOf(rawBass.size, rawMid.size, rawHigh.size)
            if (n == 0) {
                return AudioSpectrumTimeline(frameMs, FloatArray(0), FloatArray(0), FloatArray(0), emptyList())
            }

            var maxB = 1e-4f
            var maxM = 1e-4f
            var maxH = 1e-4f
            for (i in 0 until n) {
                if (rawBass[i] > maxB) maxB = rawBass[i]
                if (rawMid[i] > maxM) maxM = rawMid[i]
                if (rawHigh[i] > maxH) maxH = rawHigh[i]
            }

            val bass = FloatArray(n) { i -> (rawBass[i] / maxB).coerceIn(0f, 1f) }
            val mid = FloatArray(n) { i -> (rawMid[i] / maxM).coerceIn(0f, 1f) }
            val high = FloatArray(n) { i -> (rawHigh[i] / maxH).coerceIn(0f, 1f) }
            val drops = detectDrops(bass, mid, high, frameMs)
            return AudioSpectrumTimeline(frameMs, bass, mid, high, drops)
        }

        fun detectDrops(
            bass: FloatArray,
            mid: FloatArray,
            high: FloatArray,
            frameMs: Int = 20,
        ): List<DropWindow> {
            val n = minOf(bass.size, mid.size, high.size)
            val safeFrameMs = frameMs.coerceAtLeast(1)
            val frameSec = safeFrameMs / 1000f
            if (n * frameSec < 8f) return emptyList()

            val energy = FloatArray(n) { i ->
                bass[i] * 0.54f + mid[i] * 0.30f + high[i] * 0.16f
            }
            val prefix = FloatArray(n + 1)
            for (i in 0 until n) prefix[i + 1] = prefix[i] + energy[i]

            val fastHalf = (300 / safeFrameMs).coerceAtLeast(4)
            val slowHalf = (3500 / safeFrameMs).coerceAtLeast(25)
            val minGapFrames = (14_000 / safeFrameMs).coerceAtLeast(1)
            val dropDurFrames = (5_500 / safeFrameMs).coerceAtLeast(1)

            val drops = ArrayList<DropWindow>()
            var nextAllowedFrame = (3_500 / safeFrameMs).coerceAtLeast(1)

            for (i in nextAllowedFrame until (n - fastHalf)) {
                if (i < nextAllowedFrame) continue

                val fStart = (i - fastHalf).coerceAtLeast(0)
                val fEnd = (i + fastHalf + 1).coerceAtMost(n)
                val fastMean = (prefix[fEnd] - prefix[fStart]) / (fEnd - fStart)

                val sStart = (i - slowHalf).coerceAtLeast(0)
                val sEnd = (i + slowHalf + 1).coerceAtMost(n)
                val slowMean = (prefix[sEnd] - prefix[sStart]) / (sEnd - sStart)

                val preStart = (i - (2500 / safeFrameMs).coerceAtLeast(10)).coerceAtLeast(0)
                val preEnd = i.coerceAtLeast(preStart + 1)
                val preMean = (prefix[preEnd] - prefix[preStart]) / (preEnd - preStart)

                val isPeakDrop = fastMean >= max(0.42f, slowMean * 1.38f) &&
                    fastMean >= preMean * 1.24f &&
                    bass[i] >= 0.45f

                if (isPeakDrop) {
                    val startSec = i * frameSec
                    val endSec = minOf((i + dropDurFrames) * frameSec, n * frameSec)
                    val strength = ((fastMean / max(slowMean, 0.25f) - 1.15f) / 0.65f).coerceIn(0.65f, 1.0f)
                    drops.add(DropWindow(startSec = startSec, endSec = endSec, intensity = strength))
                    nextAllowedFrame = i + minGapFrames
                }
            }
            return drops
        }

        fun fallbackFromTimedNotes(
            notes: List<TimedBeatNote>,
            durationSec: Float,
            frameMs: Int = 20,
        ): AudioSpectrumTimeline {
            val safeDur = durationSec.coerceIn(1f, KEYFALL_MAX_ANALYZE_SEC)
            val safeFrameMs = frameMs.coerceAtLeast(1)
            val n = ((safeDur * 1000f) / safeFrameMs).toInt().coerceIn(1, 100_000)
            val bass = FloatArray(n)
            val mid = FloatArray(n)
            val high = FloatArray(n)

            for (note in notes) {
                val center = (note.timeSec * 1000f / safeFrameMs).toInt()
                if (center !in 0 until n) continue
                val decayFrames = if (note.isLong) (note.durationSec * 1000f / safeFrameMs).toInt().coerceIn(4, 45) else 8
                for (d in 0 until decayFrames) {
                    val idx = center + d
                    if (idx >= n) break
                    val env = 1f - (d.toFloat() / decayFrames)
                    when {
                        note.lane <= 1 -> bass[idx] = max(bass[idx], env * 0.90f)
                        note.lane == 2 -> mid[idx] = max(mid[idx], env * 0.85f)
                        else -> high[idx] = max(high[idx], env * 0.85f)
                    }
                    if (note.isChord) {
                        bass[idx] = max(bass[idx], env * 0.85f)
                        high[idx] = max(high[idx], env * 0.70f)
                    }
                }
            }
            val drops = detectDrops(bass, mid, high, safeFrameMs)
            return AudioSpectrumTimeline(safeFrameMs, bass, mid, high, drops)
        }
    }
}
