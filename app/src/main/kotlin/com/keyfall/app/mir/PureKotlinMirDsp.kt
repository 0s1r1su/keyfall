package com.keyfall.app.mir

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.expm1
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin mirror of `MirDspEngine` (`libkeyfall_dsp.so`) for JVM unit tests and safe
 * runtime fallback whenever the native `.so` is unavailable.
 *
 * Implements identical algorithms:
 * - Streaming anti-aliased resampling to 22,050 Hz (15-tap FIR + 2:1 for 44.1 kHz;
 *   31-tap FIR + cubic Hermite for other rates)
 * - Exact zero-drift 100.000 Hz hop alternation: 220 (even) / 221 (odd) samples/frame
 * - Center-aligned dual-STFT (periodic Hann): short N_s=512 (23.2 ms), long N_l=2048 (92.9 ms)
 * - Sparse 96-band triangular HTK Mel filterbank (27.5..11,000 Hz, no area norm), ln(1+100*X)
 * - Streaming O(1) ring-buffer Driedger HPSS (31x96, L_h=31, L_p=17, beta=2.0 -> S=H+P+R)
 * - 4-role SuperFlux (m_shift=1 [-1,+1], lag mu=1) + max-filtered 12-D chroma HCDF
 * - Harmonic-summation pitch (MIDI 43..95, 0f if unvoiced), Wiener entropy SFM, vis bands
 * - Optional Beat This! small0 50 fps 128-bin Slaney log-mel (n_fft=1024, hop=441, ln(1+1000*mel))
 * - Shared moving-median + 3-point parabolic sub-frame peak picker ([extractSubFramePeaks])
 */
object PureKotlinMirDsp {
    const val TARGET_SAMPLE_RATE = KfMirData.TARGET_SAMPLE_RATE // 22050
    const val HOP_EVEN = 220
    const val HOP_ODD = 221
    const val SHORT_FFT_SIZE = 512
    const val LONG_FFT_SIZE = 2048
    const val LONG_BINS = LONG_FFT_SIZE / 2 + 1
    const val SHORT_BINS = SHORT_FFT_SIZE / 2 + 1
    const val MEL_BANDS = KfMirData.MEL_BANDS // 96
    const val HPSS_TIME_LEN = KfMirData.HPSS_TIME_FRAMES // 31
    const val HPSS_HALF_TIME = HPSS_TIME_LEN / 2 // 15
    const val HPSS_FREQ_LEN = KfMirData.HPSS_FREQ_BINS // 17
    const val HPSS_HALF_FREQ = HPSS_FREQ_LEN / 2 // 8
    const val HPSS_MARGIN = KfMirData.HPSS_MARGIN // 2.0f
    const val LOG_GAMMA = KfMirData.MEL_LOG_GAMMA // 100.0f
    const val CHROMA_BINS = 12

    const val BT_FFT_SIZE = 1024
    const val BT_BINS = BT_FFT_SIZE / 2 + 1
    const val BT_HOP = 441
    const val BT_MELS = 128
    const val BT_LOG_MULT = 1000.0f

    private const val MAX_SAMPLES_22050 = 1200L * TARGET_SAMPLE_RATE
    private const val EPS = 1e-6f
    private const val MIN_VIS_NORM = 1e-4f
    private const val MIN_MIDI_PITCH = 43
    private const val MAX_MIDI_PITCH = 95
    private const val MIDI_PITCH_COUNT = MAX_MIDI_PITCH - MIN_MIDI_PITCH + 1 // 53
    private const val AUX_RING_SIZE = 16
    private const val AUX_RING_MASK = AUX_RING_SIZE - 1

    private const val SLANEY_F_SP = 200.0 / 3.0
    private const val SLANEY_MIN_LOG_HZ = 1000.0
    private const val SLANEY_MIN_LOG_MEL = SLANEY_MIN_LOG_HZ / SLANEY_F_SP
    private const val SLANEY_LOG_STEP = 0.06875177742094912 // ln(6.4) / 27.0

    /**
     * Exact zero-drift hop size for 100.000 Hz frame rate at 22,050 Hz:
     * even frames = 220 samples, odd frames = 221 samples (mean = exact 220.5).
     */
    fun hopForFrame(frameIndex: Int): Int = if ((frameIndex and 1) == 0) HOP_EVEN else HOP_ODD

    /**
     * Exact total 22,050 Hz samples spanned by [frameCount] frames (0.000 ms drift at 1200 s).
     */
    fun totalSamplesForFrames(frameCount: Int): Long {
        if (frameCount <= 0) return 0L
        val pairs = (frameCount / 2).toLong()
        val odd = (frameCount and 1).toLong()
        return pairs * (HOP_EVEN + HOP_ODD).toLong() + odd * HOP_EVEN.toLong()
    }

    /**
     * Convenience one-shot analysis over an entire mono PCM buffer.
     */
    fun analyze(
        pcmMono: FloatArray,
        inputSampleRate: Int = TARGET_SAMPLE_RATE,
        emitBeatThisMel: Boolean = false,
    ): MirDspFrameFeatures {
        val session = Session(inputSampleRate = inputSampleRate, emitBeatThisMel = emitBeatThisMel)
        session.pushPcm(pcmMono, 0, pcmMono.size)
        return session.finish()
    }

    /**
     * Extracts sub-frame onset peaks from a 100 Hz onset detection function using a causal/centered
     * moving-median adaptive threshold, refractory non-maximum suppression, and 3-point parabolic
     * interpolation for sub-millisecond timing accuracy.
     */
    fun extractSubFramePeaks(
        onsetCurve: FloatArray,
        channel: Int,
        hopHz: Int = KfMirData.TARGET_HOP_HZ,
        medianRadiusFrames: Int = 10,
        adaptiveDelta: Float = 0.08f,
        medianMultiplier: Float = 1.5f,
        minPeakStrength: Float = 0.10f,
        minInterOnsetFrames: Int = 4,
        minTimeSec: Float = 0f,
    ): List<SubFramePeak> {
        val n = onsetCurve.size
        if (n < 3) return emptyList()

        val radius = medianRadiusFrames.coerceAtLeast(1)
        val windowBuf = FloatArray(radius * 2 + 1)
        val minGap = minInterOnsetFrames.coerceAtLeast(1)
        val hopSec = 1.0 / hopHz.coerceAtLeast(1).toDouble()
        val useExact22050 = hopHz == KfMirData.TARGET_HOP_HZ

        val out = ArrayList<SubFramePeak>()
        for (i in 1 until n - 1) {
            val y1 = onsetCurve[i]
            if (y1 < minPeakStrength) continue
            val y0 = onsetCurve[i - 1]
            val y2 = onsetCurve[i + 1]
            if (y1 < y0 || y1 <= y2) continue

            val wStart = max(0, i - radius)
            val wEnd = min(n - 1, i + radius)
            var count = 0
            for (j in wStart..wEnd) {
                windowBuf[count++] = onsetCurve[j]
            }
            val med = fastMedian(windowBuf, count)
            val threshold = max(minPeakStrength, med * medianMultiplier + adaptiveDelta)
            if (y1 < threshold) continue

            val denom = y0 - 2f * y1 + y2
            val delta = if (abs(denom) > 1e-7f) {
                (0.5f * (y0 - y2) / denom).coerceIn(-0.5f, 0.5f)
            } else {
                0f
            }

            val baseTimeSec = if (useExact22050) {
                totalSamplesForFrames(i).toDouble() / TARGET_SAMPLE_RATE.toDouble()
            } else {
                i.toDouble() * hopSec
            }
            val peakTimeSec = (baseTimeSec + delta.toDouble() * hopSec).coerceAtLeast(0.0).toFloat()
            if (peakTimeSec < minTimeSec) continue

            val peakStrength = (y1 - 0.25f * (y0 - y2) * delta).coerceAtLeast(y1)
            if (out.isNotEmpty()) {
                val prev = out[out.size - 1]
                if (i - prev.frameIndex < minGap) {
                    if (peakStrength > prev.strength) {
                        out[out.size - 1] = SubFramePeak(
                            frameIndex = i,
                            timeSec = peakTimeSec,
                            strength = peakStrength,
                            channel = channel,
                        )
                    }
                    continue
                }
            }
            out.add(
                SubFramePeak(
                    frameIndex = i,
                    timeSec = peakTimeSec,
                    strength = peakStrength,
                    channel = channel,
                ),
            )
        }
        return out
    }

    /**
     * Real-input Radix-2 FFT magnitude spectrum (`length = N/2 + 1`), matching
     * `NativeDspBridge.nativeTestPffftRealSpectrum` for unit-test parity verification.
     */
    fun realFftMagnitude(input: FloatArray): FloatArray {
        val n = input.size
        if (n <= 0 || (n and (n - 1)) != 0) return FloatArray(0)
        val fft = Radix2Fft(n)
        val re = FloatArray(n)
        val im = FloatArray(n)
        for (i in 0 until n) re[i] = sanitize(input[i])
        fft.forward(re, im)
        val nBins = n / 2 + 1
        val mag = FloatArray(nBins)
        for (k in 0 until nBins) {
            mag[k] = sqrt(re[k] * re[k] + im[k] * im[k])
        }
        return mag
    }

    /**
     * Streaming O(1)-working-memory DSP session matching C++ `MirDspEngine`.
     */
    class Session(
        inputSampleRate: Int = TARGET_SAMPLE_RATE,
        private val emitBeatThisMel: Boolean = false,
    ) {
        private val sampleRate = if (inputSampleRate > 0) inputSampleRate else TARGET_SAMPLE_RATE
        private var finished = false

        // Resampler state
        private val resampleMode: Int // 0=pass, 1=2x FIR, 2=general FIR+Hermite
        private val firTapCount: Int
        private val firHalfTaps: Int
        private val firTaps: FloatArray
        private val firHist: FloatArray
        private var firWriteIdx = 0
        private var firPrimed = 0
        private var decimPhase = 0
        private val resampleStep: Double
        private var resamplePos = 0.0
        private var h0 = 0f
        private var h1 = 0f
        private var h2 = 0f
        private var h3 = 0f
        private var hermitePrimed = 0

        // FFT plans & reusable buffers (zero per-frame heap allocation)
        private val fftShort = Radix2Fft(SHORT_FFT_SIZE)
        private val fftLong = Radix2Fft(LONG_FFT_SIZE)
        private val fftBt = if (emitBeatThisMel) Radix2Fft(BT_FFT_SIZE) else null
        private val reBuf = FloatArray(LONG_FFT_SIZE)
        private val imBuf = FloatArray(LONG_FFT_SIZE)
        private val magLong = FloatArray(LONG_BINS)
        private val magShort = FloatArray(SHORT_BINS)
        private val magBt = if (emitBeatThisMel) FloatArray(BT_BINS) else FloatArray(0)

        // Windows
        private val hannShort = FloatArray(SHORT_FFT_SIZE)
        private val hannLong = FloatArray(LONG_FFT_SIZE)
        private val hannBt = if (emitBeatThisMel) FloatArray(BT_FFT_SIZE) else FloatArray(0)
        private val shortMagScale: Float
        private val longMagScale: Float
        private val btMagScale: Float

        // Filterbanks & band indices
        private val mel96Fb = buildMel96Filterbank()
        private val bt128Fb = if (emitBeatThisMel) buildBeatThis128Filterbank() else null
        private val melCenterHz = FloatArray(MEL_BANDS)
        private val kickStart: Int
        private val kickEnd: Int
        private val snareStart: Int
        private val snareEnd: Int
        private val hatStart: Int
        private val hatEnd: Int
        private val melodyStart: Int
        private val melodyEnd: Int
        private val sfmBinStart: Int
        private val sfmBinEnd: Int
        private val shortLowStart: Int
        private val shortLowEnd: Int
        private val shortMidStart: Int
        private val shortMidEnd: Int
        private val shortHighStart: Int
        private val shortHighEnd: Int
        private val visBassStart: Int
        private val visBassEnd: Int
        private val visMidStart: Int
        private val visMidEnd: Int
        private val visHighStart: Int
        private val visHighEnd: Int

        // Chroma table (65..2100 Hz)
        private val chromaBinStart: Int
        private val chromaBinEnd: Int
        private val chromaBinPc = IntArray(200)
        private val chromaBinFrac = FloatArray(200)

        // Core PCM ring buffer (8,192 B)
        private val pcmRing = FloatArray(LONG_FFT_SIZE)
        private var pcmWriteIdx = 0
        private var totalSamplesIn = 0L
        private var samplesUntilNextHop = (LONG_FFT_SIZE / 2).toLong()
        private var pushedFrames = 0
        private var emittedFrames = 0
        private var hpssTotalPushed = 0
        private var hpssWriteIdx = 0
        private var newFramesThisPush = 0

        // Core HPSS median ring buffer (31 * 96 floats = 11,904 B)
        private val melRing = Array(HPSS_TIME_LEN) { FloatArray(MEL_BANDS) }

        // Compact 16-slot delay rings aligned with HPSS center frame
        private val shortRing = Array(AUX_RING_SIZE) { FloatArray(3) }
        private val rawVisRing = Array(AUX_RING_SIZE) { FloatArray(3) }
        private val rawChromaRing = Array(AUX_RING_SIZE) { FloatArray(CHROMA_BINS) }
        private val rawPitchMidiRing = FloatArray(AUX_RING_SIZE)
        private val rawPitchConfRing = FloatArray(AUX_RING_SIZE)
        private val rawSfmRing = FloatArray(AUX_RING_SIZE)

        // Previous-frame SuperFlux state
        private val prevP = FloatArray(MEL_BANDS)
        private val prevHR = FloatArray(MEL_BANDS)
        private val prevShort0 = FloatArray(3)
        private val prevShort1 = FloatArray(3)
        private val prevShort2 = FloatArray(3)
        private val prevChroma = FloatArray(CHROMA_BINS)
        private var hasPrevFrame = false

        // Scratch arrays (zero alloc per frame)
        private val currMel = FloatArray(MEL_BANDS)
        private val currH = FloatArray(MEL_BANDS)
        private val currP = FloatArray(MEL_BANDS)
        private val currR = FloatArray(MEL_BANDS)
        private val currHR = FloatArray(MEL_BANDS)
        private val currPWeight = FloatArray(MEL_BANDS)
        private val medianTimeBuf = FloatArray(HPSS_TIME_LEN)
        private val medianFreqBuf = FloatArray(HPSS_FREQ_LEN)
        private val pitchSalience = FloatArray(MIDI_PITCH_COUNT)
        private val btMelScratch = if (emitBeatThisMel) FloatArray(BT_MELS) else FloatArray(0)

        // Output growable float arrays
        private val onsetKick = FloatList(1024)
        private val onsetSnare = FloatList(1024)
        private val onsetHat = FloatList(1024)
        private val onsetMelody = FloatList(1024)
        private val harmonicEnergy = FloatList(1024)
        private val percussiveEnergy = FloatList(1024)
        private val spectralFlatness = FloatList(1024)
        private val pitchMidi = FloatList(1024)
        private val pitchConfidence = FloatList(1024)
        private val visBass = FloatList(1024)
        private val visMid = FloatList(1024)
        private val visHigh = FloatList(1024)
        private val chroma12 = FloatList(1024 * CHROMA_BINS)
        private val beatThisMel128 = FloatList(if (emitBeatThisMel) 512 * BT_MELS else 0)

        private var cachedResult: MirDspFrameFeatures? = null

        init {
            resampleStep = sampleRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()
            when (sampleRate) {
                TARGET_SAMPLE_RATE -> {
                    resampleMode = 0
                    firTapCount = 0
                    firHalfTaps = 0
                    firTaps = FloatArray(0)
                    firHist = FloatArray(0)
                }
                TARGET_SAMPLE_RATE * 2 -> {
                    resampleMode = 1
                    firTapCount = 15
                    firHalfTaps = firTapCount / 2
                    firTaps = buildHammingLowpassFir(firTapCount, 9800.0 / sampleRate.toDouble())
                    firHist = FloatArray(firTapCount)
                }
                else -> {
                    resampleMode = 2
                    if (sampleRate > TARGET_SAMPLE_RATE) {
                        firTapCount = 31
                        firHalfTaps = firTapCount / 2
                        val cutoff = (0.45 * TARGET_SAMPLE_RATE.toDouble()) / sampleRate.toDouble()
                        firTaps = buildHammingLowpassFir(firTapCount, cutoff)
                        firHist = FloatArray(firTapCount)
                    } else {
                        firTapCount = 0
                        firHalfTaps = 0
                        firTaps = FloatArray(0)
                        firHist = FloatArray(0)
                    }
                }
            }

            var sumShort = 0.0
            for (i in 0 until SHORT_FFT_SIZE) {
                val w = 0.5 * (1.0 - cos(2.0 * PI * i / SHORT_FFT_SIZE))
                hannShort[i] = w.toFloat()
                sumShort += w
            }
            shortMagScale = (2.0 / sumShort).toFloat()

            var sumLong = 0.0
            for (i in 0 until LONG_FFT_SIZE) {
                val w = 0.5 * (1.0 - cos(2.0 * PI * i / LONG_FFT_SIZE))
                hannLong[i] = w.toFloat()
                sumLong += w
            }
            longMagScale = (2.0 / sumLong).toFloat()

            if (emitBeatThisMel) {
                var sumBtSq = 0.0
                for (i in 0 until BT_FFT_SIZE) {
                    val w = 0.5 * (1.0 - cos(2.0 * PI * i / BT_FFT_SIZE))
                    hannBt[i] = w.toFloat()
                    sumBtSq += hannBt[i].toDouble() * hannBt[i].toDouble()
                }
                btMagScale = (if (sumBtSq > 0.0) 1.0 / sqrt(sumBtSq) else 1.0).toFloat()
            } else {
                btMagScale = 1f
            }

            val melMin = hzToMelHtk(27.5)
            val melMax = hzToMelHtk(11000.0)
            val melStep = (melMax - melMin) / (MEL_BANDS + 1).toDouble()
            for (m in 0 until MEL_BANDS) {
                melCenterHz[m] = melToHzHtk(melMin + melStep * (m + 1)).toFloat()
            }

            val kickRange = findBandRange(melCenterHz, 30f, 180f)
            kickStart = kickRange.first
            kickEnd = kickRange.second
            val snareRange = findBandRange(melCenterHz, 180f, 4000f)
            snareStart = snareRange.first
            snareEnd = snareRange.second
            val hatRange = findBandRange(melCenterHz, 4000f, 11000f)
            hatStart = hatRange.first
            hatEnd = hatRange.second
            val melodyRange = findBandRange(melCenterHz, 150f, 4000f)
            melodyStart = melodyRange.first
            melodyEnd = melodyRange.second

            val shortBinHz = TARGET_SAMPLE_RATE.toDouble() / SHORT_FFT_SIZE.toDouble()
            shortLowStart = max(1, floor(30.0 / shortBinHz).toInt())
            shortLowEnd = min(SHORT_BINS, ceil(180.0 / shortBinHz).toInt() + 1)
            shortMidStart = shortLowEnd
            shortMidEnd = min(SHORT_BINS, ceil(4000.0 / shortBinHz).toInt() + 1)
            shortHighStart = shortMidEnd
            shortHighEnd = min(SHORT_BINS, floor(11000.0 / shortBinHz).toInt() + 1)

            val binHz = TARGET_SAMPLE_RATE.toDouble() / LONG_FFT_SIZE.toDouble()
            sfmBinStart = max(1, ceil(150.0 / binHz).toInt())
            sfmBinEnd = min(LONG_BINS, floor(3500.0 / binHz).toInt() + 1)
            visBassStart = max(1, ceil(20.0 / binHz).toInt())
            visBassEnd = min(LONG_BINS, floor(250.0 / binHz).toInt() + 1)
            visMidStart = visBassEnd
            visMidEnd = min(LONG_BINS, floor(4000.0 / binHz).toInt() + 1)
            visHighStart = visMidEnd
            visHighEnd = min(LONG_BINS, floor(11000.0 / binHz).toInt() + 1)

            chromaBinStart = max(1, ceil(65.0 / binHz).toInt())
            chromaBinEnd = min(LONG_BINS - 1, min(199, floor(2100.0 / binHz).toInt()))
            for (k in chromaBinStart..chromaBinEnd) {
                val fk = k * binHz
                val midi = 69.0 + 12.0 * log2(fk / 440.0)
                var pc = midi % 12.0
                if (pc < 0.0) pc += 12.0
                chromaBinPc[k] = floor(pc).toInt() % 12
                chromaBinFrac[k] = (pc - floor(pc)).toFloat()
            }
        }

        fun pushPcm(pcm: FloatArray, offset: Int = 0, count: Int = pcm.size - offset): Int {
            if (finished) return -1
            if (count <= 0) return 0
            require(offset >= 0 && offset <= pcm.size - count) {
                "Invalid PCM slice offset=$offset count=$count size=${pcm.size}"
            }
            newFramesThisPush = 0
            val end = offset + count
            for (i in offset until end) {
                if (totalSamplesIn >= MAX_SAMPLES_22050) break
                handleInputSample(sanitize(pcm[i]))
            }
            return newFramesThisPush
        }

        fun finish(): MirDspFrameFeatures {
            cachedResult?.let { return it }

            val flushZeros = firHalfTaps + if (resampleMode == 2) 2 else 0
            for (i in 0 until flushZeros) {
                handleInputSample(0f)
            }

            val realSamples22050 = totalSamplesIn
            if (realSamples22050 > 0L) {
                var nextCenter = totalSamplesForFrames(pushedFrames)
                val tailZeros = LONG_FFT_SIZE / 2
                for (i in 0 until tailZeros) {
                    pcmRing[pcmWriteIdx] = 0f
                    pcmWriteIdx = (pcmWriteIdx + 1) and (LONG_FFT_SIZE - 1)
                    samplesUntilNextHop--
                    if (samplesUntilNextHop <= 0L) {
                        if (nextCenter < realSamples22050) {
                            val hop = hopForFrame(pushedFrames)
                            processCurrentFrame()
                            nextCenter += hop.toLong()
                            samplesUntilNextHop += hop.toLong()
                        } else {
                            break
                        }
                    }
                }
            }

            var flushCount = 0
            while (flushCount < HPSS_HALF_TIME && emittedFrames < pushedFrames) {
                pushMelFrameToHpss(null)
                flushCount++
            }

            val bassArr = visBass.toFloatArray()
            val midArr = visMid.toFloatArray()
            val highArr = visHigh.toFloatArray()
            normalizeVisInPlace(bassArr)
            normalizeVisInPlace(midArr)
            normalizeVisInPlace(highArr)

            val btArr = if (emitBeatThisMel) beatThisMel128.toFloatArray() else FloatArray(0)
            val btFrames = if (emitBeatThisMel && btArr.isNotEmpty()) btArr.size / BT_MELS else 0

            val res = MirDspFrameFeatures(
                frameCount = emittedFrames,
                durationSec = totalSamplesForFrames(emittedFrames).toFloat() / TARGET_SAMPLE_RATE.toFloat(),
                onsetKick = onsetKick.toFloatArray(),
                onsetSnare = onsetSnare.toFloatArray(),
                onsetHat = onsetHat.toFloatArray(),
                onsetMelody = onsetMelody.toFloatArray(),
                harmonicEnergy = harmonicEnergy.toFloatArray(),
                percussiveEnergy = percussiveEnergy.toFloatArray(),
                spectralFlatness = spectralFlatness.toFloatArray(),
                pitchMidi = pitchMidi.toFloatArray(),
                pitchConfidence = pitchConfidence.toFloatArray(),
                visBass = bassArr,
                visMid = midArr,
                visHigh = highArr,
                chroma12 = chroma12.toFloatArray(),
                beatThisMelFrames = btFrames,
                beatThisMel128 = btArr,
            )
            finished = true
            cachedResult = res
            return res
        }

        private fun handleInputSample(raw: Float) {
            if (resampleMode == 0) {
                pushResampledSample(raw)
                return
            }

            var filtered = raw
            if (firTapCount > 0) {
                firHist[firWriteIdx] = raw
                var acc = 0f
                var idx = firWriteIdx
                for (t in 0 until firTapCount) {
                    acc += firTaps[t] * firHist[idx]
                    idx--
                    if (idx < 0) idx = firTapCount - 1
                }
                firWriteIdx = (firWriteIdx + 1) % firTapCount
                if (firPrimed < firHalfTaps) {
                    firPrimed++
                    return
                }
                filtered = acc
            }

            if (resampleMode == 1) {
                if (decimPhase == 0) {
                    pushResampledSample(filtered)
                }
                decimPhase = decimPhase xor 1
                return
            }

            h0 = h1
            h1 = h2
            h2 = h3
            h3 = filtered
            if (hermitePrimed < 2) {
                hermitePrimed++
                return
            }
            while (resamplePos < 1.0) {
                pushResampledSample(cubicHermite(h0, h1, h2, h3, resamplePos.toFloat()))
                resamplePos += resampleStep
            }
            resamplePos -= 1.0
        }

        private fun pushResampledSample(sample22050: Float) {
            if (totalSamplesIn >= MAX_SAMPLES_22050) return
            pcmRing[pcmWriteIdx] = sample22050
            pcmWriteIdx = (pcmWriteIdx + 1) and (LONG_FFT_SIZE - 1)
            totalSamplesIn++
            samplesUntilNextHop--
            if (samplesUntilNextHop <= 0L) {
                processCurrentFrame()
                samplesUntilNextHop += hopForFrame(pushedFrames - 1).toLong()
            }
        }

        private fun processCurrentFrame() {
            val frameIdx = pushedFrames
            val ringSlot = frameIdx and AUX_RING_MASK

            // 1. Optional Beat This! 50 fps 128-bin log-mel on every even 100 Hz frame.
            if (emitBeatThisMel && (frameIdx and 1) == 0) {
                computeBeatThisFrame()
            }

            // 2. Short-window STFT (N_s = 512) center-aligned inside pcmRing[768..1279].
            val shortOffset = (LONG_FFT_SIZE - SHORT_FFT_SIZE) / 2
            for (i in 0 until SHORT_FFT_SIZE) {
                val idx = (pcmWriteIdx + shortOffset + i) and (LONG_FFT_SIZE - 1)
                reBuf[i] = pcmRing[idx] * hannShort[i]
                imBuf[i] = 0f
            }
            fftShort.forward(reBuf, imBuf)
            for (k in 0 until SHORT_BINS) {
                magShort[k] = sqrt(reBuf[k] * reBuf[k] + imBuf[k] * imBuf[k]) * shortMagScale
            }
            var sLow = 0f
            for (k in shortLowStart until shortLowEnd) sLow += magShort[k]
            var sMid = 0f
            for (k in shortMidStart until shortMidEnd) sMid += magShort[k]
            var sHigh = 0f
            for (k in shortHighStart until shortHighEnd) sHigh += magShort[k]
            val sr = shortRing[ringSlot]
            sr[0] = ln(1f + LOG_GAMMA * sLow / max(1, shortLowEnd - shortLowStart))
            sr[1] = ln(1f + LOG_GAMMA * sMid / max(1, shortMidEnd - shortMidStart))
            sr[2] = ln(1f + LOG_GAMMA * sHigh / max(1, shortHighEnd - shortHighStart))

            // 3. Long-window STFT (N_l = 2048, df = 10.77 Hz).
            for (i in 0 until LONG_FFT_SIZE) {
                val idx = (pcmWriteIdx + i) and (LONG_FFT_SIZE - 1)
                reBuf[i] = pcmRing[idx] * hannLong[i]
                imBuf[i] = 0f
            }
            fftLong.forward(reBuf, imBuf)
            for (k in 0 until LONG_BINS) {
                magLong[k] = sqrt(reBuf[k] * reBuf[k] + imBuf[k] * imBuf[k]) * longMagScale
            }

            // 4. Raw visualization envelopes from exact FFT bins.
            val vr = rawVisRing[ringSlot]
            vr[0] = avgBandLogMag(magLong, visBassStart, visBassEnd)
            vr[1] = avgBandLogMag(magLong, visMidStart, visMidEnd)
            vr[2] = avgBandLogMag(magLong, visHighStart, visHighEnd)

            // 4b. Narrowband power spectral flatness (Wiener entropy) over 150..3500 Hz.
            var sfmSumLog = 0.0
            var sfmSumPwr = 0.0
            val sfmCount = sfmBinEnd - sfmBinStart
            for (k in sfmBinStart until sfmBinEnd) {
                val mag = magLong[k]
                val pwr = mag.toDouble() * mag.toDouble()
                sfmSumLog += ln(pwr + 1e-12)
                sfmSumPwr += pwr
            }
            val meanPwr = if (sfmCount > 0) sfmSumPwr / sfmCount.toDouble() else 0.0
            rawSfmRing[ringSlot] = if (meanPwr < 1e-10) {
                1f
            } else {
                (exp(sfmSumLog / sfmCount.toDouble()) / (meanPwr + 1e-12))
                    .toFloat()
                    .coerceIn(0f, 1f)
            }

            // 5. 12-D power-weighted L2-normalized chroma (65..2100 Hz).
            val ch = rawChromaRing[ringSlot]
            ch.fill(0f)
            for (k in chromaBinStart..chromaBinEnd) {
                val m = magLong[k]
                val pwr = m * m
                val base = chromaBinPc[k]
                val frac = chromaBinFrac[k]
                ch[base] += pwr * (1f - frac)
                ch[(base + 1) % 12] += pwr * frac
            }
            var normSq = 0f
            for (c in 0 until CHROMA_BINS) normSq += ch[c] * ch[c]
            if (normSq > 1e-14f) {
                val inv = 1f / sqrt(normSq)
                for (c in 0 until CHROMA_BINS) ch[c] *= inv
            } else {
                ch.fill(0f)
            }

            // 6. Harmonic summation pitch salience (100..2000 Hz, MIDI 43..95).
            val binsPerHz = LONG_FFT_SIZE.toFloat() / TARGET_SAMPLE_RATE.toFloat()
            var maxBandMag = 0f
            for (k in 9..190) {
                if (magLong[k] > maxBandMag) maxBandMag = magLong[k]
            }
            if (maxBandMag > 1e-4f) {
                var sumSal = 0f
                var bestSal = 0f
                var bestIdx = 0
                for (idx in 0 until MIDI_PITCH_COUNT) {
                    val midi = (MIN_MIDI_PITCH + idx).toFloat()
                    val f0 = 440.0 * 2.0.pow((midi - 69f).toDouble() / 12.0)
                    val f0Mag = interpMag(magLong, (f0 * binsPerHz).toFloat())
                    if (f0Mag < 0.22f * maxBandMag) {
                        pitchSalience[idx] = 0f
                        continue
                    }
                    var num = 0f
                    var den = 0f
                    for (h in 1..4) {
                        val hf = f0 * h
                        if (hf >= 10500.0) break
                        val w = HARM_WEIGHTS[h - 1]
                        num += w * interpMag(magLong, (hf * binsPerHz).toFloat())
                        den += w
                    }
                    val sal = if (den > 0f) num / den else 0f
                    pitchSalience[idx] = sal
                    sumSal += sal
                    if (sal > bestSal) {
                        bestSal = sal
                        bestIdx = idx
                    }
                }
                val meanSal = sumSal / MIDI_PITCH_COUNT.toFloat()
                var refinedMidi = (MIN_MIDI_PITCH + bestIdx).toFloat()
                if (bestIdx > 0 && bestIdx < MIDI_PITCH_COUNT - 1) {
                    val y0 = pitchSalience[bestIdx - 1]
                    val y1 = pitchSalience[bestIdx]
                    val y2 = pitchSalience[bestIdx + 1]
                    val denom = y0 - 2f * y1 + y2
                    if (abs(denom) > 1e-6f && y0 > 0f && y2 > 0f) {
                        refinedMidi += (0.5f * (y0 - y2) / denom).coerceIn(-0.5f, 0.5f)
                    }
                }
                val rawConf = ((bestSal - meanSal) / (bestSal + 2f * meanSal + EPS)).coerceIn(0f, 1f)
                rawPitchMidiRing[ringSlot] = if (bestSal > 1e-4f) refinedMidi else 0f
                rawPitchConfRing[ringSlot] = rawConf
            } else {
                rawPitchMidiRing[ringSlot] = 0f
                rawPitchConfRing[ringSlot] = 0f
            }

            // 7. Sparse 96-band triangular mel filterbank (no area norm) + ln(1 + 100 * X_Mel).
            mel96Fb.applyLog(magLong, LOG_GAMMA, currMel)

            pushedFrames++
            newFramesThisPush++
            pushMelFrameToHpss(currMel)
        }

        private fun computeBeatThisFrame() {
            val bt = fftBt ?: return
            val fb = bt128Fb ?: return
            val offset = (LONG_FFT_SIZE - BT_FFT_SIZE) / 2
            for (i in 0 until BT_FFT_SIZE) {
                val idx = (pcmWriteIdx + offset + i) and (LONG_FFT_SIZE - 1)
                reBuf[i] = pcmRing[idx] * hannBt[i]
                imBuf[i] = 0f
            }
            bt.forward(reBuf, imBuf)
            for (k in 0 until BT_BINS) {
                magBt[k] = sqrt(reBuf[k] * reBuf[k] + imBuf[k] * imBuf[k]) * btMagScale
            }
            fb.applyLog(magBt, BT_LOG_MULT, btMelScratch)
            beatThisMel128.addAll(btMelScratch)
        }

        private fun pushMelFrameToHpss(melLog: FloatArray?) {
            val dst = melRing[hpssWriteIdx]
            if (melLog != null) {
                System.arraycopy(melLog, 0, dst, 0, MEL_BANDS)
            } else {
                dst.fill(0f)
            }
            hpssWriteIdx = (hpssWriteIdx + 1) % HPSS_TIME_LEN
            hpssTotalPushed++

            if (hpssTotalPushed >= HPSS_HALF_TIME + 1 && emittedFrames < pushedFrames) {
                val outIdx = hpssTotalPushed - HPSS_HALF_TIME - 1
                if (outIdx == emittedFrames) {
                    emitDelayedHpssFrame(outIdx)
                    emittedFrames++
                }
            }
        }

        private fun emitDelayedHpssFrame(outIdx: Int) {
            val centerSlot = (hpssWriteIdx + HPSS_HALF_TIME) % HPSS_TIME_LEN
            val centerS = melRing[centerSlot]
            val auxSlot = outIdx and AUX_RING_MASK

            var sumH = 0f
            var sumP = 0f
            for (m in 0 until MEL_BANDS) {
                val s = centerS[m]
                for (t in 0 until HPSS_TIME_LEN) {
                    medianTimeBuf[t] = melRing[t][m]
                }
                val mh = fastMedian(medianTimeBuf, HPSS_TIME_LEN)

                for (d in -HPSS_HALF_FREQ..HPSS_HALF_FREQ) {
                    val bm = m + d
                    medianFreqBuf[d + HPSS_HALF_FREQ] =
                        if (bm in 0 until MEL_BANDS) centerS[bm] else 0f
                }
                val mp = fastMedian(medianFreqBuf, HPSS_FREQ_LEN)

                val linMh = max(0f, expm1(mh) / LOG_GAMMA)
                val linMp = max(0f, expm1(mp) / LOG_GAMMA)
                val mh2 = linMh * linMh
                val mp2 = linMp * linMp
                currPWeight[m] = mp2 / (mh2 + mp2 + 1e-12f)

                var h = 0f
                var p = 0f
                var r = 0f
                if (linMh >= HPSS_MARGIN * linMp && linMh > EPS) {
                    h = s
                    sumH += s
                } else if (linMp >= HPSS_MARGIN * linMh && linMp > EPS) {
                    p = s
                    sumP += s
                } else {
                    r = s
                    if (linMh > 1.15f * linMp && linMh > EPS) {
                        val wH = mh2 / (mh2 + mp2 + 1e-12f)
                        sumH += s * wH
                        sumP += s * (1f - wH)
                    }
                }
                currH[m] = h
                currP[m] = p
                currR[m] = r
                currHR[m] = h + r
            }

            val eH = sumH / MEL_BANDS.toFloat()
            val eP = sumP / MEL_BANDS.toFloat()
            val totalHP = eH + eP + EPS
            val hRatio = eH / totalHP

            var oKick = 0f
            var oSnare = 0f
            var oHat = 0f
            var oMelody = 0f
            val currChroma = rawChromaRing[auxSlot]
            val currShort = shortRing[auxSlot]

            if (hasPrevFrame) {
                val pMaskKick = bandPRatio(currPWeight, centerS, kickStart, kickEnd)
                val pMaskSnare = bandPRatio(currPWeight, centerS, snareStart, snareEnd)
                val pMaskHat = bandPRatio(currPWeight, centerS, hatStart, hatEnd)

                val shortLowFlux = max(0f, currShort[0] - prevShort2[0]) *
                    (1f + 0.24f * prevShort2[0])
                val shortMidFlux = max(0f, currShort[1] - prevShort2[1]) *
                    (1f + 0.24f * prevShort2[1])
                val shortHighFlux = max(0f, currShort[2] - prevShort2[2]) *
                    (1f + 0.24f * prevShort2[2])

                oKick = pMaskKick * shortLowFlux
                oSnare = pMaskSnare * shortMidFlux
                oHat = pMaskHat * shortHighFlux

                var sumMel = 0f
                for (m in melodyStart until melodyEnd) {
                    val d = currHR[m] - maxNeighbor(prevHR, m)
                    if (d > 0f) sumMel += d
                }

                var hcdf = 0f
                for (c in 0 until CHROMA_BINS) {
                    val pC = prevChroma[c]
                    val pL = prevChroma[(c + 11) % 12]
                    val pR = prevChroma[(c + 1) % 12]
                    val prevNeighNorm = sqrt(pL * pL + pC * pC + pR * pR)
                    val d = currChroma[c] - prevNeighNorm
                    if (d > 0f) hcdf += d
                }
                oMelody = sumMel / (melodyEnd - melodyStart).toFloat() + 0.25f * hRatio * hcdf
            }

            System.arraycopy(currP, 0, prevP, 0, MEL_BANDS)
            System.arraycopy(currHR, 0, prevHR, 0, MEL_BANDS)
            System.arraycopy(prevShort1, 0, prevShort2, 0, 3)
            System.arraycopy(prevShort0, 0, prevShort1, 0, 3)
            System.arraycopy(currShort, 0, prevShort0, 0, 3)
            System.arraycopy(currChroma, 0, prevChroma, 0, CHROMA_BINS)
            hasPrevFrame = true

            val sfm = rawSfmRing[auxSlot]

            val pitchGate = eH / (eH + 0.5f * eP + EPS)
            val pConf = (rawPitchConfRing[auxSlot] * pitchGate).coerceIn(0f, 1f)
            val pMidi = if (pConf >= 0.25f) rawPitchMidiRing[auxSlot] else 0f

            onsetKick.add(oKick)
            onsetSnare.add(oSnare)
            onsetHat.add(oHat)
            onsetMelody.add(oMelody)
            harmonicEnergy.add(eH)
            percussiveEnergy.add(eP)
            spectralFlatness.add(sfm)
            pitchMidi.add(pMidi)
            pitchConfidence.add(pConf)
            visBass.add(rawVisRing[auxSlot][0])
            visMid.add(rawVisRing[auxSlot][1])
            visHigh.add(rawVisRing[auxSlot][2])
            chroma12.addAll(currChroma)
        }
    }

    private class SparseFilterbank(
        private val bandCount: Int,
        private val binStart: IntArray,
        private val weightOffset: IntArray,
        private val weightCount: IntArray,
        private val weights: FloatArray,
    ) {
        fun applyLog(mag: FloatArray, logMult: Float, out: FloatArray) {
            for (m in 0 until bandCount) {
                val sk = binStart[m]
                val off = weightOffset[m]
                val cnt = weightCount[m]
                var sum = 0f
                for (j in 0 until cnt) {
                    val w = weights[off + j]
                    if (w > 0f) {
                        sum += w * mag[sk + j]
                    }
                }
                out[m] = ln(1f + logMult * sum)
            }
        }
    }

    private class Radix2Fft(private val n: Int) {
        private val logN = Integer.numberOfTrailingZeros(n)
        private val bitRev = IntArray(n)
        private val cosTable = FloatArray(n / 2)
        private val sinTable = FloatArray(n / 2)

        init {
            require(n > 0 && (n and (n - 1)) == 0) { "FFT size must be power of two: $n" }
            for (i in 0 until n) {
                var x = i
                var r = 0
                for (b in 0 until logN) {
                    r = (r shl 1) or (x and 1)
                    x = x shr 1
                }
                bitRev[i] = r
            }
            for (k in 0 until n / 2) {
                val angle = -2.0 * PI * k / n
                cosTable[k] = cos(angle).toFloat()
                sinTable[k] = sin(angle).toFloat()
            }
        }

        fun forward(re: FloatArray, im: FloatArray) {
            for (i in 0 until n) {
                val j = bitRev[i]
                if (j > i) {
                    val tr = re[i]
                    re[i] = re[j]
                    re[j] = tr
                    val ti = im[i]
                    im[i] = im[j]
                    im[j] = ti
                }
            }
            var size = 2
            while (size <= n) {
                val half = size shr 1
                val step = n / size
                var i = 0
                while (i < n) {
                    var twIdx = 0
                    for (j in 0 until half) {
                        val wr = cosTable[twIdx]
                        val wi = sinTable[twIdx]
                        val idxA = i + j
                        val idxB = idxA + half
                        val tr = wr * re[idxB] - wi * im[idxB]
                        val ti = wr * im[idxB] + wi * re[idxB]
                        re[idxB] = re[idxA] - tr
                        im[idxB] = im[idxA] - ti
                        re[idxA] += tr
                        im[idxA] += ti
                        twIdx += step
                    }
                    i += size
                }
                size = size shl 1
            }
        }
    }

    private class FloatList(initialCapacity: Int) {
        private var data = FloatArray(initialCapacity.coerceAtLeast(0))
        var size = 0
            private set

        fun add(v: Float) {
            if (size == data.size) grow(size + 1)
            data[size++] = v
        }

        fun addAll(src: FloatArray) {
            val need = size + src.size
            if (need > data.size) grow(need)
            System.arraycopy(src, 0, data, size, src.size)
            size = need
        }

        fun toFloatArray(): FloatArray = data.copyOf(size)

        private fun grow(minCapacity: Int) {
            val grown = max(minCapacity, max(64, data.size * 2))
            data = data.copyOf(grown)
        }
    }

    private val HARM_WEIGHTS = floatArrayOf(1.0f, 0.65f, 0.45f, 0.30f)

    private fun sanitize(v: Float): Float = if (v.isFinite()) v else 0f

    private fun hzToMelHtk(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)

    private fun melToHzHtk(mel: Double): Double = 700.0 * (10.0.pow(mel / 2595.0) - 1.0)

    private fun hzToMelSlaney(hz: Double): Double =
        if (hz < SLANEY_MIN_LOG_HZ) hz / SLANEY_F_SP
        else SLANEY_MIN_LOG_MEL + ln(hz / SLANEY_MIN_LOG_HZ) / SLANEY_LOG_STEP

    private fun melToHzSlaney(mel: Double): Double =
        if (mel < SLANEY_MIN_LOG_MEL) mel * SLANEY_F_SP
        else SLANEY_MIN_LOG_HZ * exp((mel - SLANEY_MIN_LOG_MEL) * SLANEY_LOG_STEP)

    private fun sinc(x: Double): Double {
        if (abs(x) < 1e-8) return 1.0
        val px = PI * x
        return sin(px) / px
    }

    private fun buildHammingLowpassFir(tapCount: Int, normalizedCutoff: Double): FloatArray {
        val taps = FloatArray(tapCount)
        val half = tapCount / 2
        var sum = 0.0
        for (i in 0 until tapCount) {
            val x = (i - half).toDouble()
            val h = 2.0 * normalizedCutoff * sinc(2.0 * normalizedCutoff * x)
            val w = 0.54 - 0.46 * cos(2.0 * PI * i / (tapCount - 1))
            val v = h * w
            taps[i] = v.toFloat()
            sum += v
        }
        if (abs(sum) > 1e-12) {
            val inv = (1.0 / sum).toFloat()
            for (i in 0 until tapCount) taps[i] *= inv
        }
        return taps
    }

    private fun cubicHermite(y0: Float, y1: Float, y2: Float, y3: Float, t: Float): Float {
        val c0 = y1
        val c1 = 0.5f * (y2 - y0)
        val c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3
        val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
        return ((c3 * t + c2) * t + c1) * t + c0
    }

    private fun buildMel96Filterbank(): SparseFilterbank {
        val melMin = hzToMelHtk(27.5)
        val melMax = hzToMelHtk(11000.0)
        val melStep = (melMax - melMin) / (MEL_BANDS + 1).toDouble()
        val binHz = TARGET_SAMPLE_RATE.toDouble() / LONG_FFT_SIZE.toDouble()

        val hzPts = DoubleArray(MEL_BANDS + 2) { i -> melToHzHtk(melMin + melStep * i) }
        val binStart = IntArray(MEL_BANDS)
        val weightOffset = IntArray(MEL_BANDS)
        val weightCount = IntArray(MEL_BANDS)
        val weights = FloatList(2048)

        for (m in 0 until MEL_BANDS) {
            val fLeft = hzPts[m]
            val fCenter = hzPts[m + 1]
            val fRight = hzPts[m + 2]
            val sk = max(1, floor(fLeft / binHz).toInt())
            val ek = min(LONG_BINS - 1, ceil(fRight / binHz).toInt())
            val off = weights.size
            var first = -1
            var last = -1
            for (k in sk..ek) {
                val fk = k * binHz
                val w = when {
                    fk in fLeft..fCenter && fCenter > fLeft -> (fk - fLeft) / (fCenter - fLeft)
                    fk > fCenter && fk <= fRight && fRight > fCenter -> (fRight - fk) / (fRight - fCenter)
                    else -> 0.0
                }
                if (w > 1e-6) {
                    if (first < 0) first = k
                    while (last >= 0 && last + 1 < k) {
                        weights.add(0f)
                        last++
                    }
                    weights.add(w.toFloat())
                    last = k
                }
            }
            if (first < 0) {
                first = (fCenter / binHz).roundToInt().coerceIn(1, LONG_BINS - 1)
                weights.add(1f)
            }
            binStart[m] = first
            weightOffset[m] = off
            weightCount[m] = weights.size - off
        }
        return SparseFilterbank(MEL_BANDS, binStart, weightOffset, weightCount, weights.toFloatArray())
    }

    private fun buildBeatThis128Filterbank(): SparseFilterbank {
        val melMin = hzToMelSlaney(30.0)
        val melMax = hzToMelSlaney(11000.0)
        val melStep = (melMax - melMin) / (BT_MELS + 1).toDouble()
        val binHz = TARGET_SAMPLE_RATE.toDouble() / BT_FFT_SIZE.toDouble()

        val hzPts = DoubleArray(BT_MELS + 2) { i -> melToHzSlaney(melMin + melStep * i) }
        val binStart = IntArray(BT_MELS)
        val weightOffset = IntArray(BT_MELS)
        val weightCount = IntArray(BT_MELS)
        val weights = FloatList(1536)

        for (m in 0 until BT_MELS) {
            val fLeft = hzPts[m]
            val fCenter = hzPts[m + 1]
            val fRight = hzPts[m + 2]
            val sk = max(0, floor(fLeft / binHz).toInt())
            val ek = min(BT_BINS - 1, ceil(fRight / binHz).toInt())
            val off = weights.size
            var first = -1
            var last = -1
            for (k in sk..ek) {
                val fk = k * binHz
                val w = when {
                    fk in fLeft..fCenter && fCenter > fLeft -> (fk - fLeft) / (fCenter - fLeft)
                    fk > fCenter && fk <= fRight && fRight > fCenter -> (fRight - fk) / (fRight - fCenter)
                    else -> 0.0
                }
                if (w > 1e-8) {
                    if (first < 0) first = k
                    while (last >= 0 && last + 1 < k) {
                        weights.add(0f)
                        last++
                    }
                    weights.add(w.toFloat())
                    last = k
                }
            }
            if (first < 0) {
                first = (fCenter / binHz).roundToInt().coerceIn(0, BT_BINS - 1)
                weights.add(1f)
            }
            binStart[m] = first
            weightOffset[m] = off
            weightCount[m] = weights.size - off
        }
        return SparseFilterbank(BT_MELS, binStart, weightOffset, weightCount, weights.toFloatArray())
    }

    private fun findBandRange(centers: FloatArray, fLo: Float, fHi: Float): Pair<Int, Int> {
        var s = centers.size
        var e = 0
        for (m in centers.indices) {
            if (centers[m] in fLo..fHi) {
                if (m < s) s = m
                if (m + 1 > e) e = m + 1
            }
        }
        return if (s >= e) 0 to 1 else s to e
    }

    private fun avgBandLogMag(mag: FloatArray, startK: Int, endK: Int): Float {
        if (endK <= startK) return 0f
        var sum = 0f
        for (k in startK until endK) sum += mag[k]
        return ln(1f + LOG_GAMMA * (sum / (endK - startK).toFloat()))
    }

    private fun interpMag(mag: FloatArray, binPos: Float): Float {
        if (binPos <= 0f || binPos >= (mag.size - 1).toFloat()) return 0f
        val i0 = binPos.toInt()
        val frac = binPos - i0.toFloat()
        return mag[i0] * (1f - frac) + mag[i0 + 1] * frac
    }

    private fun maxNeighbor(arr: FloatArray, m: Int): Float {
        var mx = arr[m]
        if (m > 0 && arr[m - 1] > mx) mx = arr[m - 1]
        if (m + 1 < arr.size && arr[m + 1] > mx) mx = arr[m + 1]
        return mx
    }

    private fun bandPRatio(currPWeight: FloatArray, centerS: FloatArray, start: Int, end: Int): Float {
        var sumPW = 0f
        var sumS = 0f
        for (m in start until end) {
            sumPW += currPWeight[m] * centerS[m]
            sumS += centerS[m]
        }
        return if (sumS > EPS) ((sumPW / (sumS + EPS)) * 1.45f).coerceIn(0f, 1f) else 0f
    }

    private fun normalizeVisInPlace(arr: FloatArray) {
        if (arr.isEmpty()) return
        val copy = arr.copyOf()
        val p995 = selectKth(copy, copy.size, (0.995 * (copy.size - 1)).roundToLong().toInt())
        if (p995 <= MIN_VIS_NORM) {
            arr.fill(0f)
            return
        }
        val inv = 1f / p995
        for (i in arr.indices) {
            arr[i] = (arr[i] * inv).coerceIn(0f, 1f)
        }
    }

    private fun fastMedian(buf: FloatArray, count: Int): Float {
        if (count <= 0) return 0f
        return selectKth(buf, count, count / 2)
    }

    private fun selectKth(arr: FloatArray, count: Int, kTarget: Int): Float {
        var left = 0
        var right = count - 1
        val k = kTarget.coerceIn(0, right)
        while (left < right) {
            val mid = (left + right) ushr 1
            val pivot = arr[mid]
            var i = left
            var j = right
            while (i <= j) {
                while (arr[i] < pivot) i++
                while (arr[j] > pivot) j--
                if (i <= j) {
                    val tmp = arr[i]
                    arr[i] = arr[j]
                    arr[j] = tmp
                    i++
                    j--
                }
            }
            if (k <= j) {
                right = j
            } else if (k >= i) {
                left = i
            } else {
                return arr[k]
            }
        }
        return arr[left]
    }
}
