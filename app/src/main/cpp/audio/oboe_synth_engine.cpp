#include "oboe_synth_engine.h"

#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <limits>

namespace keyfall::audio {

namespace {

constexpr const char* kLogTag = "KeyfallAudio";
constexpr double kPi = 3.14159265358979323846;
constexpr double kLn32 = 3.46573590279972654709;
constexpr std::array<float, 3> kErrorFreqsHz = {123.47f, 130.81f, 185.0f};
constexpr float kErrorGain = 0.18f;
constexpr float kHitTickDecayThreshold = 30.0f;
constexpr int32_t kMinValidSampleRate = 8000;
constexpr int32_t kMaxReopenAttempts = 5;

inline const char* perfModeName(oboe::PerformanceMode mode) noexcept {
    switch (mode) {
        case oboe::PerformanceMode::LowLatency: return "LowLatency";
        case oboe::PerformanceMode::PowerSaving: return "PowerSaving";
        case oboe::PerformanceMode::None: return "None";
        default: return "Unknown";
    }
}

inline const char* sharingModeName(oboe::SharingMode mode) noexcept {
    switch (mode) {
        case oboe::SharingMode::Exclusive: return "Exclusive";
        case oboe::SharingMode::Shared: return "Shared";
        default: return "Unknown";
    }
}

inline const char* audioApiName(oboe::AudioApi api) noexcept {
    switch (api) {
        case oboe::AudioApi::AAudio: return "AAudio";
        case oboe::AudioApi::OpenSLES: return "OpenSLES";
        default: return "Unspecified";
    }
}

inline float wrapPhase01(float x) noexcept {
    const int32_t whole = static_cast<int32_t>(x);
    float wrapped = x - static_cast<float>(whole);
    if (wrapped < 0.0f) {
        wrapped += 1.0f;
    }
    return wrapped;
}

}  // namespace

void OboeSynthEngine::VoiceSlot::resetForNote(
    int32_t voiceId,
    float freqHz,
    bool sustained,
    bool errorTone,
    float noteGain,
    float decayRate,
    int32_t timbreId,
    int32_t sampleRate) noexcept {
    const int32_t safeSr = std::max(sampleRate, kMinValidSampleRate);
    const float safeFreq = (std::isfinite(freqHz) && freqHz >= 0.0f) ? freqHz : 0.0f;
    const float safeGain = (std::isfinite(noteGain) && noteGain >= 0.0f) ? noteGain : 0.0f;
    const float safeDecay = (std::isfinite(decayRate) && decayRate >= 0.0f) ? decayRate : 4.6f;
    const int32_t clampedTimbre = std::clamp(timbreId, 0, 3);
    const int32_t effectiveTimbre = (!errorTone && safeDecay >= kHitTickDecayThreshold) ? 0 : clampedTimbre;

    // Continuous pitch register 0..1 spanning ~C2 (65.41 Hz) to ~C7 (2093 Hz)
    const double ratio = std::clamp(static_cast<double>(safeFreq > 0.0f ? safeFreq : 261.63f) / 65.41, 0.25, 64.0);
    const float pitch = std::clamp(static_cast<float>(std::log(ratio) / kLn32), 0.0f, 1.0f);

    active = true;
    dead = false;
    id = voiceId;
    phase01 = 0.0f;
    phaseInc01 = std::clamp(safeFreq / static_cast<float>(safeSr), 0.0f, 0.49f);
    auxPhase01 = 0.0f;
    isSustained = sustained;
    isError = errorTone;
    timbre = effectiveTimbre;
    pitchNorm = pitch;
    maxHarmonic = (phaseInc01 <= 0.0f) ? 0 : std::clamp(static_cast<int32_t>(0.48f / phaseInc01), 1, 7);
    elapsedSamples = 0;
    hammerSamples = 0;
    invHammerSamples = 0.0f;
    uint32_t freqBits = 0u;
    std::memcpy(&freqBits, &safeFreq, sizeof(freqBits));
    hammerNoiseState = (static_cast<uint32_t>(voiceId) * 747796405u) ^ (freqBits * 2654435761u) ^ 0x9E3779B9u;
    if (hammerNoiseState == 0u) hammerNoiseState = 0x13579BDFu;
    hammerFilter = 0.0f;

    float attackSec = 0.005f;
    float timbreDecayMult = 1.0f;
    float brightDecayRate = 6.5f;
    auxPhaseInc01 = 0.0f;
    auxEnabled = false;

    if (!errorTone) {
        switch (static_cast<SynthTimbre>(effectiveTimbre)) {
            case SynthTimbre::GrandPiano:
                attackSec = 0.005f;
                timbreDecayMult = 1.0f;
                brightDecayRate = 4.0f + 5.5f * pitch;
                if (safeDecay < kHitTickDecayThreshold) {
                    hammerSamples = std::max<int32_t>(1, static_cast<int32_t>(static_cast<float>(safeSr) * 0.0035f));
                    invHammerSamples = 1.0f / static_cast<float>(hammerSamples);
                }
                break;
            case SynthTimbre::RhodesEp:
                attackSec = 0.006f;
                timbreDecayMult = 0.78f;
                brightDecayRate = 5.2f + 4.5f * pitch;
                auxPhaseInc01 = 4.5f / static_cast<float>(safeSr);
                auxEnabled = true;
                break;
            case SynthTimbre::MusicBox:
                attackSec = 0.0025f;
                timbreDecayMult = 1.30f;
                brightDecayRate = 8.5f + 5.5f * pitch;
                auxPhaseInc01 = (safeFreq * 2.756f) / static_cast<float>(safeSr);
                auxEnabled = (auxPhaseInc01 > 0.0f && auxPhaseInc01 < 0.48f);
                break;
            case SynthTimbre::NeonSynth:
                attackSec = 0.004f;
                timbreDecayMult = 0.85f;
                brightDecayRate = 4.8f + 3.5f * pitch;
                auxPhaseInc01 = (safeFreq * 1.005f) / static_cast<float>(safeSr);
                auxEnabled = (auxPhaseInc01 > 0.0f && auxPhaseInc01 < 0.48f);
                break;
        }
    }

    // Frequency-dependent decay: bass sings longer & warmer, treble decays faster & crisper
    const float freqDecayMult = (errorTone || safeDecay >= kHitTickDecayThreshold)
        ? 1.0f
        : (0.58f + 1.07f * pitch);
    const float effectiveDecay = safeDecay * freqDecayMult * timbreDecayMult;

    attackSamples = std::max<int32_t>(1, static_cast<int32_t>(static_cast<float>(safeSr) * attackSec));
    gain = safeGain;
    env = 1.0f;
    decayPerSample = static_cast<float>(std::exp(-static_cast<double>(effectiveDecay) / static_cast<double>(safeSr)));
    bright = 1.0f;
    brightDecayPerSample = static_cast<float>(std::exp(-static_cast<double>(brightDecayRate) / static_cast<double>(safeSr)));
    released = false;
    releaseGain = 1.0f;
    releaseStep = 0.0f;
    stealing = false;
}

void OboeSynthEngine::VoiceSlot::copyFromForSteal(const VoiceSlot& src, float stealReleaseStep) noexcept {
    active = true;
    dead = false;
    id = src.id;
    phase01 = src.phase01;
    phaseInc01 = src.phaseInc01;
    auxPhase01 = src.auxPhase01;
    auxPhaseInc01 = src.auxPhaseInc01;
    auxEnabled = src.auxEnabled;
    isSustained = src.isSustained;
    isError = src.isError;
    timbre = src.timbre;
    pitchNorm = src.pitchNorm;
    maxHarmonic = src.maxHarmonic;
    elapsedSamples = src.elapsedSamples;
    attackSamples = src.attackSamples;
    hammerSamples = src.hammerSamples;
    invHammerSamples = src.invHammerSamples;
    hammerNoiseState = src.hammerNoiseState;
    hammerFilter = src.hammerFilter;
    gain = src.gain;
    env = src.env;
    decayPerSample = src.decayPerSample;
    bright = src.bright;
    brightDecayPerSample = src.brightDecayPerSample;
    released = true;
    releaseGain = src.releaseGain;
    releaseStep = stealReleaseStep;
    stealing = true;
}

OboeSynthEngine::SpectrumAnalyzer::SpectrumAnalyzer() {
    constexpr int32_t log2N = 9;  // log2(512)
    for (int32_t i = 0; i < kFftSize; ++i) {
        window_[i] = static_cast<float>(0.5 - 0.5 * std::cos(2.0 * kPi * i / (kFftSize - 1)));
        int32_t rev = 0;
        int32_t x = i;
        for (int32_t b = 0; b < log2N; ++b) {
            rev = (rev << 1) | (x & 1);
            x >>= 1;
        }
        bitReverse_[i] = rev;
    }
    for (int32_t i = 0; i < kFftHalf; ++i) {
        const double angle = -2.0 * kPi * i / kFftSize;
        twiddleCos_[i] = static_cast<float>(std::cos(angle));
        twiddleSin_[i] = static_cast<float>(std::sin(angle));
    }
    reset(kDefaultSampleRate);
}

void OboeSynthEngine::SpectrumAnalyzer::reset(int32_t sampleRate) noexcept {
    sampleRate_ = std::max(sampleRate, kMinValidSampleRate);
    agcBassPeak_ = 0.12f;
    agcMidPeak_ = 0.10f;
    agcHighPeak_ = 0.06f;
}

void OboeSynthEngine::SpectrumAnalyzer::analyzeWindow(const float samples[kFftSize], float outBands[3]) noexcept {
    // Copy chronological window with Hann window and bit reversal
    for (int32_t i = 0; i < kFftSize; ++i) {
        const int32_t rev = bitReverse_[i];
        real_[rev] = samples[i] * window_[i];
        imag_[rev] = 0.0f;
    }

    for (int32_t size = 2; size <= kFftSize; size <<= 1) {
        const int32_t half = size >> 1;
        const int32_t step = kFftSize / size;
        for (int32_t blockStart = 0; blockStart < kFftSize; blockStart += size) {
            int32_t twiddleIdx = 0;
            for (int32_t k = 0; k < half; ++k) {
                const int32_t evenIdx = blockStart + k;
                const int32_t oddIdx = evenIdx + half;
                const float wr = twiddleCos_[twiddleIdx];
                const float wi = twiddleSin_[twiddleIdx];
                const float orVal = real_[oddIdx];
                const float oiVal = imag_[oddIdx];
                const float tr = wr * orVal - wi * oiVal;
                const float ti = wr * oiVal + wi * orVal;
                real_[oddIdx] = real_[evenIdx] - tr;
                imag_[oddIdx] = imag_[evenIdx] - ti;
                real_[evenIdx] += tr;
                imag_[evenIdx] += ti;
                twiddleIdx += step;
            }
        }
    }

    const float sr = static_cast<float>(sampleRate_);
    const float binHz = sr / static_cast<float>(kFftSize);
    const int32_t bassMinBin = std::clamp(static_cast<int32_t>(20.0f / binHz), 1, kFftHalf - 4);
    const int32_t bassMaxBin = std::clamp(static_cast<int32_t>(250.0f / binHz), bassMinBin, kFftHalf - 3);
    const int32_t midMaxBin = std::clamp(static_cast<int32_t>(4000.0f / binHz), bassMaxBin + 1, kFftHalf - 2);
    const int32_t highMaxBin = std::clamp(static_cast<int32_t>(16000.0f / binHz), midMaxBin + 1, kFftHalf - 1);

    float bassSum = 0.0f;
    float midSum = 0.0f;
    float highSum = 0.0f;
    constexpr float invNorm = 2.0f / static_cast<float>(kFftSize);

    for (int32_t bin = bassMinBin; bin <= highMaxBin; ++bin) {
        const float re = real_[bin];
        const float im = imag_[bin];
        const float mag = std::sqrt(re * re + im * im) * invNorm;
        if (bin <= bassMaxBin) {
            bassSum += mag;
        } else if (bin <= midMaxBin) {
            midSum += mag;
        } else {
            highSum += mag;
        }
    }

    const float bassBins = static_cast<float>(std::max<int32_t>(1, bassMaxBin - bassMinBin + 1));
    const float midBins = static_cast<float>(std::max<int32_t>(1, midMaxBin - bassMaxBin));
    const float highBins = static_cast<float>(std::max<int32_t>(1, highMaxBin - midMaxBin));

    const float rawBass = compressEnergy(bassSum / bassBins);
    const float rawMid = compressEnergy(midSum / midBins);
    const float rawHigh = compressEnergy(highSum / highBins);

    agcBassPeak_ = std::max(0.06f, std::max(rawBass, agcBassPeak_ * 0.992f));
    agcMidPeak_ = std::max(0.05f, std::max(rawMid, agcMidPeak_ * 0.992f));
    agcHighPeak_ = std::max(0.03f, std::max(rawHigh, agcHighPeak_ * 0.992f));

    outBands[0] = std::clamp(rawBass / agcBassPeak_, 0.0f, 1.0f);
    outBands[1] = std::clamp(rawMid / agcMidPeak_, 0.0f, 1.0f);
    outBands[2] = std::clamp(rawHigh / agcHighPeak_, 0.0f, 1.0f);
}

float OboeSynthEngine::SpectrumAnalyzer::compressEnergy(float x) noexcept {
    if (!(x > 0.0f) || !std::isfinite(x)) return 0.0f;
    return static_cast<float>(std::log(1.0 + static_cast<double>(x) * 24.0));
}

OboeSynthEngine::OboeSynthEngine()
    : dataCallback_(*this),
      errorCallback_(*this) {
    for (int32_t i = 0; i < kWavetableSize; ++i) {
        sineTable_[i] = static_cast<float>(std::sin(2.0 * kPi * i / kWavetableSize));
    }
    for (int32_t i = 0; i < kFftRingSize; ++i) {
        fftRing_[i].store(0.0f, std::memory_order_relaxed);
    }
    for (int32_t b = 0; b < 3; ++b) {
        cachedBands_[b].store(0.0f, std::memory_order_relaxed);
    }
    configureForSampleRate(kDefaultSampleRate);
}

OboeSynthEngine::~OboeSynthEngine() {
    stop();
}

bool OboeSynthEngine::start() {
    if (running_.load(std::memory_order_acquire)) {
        return true;
    }

    std::lock_guard<std::mutex> lock(streamMutex_);
    if (running_.load(std::memory_order_relaxed)) {
        return true;
    }

    // Launch lightweight background reopen worker for headphone/Bluetooth disconnects
    {
        std::lock_guard<std::mutex> rlock(reopenMutex_);
        reopenStop_ = false;
        reopenPending_ = false;
    }
    if (!reopenThread_.joinable()) {
        reopenThread_ = std::thread(&OboeSynthEngine::reopenWorkerLoop, this);
    }

    running_.store(true, std::memory_order_release);
    if (!openAndStartStreamLocked()) {
        running_.store(false, std::memory_order_release);
        {
            std::lock_guard<std::mutex> rlock(reopenMutex_);
            reopenStop_ = true;
            reopenPending_ = false;
        }
        reopenCv_.notify_all();
        if (reopenThread_.joinable()) {
            reopenThread_.join();
        }
        return false;
    }
    return true;
}

void OboeSynthEngine::stop() {
    running_.store(false, std::memory_order_release);

    {
        std::lock_guard<std::mutex> rlock(reopenMutex_);
        reopenStop_ = true;
        reopenPending_ = false;
    }
    reopenCv_.notify_all();

    if (reopenThread_.joinable()) {
        reopenThread_.join();
    }

    {
        std::lock_guard<std::mutex> lock(streamMutex_);
        closeStreamLocked();
        clearSlots();
        sampleRate_.store(0, std::memory_order_relaxed);
        framesPerBurst_.store(0, std::memory_order_relaxed);
        performanceMode_.store(0, std::memory_order_relaxed);
        sharingMode_.store(0, std::memory_order_relaxed);
        isLowLatency_.store(false, std::memory_order_relaxed);
    }

    for (int32_t i = 0; i < kFftRingSize; ++i) {
        fftRing_[i].store(0.0f, std::memory_order_relaxed);
    }
    fftWritePos_.store(0u, std::memory_order_release);
    fftMuteResetPending_.store(false, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> slock(spectrumMutex_);
        lastFftReadPos_ = 0u;
        lastSpectrumSampleRate_ = kDefaultSampleRate;
        spectrum_.reset(kDefaultSampleRate);
        cachedBands_[0].store(0.0f, std::memory_order_relaxed);
        cachedBands_[1].store(0.0f, std::memory_order_relaxed);
        cachedBands_[2].store(0.0f, std::memory_order_relaxed);
    }
    readIndex_.store(writeIndex_.load(std::memory_order_relaxed), std::memory_order_release);
    forceClear_.store(false, std::memory_order_relaxed);
}

bool OboeSynthEngine::openAndStartStreamLocked() {
    auto tryOpen = [this](oboe::SharingMode sharingMode, std::shared_ptr<oboe::AudioStream>& outStream) -> oboe::Result {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(sharingMode)
            ->setUsage(oboe::Usage::Game)
            ->setContentType(oboe::ContentType::Music)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelConversionAllowed(true)
            ->setFormatConversionAllowed(true)
            // Intentionally leave sample rate unspecified so AAudio opens at native hardware rate (e.g. 48 kHz)
            // and bypasses the ~160 ms OS resampler.
            ->setDataCallback(&dataCallback_)
            ->setErrorCallback(&errorCallback_);
        return builder.openStream(outStream);
    };

    std::shared_ptr<oboe::AudioStream> newStream;
    oboe::Result result = tryOpen(oboe::SharingMode::Exclusive, newStream);
    if (result != oboe::Result::OK || !newStream) {
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "openStream(Exclusive) failed: %s; retrying Shared",
            oboe::convertToText(result));
        newStream.reset();
        result = tryOpen(oboe::SharingMode::Shared, newStream);
    }

    if (result != oboe::Result::OK || !newStream) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "openStream failed: %s",
            oboe::convertToText(result));
        return false;
    }

    // Configure engine BEFORE requestStart() using the stream's exact hardware sample rate.
    const int32_t rawSampleRate = newStream->getSampleRate();
    const int32_t actualSampleRate = rawSampleRate >= kMinValidSampleRate ? rawSampleRate : kDefaultSampleRate;
    const int32_t framesPerBurst = newStream->getFramesPerBurst();
    const oboe::PerformanceMode perfMode = newStream->getPerformanceMode();
    const oboe::SharingMode sharingMode = newStream->getSharingMode();
    const oboe::AudioApi audioApi = newStream->getAudioApi();
    const int32_t channelCount = std::max<int32_t>(1, newStream->getChannelCount());

    if (framesPerBurst > 0) {
        const int32_t targetFrames = framesPerBurst * 2;
        const int32_t capacity = newStream->getBufferCapacityInFrames();
        const int32_t clampedFrames = capacity > 0 ? std::min(targetFrames, capacity) : targetFrames;
        newStream->setBufferSizeInFrames(clampedFrames);
    }

    configureForSampleRate(actualSampleRate);
    streamChannelCount_.store(channelCount, std::memory_order_relaxed);
    sampleRate_.store(actualSampleRate, std::memory_order_relaxed);
    framesPerBurst_.store(framesPerBurst, std::memory_order_relaxed);
    performanceMode_.store(static_cast<int32_t>(perfMode), std::memory_order_relaxed);
    sharingMode_.store(static_cast<int32_t>(sharingMode), std::memory_order_relaxed);
    isLowLatency_.store(perfMode == oboe::PerformanceMode::LowLatency, std::memory_order_relaxed);

    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Oboe stream opened: sampleRate=%d framesPerBurst=%d channels=%d "
        "performanceMode=%d(%s) sharingMode=%d(%s) audioApi=%d(%s) "
        "bufferSize=%d bufferCap=%d",
        actualSampleRate,
        framesPerBurst,
        channelCount,
        static_cast<int32_t>(perfMode),
        perfModeName(perfMode),
        static_cast<int32_t>(sharingMode),
        sharingModeName(sharingMode),
        static_cast<int32_t>(audioApi),
        audioApiName(audioApi),
        newStream->getBufferSizeInFrames(),
        newStream->getBufferCapacityInFrames());

    result = newStream->requestStart();
    if (result != oboe::Result::OK) {
        __android_log_print(
            ANDROID_LOG_ERROR,
            kLogTag,
            "requestStart failed: %s",
            oboe::convertToText(result));
        newStream->close();
        newStream.reset();
        sampleRate_.store(0, std::memory_order_relaxed);
        framesPerBurst_.store(0, std::memory_order_relaxed);
        performanceMode_.store(0, std::memory_order_relaxed);
        sharingMode_.store(0, std::memory_order_relaxed);
        isLowLatency_.store(false, std::memory_order_relaxed);
        return false;
    }

    stream_ = std::move(newStream);
    return true;
}

void OboeSynthEngine::closeStreamLocked() {
    if (!stream_) return;
    stream_->stop();
    stream_->close();
    stream_.reset();
}

void OboeSynthEngine::configureForSampleRate(int32_t sampleRate) noexcept {
    dspSampleRate_ = std::max(sampleRate, kMinValidSampleRate);
    stealReleaseStep_ = 1.0f / std::max(1.0f, static_cast<float>(dspSampleRate_) * 0.005f);
    damperReleaseStep_ = 1.0f / std::max(1.0f, static_cast<float>(dspSampleRate_) * 0.14f);
    clearSlots();
}

void OboeSynthEngine::requestReopen(oboe::Result error) {
    lastDisconnectCode_.store(static_cast<int32_t>(error), std::memory_order_relaxed);
    if (!running_.load(std::memory_order_acquire)) {
        return;
    }
    __android_log_print(
        ANDROID_LOG_WARN,
        kLogTag,
        "Oboe stream error after close (%d: %s); scheduling reopen",
        static_cast<int32_t>(error),
        oboe::convertToText(error));
    {
        std::lock_guard<std::mutex> rlock(reopenMutex_);
        if (reopenStop_) return;
        reopenPending_ = true;
    }
    reopenCv_.notify_one();
}

void OboeSynthEngine::reopenWorkerLoop() {
    while (true) {
        {
            std::unique_lock<std::mutex> rlock(reopenMutex_);
            reopenCv_.wait(rlock, [this] { return reopenStop_ || reopenPending_; });
            if (reopenStop_) {
                return;
            }
            reopenPending_ = false;
        }

        for (int32_t attempt = 0; attempt < kMaxReopenAttempts; ++attempt) {
            if (!running_.load(std::memory_order_acquire)) {
                break;
            }
            // Brief settle delay so Android AudioService finishes routing to wired/BT output.
            const int32_t delayMs = (attempt == 0) ? 60 : (attempt == 1 ? 150 : 300);
            {
                std::unique_lock<std::mutex> rlock(reopenMutex_);
                reopenCv_.wait_for(rlock, std::chrono::milliseconds(delayMs), [this] {
                    return reopenStop_;
                });
                if (reopenStop_) {
                    return;
                }
            }

            bool reopened = false;
            {
                std::lock_guard<std::mutex> slock(streamMutex_);
                if (!running_.load(std::memory_order_relaxed)) {
                    break;
                }
                if (stream_) {
                    // Closed externally by Oboe before onErrorAfterClose; ensure handle cleanup.
                    stream_->close();
                    stream_.reset();
                }
                reopened = openAndStartStreamLocked();
            }

            if (reopened) {
                __android_log_print(
                    ANDROID_LOG_INFO,
                    kLogTag,
                    "Oboe stream reopened successfully (attempt %d, lastError=%d)",
                    attempt + 1,
                    lastDisconnectCode_.load(std::memory_order_relaxed));
                break;
            }
            __android_log_print(
                ANDROID_LOG_WARN,
                kLogTag,
                "Oboe reopen attempt %d/%d failed",
                attempt + 1,
                kMaxReopenAttempts);
        }
    }
}

void OboeSynthEngine::setMuted(bool muted) noexcept {
    muted_.store(muted, std::memory_order_relaxed);
    if (muted) {
        fftMuteResetPending_.store(true, std::memory_order_release);
        clear();
    }
}

void OboeSynthEngine::setTimbre(int32_t timbreId) noexcept {
    timbre_.store(std::clamp(timbreId, 0, 3), std::memory_order_relaxed);
}

void OboeSynthEngine::playNote(float freqHz, float gain, float decayRate) {
    SynthCommand cmd{};
    cmd.type = CommandType::NoteOn;
    cmd.freqHz = freqHz;
    cmd.gain = gain;
    cmd.decayRate = decayRate;
    enqueueCommand(cmd);
}

void OboeSynthEngine::startSustained(int32_t voiceId, float freqHz, float gain, float decayRate) {
    SynthCommand cmd{};
    cmd.type = CommandType::StartSustained;
    cmd.voiceId = voiceId;
    cmd.freqHz = freqHz;
    cmd.gain = gain;
    cmd.decayRate = decayRate;
    enqueueCommand(cmd);
}

void OboeSynthEngine::stopSustained(int32_t voiceId) {
    if (voiceId <= 0) return;
    SynthCommand cmd{};
    cmd.type = CommandType::StopSustained;
    cmd.voiceId = voiceId;
    enqueueCommand(cmd);
}

void OboeSynthEngine::playError() {
    SynthCommand cmd{};
    cmd.type = CommandType::PlayError;
    enqueueCommand(cmd);
}

void OboeSynthEngine::clear() {
    SynthCommand cmd{};
    cmd.type = CommandType::Clear;
    if (!enqueueCommand(cmd)) {
        forceClear_.store(true, std::memory_order_release);
    }
}

void OboeSynthEngine::pollSpectrum(float outBands[3]) const noexcept {
    if (muted_.load(std::memory_order_relaxed)) {
        outBands[0] = 0.0f;
        outBands[1] = 0.0f;
        outBands[2] = 0.0f;
        return;
    }

    std::unique_lock<std::mutex> lock(spectrumMutex_, std::try_to_lock);
    if (!lock.owns_lock()) {
        outBands[0] = cachedBands_[0].load(std::memory_order_relaxed);
        outBands[1] = cachedBands_[1].load(std::memory_order_relaxed);
        outBands[2] = cachedBands_[2].load(std::memory_order_relaxed);
        return;
    }

    const int32_t currentSr = sampleRate_.load(std::memory_order_relaxed);
    if (currentSr >= kMinValidSampleRate && currentSr != lastSpectrumSampleRate_) {
        lastSpectrumSampleRate_ = currentSr;
        spectrum_.reset(currentSr);
    }

    if (fftMuteResetPending_.exchange(false, std::memory_order_acquire)) {
        lastFftReadPos_ = fftWritePos_.load(std::memory_order_acquire);
        spectrum_.reset(lastSpectrumSampleRate_);
        cachedBands_[0].store(0.0f, std::memory_order_relaxed);
        cachedBands_[1].store(0.0f, std::memory_order_relaxed);
        cachedBands_[2].store(0.0f, std::memory_order_relaxed);
        outBands[0] = 0.0f;
        outBands[1] = 0.0f;
        outBands[2] = 0.0f;
        return;
    }

    const uint32_t writePos = fftWritePos_.load(std::memory_order_acquire);
    const uint32_t delta = writePos - lastFftReadPos_;
    const uint32_t minHop = static_cast<uint32_t>(std::clamp(lastSpectrumSampleRate_ / 120, 128, kFftHalf));
    if (delta < minHop) {
        outBands[0] = cachedBands_[0].load(std::memory_order_relaxed);
        outBands[1] = cachedBands_[1].load(std::memory_order_relaxed);
        outBands[2] = cachedBands_[2].load(std::memory_order_relaxed);
        return;
    }

    lastFftReadPos_ = writePos;
    const uint32_t start = writePos - static_cast<uint32_t>(kFftSize);
    float windowSamples[kFftSize];
    float peak = 0.0f;
    for (int32_t i = 0; i < kFftSize; ++i) {
        const float s = fftRing_[(start + static_cast<uint32_t>(i)) & kFftRingMask].load(std::memory_order_relaxed);
        windowSamples[i] = s;
        const float a = std::fabs(s);
        if (a > peak) peak = a;
    }

    if (peak < 1.0e-5f) {
        const float decay = std::pow(0.85f, static_cast<float>(std::min<uint32_t>(delta, kFftRingSize)) / 512.0f);
        for (int32_t b = 0; b < 3; ++b) {
            float v = cachedBands_[b].load(std::memory_order_relaxed) * decay;
            if (v < 1.0e-4f) v = 0.0f;
            cachedBands_[b].store(v, std::memory_order_relaxed);
            outBands[b] = v;
        }
        return;
    }

    float bands[3] = {0.0f, 0.0f, 0.0f};
    spectrum_.analyzeWindow(windowSamples, bands);
    cachedBands_[0].store(bands[0], std::memory_order_relaxed);
    cachedBands_[1].store(bands[1], std::memory_order_relaxed);
    cachedBands_[2].store(bands[2], std::memory_order_relaxed);
    outBands[0] = bands[0];
    outBands[1] = bands[1];
    outBands[2] = bands[2];
}

bool OboeSynthEngine::enqueueCommand(const SynthCommand& cmd) {
    std::lock_guard<std::mutex> lock(producerMutex_);
    const uint32_t write = writeIndex_.load(std::memory_order_relaxed);
    const uint32_t read = readIndex_.load(std::memory_order_acquire);
    if ((write - read) >= static_cast<uint32_t>(kCommandCapacity)) {
        return false;
    }
    commandRing_[write & kCommandMask] = cmd;
    writeIndex_.store(write + 1u, std::memory_order_release);
    return true;
}

bool OboeSynthEngine::dequeueCommand(SynthCommand& outCmd) noexcept {
    const uint32_t read = readIndex_.load(std::memory_order_relaxed);
    const uint32_t write = writeIndex_.load(std::memory_order_acquire);
    if (read == write) {
        return false;
    }
    outCmd = commandRing_[read & kCommandMask];
    readIndex_.store(read + 1u, std::memory_order_release);
    return true;
}

void OboeSynthEngine::drainCommands() noexcept {
    if (forceClear_.exchange(false, std::memory_order_acquire)) {
        clearSlots();
    }
    const int32_t currentTimbre = timbre_.load(std::memory_order_relaxed);
    SynthCommand cmd{};
    while (dequeueCommand(cmd)) {
        switch (cmd.type) {
            case CommandType::NoteOn: {
                VoiceSlot& slot = acquirePrimarySlot();
                slot.resetForNote(
                    0,
                    cmd.freqHz,
                    false,
                    false,
                    cmd.gain,
                    cmd.decayRate,
                    currentTimbre,
                    dspSampleRate_);
                break;
            }
            case CommandType::StartSustained: {
                VoiceSlot& slot = acquirePrimarySlot();
                slot.resetForNote(
                    cmd.voiceId,
                    cmd.freqHz,
                    true,
                    false,
                    cmd.gain,
                    cmd.decayRate,
                    currentTimbre,
                    dspSampleRate_);
                break;
            }
            case CommandType::StopSustained: {
                for (int32_t s = 0; s < kTotalSlots; ++s) {
                    VoiceSlot& slot = slots_[s];
                    if (slot.active && !slot.dead && slot.id == cmd.voiceId && !slot.released) {
                        slot.released = true;
                        slot.releaseStep = damperReleaseStep_;
                    }
                }
                break;
            }
            case CommandType::PlayError: {
                for (float freq : kErrorFreqsHz) {
                    VoiceSlot& slot = acquirePrimarySlot();
                    slot.resetForNote(
                        0,
                        freq,
                        false,
                        true,
                        kErrorGain,
                        7.5f,
                        0,
                        dspSampleRate_);
                }
                break;
            }
            case CommandType::Clear:
                clearSlots();
                break;
        }
    }
}

void OboeSynthEngine::clearSlots() noexcept {
    for (int32_t s = 0; s < kTotalSlots; ++s) {
        slots_[s].active = false;
        slots_[s].dead = true;
    }
}

OboeSynthEngine::VoiceSlot& OboeSynthEngine::acquirePrimarySlot() noexcept {
    VoiceSlot* quietestSlot = &slots_[0];
    float quietestLevel = std::numeric_limits<float>::max();

    for (int32_t i = 0; i < kMaxVoices; ++i) {
        VoiceSlot& slot = slots_[i];
        if (!slot.active || slot.dead) {
            return slot;
        }
        const float level = slot.env * slot.gain * slot.releaseGain;
        if (level < quietestLevel) {
            quietestLevel = level;
            quietestSlot = &slot;
        }
    }

    // Move quietest active primary voice into steal-tail slot for 5 ms click-free fade-out
    VoiceSlot& tailSlot = acquireStealTailSlot();
    tailSlot.copyFromForSteal(*quietestSlot, stealReleaseStep_);
    return *quietestSlot;
}

OboeSynthEngine::VoiceSlot& OboeSynthEngine::acquireStealTailSlot() noexcept {
    VoiceSlot* quietestTail = &slots_[kMaxVoices];
    float quietestLevel = std::numeric_limits<float>::max();

    for (int32_t i = kMaxVoices; i < kTotalSlots; ++i) {
        VoiceSlot& tail = slots_[i];
        if (!tail.active || tail.dead) {
            return tail;
        }
        const float level = tail.env * tail.gain * tail.releaseGain;
        if (level < quietestLevel) {
            quietestLevel = level;
            quietestTail = &tail;
        }
    }
    return *quietestTail;
}

float OboeSynthEngine::sampleSine(float phase01) const noexcept {
    const float norm = wrapPhase01(phase01);
    const float scaled = norm * static_cast<float>(kWavetableSize);
    const int32_t idxInt = static_cast<int32_t>(scaled);
    const int32_t idx0 = idxInt & kWavetableMask;
    const int32_t idx1 = (idx0 + 1) & kWavetableMask;
    const float frac = scaled - static_cast<float>(idxInt);
    const float a = sineTable_[idx0];
    const float b = sineTable_[idx1];
    return a + (b - a) * frac;
}

void OboeSynthEngine::renderFrames(float* outInterleaved, int32_t numFrames, int32_t channelCount) noexcept {
    drainCommands();

    const int32_t totalSamples = numFrames * channelCount;
    uint32_t wp = fftWritePos_.load(std::memory_order_relaxed);

    if (muted_.load(std::memory_order_relaxed)) {
        clearSlots();
        std::fill_n(outInterleaved, totalSamples, 0.0f);
        for (int32_t i = 0; i < numFrames; ++i) {
            fftRing_[wp & kFftRingMask].store(0.0f, std::memory_order_relaxed);
            ++wp;
        }
        fftWritePos_.store(wp, std::memory_order_release);
        return;
    }

    bool anyActive = false;
    for (int32_t s = 0; s < kTotalSlots; ++s) {
        if (slots_[s].active && !slots_[s].dead) {
            anyActive = true;
            break;
        }
    }

    if (!anyActive) {
        std::fill_n(outInterleaved, totalSamples, 0.0f);
        for (int32_t i = 0; i < numFrames; ++i) {
            fftRing_[wp & kFftRingMask].store(0.0f, std::memory_order_relaxed);
            ++wp;
        }
        fftWritePos_.store(wp, std::memory_order_release);
        return;
    }

    // Real-time-safe sample synthesis: zero sqrt/log/pow/FFT/locks/allocations.
    // Only lock-free ring writes + atomic fftWritePos_ publish for off-RT pollSpectrum().
    for (int32_t i = 0; i < numFrames; ++i) {
        float mix = 0.0f;
        for (int32_t s = 0; s < kTotalSlots; ++s) {
            VoiceSlot& slot = slots_[s];
            if (!slot.active || slot.dead) continue;

            const float attack = (slot.elapsedSamples < slot.attackSamples)
                ? static_cast<float>(slot.elapsedSamples) / static_cast<float>(slot.attackSamples)
                : 1.0f;

            float totalEnv = attack * slot.env;
            if (slot.released) {
                slot.releaseGain = std::max(0.0f, slot.releaseGain - slot.releaseStep);
                totalEnv *= slot.releaseGain;
            }

            if ((slot.released && slot.releaseGain <= 0.0f) ||
                (!slot.stealing && totalEnv < 0.0012f && slot.elapsedSamples > slot.attackSamples)) {
                slot.dead = true;
                slot.active = false;
                continue;
            }

            const float p = slot.phase01;
            float p2 = p * 2.0f;
            if (p2 >= 1.0f) p2 -= 1.0f;
            float p3 = p * 3.0f;
            if (p3 >= 2.0f) {
                p3 -= 2.0f;
            } else if (p3 >= 1.0f) {
                p3 -= 1.0f;
            }

            const int32_t mh = slot.maxHarmonic;
            float sample = 0.0f;
            if (slot.isError) {
                sample = (sampleSine(p) +
                    (mh >= 2 ? 0.5f * sampleSine(p2) : 0.0f) +
                    (mh >= 3 ? 0.35f * sampleSine(p3) : 0.0f)) * 0.6f;
            } else {
                const float b = slot.bright;
                switch (static_cast<SynthTimbre>(slot.timbre)) {
                    case SynthTimbre::GrandPiano: {
                        const float treble = slot.pitchNorm;
                        const float p4 = wrapPhase01(p * 4.0f);
                        float v = sampleSine(p) * (0.68f - 0.12f * treble);
                        if (mh >= 2) v += sampleSine(p2) * 0.22f * (0.42f + 0.58f * b) * (0.85f + 0.30f * treble);
                        if (mh >= 3) v += sampleSine(p3) * 0.09f * b * (0.75f + 0.55f * treble);
                        if (mh >= 4) v += sampleSine(p4) * 0.04f * b * (0.50f + 1.00f * treble);
                        if (slot.elapsedSamples < slot.hammerSamples) {
                            const float t = static_cast<float>(slot.elapsedSamples) * slot.invHammerSamples;
                            const float hEnv = 4.0f * t * (1.0f - t);
                            slot.hammerNoiseState = slot.hammerNoiseState * 1664525u + 1013904223u;
                            const float white = static_cast<float>((slot.hammerNoiseState >> 8) & 0xFFFFu) * (1.0f / 32768.0f) - 1.0f;
                            slot.hammerFilter += 0.25f * (white - slot.hammerFilter);
                            const float hammerGain = 0.14f + 0.04f * (1.0f - treble);
                            v += slot.hammerFilter * hEnv * hammerGain;
                        }
                        sample = v;
                        break;
                    }
                    case SynthTimbre::RhodesEp: {
                        const float trem = 0.88f + 0.12f * sampleSine(slot.auxPhase01);
                        float v = sampleSine(p) * 0.72f;
                        if (mh >= 2) v += sampleSine(p2) * 0.20f * (0.35f + 0.65f * b);
                        if (mh >= 3) v += sampleSine(p3) * 0.09f * (b * b);
                        if (mh >= 7) v += sampleSine(wrapPhase01(p * 7.0f)) * 0.05f * (b * b);
                        sample = v * trem;
                        break;
                    }
                    case SynthTimbre::MusicBox: {
                        float v = sampleSine(p) * 0.62f;
                        if (slot.auxEnabled) v += sampleSine(slot.auxPhase01) * (0.28f * b * b);
                        if (mh >= 4) v += sampleSine(wrapPhase01(p * 4.0f)) * (0.14f * b);
                        if (mh >= 6) v += sampleSine(wrapPhase01(p * 6.0f)) * (0.06f * b * b);
                        sample = v * 0.90f;
                        break;
                    }
                    case SynthTimbre::NeonSynth: {
                        float oscA = sampleSine(p) * 0.48f;
                        if (mh >= 2) oscA += sampleSine(p2) * 0.24f * (0.45f + 0.55f * b);
                        if (mh >= 3) oscA += sampleSine(p3) * 0.14f * b;
                        if (mh >= 4) oscA += sampleSine(wrapPhase01(p * 4.0f)) * 0.08f * b;
                        if (mh >= 5) oscA += sampleSine(wrapPhase01(p * 5.0f)) * 0.05f * b;
                        float oscB = 0.0f;
                        if (slot.auxEnabled) {
                            const float ap = slot.auxPhase01;
                            oscB = sampleSine(ap) * 0.45f;
                            if (slot.auxPhaseInc01 * 2.0f < 0.48f) {
                                float ap2 = ap * 2.0f;
                                if (ap2 >= 1.0f) ap2 -= 1.0f;
                                oscB += sampleSine(ap2) * 0.20f * (0.40f + 0.60f * b);
                            }
                        }
                        sample = oscA * 0.66f + oscB * 0.34f;
                        break;
                    }
                }
            }

            mix += sample * totalEnv * slot.gain;

            slot.phase01 += slot.phaseInc01;
            if (slot.phase01 >= 1.0f) slot.phase01 -= 1.0f;
            if (slot.auxEnabled) {
                slot.auxPhase01 += slot.auxPhaseInc01;
                if (slot.auxPhase01 >= 1.0f) slot.auxPhase01 -= 1.0f;
            }
            slot.env *= slot.decayPerSample;
            slot.bright *= slot.brightDecayPerSample;
            if (slot.bright < 1.0e-5f) slot.bright = 0.0f;
            ++slot.elapsedSamples;
        }

        const float safeMix = std::isfinite(mix) ? mix : 0.0f;
        const float shaped = std::tanh(safeMix * 1.15f) * 0.92f;

        if (channelCount == 1) {
            outInterleaved[i] = shaped;
        } else {
            const int32_t base = i * channelCount;
            for (int32_t ch = 0; ch < channelCount; ++ch) {
                outInterleaved[base + ch] = shaped;
            }
        }

        fftRing_[wp & kFftRingMask].store(shaped, std::memory_order_relaxed);
        ++wp;
    }

    fftWritePos_.store(wp, std::memory_order_release);
}

oboe::DataCallbackResult OboeSynthEngine::DataCallback::onAudioReady(
    oboe::AudioStream* /* audioStream */,
    void* audioData,
    int32_t numFrames) {
    if (!audioData || numFrames <= 0) {
        return oboe::DataCallbackResult::Continue;
    }
    const int32_t channels = std::max<int32_t>(1, engine_.streamChannelCount_.load(std::memory_order_relaxed));
    engine_.renderFrames(static_cast<float*>(audioData), numFrames, channels);
    return oboe::DataCallbackResult::Continue;
}

void OboeSynthEngine::ErrorCallback::onErrorAfterClose(
    oboe::AudioStream* /* audioStream */,
    oboe::Result error) {
    engine_.requestReopen(error);
}

static OboeSynthEngine& getEngine() {
    static OboeSynthEngine engine;
    return engine;
}

}  // namespace keyfall::audio

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeStart(JNIEnv* /* env */, jclass /* clazz */) {
    return keyfall::audio::getEngine().start() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeStop(JNIEnv* /* env */, jclass /* clazz */) {
    keyfall::audio::getEngine().stop();
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeGetSampleRate(JNIEnv* /* env */, jclass /* clazz */) {
    return static_cast<jint>(keyfall::audio::getEngine().getSampleRate());
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeGetFramesPerBurst(JNIEnv* /* env */, jclass /* clazz */) {
    return static_cast<jint>(keyfall::audio::getEngine().getFramesPerBurst());
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeGetPerformanceMode(JNIEnv* /* env */, jclass /* clazz */) {
    return static_cast<jint>(keyfall::audio::getEngine().getPerformanceMode());
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeGetSharingMode(JNIEnv* /* env */, jclass /* clazz */) {
    return static_cast<jint>(keyfall::audio::getEngine().getSharingMode());
}

JNIEXPORT jboolean JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeIsLowLatency(JNIEnv* /* env */, jclass /* clazz */) {
    return keyfall::audio::getEngine().isLowLatency() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeSetMuted(JNIEnv* /* env */, jclass /* clazz */, jboolean muted) {
    keyfall::audio::getEngine().setMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeSetTimbre(JNIEnv* /* env */, jclass /* clazz */, jint timbreId) {
    keyfall::audio::getEngine().setTimbre(static_cast<int32_t>(timbreId));
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativePlayNote(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jfloat freqHz,
    jfloat gain,
    jfloat decayRate) {
    keyfall::audio::getEngine().playNote(freqHz, gain, decayRate);
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeStartSustained(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jint voiceId,
    jfloat freqHz,
    jfloat gain,
    jfloat decayRate) {
    keyfall::audio::getEngine().startSustained(voiceId, freqHz, gain, decayRate);
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeStopSustained(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jint voiceId) {
    keyfall::audio::getEngine().stopSustained(voiceId);
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativePlayError(JNIEnv* /* env */, jclass /* clazz */) {
    keyfall::audio::getEngine().playError();
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativeClear(JNIEnv* /* env */, jclass /* clazz */) {
    keyfall::audio::getEngine().clear();
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_audio_NativeOboeSynth_nativePollSpectrum(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray outBands) {
    if (!env || !outBands || env->GetArrayLength(outBands) < 3) {
        return;
    }
    float bands[3] = {0.0f, 0.0f, 0.0f};
    keyfall::audio::getEngine().pollSpectrum(bands);
    env->SetFloatArrayRegion(outBands, 0, 3, bands);
}

}  // extern "C"
