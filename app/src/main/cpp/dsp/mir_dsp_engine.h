#ifndef KEYFALL_MIR_DSP_ENGINE_H
#define KEYFALL_MIR_DSP_ENGINE_H

#include <cstddef>
#include <cstdint>
#include <vector>

#include "kfmir_native.h"

struct PFFFT_Setup;

namespace keyfall::mir {

/**
 * Output of the Phase A streaming DSP pipeline at 100.000 Hz (strict 220/221 hop @ 22,050 Hz).
 * Exactly 14 arrays are emitted to match the frozen JNI contract in INTERFACE_FREEZE.md:
 *   0..11: frame-rate tracks of length frameCount
 *   12:    chroma12 flattened [frameCount * 12]
 *   13:    beatThisMel128 flattened [btFrameCount * 128] (empty if disabled)
 */
struct MirDspResult {
    int32_t frameCount = 0;
    int32_t btFrameCount = 0;
    std::vector<float> onsetKick;
    std::vector<float> onsetSnare;
    std::vector<float> onsetHat;
    std::vector<float> onsetMelody;
    std::vector<float> harmonicEnergy;
    std::vector<float> percussiveEnergy;
    std::vector<float> spectralFlatness;
    std::vector<float> pitchMidi;
    std::vector<float> pitchConfidence;
    std::vector<float> visBass;
    std::vector<float> visMid;
    std::vector<float> visHigh;
    std::vector<float> chroma12;
    std::vector<float> beatThisMel128;
};

/**
 * Streaming O(1)-working-memory anti-aliased resampler + dual-STFT + HPSS + 4-role SuperFlux
 * + 12-D chroma HCDF + optional Beat This! small0 50 fps 128-bin log-mel extractor.
 *
 * Core hot-loop buffers:
 *   pcmRing_[2048]          =  8,192 B
 *   fftBuf_[2048] (aliased) =  8,192 B
 *   fftWork_[2048]          =  8,192 B
 *   melRing_[31][96]        = 11,904 B
 *   Total core working set  = 36,480 B (35.625 KB <= 36 KB)
 *
 * Zero heap allocations occur inside the per-frame STFT/HPSS/SuperFlux loop.
 */
class MirDspEngine {
public:
    static constexpr int kTargetSampleRate = KFMIR_SAMPLE_RATE;  // 22050
    static constexpr int kShortFftSize = KFMIR_FFT_SHORT;        // 512
    static constexpr int kLongFftSize = KFMIR_FFT_LONG;          // 2048
    static constexpr int kLongBins = kLongFftSize / 2 + 1;       // 1025
    static constexpr int kShortBins = kShortFftSize / 2 + 1;     // 257
    static constexpr int kMelBands = KFMIR_MEL_BANDS;            // 96
    static constexpr int kHpssTimeLen = KFMIR_HPSS_TIME_LEN;     // 31
    static constexpr int kHpssHalfTime = kHpssTimeLen / 2;       // 15
    static constexpr int kHpssFreqLen = KFMIR_HPSS_FREQ_LEN;     // 17
    static constexpr int kHpssHalfFreq = kHpssFreqLen / 2;       // 8
    static constexpr float kHpssMargin = KFMIR_HPSS_MARGIN;      // 2.0f
    static constexpr float kLogGamma = KFMIR_LOG_GAMMA;          // 100.0f
    static constexpr int kChromaBins = KFMIR_CHROMA_BINS;        // 12

    static constexpr int kBtFftSize = KFMIR_BT_FFT;              // 1024
    static constexpr int kBtBins = kBtFftSize / 2 + 1;           // 513
    static constexpr int kBtHop = KFMIR_BT_HOP;                  // 441 (50 fps)
    static constexpr int kBtMels = KFMIR_BT_MELS;                // 128
    static constexpr float kBtLogMult = KFMIR_BT_LOG_MULT;       // 1000.0f

    static constexpr int64_t kMaxSamples22050 = 1200LL * kTargetSampleRate;
    static constexpr int kMaxFirTaps = 31;
    static constexpr int kAuxRingSize = 16;  // >= kHpssHalfTime + 1, power of 2
    static constexpr int kAuxRingMask = kAuxRingSize - 1;

    MirDspEngine(int inputSampleRate, bool emitBeatThisMel);
    ~MirDspEngine();

    MirDspEngine(const MirDspEngine&) = delete;
    MirDspEngine& operator=(const MirDspEngine&) = delete;

    bool isValid() const noexcept { return valid_; }

    /**
     * Feeds mono float PCM samples at inputSampleRate.
     * Returns the number of new 100 Hz STFT frames analyzed during this call, or -1 on error.
     */
    int pushPcm(const float* samples, int count) noexcept;

    /**
     * Flushes trailing resampler, STFT center-pad, and HPSS median delay buffers,
     * normalizes visBass/visMid/visHigh robustly to [0, 1], and returns the result.
     * Safe to call multiple times (subsequent calls return the finalized result).
     */
    const MirDspResult* finish() noexcept;

private:
    struct SparseFilterbank {
        int bandCount = 0;
        std::vector<int> binStart;
        std::vector<int> weightOffset;
        std::vector<int> weightCount;
        std::vector<float> weights;
    };

    void initResampler(int inputSampleRate) noexcept;
    void initWindows() noexcept;
    void initMel96Filterbank();
    void initBeatThis128Filterbank();
    void initChromaAndPitchTables();

    void handleInputSample(float raw) noexcept;
    void pushResampledSample(float sample22050) noexcept;
    void processCurrentFrame() noexcept;
    void computeBeatThisFrame() noexcept;
    void pushMelFrameToHpss(const float* melLog, bool isFlush) noexcept;
    void emitDelayedHpssFrame(int outIdx) noexcept;
    void normalizeVisBands() noexcept;

    static float cubicHermite(float y0, float y1, float y2, float y3, float t) noexcept;
    static float fastMedian(float* buf, int count) noexcept;
    static float computePercentile(std::vector<float>& scratch, float p) noexcept;

    int inputSampleRate_ = kTargetSampleRate;
    bool emitBeatThisMel_ = false;
    bool valid_ = false;
    bool finished_ = false;

    // Resampler state (O(1))
    enum class ResampleMode { PassThrough, Decimate2x, GeneralFirHermite };
    ResampleMode resampleMode_ = ResampleMode::PassThrough;
    int firTapCount_ = 0;
    int firHalfTaps_ = 0;
    int firWriteIdx_ = 0;
    int firPrimed_ = 0;
    float firTaps_[kMaxFirTaps]{};
    float firHist_[kMaxFirTaps]{};
    int decimPhase_ = 0;
    double resampleStep_ = 1.0;
    double resamplePos_ = 0.0;
    float hermiteHist_[4]{};
    int hermitePrimed_ = 0;

    // PFFFT setups and 64-byte aligned buffers (input/output aliased in fftBuf_)
    PFFFT_Setup* fftShort_ = nullptr;
    PFFFT_Setup* fftLong_ = nullptr;
    PFFFT_Setup* fftBt_ = nullptr;
    float* fftBuf_ = nullptr;   // 2048 floats (8,192 B)
    float* fftWork_ = nullptr;  // 2048 floats (8,192 B)

    // Precomputed periodic Hann windows (read-only after init)
    float hannShort_[kShortFftSize]{};
    float hannLong_[kLongFftSize]{};
    float hannBt_[kBtFftSize]{};
    float shortMagScale_ = 1.0f;
    float longMagScale_ = 1.0f;
    float btMagScale_ = 1.0f;

    // Precomputed sparse filterbanks and band ranges (read-only after init)
    SparseFilterbank mel96Fb_;
    SparseFilterbank bt128Fb_;
    float melCenterHz_[kMelBands]{};
    int kickStart_ = 0, kickEnd_ = 0;
    int snareStart_ = 0, snareEnd_ = 0;
    int hatStart_ = 0, hatEnd_ = 0;
    int melodyStart_ = 0, melodyEnd_ = 0;
    int sfmBinStart_ = 14, sfmBinEnd_ = 326;
    int shortLowStartBin_ = 1, shortLowEndBin_ = 4;
    int shortMidStartBin_ = 4, shortMidEndBin_ = 93;
    int shortHighStartBin_ = 93, shortHighEndBin_ = 255;
    int visBassStartBin_ = 2, visBassEndBin_ = 23;
    int visMidStartBin_ = 23, visMidEndBin_ = 372;
    int visHighStartBin_ = 372, visHighEndBin_ = 1022;

    // Precomputed pitch-class bin map for chroma (65..2100 Hz)
    int chromaBinStart_ = 6;
    int chromaBinEnd_ = 195;
    int chromaBinPc_[200]{};
    float chromaBinFrac_[200]{};

    // Core streaming STFT ring buffer (8,192 B)
    float pcmRing_[kLongFftSize]{};
    int pcmWriteIdx_ = 0;
    int64_t totalSamplesIn_ = 0;
    int64_t samplesUntilNextHop_ = kLongFftSize / 2;  // pre-roll 1024 so frame 0 centers at t=0
    int pushedFrames_ = 0;
    int emittedFrames_ = 0;
    int hpssTotalPushed_ = 0;
    int hpssWriteIdx_ = 0;
    int newFramesThisPush_ = 0;

    // Core HPSS median ring buffer: 31 x 96 x 4B = 11,904 B (11.625 KB)
    float melRing_[kHpssTimeLen][kMelBands]{};

    // Compact 16-slot delay rings aligned with HPSS center frame (outIdx = pushedIdx - 15)
    float shortRing_[kAuxRingSize][3]{};
    float rawVisRing_[kAuxRingSize][3]{};
    float rawChromaRing_[kAuxRingSize][kChromaBins]{};
    float rawPitchMidiRing_[kAuxRingSize]{};
    float rawPitchConfRing_[kAuxRingSize]{};
    float rawSfmRing_[kAuxRingSize]{};

    // Previous-frame SuperFlux state (zero heap alloc)
    float prevHR_[kMelBands]{};
    float prevShortHist_[3][3]{};  // 3-frame (30 ms) history for symmetric short-window onset bell
    float prevChroma_[kChromaBins]{};
    bool hasPrevFrame_ = false;

    // Stack/member scratch buffers for HPSS & per-frame work (reused every frame)
    float currMel_[kMelBands]{};
    float currH_[kMelBands]{};
    float currP_[kMelBands]{};
    float currR_[kMelBands]{};
    float currHR_[kMelBands]{};
    float currPWeight_[kMelBands]{};
    float medianTimeBuf_[kHpssTimeLen]{};
    float medianFreqBuf_[kHpssFreqLen]{};
    float magLongScratch_[kLongBins]{};
    float magShortScratch_[kShortBins]{};
    float btMelScratch_[kBtMels]{};
    // Pitch salience uses long spectrum in-place via 53-MIDI buffer
    float pitchSalience_[53]{};

    // Output vectors (appended monotonically; reserved in batches)
    MirDspResult result_;
};

}  // namespace keyfall::mir

// C-linkage opaque MP3 decoder API implemented in mp3_minimp3_decoder.cpp
#ifdef __cplusplus
extern "C" {
#endif

typedef struct KfMp3Decoder KfMp3Decoder;

KfMp3Decoder* kf_mp3_open(const char* file_path);
int kf_mp3_read_mono(KfMp3Decoder* dec, float* out_mono, int max_samples);
int kf_mp3_get_sample_rate(const KfMp3Decoder* dec);
void kf_mp3_close(KfMp3Decoder* dec);

#ifdef __cplusplus
}
#endif

#endif  // KEYFALL_MIR_DSP_ENGINE_H
