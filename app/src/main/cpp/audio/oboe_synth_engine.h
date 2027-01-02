#ifndef KEYFALL_OBOE_SYNTH_ENGINE_H
#define KEYFALL_OBOE_SYNTH_ENGINE_H

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>

#include <oboe/Oboe.h>

namespace keyfall::audio {

/**
 * Real-time low-latency polyphonic wavetable piano synthesizer driven by Google Oboe.
 *
 * Thread-safety contract:
 * - Control methods (start, stop, setSampleRate) are synchronized with streamMutex_.
 * - Producer methods (enqueue*) serialize only among producers via producerMutex_,
 *   pushing fixed-size commands into a single-producer/single-consumer ring buffer.
 * - The Oboe audio callback (onAudioReady) is strictly lock-free, allocation-free,
 *   and JNI-free: it only pops commands via acquire/release atomics, renders float samples,
 *   and pushes mono output samples into a lock-free ring buffer for off-RT FFT analysis.
 */
class OboeSynthEngine {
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
    static constexpr int32_t kFftRingSize = 4096;
    static constexpr uint32_t kFftRingMask = static_cast<uint32_t>(kFftRingSize - 1);

    enum class SynthTimbre : int32_t {
        GrandPiano = 0,
        RhodesEp = 1,
        MusicBox = 2,
        NeonSynth = 3,
    };

    OboeSynthEngine();
    ~OboeSynthEngine();

    OboeSynthEngine(const OboeSynthEngine&) = delete;
    OboeSynthEngine& operator=(const OboeSynthEngine&) = delete;

    bool start();
    void stop();

    int32_t getSampleRate() const noexcept { return sampleRate_.load(std::memory_order_relaxed); }
    int32_t getFramesPerBurst() const noexcept { return framesPerBurst_.load(std::memory_order_relaxed); }
    int32_t getPerformanceMode() const noexcept { return performanceMode_.load(std::memory_order_relaxed); }
    int32_t getSharingMode() const noexcept { return sharingMode_.load(std::memory_order_relaxed); }
    bool isLowLatency() const noexcept { return isLowLatency_.load(std::memory_order_relaxed); }

    void setMuted(bool muted) noexcept;
    void setTimbre(int32_t timbreId) noexcept;
    void playNote(float freqHz, float gain, float decayRate);
    void startSustained(int32_t voiceId, float freqHz, float gain, float decayRate);
    void stopSustained(int32_t voiceId);
    void playError();
    void clear();
    void pollSpectrum(float outBands[3]) const noexcept;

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
        float auxPhase01 = 0.0f;
        float auxPhaseInc01 = 0.0f;
        bool auxEnabled = false;
        bool isSustained = false;
        bool isError = false;
        int32_t timbre = 0;
        float pitchNorm = 0.4f;
        int32_t maxHarmonic = 7;
        int32_t elapsedSamples = 0;
        int32_t attackSamples = 1;
        int32_t hammerSamples = 0;
        float invHammerSamples = 0.0f;
        uint32_t hammerNoiseState = 0x13579BDFu;
        float hammerFilter = 0.0f;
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
            int32_t timbreId,
            int32_t sampleRate) noexcept;

        void copyFromForSteal(const VoiceSlot& src, float stealReleaseStep) noexcept;
    };

    class SpectrumAnalyzer {
    public:
        SpectrumAnalyzer();
        void reset(int32_t sampleRate) noexcept;
        void analyzeWindow(const float samples[kFftSize], float outBands[3]) noexcept;

    private:
        static float compressEnergy(float x) noexcept;

        int32_t sampleRate_ = kDefaultSampleRate;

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

    class DataCallback final : public oboe::AudioStreamDataCallback {
    public:
        explicit DataCallback(OboeSynthEngine& engine) : engine_(engine) {}
        oboe::DataCallbackResult onAudioReady(
            oboe::AudioStream* audioStream,
            void* audioData,
            int32_t numFrames) override;

    private:
        OboeSynthEngine& engine_;
    };

    class ErrorCallback final : public oboe::AudioStreamErrorCallback {
    public:
        explicit ErrorCallback(OboeSynthEngine& engine) : engine_(engine) {}
        void onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) override;

    private:
        OboeSynthEngine& engine_;
    };

    bool openAndStartStreamLocked();
    void closeStreamLocked();
    void configureForSampleRate(int32_t sampleRate) noexcept;
    void reopenWorkerLoop();
    void requestReopen(oboe::Result error);

    bool enqueueCommand(const SynthCommand& cmd);
    bool dequeueCommand(SynthCommand& outCmd) noexcept;
    void drainCommands() noexcept;
    void clearSlots() noexcept;
    VoiceSlot& acquirePrimarySlot() noexcept;
    VoiceSlot& acquireStealTailSlot() noexcept;
    float sampleSine(float phase01) const noexcept;
    void renderFrames(float* outInterleaved, int32_t numFrames, int32_t channelCount) noexcept;

    // Static wavetable initialized once
    std::array<float, kWavetableSize> sineTable_{};

    // Audio-thread-only DSP state (mutated only while stream is stopped or inside onAudioReady)
    std::array<VoiceSlot, kTotalSlots> slots_{};
    int32_t dspSampleRate_ = kDefaultSampleRate;
    float stealReleaseStep_ = 1.0f / 240.0f;
    float damperReleaseStep_ = 1.0f / 6720.0f;

    // Lock-free FFT ring buffer written strictly by onAudioReady, read by pollSpectrum()
    std::array<std::atomic<float>, kFftRingSize> fftRing_{};
    alignas(64) std::atomic<uint32_t> fftWritePos_{0};
    mutable std::atomic<bool> fftMuteResetPending_{false};

    // Off-RT spectrum analyzer state (never touched inside onAudioReady)
    mutable std::mutex spectrumMutex_;
    mutable SpectrumAnalyzer spectrum_{};
    mutable uint32_t lastFftReadPos_ = 0;
    mutable int32_t lastSpectrumSampleRate_ = kDefaultSampleRate;
    mutable std::array<std::atomic<float>, 3> cachedBands_{};

    // Lock-free SPSC ring buffer (producer side serialized by producerMutex_, consumer is lock-free)
    std::mutex producerMutex_;
    std::array<SynthCommand, kCommandCapacity> commandRing_{};
    alignas(64) std::atomic<uint32_t> writeIndex_{0};
    alignas(64) std::atomic<uint32_t> readIndex_{0};
    std::atomic<bool> forceClear_{false};

    // Shared real-time atomics
    std::atomic<bool> muted_{false};
    std::atomic<int32_t> timbre_{static_cast<int32_t>(SynthTimbre::GrandPiano)};
    std::atomic<int32_t> sampleRate_{0};
    std::atomic<int32_t> framesPerBurst_{0};
    std::atomic<int32_t> performanceMode_{0};
    std::atomic<int32_t> sharingMode_{0};
    std::atomic<bool> isLowLatency_{false};
    std::atomic<int32_t> streamChannelCount_{1};

    // Stream lifecycle & asynchronous reopen worker (never locked in onAudioReady)
    std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    DataCallback dataCallback_;
    ErrorCallback errorCallback_;

    std::atomic<bool> running_{false};
    std::mutex reopenMutex_;
    std::condition_variable reopenCv_;
    bool reopenStop_ = false;
    bool reopenPending_ = false;
    std::atomic<int32_t> lastDisconnectCode_{0};
    std::thread reopenThread_;
};

}  // namespace keyfall::audio

#endif  // KEYFALL_OBOE_SYNTH_ENGINE_H
