/* Dedicated Classic Web Worker for Keyfall Phase A MIR DSP.
 * Mirrors PureKotlinMirDsp.kt with zero external/CDN dependencies:
 * - Resampling to 22,050 Hz mono (passthrough or anti-aliased averaging + linear interpolation)
 * - Exact zero-drift 100.000 Hz alternating hop (220 even / 221 odd samples)
 * - Center-aligned dual-STFT (short N=512, long N=2048) via fast radix-2 FFT
 * - 96-band HTK log-mel filterbank (27.5..11,000 Hz, ln(1+100*X)) + optional 128-bin Beat This! 50 fps Slaney log-mel
 * - 17-frame time / 17-bin freq median HPSS (Driedger beta=2.0)
 * - 4-band SuperFlux onsetKick / onsetSnare / onsetHat / onsetMelody + 12-D chroma HCDF
 * - Harmonic-summation pitchMidi (MIDI 43..95) + pitchConfidence
 * - 3-band visBass / visMid / visHigh (p99.5 normalized) & Wiener entropy spectralFlatness
 *
 * Also exportable under Node.js (module.exports) for offline smoke testing.
 */
'use strict';

(function (globalScope) {
  const TARGET_SR = 22050;
  const HOP_EVEN = 220;
  const HOP_ODD = 221;
  const SHORT_FFT = 512;
  const SHORT_BINS = (SHORT_FFT >> 1) + 1;
  const LONG_FFT = 2048;
  const LONG_BINS = (LONG_FFT >> 1) + 1;
  const MEL_BANDS = 96;
  const HPSS_TIME_LEN = 17;
  const HPSS_HALF_TIME = HPSS_TIME_LEN >> 1; // 8
  const HPSS_FREQ_LEN = 17;
  const HPSS_HALF_FREQ = HPSS_FREQ_LEN >> 1; // 8
  const HPSS_MARGIN = 2.0;
  const LOG_GAMMA = 100.0;
  const CHROMA_BINS = 12;

  const BT_FFT = 1024;
  const BT_BINS = (BT_FFT >> 1) + 1;
  const BT_MELS = 128;
  const BT_LOG_MULT = 1000.0;

  const MAX_SAMPLES_22050 = 1200 * TARGET_SR;
  const EPS = 1e-6;
  const MIN_VIS_NORM = 1e-4;
  const MIN_MIDI_PITCH = 43;
  const MAX_MIDI_PITCH = 95;
  const MIDI_PITCH_COUNT = MAX_MIDI_PITCH - MIN_MIDI_PITCH + 1; // 53
  const AUX_RING_SIZE = 16;
  const AUX_RING_MASK = AUX_RING_SIZE - 1;

  const SLANEY_F_SP = 200.0 / 3.0;
  const SLANEY_MIN_LOG_HZ = 1000.0;
  const SLANEY_MIN_LOG_MEL = SLANEY_MIN_LOG_HZ / SLANEY_F_SP;
  const SLANEY_LOG_STEP = 0.06875177742094912; // ln(6.4) / 27.0
  const HARM_WEIGHTS = new Float32Array([1.0, 0.65, 0.45, 0.30]);

  function sanitize(v) {
    return Number.isFinite(v) ? v : 0;
  }

  function hopForFrame(frameIndex) {
    return (frameIndex & 1) === 0 ? HOP_EVEN : HOP_ODD;
  }

  function totalSamplesForFrames(frameCount) {
    if (frameCount <= 0) return 0;
    const pairs = frameCount >> 1;
    const odd = frameCount & 1;
    return pairs * (HOP_EVEN + HOP_ODD) + odd * HOP_EVEN;
  }

  function hzToMelHtk(hz) {
    return 2595.0 * Math.log10(1.0 + hz / 700.0);
  }

  function melToHzHtk(mel) {
    return 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0);
  }

  function hzToMelSlaney(hz) {
    return hz < SLANEY_MIN_LOG_HZ
      ? hz / SLANEY_F_SP
      : SLANEY_MIN_LOG_MEL + Math.log(hz / SLANEY_MIN_LOG_HZ) / SLANEY_LOG_STEP;
  }

  function melToHzSlaney(mel) {
    return mel < SLANEY_MIN_LOG_MEL
      ? mel * SLANEY_F_SP
      : SLANEY_MIN_LOG_HZ * Math.exp((mel - SLANEY_MIN_LOG_MEL) * SLANEY_LOG_STEP);
  }

  function selectKth(arr, count, kTarget) {
    if (count <= 0) return 0;
    let left = 0;
    let right = count - 1;
    const k = Math.max(0, Math.min(right, kTarget));
    while (left < right) {
      const mid = (left + right) >>> 1;
      const pivot = arr[mid];
      let i = left;
      let j = right;
      while (i <= j) {
        while (arr[i] < pivot) i++;
        while (arr[j] > pivot) j--;
        if (i <= j) {
          const tmp = arr[i];
          arr[i] = arr[j];
          arr[j] = tmp;
          i++;
          j--;
        }
      }
      if (k <= j) right = j;
      else if (k >= i) left = i;
      else return arr[k];
    }
    return arr[left];
  }

  function fastMedian(buf, count) {
    return count <= 0 ? 0 : selectKth(buf, count, count >> 1);
  }

  function normalizeVisInPlace(arr) {
    const n = arr.length;
    if (n === 0) return;
    const copy = new Float32Array(arr);
    const p995 = selectKth(copy, n, Math.round(0.995 * (n - 1)));
    if (!Number.isFinite(p995) || p995 <= MIN_VIS_NORM) {
      arr.fill(0);
      return;
    }
    const inv = 1.0 / p995;
    for (let i = 0; i < n; i++) {
      const v = arr[i] * inv;
      arr[i] = v > 1 ? 1 : (v < 0 || !Number.isFinite(v) ? 0 : v);
    }
  }

  function createRadix2Fft(n) {
    const logN = Math.round(Math.log2(n));
    const bitRev = new Int32Array(n);
    const cosT = new Float32Array(n >> 1);
    const sinT = new Float32Array(n >> 1);
    for (let i = 0; i < n; i++) {
      let x = i;
      let r = 0;
      for (let b = 0; b < logN; b++) {
        r = (r << 1) | (x & 1);
        x >>= 1;
      }
      bitRev[i] = r;
    }
    for (let k = 0; k < (n >> 1); k++) {
      const a = (-2.0 * Math.PI * k) / n;
      cosT[k] = Math.cos(a);
      sinT[k] = Math.sin(a);
    }
    return {
      forward(re, im) {
        for (let i = 0; i < n; i++) {
          const j = bitRev[i];
          if (j > i) {
            let t = re[i]; re[i] = re[j]; re[j] = t;
            t = im[i]; im[i] = im[j]; im[j] = t;
          }
        }
        for (let size = 2; size <= n; size <<= 1) {
          const half = size >> 1;
          const step = n / size;
          for (let i = 0; i < n; i += size) {
            let tw = 0;
            for (let j = 0; j < half; j++) {
              const wr = cosT[tw];
              const wi = sinT[tw];
              const a = i + j;
              const b = a + half;
              const tr = wr * re[b] - wi * im[b];
              const ti = wr * im[b] + wi * re[b];
              re[b] = re[a] - tr;
              im[b] = im[a] - ti;
              re[a] += tr;
              im[a] += ti;
              tw += step;
            }
          }
        }
      },
    };
  }

  function createHannWindow(n) {
    const w = new Float32Array(n);
    let sum = 0;
    let sumSq = 0;
    for (let i = 0; i < n; i++) {
      const v = 0.5 * (1.0 - Math.cos((2.0 * Math.PI * i) / n));
      w[i] = v;
      sum += v;
      sumSq += v * v;
    }
    return { window: w, sum, sumSq };
  }

  function buildSparseFilterbank(bandCount, fftSize, fMin, fMax, hzToMel, melToHz, minBin, minWeight) {
    const nBins = (fftSize >> 1) + 1;
    const binHz = TARGET_SR / fftSize;
    const melMin = hzToMel(fMin);
    const melMax = hzToMel(fMax);
    const melStep = (melMax - melMin) / (bandCount + 1);
    const hzPts = new Float64Array(bandCount + 2);
    const centers = new Float32Array(bandCount);
    for (let i = 0; i < bandCount + 2; i++) {
      hzPts[i] = melToHz(melMin + melStep * i);
    }
    for (let m = 0; m < bandCount; m++) {
      centers[m] = hzPts[m + 1];
    }

    const binStart = new Int32Array(bandCount);
    const weightOffset = new Int32Array(bandCount);
    const weightCount = new Int32Array(bandCount);
    const weightsArr = [];

    for (let m = 0; m < bandCount; m++) {
      const fL = hzPts[m];
      const fC = hzPts[m + 1];
      const fR = hzPts[m + 2];
      const sk = Math.max(minBin, Math.floor(fL / binHz));
      const ek = Math.min(nBins - 1, Math.ceil(fR / binHz));
      const off = weightsArr.length;
      let first = -1;
      let last = -1;
      for (let k = sk; k <= ek; k++) {
        const fk = k * binHz;
        let w = 0;
        if (fk >= fL && fk <= fC && fC > fL) w = (fk - fL) / (fC - fL);
        else if (fk > fC && fk <= fR && fR > fC) w = (fR - fk) / (fR - fC);
        if (w > minWeight) {
          if (first < 0) first = k;
          while (last >= 0 && last + 1 < k) {
            weightsArr.push(0);
            last++;
          }
          weightsArr.push(w);
          last = k;
        }
      }
      if (first < 0) {
        first = Math.max(minBin, Math.min(nBins - 1, Math.round(fC / binHz)));
        weightsArr.push(1);
      }
      binStart[m] = first;
      weightOffset[m] = off;
      weightCount[m] = weightsArr.length - off;
    }

    const weights = new Float32Array(weightsArr);
    return {
      centers,
      applyLog(mag, logMult, out) {
        for (let m = 0; m < bandCount; m++) {
          const sk = binStart[m];
          const off = weightOffset[m];
          const cnt = weightCount[m];
          let sum = 0;
          for (let j = 0; j < cnt; j++) {
            const w = weights[off + j];
            if (w > 0) sum += w * mag[sk + j];
          }
          out[m] = Math.log(1.0 + logMult * sum);
        }
      },
    };
  }

  function findBandRange(centers, fLo, fHi) {
    let s = centers.length;
    let e = 0;
    for (let m = 0; m < centers.length; m++) {
      if (centers[m] >= fLo && centers[m] <= fHi) {
        if (m < s) s = m;
        if (m + 1 > e) e = m + 1;
      }
    }
    return s >= e ? [0, 1] : [s, e];
  }

  function avgBandLogMag(mag, startK, endK) {
    if (endK <= startK) return 0;
    let sum = 0;
    for (let k = startK; k < endK; k++) sum += mag[k];
    return Math.log(1.0 + LOG_GAMMA * (sum / (endK - startK)));
  }

  function interpMag(mag, binPos) {
    if (binPos <= 0 || binPos >= mag.length - 1) return 0;
    const i0 = binPos | 0;
    const frac = binPos - i0;
    return mag[i0] * (1 - frac) + mag[i0 + 1] * frac;
  }

  function maxNeighbor(arr, m) {
    let mx = arr[m];
    if (m > 0 && arr[m - 1] > mx) mx = arr[m - 1];
    if (m + 1 < arr.length && arr[m + 1] > mx) mx = arr[m + 1];
    return mx;
  }

  function bandPRatio(currPWeight, centerS, start, end) {
    let sumPW = 0;
    let sumS = 0;
    for (let m = start; m < end; m++) {
      sumPW += currPWeight[m] * centerS[m];
      sumS += centerS[m];
    }
    if (sumS <= EPS) return 0;
    const v = (sumPW / (sumS + EPS)) * 1.45;
    return v > 1 ? 1 : (v < 0 ? 0 : v);
  }

  function resampleTo22050(pcm, inputSr) {
    const srcLen = pcm.length;
    if (srcLen === 0) return new Float32Array(0);
    const sr = inputSr > 0 ? inputSr : TARGET_SR;
    if (sr === TARGET_SR) {
      const cap = Math.min(srcLen, MAX_SAMPLES_22050);
      const out = new Float32Array(cap);
      for (let i = 0; i < cap; i++) out[i] = sanitize(pcm[i]);
      return out;
    }
    const step = sr / TARGET_SR;
    const targetLen = Math.min(MAX_SAMPLES_22050, Math.max(1, Math.floor(srcLen / step)));
    const out = new Float32Array(targetLen);
    if (step >= 1.9 && step <= 2.1) {
      // Fast 2:1 box-averaged decimation (simple anti-aliasing for 44.1 kHz)
      for (let i = 0; i < targetLen; i++) {
        const p = i * step;
        const i0 = Math.min(srcLen - 1, Math.floor(p));
        const i1 = Math.min(srcLen - 1, i0 + 1);
        out[i] = 0.5 * (sanitize(pcm[i0]) + sanitize(pcm[i1]));
      }
    } else {
      for (let i = 0; i < targetLen; i++) {
        const pos = i * step;
        const i0 = Math.floor(pos);
        if (i0 >= srcLen - 1) {
          out[i] = sanitize(pcm[srcLen - 1]);
        } else {
          const frac = pos - i0;
          const v0 = sanitize(pcm[i0]);
          const v1 = sanitize(pcm[i0 + 1]);
          out[i] = v0 + (v1 - v0) * frac;
        }
      }
    }
    return out;
  }

  function makeGrowable(initCap) {
    let data = new Float32Array(Math.max(16, initCap));
    let size = 0;
    return {
      push(v) {
        if (size === data.length) {
          const next = new Float32Array(Math.max(64, data.length << 1));
          next.set(data);
          data = next;
        }
        data[size++] = Number.isFinite(v) ? v : 0;
      },
      pushAll(src) {
        const need = size + src.length;
        if (need > data.length) {
          let cap = data.length;
          while (cap < need) cap = Math.max(64, cap << 1);
          const next = new Float32Array(cap);
          next.set(data);
          data = next;
        }
        for (let i = 0; i < src.length; i++) {
          const v = src[i];
          data[size + i] = Number.isFinite(v) ? v : 0;
        }
        size = need;
      },
      toFloat32Array() {
        return data.slice(0, size);
      },
    };
  }

  // Reusable DSP plans across worker invocations
  const fftShort = createRadix2Fft(SHORT_FFT);
  const fftLong = createRadix2Fft(LONG_FFT);
  const fftBt = createRadix2Fft(BT_FFT);
  const hannShortObj = createHannWindow(SHORT_FFT);
  const hannLongObj = createHannWindow(LONG_FFT);
  const hannBtObj = createHannWindow(BT_FFT);
  const shortMagScale = 2.0 / hannShortObj.sum;
  const longMagScale = 2.0 / hannLongObj.sum;
  const btMagScale = hannBtObj.sumSq > 0 ? 1.0 / Math.sqrt(hannBtObj.sumSq) : 1.0;

  const mel96Fb = buildSparseFilterbank(MEL_BANDS, LONG_FFT, 27.5, 11000.0, hzToMelHtk, melToHzHtk, 1, 1e-6);
  const bt128Fb = buildSparseFilterbank(BT_MELS, BT_FFT, 30.0, 11000.0, hzToMelSlaney, melToHzSlaney, 0, 1e-8);

  const [kickStart, kickEnd] = findBandRange(mel96Fb.centers, 30, 180);
  const [snareStart, snareEnd] = findBandRange(mel96Fb.centers, 180, 4000);
  const [hatStart, hatEnd] = findBandRange(mel96Fb.centers, 4000, 11000);
  const [melodyStart, melodyEnd] = findBandRange(mel96Fb.centers, 150, 4000);

  const shortBinHz = TARGET_SR / SHORT_FFT;
  const shortLowStart = Math.max(1, Math.floor(30.0 / shortBinHz));
  const shortLowEnd = Math.min(SHORT_BINS, Math.ceil(180.0 / shortBinHz) + 1);
  const shortMidStart = shortLowEnd;
  const shortMidEnd = Math.min(SHORT_BINS, Math.ceil(4000.0 / shortBinHz) + 1);
  const shortHighStart = shortMidEnd;
  const shortHighEnd = Math.min(SHORT_BINS, Math.floor(11000.0 / shortBinHz) + 1);

  const binHz = TARGET_SR / LONG_FFT;
  const sfmBinStart = Math.max(1, Math.ceil(150.0 / binHz));
  const sfmBinEnd = Math.min(LONG_BINS, Math.floor(3500.0 / binHz) + 1);
  const visBassStart = Math.max(1, Math.ceil(20.0 / binHz));
  const visBassEnd = Math.min(LONG_BINS, Math.floor(250.0 / binHz) + 1);
  const visMidStart = visBassEnd;
  const visMidEnd = Math.min(LONG_BINS, Math.floor(4000.0 / binHz) + 1);
  const visHighStart = visMidEnd;
  const visHighEnd = Math.min(LONG_BINS, Math.floor(11000.0 / binHz) + 1);

  const chromaBinStart = Math.max(1, Math.ceil(65.0 / binHz));
  const chromaBinEnd = Math.min(LONG_BINS - 1, Math.min(199, Math.floor(2100.0 / binHz)));
  const chromaBinPc = new Int32Array(200);
  const chromaBinFrac = new Float32Array(200);
  for (let k = chromaBinStart; k <= chromaBinEnd; k++) {
    const fk = k * binHz;
    const midi = 69.0 + 12.0 * Math.log2(fk / 440.0);
    let pc = midi % 12.0;
    if (pc < 0) pc += 12.0;
    chromaBinPc[k] = Math.floor(pc) % 12;
    chromaBinFrac[k] = pc - Math.floor(pc);
  }

  const pitchF0 = new Float64Array(MIDI_PITCH_COUNT);
  for (let idx = 0; idx < MIDI_PITCH_COUNT; idx++) {
    pitchF0[idx] = 440.0 * Math.pow(2.0, (MIN_MIDI_PITCH + idx - 69) / 12.0);
  }

  function analyzePcmMir(pcmInput, inputSampleRate, emitBeatThisMel, onProgress) {
    const emitBt = !!emitBeatThisMel;
    const pcm = resampleTo22050(pcmInput, inputSampleRate);
    const totalSamples = pcm.length;
    const estFrames = Math.max(16, Math.ceil(totalSamples / 220.5) + 4);

    // Scratch buffers (zero per-frame allocation)
    const reShort = new Float32Array(SHORT_FFT);
    const imShort = new Float32Array(SHORT_FFT);
    const magShort = new Float32Array(SHORT_BINS);
    const reLong = new Float32Array(LONG_FFT);
    const imLong = new Float32Array(LONG_FFT);
    const magLong = new Float32Array(LONG_BINS);
    const reBt = emitBt ? new Float32Array(BT_FFT) : null;
    const imBt = emitBt ? new Float32Array(BT_FFT) : null;
    const magBt = emitBt ? new Float32Array(BT_BINS) : null;
    const btMelScratch = emitBt ? new Float32Array(BT_MELS) : null;

    const pcmRing = new Float32Array(LONG_FFT);
    let pcmWriteIdx = 0;
    let totalSamplesIn = 0;
    let samplesUntilNextHop = LONG_FFT >> 1; // 1024
    let pushedFrames = 0;
    let emittedFrames = 0;
    let hpssTotalPushed = 0;
    let hpssWriteIdx = 0;

    const melRing = new Array(HPSS_TIME_LEN);
    for (let t = 0; t < HPSS_TIME_LEN; t++) melRing[t] = new Float32Array(MEL_BANDS);
    const shortRing = new Array(AUX_RING_SIZE);
    const rawVisRing = new Array(AUX_RING_SIZE);
    const rawChromaRing = new Array(AUX_RING_SIZE);
    for (let i = 0; i < AUX_RING_SIZE; i++) {
      shortRing[i] = new Float32Array(3);
      rawVisRing[i] = new Float32Array(3);
      rawChromaRing[i] = new Float32Array(CHROMA_BINS);
    }
    const rawPitchMidiRing = new Float32Array(AUX_RING_SIZE);
    const rawPitchConfRing = new Float32Array(AUX_RING_SIZE);
    const rawSfmRing = new Float32Array(AUX_RING_SIZE);

    const prevHR = new Float32Array(MEL_BANDS);
    const prevShort0 = new Float32Array(3);
    const prevShort1 = new Float32Array(3);
    const prevShort2 = new Float32Array(3);
    const prevChroma = new Float32Array(CHROMA_BINS);
    let hasPrevFrame = false;

    const currMel = new Float32Array(MEL_BANDS);
    const currH = new Float32Array(MEL_BANDS);
    const currP = new Float32Array(MEL_BANDS);
    const currR = new Float32Array(MEL_BANDS);
    const currHR = new Float32Array(MEL_BANDS);
    const currPWeight = new Float32Array(MEL_BANDS);
    const medianTimeBuf = new Float32Array(HPSS_TIME_LEN);
    const medianFreqBuf = new Float32Array(HPSS_FREQ_LEN);
    const pitchSalience = new Float32Array(MIDI_PITCH_COUNT);

    const onsetKick = makeGrowable(estFrames);
    const onsetSnare = makeGrowable(estFrames);
    const onsetHat = makeGrowable(estFrames);
    const onsetMelody = makeGrowable(estFrames);
    const harmonicEnergy = makeGrowable(estFrames);
    const percussiveEnergy = makeGrowable(estFrames);
    const spectralFlatness = makeGrowable(estFrames);
    const pitchMidi = makeGrowable(estFrames);
    const pitchConfidence = makeGrowable(estFrames);
    const visBass = makeGrowable(estFrames);
    const visMid = makeGrowable(estFrames);
    const visHigh = makeGrowable(estFrames);
    const chroma12 = makeGrowable(estFrames * CHROMA_BINS);
    const beatThisMel128 = emitBt ? makeGrowable((estFrames >> 1) * BT_MELS) : null;

    const binsPerHz = LONG_FFT / TARGET_SR;
    const shortOffset = (LONG_FFT - SHORT_FFT) >> 1;
    const btOffset = (LONG_FFT - BT_FFT) >> 1;
    const hShort = hannShortObj.window;
    const hLong = hannLongObj.window;
    const hBt = hannBtObj.window;

    function emitDelayedHpssFrame(outIdx) {
      const centerSlot = (hpssWriteIdx + HPSS_HALF_TIME) % HPSS_TIME_LEN;
      const centerS = melRing[centerSlot];
      const auxSlot = outIdx & AUX_RING_MASK;

      let sumH = 0;
      let sumP = 0;
      for (let m = 0; m < MEL_BANDS; m++) {
        const s = centerS[m];
        for (let t = 0; t < HPSS_TIME_LEN; t++) {
          medianTimeBuf[t] = melRing[t][m];
        }
        const mh = fastMedian(medianTimeBuf, HPSS_TIME_LEN);

        for (let d = -HPSS_HALF_FREQ; d <= HPSS_HALF_FREQ; d++) {
          const bm = m + d;
          medianFreqBuf[d + HPSS_HALF_FREQ] = (bm >= 0 && bm < MEL_BANDS) ? centerS[bm] : 0;
        }
        const mp = fastMedian(medianFreqBuf, HPSS_FREQ_LEN);

        const linMh = Math.max(0, Math.expm1(mh) / LOG_GAMMA);
        const linMp = Math.max(0, Math.expm1(mp) / LOG_GAMMA);
        const mh2 = linMh * linMh;
        const mp2 = linMp * linMp;
        currPWeight[m] = mp2 / (mh2 + mp2 + 1e-12);

        let h = 0;
        let p = 0;
        let r = 0;
        if (linMh >= HPSS_MARGIN * linMp && linMh > EPS) {
          h = s;
          sumH += s;
        } else if (linMp >= HPSS_MARGIN * linMh && linMp > EPS) {
          p = s;
          sumP += s;
        } else {
          r = s;
          if (linMh > 1.15 * linMp && linMh > EPS) {
            const wH = mh2 / (mh2 + mp2 + 1e-12);
            sumH += s * wH;
            sumP += s * (1 - wH);
          }
        }
        currH[m] = h;
        currP[m] = p;
        currR[m] = r;
        currHR[m] = h + r;
      }

      const eH = sumH / MEL_BANDS;
      const eP = sumP / MEL_BANDS;
      const hRatio = eH / (eH + eP + EPS);

      let oKick = 0;
      let oSnare = 0;
      let oHat = 0;
      let oMelody = 0;
      const currChroma = rawChromaRing[auxSlot];
      const currShort = shortRing[auxSlot];

      if (hasPrevFrame) {
        const pMaskKick = bandPRatio(currPWeight, centerS, kickStart, kickEnd);
        const pMaskSnare = bandPRatio(currPWeight, centerS, snareStart, snareEnd);
        const pMaskHat = bandPRatio(currPWeight, centerS, hatStart, hatEnd);

        const shortLowFlux = Math.max(0, currShort[0] - prevShort2[0]) * (1 + 0.24 * prevShort2[0]);
        const shortMidFlux = Math.max(0, currShort[1] - prevShort2[1]) * (1 + 0.24 * prevShort2[1]);
        const shortHighFlux = Math.max(0, currShort[2] - prevShort2[2]) * (1 + 0.24 * prevShort2[2]);

        oKick = pMaskKick * shortLowFlux;
        oSnare = pMaskSnare * shortMidFlux;
        oHat = pMaskHat * shortHighFlux;

        let sumMel = 0;
        for (let m = melodyStart; m < melodyEnd; m++) {
          const d = currHR[m] - maxNeighbor(prevHR, m);
          if (d > 0) sumMel += d;
        }
        let hcdf = 0;
        for (let c = 0; c < CHROMA_BINS; c++) {
          const pC = prevChroma[c];
          const pL = prevChroma[(c + 11) % 12];
          const pR = prevChroma[(c + 1) % 12];
          const prevNorm = Math.sqrt(pL * pL + pC * pC + pR * pR);
          const d = currChroma[c] - prevNorm;
          if (d > 0) hcdf += d;
        }
        oMelody = sumMel / (melodyEnd - melodyStart) + 0.25 * hRatio * hcdf;
      }

      prevHR.set(currHR);
      prevShort2.set(prevShort1);
      prevShort1.set(prevShort0);
      prevShort0.set(currShort);
      prevChroma.set(currChroma);
      hasPrevFrame = true;

      const sfm = rawSfmRing[auxSlot];
      const pitchGate = eH / (eH + 0.5 * eP + EPS);
      const pConfRaw = rawPitchConfRing[auxSlot] * pitchGate;
      const pConf = pConfRaw > 1 ? 1 : (pConfRaw < 0 ? 0 : pConfRaw);
      const pMidi = pConf >= 0.25 ? rawPitchMidiRing[auxSlot] : 0;

      onsetKick.push(oKick);
      onsetSnare.push(oSnare);
      onsetHat.push(oHat);
      onsetMelody.push(oMelody);
      harmonicEnergy.push(eH);
      percussiveEnergy.push(eP);
      spectralFlatness.push(sfm);
      pitchMidi.push(pMidi);
      pitchConfidence.push(pConf);
      visBass.push(rawVisRing[auxSlot][0]);
      visMid.push(rawVisRing[auxSlot][1]);
      visHigh.push(rawVisRing[auxSlot][2]);
      chroma12.pushAll(currChroma);
    }

    function pushMelFrameToHpss(melLog) {
      const dst = melRing[hpssWriteIdx];
      if (melLog) dst.set(melLog);
      else dst.fill(0);
      hpssWriteIdx = (hpssWriteIdx + 1) % HPSS_TIME_LEN;
      hpssTotalPushed++;

      if (hpssTotalPushed >= HPSS_HALF_TIME + 1 && emittedFrames < pushedFrames) {
        const outIdx = hpssTotalPushed - HPSS_HALF_TIME - 1;
        if (outIdx === emittedFrames) {
          emitDelayedHpssFrame(outIdx);
          emittedFrames++;
        }
      }
    }

    function processCurrentFrame() {
      const frameIdx = pushedFrames;
      const ringSlot = frameIdx & AUX_RING_MASK;

      // 1. Optional Beat This! 50 fps 128-bin Slaney log-mel on even 100 Hz frames
      if (emitBt && (frameIdx & 1) === 0) {
        for (let i = 0; i < BT_FFT; i++) {
          reBt[i] = pcmRing[(pcmWriteIdx + btOffset + i) & (LONG_FFT - 1)] * hBt[i];
          imBt[i] = 0;
        }
        fftBt.forward(reBt, imBt);
        for (let k = 0; k < BT_BINS; k++) {
          magBt[k] = Math.hypot(reBt[k], imBt[k]) * btMagScale;
        }
        bt128Fb.applyLog(magBt, BT_LOG_MULT, btMelScratch);
        beatThisMel128.pushAll(btMelScratch);
      }

      // 2. Short-window STFT (N=512)
      for (let i = 0; i < SHORT_FFT; i++) {
        reShort[i] = pcmRing[(pcmWriteIdx + shortOffset + i) & (LONG_FFT - 1)] * hShort[i];
        imShort[i] = 0;
      }
      fftShort.forward(reShort, imShort);
      for (let k = 0; k < SHORT_BINS; k++) {
        magShort[k] = Math.hypot(reShort[k], imShort[k]) * shortMagScale;
      }
      let sLow = 0, sMid = 0, sHigh = 0;
      for (let k = shortLowStart; k < shortLowEnd; k++) sLow += magShort[k];
      for (let k = shortMidStart; k < shortMidEnd; k++) sMid += magShort[k];
      for (let k = shortHighStart; k < shortHighEnd; k++) sHigh += magShort[k];
      const sr = shortRing[ringSlot];
      sr[0] = Math.log(1 + LOG_GAMMA * sLow / Math.max(1, shortLowEnd - shortLowStart));
      sr[1] = Math.log(1 + LOG_GAMMA * sMid / Math.max(1, shortMidEnd - shortMidStart));
      sr[2] = Math.log(1 + LOG_GAMMA * sHigh / Math.max(1, shortHighEnd - shortHighStart));

      // 3. Long-window STFT (N=2048)
      for (let i = 0; i < LONG_FFT; i++) {
        reLong[i] = pcmRing[(pcmWriteIdx + i) & (LONG_FFT - 1)] * hLong[i];
        imLong[i] = 0;
      }
      fftLong.forward(reLong, imLong);
      for (let k = 0; k < LONG_BINS; k++) {
        magLong[k] = Math.hypot(reLong[k], imLong[k]) * longMagScale;
      }

      // 4. Raw vis envelopes
      const vr = rawVisRing[ringSlot];
      vr[0] = avgBandLogMag(magLong, visBassStart, visBassEnd);
      vr[1] = avgBandLogMag(magLong, visMidStart, visMidEnd);
      vr[2] = avgBandLogMag(magLong, visHighStart, visHighEnd);

      // 4b. Narrowband spectral flatness (Wiener entropy)
      let sfmSumLog = 0;
      let sfmSumPwr = 0;
      const sfmCount = sfmBinEnd - sfmBinStart;
      for (let k = sfmBinStart; k < sfmBinEnd; k++) {
        const m = magLong[k];
        const pwr = m * m;
        sfmSumLog += Math.log(pwr + 1e-12);
        sfmSumPwr += pwr;
      }
      const meanPwr = sfmCount > 0 ? sfmSumPwr / sfmCount : 0;
      if (meanPwr < 1e-10) {
        rawSfmRing[ringSlot] = 1;
      } else {
        const sfmVal = Math.exp(sfmSumLog / sfmCount) / (meanPwr + 1e-12);
        rawSfmRing[ringSlot] = sfmVal > 1 ? 1 : (sfmVal < 0 ? 0 : sfmVal);
      }

      // 5. 12-D L2-normalized chroma
      const ch = rawChromaRing[ringSlot];
      ch.fill(0);
      for (let k = chromaBinStart; k <= chromaBinEnd; k++) {
        const m = magLong[k];
        const pwr = m * m;
        const base = chromaBinPc[k];
        const frac = chromaBinFrac[k];
        ch[base] += pwr * (1 - frac);
        ch[(base + 1) % 12] += pwr * frac;
      }
      let normSq = 0;
      for (let c = 0; c < CHROMA_BINS; c++) normSq += ch[c] * ch[c];
      if (normSq > 1e-14) {
        const inv = 1 / Math.sqrt(normSq);
        for (let c = 0; c < CHROMA_BINS; c++) ch[c] *= inv;
      } else {
        ch.fill(0);
      }

      // 6. Harmonic-summation pitch salience (MIDI 43..95)
      let maxBandMag = 0;
      for (let k = 9; k <= 190; k++) {
        if (magLong[k] > maxBandMag) maxBandMag = magLong[k];
      }
      if (maxBandMag > 1e-4) {
        let sumSal = 0;
        let bestSal = 0;
        let bestIdx = 0;
        for (let idx = 0; idx < MIDI_PITCH_COUNT; idx++) {
          const f0 = pitchF0[idx];
          const f0Mag = interpMag(magLong, f0 * binsPerHz);
          if (f0Mag < 0.22 * maxBandMag) {
            pitchSalience[idx] = 0;
            continue;
          }
          let num = 0;
          let den = 0;
          for (let h = 1; h <= 4; h++) {
            const hf = f0 * h;
            if (hf >= 10500.0) break;
            const w = HARM_WEIGHTS[h - 1];
            num += w * interpMag(magLong, hf * binsPerHz);
            den += w;
          }
          const sal = den > 0 ? num / den : 0;
          pitchSalience[idx] = sal;
          sumSal += sal;
          if (sal > bestSal) {
            bestSal = sal;
            bestIdx = idx;
          }
        }
        const meanSal = sumSal / MIDI_PITCH_COUNT;
        let refinedMidi = MIN_MIDI_PITCH + bestIdx;
        if (bestIdx > 0 && bestIdx < MIDI_PITCH_COUNT - 1) {
          const y0 = pitchSalience[bestIdx - 1];
          const y1 = pitchSalience[bestIdx];
          const y2 = pitchSalience[bestIdx + 1];
          const denom = y0 - 2 * y1 + y2;
          if (Math.abs(denom) > 1e-6 && y0 > 0 && y2 > 0) {
            const d = Math.max(-0.5, Math.min(0.5, 0.5 * (y0 - y2) / denom));
            refinedMidi += d;
          }
        }
        const rawConf = Math.max(0, Math.min(1, (bestSal - meanSal) / (bestSal + 2 * meanSal + EPS)));
        rawPitchMidiRing[ringSlot] = bestSal > 1e-4 ? refinedMidi : 0;
        rawPitchConfRing[ringSlot] = rawConf;
      } else {
        rawPitchMidiRing[ringSlot] = 0;
        rawPitchConfRing[ringSlot] = 0;
      }

      // 7. 96-band HTK log-mel
      mel96Fb.applyLog(magLong, LOG_GAMMA, currMel);

      pushedFrames++;
      pushMelFrameToHpss(currMel);
    }

    // Stream PCM in chunks to emit smooth progress messages
    const progressStep = Math.max(4410, Math.floor(totalSamples / 40));
    let nextReport = progressStep;
    for (let i = 0; i < totalSamples; i++) {
      pcmRing[pcmWriteIdx] = pcm[i];
      pcmWriteIdx = (pcmWriteIdx + 1) & (LONG_FFT - 1);
      totalSamplesIn++;
      samplesUntilNextHop--;
      if (samplesUntilNextHop <= 0) {
        processCurrentFrame();
        samplesUntilNextHop += hopForFrame(pushedFrames - 1);
      }
      if (onProgress && i >= nextReport) {
        onProgress(Math.min(0.95, i / totalSamples));
        nextReport += progressStep;
      }
    }

    // Flush tail zeros for center alignment
    if (totalSamplesIn > 0) {
      let nextCenter = totalSamplesForFrames(pushedFrames);
      const tailZeros = LONG_FFT >> 1;
      for (let i = 0; i < tailZeros; i++) {
        pcmRing[pcmWriteIdx] = 0;
        pcmWriteIdx = (pcmWriteIdx + 1) & (LONG_FFT - 1);
        samplesUntilNextHop--;
        if (samplesUntilNextHop <= 0) {
          if (nextCenter < totalSamplesIn) {
            const hop = hopForFrame(pushedFrames);
            processCurrentFrame();
            nextCenter += hop;
            samplesUntilNextHop += hop;
          } else {
            break;
          }
        }
      }
    }

    let flushCount = 0;
    while (flushCount < HPSS_HALF_TIME && emittedFrames < pushedFrames) {
      pushMelFrameToHpss(null);
      flushCount++;
    }

    const bassArr = visBass.toFloat32Array();
    const midArr = visMid.toFloat32Array();
    const highArr = visHigh.toFloat32Array();
    normalizeVisInPlace(bassArr);
    normalizeVisInPlace(midArr);
    normalizeVisInPlace(highArr);

    const btArr = emitBt ? beatThisMel128.toFloat32Array() : new Float32Array(0);
    const btFrames = emitBt && btArr.length > 0 ? Math.floor(btArr.length / BT_MELS) : 0;

    if (onProgress) onProgress(1.0);

    return {
      frameCount: emittedFrames,
      durationSec: totalSamplesForFrames(emittedFrames) / TARGET_SR,
      onsetKick: onsetKick.toFloat32Array(),
      onsetSnare: onsetSnare.toFloat32Array(),
      onsetHat: onsetHat.toFloat32Array(),
      onsetMelody: onsetMelody.toFloat32Array(),
      harmonicEnergy: harmonicEnergy.toFloat32Array(),
      percussiveEnergy: percussiveEnergy.toFloat32Array(),
      spectralFlatness: spectralFlatness.toFloat32Array(),
      pitchMidi: pitchMidi.toFloat32Array(),
      pitchConfidence: pitchConfidence.toFloat32Array(),
      visBass: bassArr,
      visMid: midArr,
      visHigh: highArr,
      chroma12: chroma12.toFloat32Array(),
      beatThisMelFrames: btFrames,
      beatThisMel128: btArr,
    };
  }

  // CommonJS export for Node.js smoke tests
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = { analyzePcmMir, TARGET_SR };
  }

  // Web Worker runtime listener
  if (typeof globalScope !== 'undefined' && typeof globalScope.importScripts === 'function' && typeof globalScope.addEventListener === 'function') {
    globalScope.addEventListener('message', (event) => {
      const data = event.data || {};
      if (data.type !== 'analyze') return;
      const requestId = data.requestId || 0;
      try {
        const pcm = new Float32Array(data.pcmBuffer);
        const sampleRate = Number(data.sampleRate) || TARGET_SR;
        const emitBeatThisMel = !!data.emitBeatThisMel;
        const res = analyzePcmMir(pcm, sampleRate, emitBeatThisMel, (p) => {
          globalScope.postMessage({ type: 'progress', requestId, p });
        });

        const transfers = [
          res.onsetKick.buffer,
          res.onsetSnare.buffer,
          res.onsetHat.buffer,
          res.onsetMelody.buffer,
          res.harmonicEnergy.buffer,
          res.percussiveEnergy.buffer,
          res.spectralFlatness.buffer,
          res.pitchMidi.buffer,
          res.pitchConfidence.buffer,
          res.visBass.buffer,
          res.visMid.buffer,
          res.visHigh.buffer,
          res.chroma12.buffer,
        ];
        if (res.beatThisMel128.byteLength > 0) {
          transfers.push(res.beatThisMel128.buffer);
        }

        globalScope.postMessage(
          {
            type: 'done',
            requestId,
            ok: true,
            frameCount: res.frameCount,
            durationSec: res.durationSec,
            onsetKick: res.onsetKick,
            onsetSnare: res.onsetSnare,
            onsetHat: res.onsetHat,
            onsetMelody: res.onsetMelody,
            harmonicEnergy: res.harmonicEnergy,
            percussiveEnergy: res.percussiveEnergy,
            spectralFlatness: res.spectralFlatness,
            pitchMidi: res.pitchMidi,
            pitchConfidence: res.pitchConfidence,
            visBass: res.visBass,
            visMid: res.visMid,
            visHigh: res.visHigh,
            chroma12: res.chroma12,
            beatThisMelFrames: res.beatThisMelFrames,
            beatThisMel128: res.beatThisMel128,
          },
          transfers
        );
      } catch (err) {
        globalScope.postMessage({
          type: 'error',
          requestId,
          ok: false,
          error: err && err.message ? err.message : String(err),
        });
      }
    });
  }
})(typeof self !== 'undefined' ? self : globalThis);
