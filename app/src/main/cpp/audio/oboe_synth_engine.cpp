#include "oboe_synth_engine.h"

#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <limits>

namespace keyfall::audio {

namespace {

constexpr const char* kLogTag = "KeyfallAudio";
constexpr double kPi = 3.14159265358979323846;
constexpr std::array<float, 3> kErrorFreqsHz = {123.47f, 130.81f, 185.0f};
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
    int32_t sampleRate) noexcept {
    const int32_t safeSr = std::max(sampleRate, kMinValidSampleRate);
    const float safeFreq = (std::isfinite(freqHz) && freqHz >= 0.0f) ? freqHz : 0.0f;
    const float safeGain = (std::isfinite(noteGain) && noteGain >= 0.0f) ? noteGain : 0.0f;
    const float safeDecay = (std::isfinite(decayRate) && decayRate >= 0.0f) ? decayRate : 4.6f;

    active = true;
    dead = false;
    id = voiceId;
    phase01 = 0.0f;
    phaseInc01 = std::clamp(safeFreq / static_cast<float>(safeSr), 0.0f, 0.49f);
    isSustained = sustained;
    isError = errorTone;
    elapsedSamples = 0;
    attackSamples = std::max<int32_t>(1, static_cast<int32_t>(static_cast<float>(safeSr) * 0.005f));
    gain = safeGain;
    env = 1.0f;
    decayPerSample = static_cast<float>(std::exp(-static_cast<double>(safeDecay) / static_cast<double>(safeSr)));
    bright = 1.0f;
    brightDecayPerSample = static_cast<float>(std::exp(-6.5 / static_cast<double>(safeSr)));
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
    isSustained = src.isSustained;
    isError = src.isError;
    elapsedSamples = src.elapsedSamples;
    attackSamples = src.attackSamples;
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
    ringWrite_ = 0;
    hopCounter_ = 0;
    // Update ~90 Hz visual spectrum cleanly across 48 kHz / 96 kHz / 44.1 kHz bursts
    hopSize_ = std::clamp(sampleRate_ / 90, 128, kFftSize);
    ring_.fill(0.0f);
    agcBassPeak_ = 0.12f;
    agcMidPeak_ = 0.10f;
    agcHighPeak_ = 0.06f;
}

void OboeSynthEngine::SpectrumAnalyzer::pushSamplesAndAnalyze(
    const float* samples,
    int32_t count,
    float outBands[3],
    bool& updated) noexcept {
    updated = false;
    for (int32_t i = 0; i < count; ++i) {
        ring_[ringWrite_] = samples[i];
        ringWrite_ = (ringWrite_ + 1) & (kFftSize - 1);
        ++hopCounter_;
        if (hopCounter_ >= hopSize_) {
            hopCounter_ = 0;
            computeFftBands(outBands);
            updated = true;
        }
    }
}

void OboeSynthEngine::SpectrumAnalyzer::computeFftBands(float outBands[3]) noexcept {
    // Copy circular buffer in chronological order with Hann window and bit reversal
    for (int32_t i = 0; i < kFftSize; ++i) {
        const int32_t idx = (ringWrite_ + i) & (kFftSize - 1);
        const int32_t rev = bitReverse_[i];
        real_[rev] = ring_[idx] * window_[i];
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

    liveBass_.store(0.0f, std::memory_order_relaxed);
    liveMid_.store(0.0f, std::memory_order_relaxed);
    liveHigh_.store(0.0f, std::memory_order_relaxed);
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
    spectrum_.reset(dspSampleRate_);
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
        clear();
    }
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
    outBands[0] = liveBass_.load(std::memory_order_relaxed);
    outBands[1] = liveMid_.load(std::memory_order_relaxed);
    outBands[2] = liveHigh_.load(std::memory_order_relaxed);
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
                        0.28f,
                        7.5f,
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
    if (muted_.load(std::memory_order_relaxed)) {
        clearSlots();
        std::fill_n(outInterleaved, totalSamples, 0.0f);
        liveBass_.store(0.0f, std::memory_order_relaxed);
        liveMid_.store(0.0f, std::memory_order_relaxed);
        liveHigh_.store(0.0f, std::memory_order_relaxed);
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
        const float decay = std::pow(0.85f, static_cast<float>(numFrames) / 512.0f);
        liveBass_.store(liveBass_.load(std::memory_order_relaxed) * decay, std::memory_order_relaxed);
        liveMid_.store(liveMid_.load(std::memory_order_relaxed) * decay, std::memory_order_relaxed);
        liveHigh_.store(liveHigh_.load(std::memory_order_relaxed) * decay, std::memory_order_relaxed);
        return;
    }

    // Stack buffer for mono spectrum analysis (zero heap allocation)
    constexpr int32_t kSpecChunk = 256;
    float monoChunk[kSpecChunk];
    int32_t chunkIdx = 0;
    float bands[3] = {0.0f, 0.0f, 0.0f};
    bool specUpdated = false;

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

            float sample = 0.0f;
            if (slot.isError) {
                sample = (sampleSine(p) + 0.5f * sampleSine(p2) + 0.35f * sampleSine(p3)) * 0.6f;
            } else {
                const float p4 = wrapPhase01(p * 4.0f);
                const float b = slot.bright;
                sample = sampleSine(p) * 0.62f +
                    sampleSine(p2) * 0.24f * (0.4f + 0.6f * b) +
                    sampleSine(p3) * 0.10f * b +
                    sampleSine(p4) * 0.04f * b;
            }

            mix += sample * totalEnv * slot.gain;

            slot.phase01 += slot.phaseInc01;
            if (slot.phase01 >= 1.0f) slot.phase01 -= 1.0f;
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

        monoChunk[chunkIdx++] = shaped;
        if (chunkIdx == kSpecChunk) {
            spectrum_.pushSamplesAndAnalyze(monoChunk, chunkIdx, bands, specUpdated);
            if (specUpdated) {
                liveBass_.store(bands[0], std::memory_order_relaxed);
                liveMid_.store(bands[1], std::memory_order_relaxed);
                liveHigh_.store(bands[2], std::memory_order_relaxed);
            }
            chunkIdx = 0;
        }
    }

    if (chunkIdx > 0) {
        spectrum_.pushSamplesAndAnalyze(monoChunk, chunkIdx, bands, specUpdated);
        if (specUpdated) {
            liveBass_.store(bands[0], std::memory_order_relaxed);
            liveMid_.store(bands[1], std::memory_order_relaxed);
            liveHigh_.store(bands[2], std::memory_order_relaxed);
        }
    }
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
