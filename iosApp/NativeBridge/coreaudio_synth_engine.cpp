#include "coreaudio_synth_engine.h"

#ifdef __APPLE__
#include <AudioToolbox/AudioToolbox.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <limits>
#include <mutex>

namespace keyfall::audio {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr std::array<float, 3> kErrorFreqsHz = {123.47f, 130.81f, 185.0f};
constexpr int32_t kMinValidSampleRate = 8000;

inline float wrapPhase01(float x) noexcept {
    const int32_t whole = static_cast<int32_t>(x);
    float wrapped = x - static_cast<float>(whole);
    if (wrapped < 0.0f) {
        wrapped += 1.0f;
    }
    return wrapped;
}

class CoreAudioSynthEngine {
public:
    static constexpr int32_t kDefaultSampleRate = 48000;
    static constexpr int32_t kMaxVoices = 14;
    static constexpr int32_t kStealTailSlots = 4;
    static constexpr int32_t kTotalSlots = kMaxVoices + kStealTailSlots;
    static constexpr int32_t kWavetableSize = 2048;
    static constexpr int32_t kWavetableMask = kWavetableSize - 1;
    static constexpr int32_t kCommandCapacity = 256;
    static constexpr int32_t kCommandMask = kCommandCapacity - 1;
    static constexpr int32_t kFftSize = 512;
    static constexpr int32_t kFftHalf = kFftSize / 2;

    CoreAudioSynthEngine() {
        for (int32_t i = 0; i < kWavetableSize; ++i) {
            sineTable_[i] = static_cast<float>(std::sin(2.0 * kPi * i / kWavetableSize));
        }
        configureForSampleRate(kDefaultSampleRate);
    }

    ~CoreAudioSynthEngine() {
        stop();
    }

    bool start() {
        std::lock_guard<std::mutex> lock(unitMutex_);
        if (running_.load(std::memory_order_acquire) && audioUnit_ != nullptr) {
            return true;
        }

        AudioComponentDescription desc{};
        desc.componentType = kAudioUnitType_Output;
        desc.componentSubType = kAudioUnitSubType_RemoteIO;
        desc.componentManufacturer = kAudioUnitManufacturer_Apple;

        AudioComponent comp = AudioComponentFindNext(nullptr, &desc);
        if (!comp) {
            return false;
        }

        AudioUnit unit = nullptr;
        if (AudioComponentInstanceNew(comp, &unit) != noErr || !unit) {
            return false;
        }

        // Disable input bus (1), enable output bus (0)
        UInt32 enableOutput = 1;
        UInt32 enableInput = 0;
        AudioUnitSetProperty(
            unit,
            kAudioOutputUnitProperty_EnableIO,
            kAudioUnitScope_Output,
            0,
            &enableOutput,
            sizeof(enableOutput));
        AudioUnitSetProperty(
            unit,
            kAudioOutputUnitProperty_EnableIO,
            kAudioUnitScope_Input,
            1,
            &enableInput,
            sizeof(enableInput));

        // Query hardware sample rate on output scope; fall back to 48 kHz
        Float64 hwRate = 0.0;
        UInt32 rateSize = sizeof(hwRate);
        if (AudioUnitGetProperty(
                unit,
                kAudioUnitProperty_SampleRate,
                kAudioUnitScope_Output,
                0,
                &hwRate,
                &rateSize) != noErr ||
            hwRate < kMinValidSampleRate) {
            hwRate = static_cast<Float64>(kDefaultSampleRate);
        }

        const int32_t actualSr = static_cast<int32_t>(std::llround(hwRate));

        // Mono non-interleaved Float32 stream format on input scope of output element 0
        AudioStreamBasicDescription fmt{};
        fmt.mSampleRate = hwRate;
        fmt.mFormatID = kAudioFormatLinearPCM;
        fmt.mFormatFlags = kAudioFormatFlagsNativeFloatPacked | kAudioFormatFlagIsNonInterleaved;
        fmt.mBitsPerChannel = 32;
        fmt.mChannelsPerFrame = 1;
        fmt.mFramesPerPacket = 1;
        fmt.mBytesPerFrame = sizeof(float);
        fmt.mBytesPerPacket = sizeof(float);

        if (AudioUnitSetProperty(
                unit,
                kAudioUnitProperty_StreamFormat,
                kAudioUnitScope_Input,
                0,
                &fmt,
                sizeof(fmt)) != noErr) {
            AudioComponentInstanceDispose(unit);
            return false;
        }

        AURenderCallbackStruct cb{};
        cb.inputProc = &CoreAudioSynthEngine::renderCallback;
        cb.inputProcRefCon = this;
        if (AudioUnitSetProperty(
                unit,
                kAudioUnitProperty_SetRenderCallback,
                kAudioUnitScope_Input,
                0,
                &cb,
                sizeof(cb)) != noErr) {
            AudioComponentInstanceDispose(unit);
            return false;
        }

        configureForSampleRate(actualSr);
        sampleRate_.store(actualSr, std::memory_order_relaxed);

        if (AudioUnitInitialize(unit) != noErr) {
            AudioComponentInstanceDispose(unit);
            sampleRate_.store(0, std::memory_order_relaxed);
            return false;
        }
        if (AudioOutputUnitStart(unit) != noErr) {
            AudioUnitUninitialize(unit);
            AudioComponentInstanceDispose(unit);
            sampleRate_.store(0, std::memory_order_relaxed);
            return false;
        }

        audioUnit_ = unit;
        running_.store(true, std::memory_order_release);
        return true;
    }

    void stop() {
        running_.store(false, std::memory_order_release);
        std::lock_guard<std::mutex> lock(unitMutex_);
        if (audioUnit_) {
            AudioOutputUnitStop(audioUnit_);
            AudioUnitUninitialize(audioUnit_);
            AudioComponentInstanceDispose(audioUnit_);
            audioUnit_ = nullptr;
        }
        clearSlots();
        sampleRate_.store(0, std::memory_order_relaxed);
        liveBass_.store(0.0f, std::memory_order_relaxed);
        liveMid_.store(0.0f, std::memory_order_relaxed);
        liveHigh_.store(0.0f, std::memory_order_relaxed);
        readIndex_.store(writeIndex_.load(std::memory_order_relaxed), std::memory_order_release);
        forceClear_.store(false, std::memory_order_relaxed);
    }

    int32_t getSampleRate() const noexcept {
        return sampleRate_.load(std::memory_order_relaxed);
    }

    void setMuted(bool muted) noexcept {
        muted_.store(muted, std::memory_order_relaxed);
        if (muted) {
            clear();
        }
    }

    void playNote(float freqHz, float gain, float decayRate) {
        enqueueCommand({CommandType::NoteOn, 0, freqHz, gain, decayRate});
    }

    void startSustained(int32_t voiceId, float freqHz, float gain, float decayRate) {
        enqueueCommand({CommandType::StartSustained, voiceId, freqHz, gain, decayRate});
    }

    void stopSustained(int32_t voiceId) {
        if (voiceId <= 0) return;
        enqueueCommand({CommandType::StopSustained, voiceId, 0.0f, 0.0f, 0.0f});
    }

    void playError() {
        enqueueCommand({CommandType::PlayError, 0, 0.0f, 0.0f, 0.0f});
    }

    void clear() {
        if (!enqueueCommand({CommandType::Clear, 0, 0.0f, 0.0f, 0.0f})) {
            forceClear_.store(true, std::memory_order_release);
        }
    }

    void pollSpectrum(float outBands[3]) const noexcept {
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

private:
    enum class CommandType : uint8_t {
        NoteOn,
        StartSustained,
        StopSustained,
        PlayError,
        Clear,
    };

    struct SynthCommand {
        CommandType type = CommandType::Clear;
        int32_t voiceId = 0;
        float freqHz = 0.0f;
        float gain = 0.0f;
        float decayRate = 0.0f;
    };

    struct VoiceSlot {
        bool active = false;
        bool dead = true;
        int32_t id = 0;
        float phase01 = 0.0f;
        float phaseInc01 = 0.0f;
        bool isSustained = false;
        bool isError = false;
        int32_t elapsedSamples = 0;
        int32_t attackSamples = 1;
        float gain = 0.0f;
        float env = 0.0f;
        float decayPerSample = 1.0f;
        float bright = 1.0f;
        float brightDecayPerSample = 1.0f;
        bool released = false;
        float releaseGain = 1.0f;
        float releaseStep = 0.0f;
        bool stealing = false;

        void resetForNote(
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

        void copyFromForSteal(const VoiceSlot& src, float stealReleaseStep) noexcept {
            *this = src;
            active = true;
            dead = false;
            released = true;
            releaseStep = stealReleaseStep;
            stealing = true;
        }
    };

    class SpectrumAnalyzer {
    public:
        SpectrumAnalyzer() {
            constexpr int32_t log2N = 9;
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

        void reset(int32_t sampleRate) noexcept {
            sampleRate_ = std::max(sampleRate, kMinValidSampleRate);
            ringWrite_ = 0;
            hopCounter_ = 0;
            hopSize_ = std::clamp(sampleRate_ / 90, 128, kFftSize);
            ring_.fill(0.0f);
            agcBassPeak_ = 0.12f;
            agcMidPeak_ = 0.10f;
            agcHighPeak_ = 0.06f;
        }

        void pushSamplesAndAnalyze(const float* samples, int32_t count, float outBands[3], bool& updated) noexcept {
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

    private:
        void computeFftBands(float outBands[3]) noexcept {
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
                        const float tr = wr * real_[oddIdx] - wi * imag_[oddIdx];
                        const float ti = wr * imag_[oddIdx] + wi * real_[oddIdx];
                        real_[oddIdx] = real_[evenIdx] - tr;
                        imag_[oddIdx] = imag_[evenIdx] - ti;
                        real_[evenIdx] += tr;
                        imag_[evenIdx] += ti;
                        twiddleIdx += step;
                    }
                }
            }

            const float binHz = static_cast<float>(sampleRate_) / static_cast<float>(kFftSize);
            const int32_t bassMinBin = std::clamp(static_cast<int32_t>(20.0f / binHz), 1, kFftHalf - 4);
            const int32_t bassMaxBin = std::clamp(static_cast<int32_t>(250.0f / binHz), bassMinBin, kFftHalf - 3);
            const int32_t midMaxBin = std::clamp(static_cast<int32_t>(4000.0f / binHz), bassMaxBin + 1, kFftHalf - 2);
            const int32_t highMaxBin = std::clamp(static_cast<int32_t>(16000.0f / binHz), midMaxBin + 1, kFftHalf - 1);

            float bassSum = 0.0f, midSum = 0.0f, highSum = 0.0f;
            constexpr float invNorm = 2.0f / static_cast<float>(kFftSize);
            for (int32_t bin = bassMinBin; bin <= highMaxBin; ++bin) {
                const float mag = std::sqrt(real_[bin] * real_[bin] + imag_[bin] * imag_[bin]) * invNorm;
                if (bin <= bassMaxBin) bassSum += mag;
                else if (bin <= midMaxBin) midSum += mag;
                else highSum += mag;
            }

            const float rawBass = compressEnergy(bassSum / std::max<int32_t>(1, bassMaxBin - bassMinBin + 1));
            const float rawMid = compressEnergy(midSum / std::max<int32_t>(1, midMaxBin - bassMaxBin));
            const float rawHigh = compressEnergy(highSum / std::max<int32_t>(1, highMaxBin - midMaxBin));

            agcBassPeak_ = std::max(0.06f, std::max(rawBass, agcBassPeak_ * 0.992f));
            agcMidPeak_ = std::max(0.05f, std::max(rawMid, agcMidPeak_ * 0.992f));
            agcHighPeak_ = std::max(0.03f, std::max(rawHigh, agcHighPeak_ * 0.992f));

            outBands[0] = std::clamp(rawBass / agcBassPeak_, 0.0f, 1.0f);
            outBands[1] = std::clamp(rawMid / agcMidPeak_, 0.0f, 1.0f);
            outBands[2] = std::clamp(rawHigh / agcHighPeak_, 0.0f, 1.0f);
        }

        static float compressEnergy(float x) noexcept {
            if (!(x > 0.0f) || !std::isfinite(x)) return 0.0f;
            return static_cast<float>(std::log(1.0 + static_cast<double>(x) * 24.0));
        }

        int32_t sampleRate_ = kDefaultSampleRate;
        int32_t ringWrite_ = 0;
        int32_t hopCounter_ = 0;
        int32_t hopSize_ = 256;
        std::array<float, kFftSize> ring_{};
        std::array<float, kFftSize> window_{};
        std::array<float, kFftSize> real_{};
        std::array<float, kFftSize> imag_{};
        std::array<int32_t, kFftSize> bitReverse_{};
        std::array<float, kFftHalf> twiddleCos_{};
        std::array<float, kFftHalf> twiddleSin_{};
        float agcBassPeak_ = 0.12f;
        float agcMidPeak_ = 0.10f;
        float agcHighPeak_ = 0.06f;
    };

    void configureForSampleRate(int32_t sampleRate) noexcept {
        dspSampleRate_ = std::max(sampleRate, kMinValidSampleRate);
        stealReleaseStep_ = 1.0f / std::max(1.0f, static_cast<float>(dspSampleRate_) * 0.005f);
        damperReleaseStep_ = 1.0f / std::max(1.0f, static_cast<float>(dspSampleRate_) * 0.14f);
        clearSlots();
        spectrum_.reset(dspSampleRate_);
    }

    bool enqueueCommand(const SynthCommand& cmd) {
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

    bool dequeueCommand(SynthCommand& outCmd) noexcept {
        const uint32_t read = readIndex_.load(std::memory_order_relaxed);
        const uint32_t write = writeIndex_.load(std::memory_order_acquire);
        if (read == write) return false;
        outCmd = commandRing_[read & kCommandMask];
        readIndex_.store(read + 1u, std::memory_order_release);
        return true;
    }

    void drainCommands() noexcept {
        if (forceClear_.exchange(false, std::memory_order_acquire)) {
            clearSlots();
        }
        SynthCommand cmd{};
        while (dequeueCommand(cmd)) {
            switch (cmd.type) {
                case CommandType::NoteOn:
                    acquirePrimarySlot().resetForNote(0, cmd.freqHz, false, false, cmd.gain, cmd.decayRate, dspSampleRate_);
                    break;
                case CommandType::StartSustained:
                    acquirePrimarySlot().resetForNote(cmd.voiceId, cmd.freqHz, true, false, cmd.gain, cmd.decayRate, dspSampleRate_);
                    break;
                case CommandType::StopSustained:
                    for (int32_t s = 0; s < kTotalSlots; ++s) {
                        VoiceSlot& slot = slots_[s];
                        if (slot.active && !slot.dead && slot.id == cmd.voiceId && !slot.released) {
                            slot.released = true;
                            slot.releaseStep = damperReleaseStep_;
                        }
                    }
                    break;
                case CommandType::PlayError:
                    for (float freq : kErrorFreqsHz) {
                        acquirePrimarySlot().resetForNote(0, freq, false, true, 0.28f, 7.5f, dspSampleRate_);
                    }
                    break;
                case CommandType::Clear:
                    clearSlots();
                    break;
            }
        }
    }

    void clearSlots() noexcept {
        for (int32_t s = 0; s < kTotalSlots; ++s) {
            slots_[s].active = false;
            slots_[s].dead = true;
        }
    }

    VoiceSlot& acquirePrimarySlot() noexcept {
        VoiceSlot* quietestSlot = &slots_[0];
        float quietestLevel = std::numeric_limits<float>::max();
        for (int32_t i = 0; i < kMaxVoices; ++i) {
            VoiceSlot& slot = slots_[i];
            if (!slot.active || slot.dead) return slot;
            const float level = slot.env * slot.gain * slot.releaseGain;
            if (level < quietestLevel) {
                quietestLevel = level;
                quietestSlot = &slot;
            }
        }
        acquireStealTailSlot().copyFromForSteal(*quietestSlot, stealReleaseStep_);
        return *quietestSlot;
    }

    VoiceSlot& acquireStealTailSlot() noexcept {
        VoiceSlot* quietestTail = &slots_[kMaxVoices];
        float quietestLevel = std::numeric_limits<float>::max();
        for (int32_t i = kMaxVoices; i < kTotalSlots; ++i) {
            VoiceSlot& tail = slots_[i];
            if (!tail.active || tail.dead) return tail;
            const float level = tail.env * tail.gain * tail.releaseGain;
            if (level < quietestLevel) {
                quietestLevel = level;
                quietestTail = &tail;
            }
        }
        return *quietestTail;
    }

    float sampleSine(float phase01) const noexcept {
        const float scaled = wrapPhase01(phase01) * static_cast<float>(kWavetableSize);
        const int32_t idxInt = static_cast<int32_t>(scaled);
        const int32_t idx0 = idxInt & kWavetableMask;
        const int32_t idx1 = (idx0 + 1) & kWavetableMask;
        const float frac = scaled - static_cast<float>(idxInt);
        return sineTable_[idx0] + (sineTable_[idx1] - sineTable_[idx0]) * frac;
    }

    void renderFrames(float* outMono, int32_t numFrames) noexcept {
        drainCommands();
        if (muted_.load(std::memory_order_relaxed)) {
            clearSlots();
            std::fill_n(outMono, numFrames, 0.0f);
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
            std::fill_n(outMono, numFrames, 0.0f);
            const float decay = std::pow(0.85f, static_cast<float>(numFrames) / 512.0f);
            liveBass_.store(liveBass_.load(std::memory_order_relaxed) * decay, std::memory_order_relaxed);
            liveMid_.store(liveMid_.load(std::memory_order_relaxed) * decay, std::memory_order_relaxed);
            liveHigh_.store(liveHigh_.load(std::memory_order_relaxed) * decay, std::memory_order_relaxed);
            return;
        }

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
                if (p3 >= 2.0f) p3 -= 2.0f;
                else if (p3 >= 1.0f) p3 -= 1.0f;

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

            const float shaped = std::tanh((std::isfinite(mix) ? mix : 0.0f) * 1.15f) * 0.92f;
            outMono[i] = shaped;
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

    static OSStatus renderCallback(
        void* inRefCon,
        AudioUnitRenderActionFlags* /* ioActionFlags */,
        const AudioTimeStamp* /* inTimeStamp */,
        UInt32 /* inBusNumber */,
        UInt32 inNumberFrames,
        AudioBufferList* ioData) {
        if (!inRefCon || !ioData || ioData->mNumberBuffers == 0) {
            return noErr;
        }
        auto* self = static_cast<CoreAudioSynthEngine*>(inRefCon);
        float* out = static_cast<float*>(ioData->mBuffers[0].mData);
        if (!out) return noErr;
        self->renderFrames(out, static_cast<int32_t>(inNumberFrames));
        for (UInt32 b = 1; b < ioData->mNumberBuffers; ++b) {
            float* extra = static_cast<float*>(ioData->mBuffers[b].mData);
            if (extra) {
                std::copy_n(out, inNumberFrames, extra);
            }
        }
        return noErr;
    }

    std::array<float, kWavetableSize> sineTable_{};
    std::array<VoiceSlot, kTotalSlots> slots_{};
    int32_t dspSampleRate_ = kDefaultSampleRate;
    float stealReleaseStep_ = 1.0f / 240.0f;
    float damperReleaseStep_ = 1.0f / 6720.0f;
    SpectrumAnalyzer spectrum_{};

    std::mutex producerMutex_;
    std::array<SynthCommand, kCommandCapacity> commandRing_{};
    alignas(64) std::atomic<uint32_t> writeIndex_{0};
    alignas(64) std::atomic<uint32_t> readIndex_{0};
    std::atomic<bool> forceClear_{false};

    std::atomic<bool> muted_{false};
    std::atomic<float> liveBass_{0.0f};
    std::atomic<float> liveMid_{0.0f};
    std::atomic<float> liveHigh_{0.0f};
    std::atomic<int32_t> sampleRate_{0};
    std::atomic<bool> running_{false};

    std::mutex unitMutex_;
    AudioUnit audioUnit_ = nullptr;
};

CoreAudioSynthEngine& getEngine() {
    static CoreAudioSynthEngine engine;
    return engine;
}

}  // namespace

}  // namespace keyfall::audio

extern "C" {

int32_t kf_ios_synth_start(void) {
    return keyfall::audio::getEngine().start() ? 1 : 0;
}

void kf_ios_synth_stop(void) {
    keyfall::audio::getEngine().stop();
}

int32_t kf_ios_synth_get_sample_rate(void) {
    return keyfall::audio::getEngine().getSampleRate();
}

void kf_ios_synth_set_muted(int32_t muted) {
    keyfall::audio::getEngine().setMuted(muted != 0);
}

void kf_ios_synth_play_note(float freq_hz, float gain, float decay_rate) {
    keyfall::audio::getEngine().playNote(freq_hz, gain, decay_rate);
}

void kf_ios_synth_start_sustained(int32_t voice_id, float freq_hz, float gain, float decay_rate) {
    keyfall::audio::getEngine().startSustained(voice_id, freq_hz, gain, decay_rate);
}

void kf_ios_synth_stop_sustained(int32_t voice_id) {
    keyfall::audio::getEngine().stopSustained(voice_id);
}

void kf_ios_synth_play_error(void) {
    keyfall::audio::getEngine().playError();
}

void kf_ios_synth_clear(void) {
    keyfall::audio::getEngine().clear();
}

void kf_ios_synth_poll_spectrum(float out_bands[3]) {
    if (!out_bands) return;
    keyfall::audio::getEngine().pollSpectrum(out_bands);
}

}  // extern "C"

#else
extern "C" {
int32_t kf_ios_synth_start(void) { return 0; }
void kf_ios_synth_stop(void) {}
int32_t kf_ios_synth_get_sample_rate(void) { return 0; }
void kf_ios_synth_set_muted(int32_t) {}
void kf_ios_synth_play_note(float, float, float) {}
void kf_ios_synth_start_sustained(int32_t, float, float, float) {}
void kf_ios_synth_stop_sustained(int32_t) {}
void kf_ios_synth_play_error(void) {}
void kf_ios_synth_clear(void) {}
void kf_ios_synth_poll_spectrum(float out_bands[3]) {
    if (!out_bands) return;
    out_bands[0] = out_bands[1] = out_bands[2] = 0.0f;
}
}
#endif
