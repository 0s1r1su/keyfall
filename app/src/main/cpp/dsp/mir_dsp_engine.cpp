#include "mir_dsp_engine.h"

#include "pffft/pffft.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace keyfall::mir {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr float kEps = 1e-6f;
constexpr float kMinVisNorm = 1e-4f;
constexpr int kMinMidiPitch = 43;  // G2 = 98.0 Hz
constexpr int kMaxMidiPitch = 95;  // B6 = 1975.5 Hz
constexpr int kMidiPitchCount = kMaxMidiPitch - kMinMidiPitch + 1;  // 53

// Slaney mel constants (matching torchaudio / librosa mel_scale="slaney")
constexpr double kSlaneyFSp = 200.0 / 3.0;
constexpr double kSlaneyMinLogHz = 1000.0;
constexpr double kSlaneyMinLogMel = kSlaneyMinLogHz / kSlaneyFSp;  // 15.0
constexpr double kSlaneyLogStep = 0.06875177742094912;  // ln(6.4) / 27.0

inline double hzToMelHtk(double hz) noexcept {
    return 2595.0 * std::log10(1.0 + hz / 700.0);
}

inline double melToHzHtk(double mel) noexcept {
    return 700.0 * (std::pow(10.0, mel / 2595.0) - 1.0);
}

inline double hzToMelSlaney(double hz) noexcept {
    if (hz < kSlaneyMinLogHz) {
        return hz / kSlaneyFSp;
    }
    return kSlaneyMinLogMel + std::log(hz / kSlaneyMinLogHz) / kSlaneyLogStep;
}

inline double melToHzSlaney(double mel) noexcept {
    if (mel < kSlaneyMinLogMel) {
        return mel * kSlaneyFSp;
    }
    return kSlaneyMinLogHz * std::exp((mel - kSlaneyMinLogMel) * kSlaneyLogStep);
}

inline float clamp01(float v) noexcept {
    return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
}

inline float sanitize(float v) noexcept {
    return std::isfinite(v) ? v : 0.0f;
}

inline double sinc(double x) noexcept {
    if (std::fabs(x) < 1e-8) {
        return 1.0;
    }
    const double px = kPi * x;
    return std::sin(px) / px;
}

inline void buildHammingLowpassFir(float* taps, int tapCount, double normalizedCutoff) noexcept {
    const int half = tapCount / 2;
    double sum = 0.0;
    for (int i = 0; i < tapCount; ++i) {
        const double x = static_cast<double>(i - half);
        const double h = 2.0 * normalizedCutoff * sinc(2.0 * normalizedCutoff * x);
        const double w = 0.54 - 0.46 * std::cos(2.0 * kPi * i / (tapCount - 1));
        const double v = h * w;
        taps[i] = static_cast<float>(v);
        sum += v;
    }
    if (std::fabs(sum) > 1e-12) {
        const float inv = static_cast<float>(1.0 / sum);
        for (int i = 0; i < tapCount; ++i) {
            taps[i] *= inv;
        }
    }
}

inline float sampleMagInterp(const float* orderedFft, int nBins, float binPos, float scale) noexcept {
    if (binPos <= 0.0f || binPos >= static_cast<float>(nBins - 1)) {
        return 0.0f;
    }
    const int i0 = static_cast<int>(binPos);
    const int i1 = i0 + 1;
    const float frac = binPos - static_cast<float>(i0);
    auto binMag = [orderedFft, nBins, scale](int k) noexcept -> float {
        if (k == 0) {
            return std::fabs(orderedFft[0]) * scale;
        }
        if (k == nBins - 1) {
            return std::fabs(orderedFft[1]) * scale;
        }
        const float re = orderedFft[2 * k];
        const float im = orderedFft[2 * k + 1];
        return std::sqrt(re * re + im * im) * scale;
    };
    return binMag(i0) * (1.0f - frac) + binMag(i1) * frac;
}

inline float orderedBinMag(const float* orderedFft, int nBins, int k, float scale) noexcept {
    if (k <= 0) {
        return std::fabs(orderedFft[0]) * scale;
    }
    if (k >= nBins - 1) {
        return std::fabs(orderedFft[1]) * scale;
    }
    const float re = orderedFft[2 * k];
    const float im = orderedFft[2 * k + 1];
    return std::sqrt(re * re + im * im) * scale;
}

}  // namespace

MirDspEngine::MirDspEngine(int inputSampleRate, bool emitBeatThisMel)
    : inputSampleRate_(inputSampleRate > 0 ? inputSampleRate : kTargetSampleRate),
      emitBeatThisMel_(emitBeatThisMel) {
    fftShort_ = pffft_new_setup(kShortFftSize, PFFFT_REAL);
    fftLong_ = pffft_new_setup(kLongFftSize, PFFFT_REAL);
    if (emitBeatThisMel_) {
        fftBt_ = pffft_new_setup(kBtFftSize, PFFFT_REAL);
    }

    fftBuf_ = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(kLongFftSize) * sizeof(float)));
    fftWork_ = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(kLongFftSize) * sizeof(float)));

    if (!fftShort_ || !fftLong_ || (emitBeatThisMel_ && !fftBt_) || !fftBuf_ || !fftWork_) {
        valid_ = false;
        return;
    }

    std::memset(fftBuf_, 0, static_cast<size_t>(kLongFftSize) * sizeof(float));
    std::memset(fftWork_, 0, static_cast<size_t>(kLongFftSize) * sizeof(float));

    initResampler(inputSampleRate_);
    initWindows();
    initMel96Filterbank();
    if (emitBeatThisMel_) {
        initBeatThis128Filterbank();
    }
    initChromaAndPitchTables();

    // Reserve initial capacity for ~30 seconds to minimize early vector reallocations.
    constexpr size_t kInitialFrames = 3000;
    result_.onsetKick.reserve(kInitialFrames);
    result_.onsetSnare.reserve(kInitialFrames);
    result_.onsetHat.reserve(kInitialFrames);
    result_.onsetMelody.reserve(kInitialFrames);
    result_.harmonicEnergy.reserve(kInitialFrames);
    result_.percussiveEnergy.reserve(kInitialFrames);
    result_.spectralFlatness.reserve(kInitialFrames);
    result_.pitchMidi.reserve(kInitialFrames);
    result_.pitchConfidence.reserve(kInitialFrames);
    result_.visBass.reserve(kInitialFrames);
    result_.visMid.reserve(kInitialFrames);
    result_.visHigh.reserve(kInitialFrames);
    result_.chroma12.reserve(kInitialFrames * kChromaBins);
    if (emitBeatThisMel_) {
        result_.beatThisMel128.reserve((kInitialFrames / 2 + 1) * kBtMels);
    }

    valid_ = true;
}

MirDspEngine::~MirDspEngine() {
    if (fftShort_) {
        pffft_destroy_setup(fftShort_);
        fftShort_ = nullptr;
    }
    if (fftLong_) {
        pffft_destroy_setup(fftLong_);
        fftLong_ = nullptr;
    }
    if (fftBt_) {
        pffft_destroy_setup(fftBt_);
        fftBt_ = nullptr;
    }
    if (fftBuf_) {
        pffft_aligned_free(fftBuf_);
        fftBuf_ = nullptr;
    }
    if (fftWork_) {
        pffft_aligned_free(fftWork_);
        fftWork_ = nullptr;
    }
}

void MirDspEngine::initResampler(int inputSampleRate) noexcept {
    resampleStep_ = static_cast<double>(inputSampleRate) / static_cast<double>(kTargetSampleRate);
    resamplePos_ = 0.0;
    decimPhase_ = 0;
    firWriteIdx_ = 0;
    firPrimed_ = 0;
    hermitePrimed_ = 0;
    std::memset(firHist_, 0, sizeof(firHist_));
    std::memset(hermiteHist_, 0, sizeof(hermiteHist_));

    if (inputSampleRate == kTargetSampleRate) {
        resampleMode_ = ResampleMode::PassThrough;
        firTapCount_ = 0;
        firHalfTaps_ = 0;
    } else if (inputSampleRate == kTargetSampleRate * 2) {
        // 44,100 Hz -> 22,050 Hz: 15-tap Hamming windowed-sinc LPF (~9.8 kHz) + 2:1 decimation.
        resampleMode_ = ResampleMode::Decimate2x;
        firTapCount_ = 15;
        firHalfTaps_ = firTapCount_ / 2;
        const double cutoff = 9800.0 / static_cast<double>(inputSampleRate);
        buildHammingLowpassFir(firTaps_, firTapCount_, cutoff);
    } else {
        resampleMode_ = ResampleMode::GeneralFirHermite;
        if (inputSampleRate > kTargetSampleRate) {
            firTapCount_ = 31;
            firHalfTaps_ = firTapCount_ / 2;
            const double cutoff = (0.45 * static_cast<double>(kTargetSampleRate)) /
                                  static_cast<double>(inputSampleRate);
            buildHammingLowpassFir(firTaps_, firTapCount_, cutoff);
        } else {
            firTapCount_ = 0;
            firHalfTaps_ = 0;
        }
    }
}

void MirDspEngine::initWindows() noexcept {
    double sumShort = 0.0;
    for (int i = 0; i < kShortFftSize; ++i) {
        const double w = 0.5 * (1.0 - std::cos(2.0 * kPi * i / kShortFftSize));
        hannShort_[i] = static_cast<float>(w);
        sumShort += w;
    }
    shortMagScale_ = static_cast<float>(2.0 / sumShort);

    double sumLong = 0.0;
    for (int i = 0; i < kLongFftSize; ++i) {
        const double w = 0.5 * (1.0 - std::cos(2.0 * kPi * i / kLongFftSize));
        hannLong_[i] = static_cast<float>(w);
        sumLong += w;
    }
    longMagScale_ = static_cast<float>(2.0 / sumLong);

    double sumBtSq = 0.0;
    for (int i = 0; i < kBtFftSize; ++i) {
        const double w = 0.5 * (1.0 - std::cos(2.0 * kPi * i / kBtFftSize));
        hannBt_[i] = static_cast<float>(w);
        sumBtSq += static_cast<double>(hannBt_[i]) * static_cast<double>(hannBt_[i]);
    }
    // torchaudio MelSpectrogram(..., normalized="frame_length", power=1) scales by 1 / sqrt(sum(window^2)).
    btMagScale_ = (sumBtSq > 0.0) ? static_cast<float>(1.0 / std::sqrt(sumBtSq)) : 1.0f;
}

void MirDspEngine::initMel96Filterbank() {
    constexpr double kFMin = 27.5;
    constexpr double kFMax = 11000.0;
    const double melMin = hzToMelHtk(kFMin);
    const double melMax = hzToMelHtk(kFMax);
    const double melStep = (melMax - melMin) / static_cast<double>(kMelBands + 1);
    const double binHz = static_cast<double>(kTargetSampleRate) / static_cast<double>(kLongFftSize);

    double hzPts[kMelBands + 2]{};
    for (int i = 0; i < kMelBands + 2; ++i) {
        hzPts[i] = melToHzHtk(melMin + melStep * i);
    }

    mel96Fb_.bandCount = kMelBands;
    mel96Fb_.binStart.resize(kMelBands);
    mel96Fb_.weightOffset.resize(kMelBands);
    mel96Fb_.weightCount.resize(kMelBands);
    mel96Fb_.weights.clear();
    mel96Fb_.weights.reserve(2048);

    // Build sparse triangular mel filterbank WITHOUT area normalization.
    for (int m = 0; m < kMelBands; ++m) {
        const double fLeft = hzPts[m];
        const double fCenter = hzPts[m + 1];
        const double fRight = hzPts[m + 2];
        melCenterHz_[m] = static_cast<float>(fCenter);

        const int startK = std::max(1, static_cast<int>(std::floor(fLeft / binHz)));
        const int endK = std::min(kLongBins - 1, static_cast<int>(std::ceil(fRight / binHz)));

        const int offset = static_cast<int>(mel96Fb_.weights.size());
        int firstNonZero = -1;
        int lastNonZero = -1;
        for (int k = startK; k <= endK; ++k) {
            const double fk = k * binHz;
            double w = 0.0;
            if (fk >= fLeft && fk <= fCenter && fCenter > fLeft) {
                w = (fk - fLeft) / (fCenter - fLeft);
            } else if (fk > fCenter && fk <= fRight && fRight > fCenter) {
                w = (fRight - fk) / (fRight - fCenter);
            }
            if (w > 1e-6) {
                if (firstNonZero < 0) {
                    firstNonZero = k;
                }
                while (lastNonZero >= 0 && lastNonZero + 1 < k) {
                    mel96Fb_.weights.push_back(0.0f);
                    ++lastNonZero;
                }
                mel96Fb_.weights.push_back(static_cast<float>(w));
                lastNonZero = k;
            }
        }

        if (firstNonZero < 0) {
            // Ensure ultra-low bands (e.g. 27.5..50 Hz) always sample their nearest FFT bin.
            const int nearest = std::clamp(static_cast<int>(std::llround(fCenter / binHz)), 1, kLongBins - 1);
            firstNonZero = nearest;
            mel96Fb_.weights.push_back(1.0f);
            lastNonZero = nearest;
        }

        mel96Fb_.binStart[m] = firstNonZero;
        mel96Fb_.weightOffset[m] = offset;
        mel96Fb_.weightCount[m] = static_cast<int>(mel96Fb_.weights.size()) - offset;
    }

    auto findBandRange = [this](float fLo, float fHi, int& outStart, int& outEnd) noexcept {
        int s = kMelBands;
        int e = 0;
        for (int m = 0; m < kMelBands; ++m) {
            if (melCenterHz_[m] >= fLo && melCenterHz_[m] <= fHi) {
                if (m < s) s = m;
                if (m + 1 > e) e = m + 1;
            }
        }
        if (s >= e) {
            s = 0;
            e = 1;
        }
        outStart = s;
        outEnd = e;
    };

    findBandRange(30.0f, 180.0f, kickStart_, kickEnd_);
    findBandRange(180.0f, 4000.0f, snareStart_, snareEnd_);
    findBandRange(4000.0f, 11000.0f, hatStart_, hatEnd_);
    findBandRange(150.0f, 4000.0f, melodyStart_, melodyEnd_);
    sfmBinStart_ = std::max(1, static_cast<int>(std::ceil(150.0 / binHz)));
    sfmBinEnd_ = std::min(kLongBins, static_cast<int>(std::floor(3500.0 / binHz)) + 1);

    const double shortBinHz = static_cast<double>(kTargetSampleRate) / static_cast<double>(kShortFftSize);
    shortLowStartBin_ = std::max(1, static_cast<int>(std::floor(30.0 / shortBinHz)));
    shortLowEndBin_ = std::min(kShortBins, static_cast<int>(std::ceil(180.0 / shortBinHz)) + 1);
    shortMidStartBin_ = shortLowEndBin_;
    shortMidEndBin_ = std::min(kShortBins, static_cast<int>(std::ceil(4000.0 / shortBinHz)) + 1);
    shortHighStartBin_ = shortMidEndBin_;
    shortHighEndBin_ = std::min(kShortBins, static_cast<int>(std::floor(11000.0 / shortBinHz)) + 1);

    visBassStartBin_ = std::max(1, static_cast<int>(std::ceil(20.0 / binHz)));      // bin 2 (~21.5 Hz)
    visBassEndBin_ = std::min(kLongBins, static_cast<int>(std::floor(250.0 / binHz)) + 1);  // bin 24 (~247.6 Hz -> 22 bins)
    visMidStartBin_ = visBassEndBin_;
    visMidEndBin_ = std::min(kLongBins, static_cast<int>(std::floor(4000.0 / binHz)) + 1);
    visHighStartBin_ = visMidEndBin_;
    visHighEndBin_ = std::min(kLongBins, static_cast<int>(std::floor(11000.0 / binHz)) + 1);
}

void MirDspEngine::initBeatThis128Filterbank() {
    constexpr double kFMin = 30.0;
    constexpr double kFMax = 11000.0;
    const double melMin = hzToMelSlaney(kFMin);
    const double melMax = hzToMelSlaney(kFMax);
    const double melStep = (melMax - melMin) / static_cast<double>(kBtMels + 1);
    const double binHz = static_cast<double>(kTargetSampleRate) / static_cast<double>(kBtFftSize);

    double hzPts[kBtMels + 2]{};
    for (int i = 0; i < kBtMels + 2; ++i) {
        hzPts[i] = melToHzSlaney(melMin + melStep * i);
    }

    bt128Fb_.bandCount = kBtMels;
    bt128Fb_.binStart.resize(kBtMels);
    bt128Fb_.weightOffset.resize(kBtMels);
    bt128Fb_.weightCount.resize(kBtMels);
    bt128Fb_.weights.clear();
    bt128Fb_.weights.reserve(1536);

    // Slaney mel scale without area normalization (norm=None, unit-peak triangles 0..1),
    // matching upstream torchaudio default.
    for (int m = 0; m < kBtMels; ++m) {
        const double fLeft = hzPts[m];
        const double fCenter = hzPts[m + 1];
        const double fRight = hzPts[m + 2];

        const int startK = std::max(0, static_cast<int>(std::floor(fLeft / binHz)));
        const int endK = std::min(kBtBins - 1, static_cast<int>(std::ceil(fRight / binHz)));

        const int offset = static_cast<int>(bt128Fb_.weights.size());
        int firstNonZero = -1;
        int lastNonZero = -1;
        for (int k = startK; k <= endK; ++k) {
            const double fk = k * binHz;
            double w = 0.0;
            if (fk >= fLeft && fk <= fCenter && fCenter > fLeft) {
                w = (fk - fLeft) / (fCenter - fLeft);
            } else if (fk > fCenter && fk <= fRight && fRight > fCenter) {
                w = (fRight - fk) / (fRight - fCenter);
            }
            if (w > 1e-8) {
                if (firstNonZero < 0) {
                    firstNonZero = k;
                }
                while (lastNonZero >= 0 && lastNonZero + 1 < k) {
                    bt128Fb_.weights.push_back(0.0f);
                    ++lastNonZero;
                }
                bt128Fb_.weights.push_back(static_cast<float>(w));
                lastNonZero = k;
            }
        }
        if (firstNonZero < 0) {
            const int nearest = std::clamp(static_cast<int>(std::llround(fCenter / binHz)), 0, kBtBins - 1);
            firstNonZero = nearest;
            bt128Fb_.weights.push_back(1.0f);
        }

        bt128Fb_.binStart[m] = firstNonZero;
        bt128Fb_.weightOffset[m] = offset;
        bt128Fb_.weightCount[m] = static_cast<int>(bt128Fb_.weights.size()) - offset;
    }
}

void MirDspEngine::initChromaAndPitchTables() {
    const double binHz = static_cast<double>(kTargetSampleRate) / static_cast<double>(kLongFftSize);
    chromaBinStart_ = std::max(1, static_cast<int>(std::ceil(65.0 / binHz)));
    chromaBinEnd_ = std::min(kLongBins - 1, std::min(199, static_cast<int>(std::floor(2100.0 / binHz))));
    for (int k = chromaBinStart_; k <= chromaBinEnd_; ++k) {
        const double fk = k * binHz;
        const double midi = 69.0 + 12.0 * std::log2(fk / 440.0);
        double pc = std::fmod(midi, 12.0);
        if (pc < 0.0) {
            pc += 12.0;
        }
        const int base = static_cast<int>(std::floor(pc)) % 12;
        chromaBinPc_[k] = base;
        chromaBinFrac_[k] = static_cast<float>(pc - std::floor(pc));
    }
}

float MirDspEngine::cubicHermite(float y0, float y1, float y2, float y3, float t) noexcept {
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
}

float MirDspEngine::fastMedian(float* buf, int count) noexcept {
    if (count <= 0) {
        return 0.0f;
    }
    const int mid = count / 2;
    std::nth_element(buf, buf + mid, buf + count);
    return buf[mid];
}

float MirDspEngine::computePercentile(std::vector<float>& scratch, float p) noexcept {
    if (scratch.empty()) {
        return 0.0f;
    }
    const size_t idx = std::min(
        scratch.size() - 1,
        static_cast<size_t>(std::llround(p * static_cast<double>(scratch.size() - 1))));
    std::nth_element(scratch.begin(), scratch.begin() + static_cast<std::ptrdiff_t>(idx), scratch.end());
    return scratch[idx];
}

int MirDspEngine::pushPcm(const float* samples, int count) noexcept {
    if (!valid_ || finished_ || !samples || count <= 0) {
        return finished_ ? -1 : 0;
    }
    newFramesThisPush_ = 0;
    for (int i = 0; i < count; ++i) {
        if (totalSamplesIn_ >= kMaxSamples22050) {
            break;
        }
        handleInputSample(sanitize(samples[i]));
    }
    return newFramesThisPush_;
}

void MirDspEngine::handleInputSample(float raw) noexcept {
    if (resampleMode_ == ResampleMode::PassThrough) {
        pushResampledSample(raw);
        return;
    }

    float filtered = raw;
    if (firTapCount_ > 0) {
        firHist_[firWriteIdx_] = raw;
        float acc = 0.0f;
        int idx = firWriteIdx_;
        for (int t = 0; t < firTapCount_; ++t) {
            acc += firTaps_[t] * firHist_[idx];
            if (--idx < 0) {
                idx = firTapCount_ - 1;
            }
        }
        firWriteIdx_ = (firWriteIdx_ + 1) % firTapCount_;
        // Skip FIR startup group delay so output t=0 aligns with input t=0.
        if (firPrimed_ < firHalfTaps_) {
            ++firPrimed_;
            return;
        }
        filtered = acc;
    }

    if (resampleMode_ == ResampleMode::Decimate2x) {
        if (decimPhase_ == 0) {
            pushResampledSample(filtered);
        }
        decimPhase_ ^= 1;
        return;
    }

    // General cubic Hermite resampler (e.g. 48,000 Hz, 32,000 Hz, 96,000 Hz, 16,000 Hz -> 22,050 Hz).
    hermiteHist_[0] = hermiteHist_[1];
    hermiteHist_[1] = hermiteHist_[2];
    hermiteHist_[2] = hermiteHist_[3];
    hermiteHist_[3] = filtered;
    if (hermitePrimed_ < 2) {
        ++hermitePrimed_;
        return;
    }
    while (resamplePos_ < 1.0) {
        const float out = cubicHermite(
            hermiteHist_[0],
            hermiteHist_[1],
            hermiteHist_[2],
            hermiteHist_[3],
            static_cast<float>(resamplePos_));
        pushResampledSample(out);
        resamplePos_ += resampleStep_;
    }
    resamplePos_ -= 1.0;
}

void MirDspEngine::pushResampledSample(float sample22050) noexcept {
    if (totalSamplesIn_ >= kMaxSamples22050) {
        return;
    }
    pcmRing_[pcmWriteIdx_] = sample22050;
    pcmWriteIdx_ = (pcmWriteIdx_ + 1) & (kLongFftSize - 1);
    ++totalSamplesIn_;

    --samplesUntilNextHop_;
    if (samplesUntilNextHop_ <= 0) {
        processCurrentFrame();
        samplesUntilNextHop_ += kfmir_hop_for_frame(pushedFrames_ - 1);
    }
}

void MirDspEngine::processCurrentFrame() noexcept {
    const int frameIdx = pushedFrames_;
    const int ringSlot = frameIdx & kAuxRingMask;

    // 1. Optional Beat This! 50 fps 128-bin log-mel on every even 100 Hz frame.
    // Exact center alignment: 220 + 221 = 441 = KFMIR_BT_HOP, window [512..1535] centers on slot 1024!
    if (emitBeatThisMel_ && ((frameIdx & 1) == 0)) {
        computeBeatThisFrame();
    }

    // 2. Short-window STFT (N_s = 512, 23.2 ms) center-aligned inside pcmRing_[768..1279].
    constexpr int kShortOffset = (kLongFftSize - kShortFftSize) / 2;  // 768
    for (int i = 0; i < kShortFftSize; ++i) {
        const int idx = (pcmWriteIdx_ + kShortOffset + i) & (kLongFftSize - 1);
        fftBuf_[i] = pcmRing_[idx] * hannShort_[i];
    }
    pffft_transform_ordered(fftShort_, fftBuf_, fftBuf_, fftWork_, PFFFT_FORWARD);
    for (int k = 0; k < kShortBins; ++k) {
        magShortScratch_[k] = orderedBinMag(fftBuf_, kShortBins, k, shortMagScale_);
    }

    float sLow = 0.0f;
    for (int k = shortLowStartBin_; k < shortLowEndBin_; ++k) {
        sLow += magShortScratch_[k];
    }
    float sMid = 0.0f;
    for (int k = shortMidStartBin_; k < shortMidEndBin_; ++k) {
        sMid += magShortScratch_[k];
    }
    float sHigh = 0.0f;
    for (int k = shortHighStartBin_; k < shortHighEndBin_; ++k) {
        sHigh += magShortScratch_[k];
    }
    shortRing_[ringSlot][0] = std::log1p(kLogGamma * sLow /
        std::max(1, shortLowEndBin_ - shortLowStartBin_));
    shortRing_[ringSlot][1] = std::log1p(kLogGamma * sMid /
        std::max(1, shortMidEndBin_ - shortMidStartBin_));
    shortRing_[ringSlot][2] = std::log1p(kLogGamma * sHigh /
        std::max(1, shortHighEndBin_ - shortHighStartBin_));

    // 3. Long-window STFT (N_l = 2048, 92.9 ms, df = 10.77 Hz, 22 bass bins in 20..250 Hz).
    for (int i = 0; i < kLongFftSize; ++i) {
        const int idx = (pcmWriteIdx_ + i) & (kLongFftSize - 1);
        fftBuf_[i] = pcmRing_[idx] * hannLong_[i];
    }
    // Input and output safely alias in PFFFT ordered transform.
    pffft_transform_ordered(fftLong_, fftBuf_, fftBuf_, fftWork_, PFFFT_FORWARD);

    // Cache long-window bin magnitudes once per frame (~4x fewer sqrt calls).
    magLongScratch_[0] = std::fabs(fftBuf_[0]) * longMagScale_;
    for (int k = 1; k < kLongBins - 1; ++k) {
        const float re = fftBuf_[2 * k];
        const float im = fftBuf_[2 * k + 1];
        magLongScratch_[k] = std::sqrt(re * re + im * im) * longMagScale_;
    }
    magLongScratch_[kLongBins - 1] = std::fabs(fftBuf_[1]) * longMagScale_;

    auto sampleCachedMag = [this](float binPos) noexcept -> float {
        if (binPos <= 0.0f || binPos >= static_cast<float>(kLongBins - 1)) return 0.0f;
        const int i0 = static_cast<int>(binPos);
        const float frac = binPos - static_cast<float>(i0);
        return magLongScratch_[i0] * (1.0f - frac) + magLongScratch_[i0 + 1] * frac;
    };

    // 4. Raw visualization envelopes from exact FFT bins (20..250, 250..4000, 4000..11000 Hz).
    auto avgBandMag = [this](int startK, int endK) noexcept -> float {
        if (endK <= startK) return 0.0f;
        float sum = 0.0f;
        for (int k = startK; k < endK; ++k) {
            sum += magLongScratch_[k];
        }
        return std::log1p(kLogGamma * (sum / static_cast<float>(endK - startK)));
    };
    rawVisRing_[ringSlot][0] = avgBandMag(visBassStartBin_, visBassEndBin_);
    rawVisRing_[ringSlot][1] = avgBandMag(visMidStartBin_, visMidEndBin_);
    rawVisRing_[ringSlot][2] = avgBandMag(visHighStartBin_, visHighEndBin_);

    // 4b. Narrowband power spectral flatness (Wiener entropy) over 150..3500 Hz.
    double sfmSumLog = 0.0;
    double sfmSumPwr = 0.0;
    const int sfmCount = sfmBinEnd_ - sfmBinStart_;
    for (int k = sfmBinStart_; k < sfmBinEnd_; ++k) {
        const float mag = magLongScratch_[k];
        const double pwr = static_cast<double>(mag) * static_cast<double>(mag);
        sfmSumLog += std::log(pwr + 1e-12);
        sfmSumPwr += pwr;
    }
    const double meanPwr = (sfmCount > 0) ? (sfmSumPwr / static_cast<double>(sfmCount)) : 0.0;
    rawSfmRing_[ringSlot] = (meanPwr < 1e-10)
        ? 1.0f
        : clamp01(static_cast<float>(
              std::exp(sfmSumLog / static_cast<double>(sfmCount)) / (meanPwr + 1e-12)));

    // 5. 12-D power-weighted L2-normalized chroma from long-window spectrum (65..2100 Hz).
    float* chromaOut = rawChromaRing_[ringSlot];
    std::memset(chromaOut, 0, sizeof(float) * kChromaBins);
    for (int k = chromaBinStart_; k <= chromaBinEnd_; ++k) {
        const float mag = magLongScratch_[k];
        const float pwr = mag * mag;
        const int base = chromaBinPc_[k];
        const float frac = chromaBinFrac_[k];
        chromaOut[base] += pwr * (1.0f - frac);
        chromaOut[(base + 1) % 12] += pwr * frac;
    }
    float chromaNormSq = 0.0f;
    for (int c = 0; c < kChromaBins; ++c) {
        chromaNormSq += chromaOut[c] * chromaOut[c];
    }
    if (chromaNormSq > 1e-14f) {
        const float invNorm = 1.0f / std::sqrt(chromaNormSq);
        for (int c = 0; c < kChromaBins; ++c) {
            chromaOut[c] *= invNorm;
        }
    } else {
        std::memset(chromaOut, 0, sizeof(float) * kChromaBins);
    }

    // 6. Lightweight harmonic summation pitch salience (100..2000 Hz, MIDI 43..95).
    const float binsPerHz = static_cast<float>(kLongFftSize) / static_cast<float>(kTargetSampleRate);
    float maxBandMag = 0.0f;
    for (int k = 9; k <= 190; ++k) {
        const float m = magLongScratch_[k];
        if (m > maxBandMag) maxBandMag = m;
    }
    if (maxBandMag > 1e-4f) {
        static constexpr float kHarmWeights[4] = {1.0f, 0.65f, 0.45f, 0.30f};
        float sumSal = 0.0f;
        float bestSal = 0.0f;
        int bestIdx = 0;
        for (int idx = 0; idx < kMidiPitchCount; ++idx) {
            const float midi = static_cast<float>(kMinMidiPitch + idx);
            const float f0 = 440.0f * std::pow(2.0f, (midi - 69.0f) / 12.0f);
            const float f0Mag = sampleCachedMag(f0 * binsPerHz);
            if (f0Mag < 0.22f * maxBandMag) {
                pitchSalience_[idx] = 0.0f;
                continue;
            }
            float num = 0.0f;
            float den = 0.0f;
            for (int h = 1; h <= 4; ++h) {
                const float hf = f0 * static_cast<float>(h);
                if (hf >= 10500.0f) break;
                num += kHarmWeights[h - 1] * sampleCachedMag(hf * binsPerHz);
                den += kHarmWeights[h - 1];
            }
            const float sal = (den > 0.0f) ? (num / den) : 0.0f;
            pitchSalience_[idx] = sal;
            sumSal += sal;
            if (sal > bestSal) {
                bestSal = sal;
                bestIdx = idx;
            }
        }
        const float meanSal = sumSal / static_cast<float>(kMidiPitchCount);
        float refinedMidi = static_cast<float>(kMinMidiPitch + bestIdx);
        if (bestIdx > 0 && bestIdx < kMidiPitchCount - 1) {
            const float y0 = pitchSalience_[bestIdx - 1];
            const float y1 = pitchSalience_[bestIdx];
            const float y2 = pitchSalience_[bestIdx + 1];
            const float denom = y0 - 2.0f * y1 + y2;
            if (std::fabs(denom) > 1e-6f && y0 > 0.0f && y2 > 0.0f) {
                refinedMidi += std::clamp(0.5f * (y0 - y2) / denom, -0.5f, 0.5f);
            }
        }
        const float rawConf = clamp01((bestSal - meanSal) / (bestSal + 2.0f * meanSal + kEps));
        rawPitchMidiRing_[ringSlot] = (bestSal > 1e-4f) ? refinedMidi : 0.0f;
        rawPitchConfRing_[ringSlot] = rawConf;
    } else {
        rawPitchMidiRing_[ringSlot] = 0.0f;
        rawPitchConfRing_[ringSlot] = 0.0f;
    }

    // 7. Sparse 96-band triangular mel filterbank (no area norm) + ln(1 + 100 * X_Mel).
    for (int m = 0; m < kMelBands; ++m) {
        const int startK = mel96Fb_.binStart[m];
        const int off = mel96Fb_.weightOffset[m];
        const int cnt = mel96Fb_.weightCount[m];
        float sum = 0.0f;
        for (int j = 0; j < cnt; ++j) {
            const float w = mel96Fb_.weights[off + j];
            if (w > 0.0f) {
                sum += w * magLongScratch_[startK + j];
            }
        }
        currMel_[m] = std::log1p(kLogGamma * sum);
    }

    ++pushedFrames_;
    ++newFramesThisPush_;
    pushMelFrameToHpss(currMel_, false);
}

void MirDspEngine::computeBeatThisFrame() noexcept {
    constexpr int kBtOffset = (kLongFftSize - kBtFftSize) / 2;  // 512
    for (int i = 0; i < kBtFftSize; ++i) {
        const int idx = (pcmWriteIdx_ + kBtOffset + i) & (kLongFftSize - 1);
        fftBuf_[i] = pcmRing_[idx] * hannBt_[i];
    }
    pffft_transform_ordered(fftBt_, fftBuf_, fftBuf_, fftWork_, PFFFT_FORWARD);

    for (int m = 0; m < kBtMels; ++m) {
        const int startK = bt128Fb_.binStart[m];
        const int off = bt128Fb_.weightOffset[m];
        const int cnt = bt128Fb_.weightCount[m];
        float sum = 0.0f;
        for (int j = 0; j < cnt; ++j) {
            const float w = bt128Fb_.weights[off + j];
            if (w > 0.0f) {
                sum += w * orderedBinMag(fftBuf_, kBtBins, startK + j, btMagScale_);
            }
        }
        btMelScratch_[m] = std::log1p(kBtLogMult * sum);
    }
    result_.beatThisMel128.insert(result_.beatThisMel128.end(), btMelScratch_, btMelScratch_ + kBtMels);
}

void MirDspEngine::pushMelFrameToHpss(const float* melLog, bool isFlush) noexcept {
    if (melLog) {
        std::memcpy(melRing_[hpssWriteIdx_], melLog, sizeof(float) * kMelBands);
    } else {
        std::memset(melRing_[hpssWriteIdx_], 0, sizeof(float) * kMelBands);
    }
    hpssWriteIdx_ = (hpssWriteIdx_ + 1) % kHpssTimeLen;
    ++hpssTotalPushed_;

    // Emit delayed center frame once half-window future context is loaded (15-frame delay).
    if (hpssTotalPushed_ >= kHpssHalfTime + 1 && emittedFrames_ < pushedFrames_) {
        const int outIdx = hpssTotalPushed_ - kHpssHalfTime - 1;
        if (outIdx == emittedFrames_) {
            emitDelayedHpssFrame(outIdx);
            ++emittedFrames_;
        }
    }
    (void)isFlush;
}

void MirDspEngine::emitDelayedHpssFrame(int outIdx) noexcept {
    const int centerSlot = (hpssWriteIdx_ + kHpssHalfTime) % kHpssTimeLen;
    const float* centerS = melRing_[centerSlot];
    const int auxSlot = outIdx & kAuxRingMask;

    // 1. Streaming Driedger HPSS (L_h=31, L_p=17, beta=2.0) -> exact disjoint S = H + P + R.
    float sumH = 0.0f;
    float sumP = 0.0f;
    for (int m = 0; m < kMelBands; ++m) {
        const float s = centerS[m];
        for (int t = 0; t < kHpssTimeLen; ++t) {
            medianTimeBuf_[t] = melRing_[t][m];
        }
        const float mh = fastMedian(medianTimeBuf_, kHpssTimeLen);

        for (int d = -kHpssHalfFreq; d <= kHpssHalfFreq; ++d) {
            const int bm = m + d;
            medianFreqBuf_[d + kHpssHalfFreq] = (bm >= 0 && bm < kMelBands) ? centerS[bm] : 0.0f;
        }
        const float mp = fastMedian(medianFreqBuf_, kHpssFreqLen);

        const float linMh = std::max(0.0f, std::expm1(mh) / kLogGamma);
        const float linMp = std::max(0.0f, std::expm1(mp) / kLogGamma);
        const float mh2 = linMh * linMh;
        const float mp2 = linMp * linMp;
        currPWeight_[m] = mp2 / (mh2 + mp2 + 1e-12f);

        float h = 0.0f;
        float p = 0.0f;
        float r = 0.0f;
        if (linMh >= kHpssMargin * linMp && linMh > kEps) {
            h = s;
            sumH += s;
        } else if (linMp >= kHpssMargin * linMh && linMp > kEps) {
            p = s;
            sumP += s;
        } else {
            r = s;
            if (linMh > 1.15f * linMp && linMh > kEps) {
                const float wH = mh2 / (mh2 + mp2 + 1e-12f);
                sumH += s * wH;
                sumP += s * (1.0f - wH);
            }
        }
        currH_[m] = h;
        currP_[m] = p;
        currR_[m] = r;
        currHR_[m] = h + r;
    }

    const float eH = sumH / static_cast<float>(kMelBands);
    const float eP = sumP / static_cast<float>(kMelBands);
    const float totalHP = eH + eP + kEps;
    const float hRatio = eH / totalHP;

    // 2. 4-Role SuperFlux (m_shift = 1 max-filter [-1, +1], lag mu = 1 frame = 10 ms) + HCDF.
    float oKick = 0.0f;
    float oSnare = 0.0f;
    float oHat = 0.0f;
    float oMelody = 0.0f;
    const float* currChroma = rawChromaRing_[auxSlot];
    const float* currShort = shortRing_[auxSlot];

    if (hasPrevFrame_) {
        auto maxHR = [this](int m) noexcept -> float {
            float mx = prevHR_[m];
            if (m > 0 && prevHR_[m - 1] > mx) mx = prevHR_[m - 1];
            if (m + 1 < kMelBands && prevHR_[m + 1] > mx) mx = prevHR_[m + 1];
            return mx;
        };

        // Gate short-window (N_s=512, 23.2 ms) transient flux above its 30 ms baseline by each
        // band's soft linear-domain HPSS percussive Wiener mask (currPWeight_). The 30 ms lookback
        // preserves the full symmetric Hann bell (~3 frames wide) without -30 ms N_l pre-ringing,
        // enabling sub-millisecond 3-point parabolic onset interpolation while rejecting steady pads
        // and preserving drum hits inside dense distorted choruses.
        auto bandPRatio = [this, centerS](int s, int e) noexcept -> float {
            float sumPW = 0.0f;
            float sumS = 0.0f;
            for (int m = s; m < e; ++m) {
                sumPW += currPWeight_[m] * centerS[m];
                sumS += centerS[m];
            }
            return (sumS > kEps) ? clamp01((sumPW / (sumS + kEps)) * 1.45f) : 0.0f;
        };

        const float pMaskKick = bandPRatio(kickStart_, kickEnd_);
        const float pMaskSnare = bandPRatio(snareStart_, snareEnd_);
        const float pMaskHat = bandPRatio(hatStart_, hatEnd_);

        const float shortLowFlux = std::max(0.0f, currShort[0] - prevShortHist_[2][0]) *
            (1.0f + 0.24f * prevShortHist_[2][0]);
        const float shortMidFlux = std::max(0.0f, currShort[1] - prevShortHist_[2][1]) *
            (1.0f + 0.24f * prevShortHist_[2][1]);
        const float shortHighFlux = std::max(0.0f, currShort[2] - prevShortHist_[2][2]) *
            (1.0f + 0.24f * prevShortHist_[2][2]);

        oKick = pMaskKick * shortLowFlux;
        oSnare = pMaskSnare * shortMidFlux;
        oHat = pMaskHat * shortHighFlux;

        float sumMel = 0.0f;
        for (int m = melodyStart_; m < melodyEnd_; ++m) {
            const float d = currHR_[m] - maxHR(m);
            if (d > 0.0f) sumMel += d;
        }

        // Neighborhood-norm positive 12-D chroma novelty (HCDF) eliminates L2-split vibrato leakage
        // when pitch oscillates +-50 cents between adjacent pitch classes, while preserving >=2-semitone changes.
        float hcdf = 0.0f;
        for (int c = 0; c < kChromaBins; ++c) {
            const float pC = prevChroma_[c];
            const float pL = prevChroma_[(c + 11) % 12];
            const float pR = prevChroma_[(c + 1) % 12];
            const float prevNeighNorm = std::sqrt(pL * pL + pC * pC + pR * pR);
            const float d = currChroma[c] - prevNeighNorm;
            if (d > 0.0f) hcdf += d;
        }
        oMelody = (sumMel / static_cast<float>(melodyEnd_ - melodyStart_)) + 0.25f * hRatio * hcdf;
    }

    std::memcpy(prevHR_, currHR_, sizeof(float) * kMelBands);
    std::memcpy(prevShortHist_[2], prevShortHist_[1], sizeof(float) * 3);
    std::memcpy(prevShortHist_[1], prevShortHist_[0], sizeof(float) * 3);
    std::memcpy(prevShortHist_[0], currShort, sizeof(float) * 3);
    std::memcpy(prevChroma_, currChroma, sizeof(float) * kChromaBins);
    hasPrevFrame_ = true;

    // 3. Narrowband power spectral flatness (Wiener entropy, 150..3500 Hz) aligned with center frame.
    const float sfm = rawSfmRing_[auxSlot];

    // 4. Pitch gated by harmonic dominance ratio so pure percussion stays unvoiced (0f).
    const float pitchGate = eH / (eH + 0.5f * eP + kEps);
    const float pitchConf = clamp01(rawPitchConfRing_[auxSlot] * pitchGate);
    const float pitchMidi = (pitchConf >= 0.25f) ? rawPitchMidiRing_[auxSlot] : 0.0f;

    result_.onsetKick.push_back(oKick);
    result_.onsetSnare.push_back(oSnare);
    result_.onsetHat.push_back(oHat);
    result_.onsetMelody.push_back(oMelody);
    result_.harmonicEnergy.push_back(eH);
    result_.percussiveEnergy.push_back(eP);
    result_.spectralFlatness.push_back(sfm);
    result_.pitchMidi.push_back(pitchMidi);
    result_.pitchConfidence.push_back(pitchConf);
    result_.visBass.push_back(rawVisRing_[auxSlot][0]);
    result_.visMid.push_back(rawVisRing_[auxSlot][1]);
    result_.visHigh.push_back(rawVisRing_[auxSlot][2]);
    result_.chroma12.insert(result_.chroma12.end(), currChroma, currChroma + kChromaBins);
}

void MirDspEngine::normalizeVisBands() noexcept {
    auto normOne = [](std::vector<float>& vec) noexcept {
        if (vec.empty()) return;
        std::vector<float> tmp(vec);
        const float p995 = computePercentile(tmp, 0.995f);
        if (p995 <= kMinVisNorm) {
            std::fill(vec.begin(), vec.end(), 0.0f);
            return;
        }
        const float inv = 1.0f / p995;
        for (float& v : vec) {
            v = clamp01(v * inv);
        }
    };
    normOne(result_.visBass);
    normOne(result_.visMid);
    normOne(result_.visHigh);
}

const MirDspResult* MirDspEngine::finish() noexcept {
    if (!valid_) {
        return nullptr;
    }
    if (finished_) {
        return &result_;
    }

    // 1. Flush FIR group delay (and Hermite lookahead) so final audio is not clipped.
    const int flushZeros = firHalfTaps_ + (resampleMode_ == ResampleMode::GeneralFirHermite ? 2 : 0);
    for (int i = 0; i < flushZeros; ++i) {
        handleInputSample(0.0f);
    }

    const int64_t realSamples22050 = totalSamplesIn_;
    if (realSamples22050 > 0) {
        // Compute exact frame center cursor matching emitted hops (220/221 alternation).
        int64_t nextCenter = 0;
        for (int i = 0; i < pushedFrames_; ++i) {
            nextCenter += kfmir_hop_for_frame(i);
        }

        // 2. Feed trailing center-pad zeros (N_l/2 = 1024) without exceeding real audio span.
        constexpr int kTailZeros = kLongFftSize / 2;
        for (int i = 0; i < kTailZeros; ++i) {
            pcmRing_[pcmWriteIdx_] = 0.0f;
            pcmWriteIdx_ = (pcmWriteIdx_ + 1) & (kLongFftSize - 1);
            --samplesUntilNextHop_;
            if (samplesUntilNextHop_ <= 0) {
                if (nextCenter < realSamples22050) {
                    const int hop = kfmir_hop_for_frame(pushedFrames_);
                    processCurrentFrame();
                    nextCenter += hop;
                    samplesUntilNextHop_ += hop;
                } else {
                    break;
                }
            }
        }
    }

    // 3. Flush HPSS causal median delay (15 frames) so emittedFrames_ == pushedFrames_.
    for (int i = 0; i < kHpssHalfTime && emittedFrames_ < pushedFrames_; ++i) {
        pushMelFrameToHpss(nullptr, true);
    }

    // 4. Robustly normalize visualization bands to [0, 1].
    normalizeVisBands();

    result_.frameCount = emittedFrames_;
    result_.btFrameCount = emitBeatThisMel_
        ? static_cast<int32_t>(result_.beatThisMel128.size() / kBtMels)
        : 0;
    finished_ = true;
    return &result_;
}

}  // namespace keyfall::mir
