package com.keyfall.app.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Zero-allocation pure-Kotlin Radix-2 Cooley-Tukey FFT processor.
 * Computes normalized 3-band spectral magnitudes (bass / mid / high) in real time
 * from PCM16 or normalized float audio buffers.
 */
class FftProcessor(
    val fftSize: Int = 512,
) {
    init {
        require(fftSize >= 32 && (fftSize and (fftSize - 1)) == 0) {
            "fftSize must be a power of 2 >= 32, got $fftSize"
        }
    }

    private val halfSize = fftSize / 2
    private val real = FloatArray(fftSize)
    private val imag = FloatArray(fftSize)
    private val magBuf = FloatArray(halfSize)
    private val prevMagBuf = FloatArray(halfSize)
    private var hasPrevFrame = false
    private val window = FloatArray(fftSize) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i / (fftSize - 1))).toFloat()
    }

    private val bitReverse = IntArray(fftSize)
    private val twiddleCos = FloatArray(halfSize)
    private val twiddleSin = FloatArray(halfSize)

    // Smooth adaptive AGC peak trackers for each band so quiet & loud tracks both react smoothly
    private var agcBassPeak = 0.12f
    private var agcMidPeak = 0.10f
    private var agcHighPeak = 0.06f

    init {
        val log2N = Integer.numberOfTrailingZeros(fftSize)
        for (i in 0 until fftSize) {
            var rev = 0
            var x = i
            for (b in 0 until log2N) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitReverse[i] = rev
        }
        for (i in 0 until halfSize) {
            val angle = -2.0 * PI * i / fftSize
            twiddleCos[i] = cos(angle).toFloat()
            twiddleSin[i] = sin(angle).toFloat()
        }
    }

    fun resetAgc() {
        agcBassPeak = 0.12f
        agcMidPeak = 0.10f
        agcHighPeak = 0.06f
        prevMagBuf.fill(0f)
        hasPrevFrame = false
    }

    /**
     * Analyzes normalized float samples (`-1f..1f`) at [sampleRate] Hz and computes:
     * - [outLinearBands]: linear RMS-scaled FFT magnitudes for Low (20–250 Hz), Mid (250–4000 Hz), High (4000+ Hz)
     * - [outFluxBands]: per-bin half-wave rectified Spectral Flux in those 3 frequency bands
     * - [outLogAgcBands]: optional log-compressed magnitudes for visualization timelines
     * Zero heap allocations.
     */
    fun analyzeMultibandFlux(
        samples: FloatArray,
        sampleRate: Int,
        outLinearBands: FloatArray,
        outFluxBands: FloatArray,
        outLogAgcBands: FloatArray? = null,
        offset: Int = 0,
        count: Int = samples.size - offset,
    ) {
        val available = (samples.size - offset).coerceAtLeast(0)
        val n = minOf(fftSize, count.coerceAtLeast(0), available)
        for (i in 0 until fftSize) {
            val sample = if (i < n) samples[offset + i] else 0f
            val rev = bitReverse[i]
            real[rev] = sample * window[i]
            imag[rev] = 0f
        }
        runFftInPlace()

        val sr = sampleRate.coerceAtLeast(8000).toFloat()
        val binHz = sr / fftSize
        val bassMinBin = (20f / binHz).toInt().coerceIn(1, halfSize - 4)
        val bassMaxBin = (250f / binHz).toInt().coerceIn(bassMinBin, halfSize - 3)
        val midMaxBin = (4000f / binHz).toInt().coerceIn(bassMaxBin + 1, halfSize - 2)
        val highMaxBin = (16000f / binHz).toInt().coerceIn(midMaxBin + 1, halfSize - 1)

        var bassSq = 0f
        var midSq = 0f
        var highSq = 0f
        var fluxLow = 0f
        var fluxMid = 0f
        var fluxHigh = 0f
        var bassMagSum = 0f
        var midMagSum = 0f
        var highMagSum = 0f

        val invNorm = 2f / fftSize
        for (bin in bassMinBin..highMaxBin) {
            val re = real[bin]
            val im = imag[bin]
            val mag = sqrt(re * re + im * im) * invNorm
            magBuf[bin] = mag
            val diff = if (hasPrevFrame) max(0f, mag - prevMagBuf[bin]) else 0f
            prevMagBuf[bin] = mag

            when {
                bin <= bassMaxBin -> {
                    bassSq += mag * mag
                    bassMagSum += mag
                    fluxLow += diff
                }
                bin <= midMaxBin -> {
                    midSq += mag * mag
                    midMagSum += mag
                    fluxMid += diff
                }
                else -> {
                    highSq += mag * mag
                    highMagSum += mag
                    fluxHigh += diff
                }
            }
        }
        hasPrevFrame = true

        val bassBins = (bassMaxBin - bassMinBin + 1).coerceAtLeast(1)
        val midBins = (midMaxBin - bassMaxBin).coerceAtLeast(1)
        val highBins = (highMaxBin - midMaxBin).coerceAtLeast(1)

        outLinearBands[0] = sqrt(bassSq / bassBins)
        outLinearBands[1] = sqrt(midSq / midBins)
        outLinearBands[2] = sqrt(highSq / highBins)

        outFluxBands[0] = fluxLow / bassBins
        outFluxBands[1] = fluxMid / midBins
        outFluxBands[2] = fluxHigh / highBins

        if (outLogAgcBands != null && outLogAgcBands.size >= 3) {
            outLogAgcBands[0] = compressEnergy(bassMagSum / bassBins)
            outLogAgcBands[1] = compressEnergy(midMagSum / midBins)
            outLogAgcBands[2] = compressEnergy(highMagSum / highBins)
        }
    }

    /**
     * Analyzes [pcm] (16-bit signed PCM) at [sampleRate] Hz and writes normalized
     * `[bass, mid, high]` energies in `0f..1f` into [outBands] (length >= 3).
     */
    fun analyzePcm16(
        pcm: ShortArray,
        sampleRate: Int,
        outBands: FloatArray,
        count: Int = pcm.size,
    ) {
        val n = minOf(fftSize, count, pcm.size)
        for (i in 0 until fftSize) {
            val sample = if (i < n) pcm[i] / 32768f else 0f
            val rev = bitReverse[i]
            real[rev] = sample * window[i]
            imag[rev] = 0f
        }
        computeAndExtractBands(sampleRate, outBands)
    }

    /**
     * Analyzes normalized float samples (`-1f..1f`) at [sampleRate] Hz and writes
     * raw (non-AGC) or AGC-normalized `[bass, mid, high]` energies into [outBands].
     */
    fun analyzeFloats(
        samples: FloatArray,
        sampleRate: Int,
        outBands: FloatArray,
        offset: Int = 0,
        count: Int = samples.size - offset,
        applyAgc: Boolean = true,
    ) {
        val available = (samples.size - offset).coerceAtLeast(0)
        val n = minOf(fftSize, count.coerceAtLeast(0), available)
        for (i in 0 until fftSize) {
            val sample = if (i < n) samples[offset + i] else 0f
            val rev = bitReverse[i]
            real[rev] = sample * window[i]
            imag[rev] = 0f
        }
        computeAndExtractBands(sampleRate, outBands, applyAgc = applyAgc)
    }

    private fun computeAndExtractBands(
        sampleRate: Int,
        outBands: FloatArray,
        applyAgc: Boolean = true,
    ) {
        runFftInPlace()

        val sr = sampleRate.coerceAtLeast(8000).toFloat()
        val binHz = sr / fftSize
        val bassMinBin = (20f / binHz).toInt().coerceIn(1, halfSize - 4)
        val bassMaxBin = (250f / binHz).toInt().coerceIn(bassMinBin, halfSize - 3)
        val midMaxBin = (4000f / binHz).toInt().coerceIn(bassMaxBin + 1, halfSize - 2)
        val highMaxBin = (16000f / binHz).toInt().coerceIn(midMaxBin + 1, halfSize - 1)

        var bassSum = 0f
        var midSum = 0f
        var highSum = 0f

        val invNorm = 2f / fftSize
        for (bin in bassMinBin..highMaxBin) {
            val re = real[bin]
            val im = imag[bin]
            val mag = sqrt(re * re + im * im) * invNorm
            when {
                bin <= bassMaxBin -> bassSum += mag
                bin <= midMaxBin -> midSum += mag
                else -> highSum += mag
            }
        }

        val bassBins = (bassMaxBin - bassMinBin + 1).coerceAtLeast(1)
        val midBins = (midMaxBin - bassMaxBin).coerceAtLeast(1)
        val highBins = (highMaxBin - midMaxBin).coerceAtLeast(1)

        // Per-band log compression so quiet overtones are visible without clipping peaks
        val rawBass = compressEnergy(bassSum / bassBins)
        val rawMid = compressEnergy(midSum / midBins)
        val rawHigh = compressEnergy(highSum / highBins)

        if (!applyAgc) {
            outBands[0] = rawBass
            outBands[1] = rawMid
            outBands[2] = rawHigh
            return
        }

        agcBassPeak = max(rawBass, agcBassPeak * 0.992f).coerceAtLeast(0.06f)
        agcMidPeak = max(rawMid, agcMidPeak * 0.992f).coerceAtLeast(0.05f)
        agcHighPeak = max(rawHigh, agcHighPeak * 0.992f).coerceAtLeast(0.03f)

        outBands[0] = (rawBass / agcBassPeak).coerceIn(0f, 1f)
        outBands[1] = (rawMid / agcMidPeak).coerceIn(0f, 1f)
        outBands[2] = (rawHigh / agcHighPeak).coerceIn(0f, 1f)
    }

    private fun runFftInPlace() {
        var size = 2
        while (size <= fftSize) {
            val half = size ushr 1
            val step = fftSize / size
            var blockStart = 0
            while (blockStart < fftSize) {
                var twiddleIdx = 0
                for (k in 0 until half) {
                    val evenIdx = blockStart + k
                    val oddIdx = evenIdx + half
                    val wr = twiddleCos[twiddleIdx]
                    val wi = twiddleSin[twiddleIdx]
                    val or = real[oddIdx]
                    val oi = imag[oddIdx]
                    val tr = wr * or - wi * oi
                    val ti = wr * oi + wi * or
                    real[oddIdx] = real[evenIdx] - tr
                    imag[oddIdx] = imag[evenIdx] - ti
                    real[evenIdx] += tr
                    imag[evenIdx] += ti
                    twiddleIdx += step
                }
                blockStart += size
            }
            size = size shl 1
        }
    }

    private fun compressEnergy(x: Float): Float {
        if (x <= 0f || !x.isFinite()) return 0f
        return ln(1.0 + x * 24.0).toFloat()
    }
}
