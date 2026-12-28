#include "kf_ios_dsp_bridge.h"

#include "kf_ios_audio_decode.h"
#include "mir_dsp_engine.h"
#include "pffft/pffft.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <new>

namespace {

constexpr int32_t kStreamChunkSamples = 4096;

void fillResultView(
    int64_t handle,
    const keyfall::mir::MirDspResult* res,
    KfIosMirResultView* out_view) noexcept {
    std::memset(out_view, 0, sizeof(*out_view));
    out_view->engine_handle = handle;
    out_view->frame_count = res->frameCount;
    out_view->bt_frame_count = res->btFrameCount;
    out_view->duration_sec = (res->frameCount > 0)
        ? (static_cast<float>(res->frameCount) / static_cast<float>(KFMIR_HOP_HZ))
        : 0.0f;
    out_view->onset_kick = res->onsetKick.data();
    out_view->onset_snare = res->onsetSnare.data();
    out_view->onset_hat = res->onsetHat.data();
    out_view->onset_melody = res->onsetMelody.data();
    out_view->harmonic_energy = res->harmonicEnergy.data();
    out_view->percussive_energy = res->percussiveEnergy.data();
    out_view->spectral_flatness = res->spectralFlatness.data();
    out_view->pitch_midi = res->pitchMidi.data();
    out_view->pitch_confidence = res->pitchConfidence.data();
    out_view->vis_bass = res->visBass.data();
    out_view->vis_mid = res->visMid.data();
    out_view->vis_high = res->visHigh.data();
    out_view->chroma12 = res->chroma12.data();
    out_view->beat_this_mel128 = res->beatThisMel128.data();
}

}  // namespace

extern "C" {

int64_t kf_ios_dsp_create(int32_t input_sample_rate, int32_t emit_beat_this_mel) {
    if (input_sample_rate <= 0) {
        return 0;
    }
    auto* engine = new (std::nothrow) keyfall::mir::MirDspEngine(
        static_cast<int>(input_sample_rate),
        emit_beat_this_mel != 0);
    if (!engine || !engine->isValid()) {
        delete engine;
        return 0;
    }
    return reinterpret_cast<int64_t>(engine);
}

int32_t kf_ios_dsp_push_pcm(int64_t handle, const float* pcm, int32_t offset, int32_t count) {
    if (handle == 0 || !pcm || offset < 0 || count < 0) {
        return -1;
    }
    if (count == 0) {
        return 0;
    }
    auto* engine = reinterpret_cast<keyfall::mir::MirDspEngine*>(handle);
    return static_cast<int32_t>(engine->pushPcm(pcm + offset, static_cast<int>(count)));
}

int32_t kf_ios_dsp_finish(int64_t handle, KfIosMirResultView* out_view) {
    if (handle == 0 || !out_view) {
        return 0;
    }
    auto* engine = reinterpret_cast<keyfall::mir::MirDspEngine*>(handle);
    const keyfall::mir::MirDspResult* res = engine->finish();
    if (!res) {
        return 0;
    }
    fillResultView(handle, res, out_view);
    return 1;
}

void kf_ios_dsp_destroy(int64_t handle) {
    if (handle == 0) {
        return;
    }
    auto* engine = reinterpret_cast<keyfall::mir::MirDspEngine*>(handle);
    delete engine;
}

int32_t kf_ios_dsp_analyze_file(
    const char* file_path,
    float max_seconds,
    int32_t emit_beat_this_mel,
    KfIosProgressCallback progress_cb,
    void* user_data,
    KfIosMirResultView* out_view) {
    if (!file_path || file_path[0] == '\0' || !out_view || max_seconds <= 0.0f) {
        return 0;
    }
    std::memset(out_view, 0, sizeof(*out_view));

    float chunk[kStreamChunkSamples];
    int32_t sampleRate = 0;
    float durationSec = 0.0f;
    int64_t totalRead = 0;

    KfIosAudioDecoder* extDec = kf_ios_decoder_open(file_path);
    KfMp3Decoder* mp3Dec = nullptr;
    if (extDec) {
        sampleRate = kf_ios_decoder_get_sample_rate(extDec);
        durationSec = kf_ios_decoder_get_duration_sec(extDec);
    } else {
        mp3Dec = kf_mp3_open(file_path);
        if (!mp3Dec) {
            return 0;
        }
        sampleRate = kf_mp3_get_sample_rate(mp3Dec);
    }

    if (sampleRate < 8000) {
        if (extDec) kf_ios_decoder_close(extDec);
        if (mp3Dec) kf_mp3_close(mp3Dec);
        return 0;
    }

    auto* engine = new (std::nothrow) keyfall::mir::MirDspEngine(
        static_cast<int>(sampleRate),
        emit_beat_this_mel != 0);
    if (!engine || !engine->isValid()) {
        delete engine;
        if (extDec) kf_ios_decoder_close(extDec);
        if (mp3Dec) kf_mp3_close(mp3Dec);
        return 0;
    }

    const int64_t maxSamples = std::max<int64_t>(
        1,
        static_cast<int64_t>(static_cast<double>(max_seconds) * static_cast<double>(sampleRate)));
    const int64_t estTotalSamples = (durationSec > 0.0f)
        ? std::min<int64_t>(
            maxSamples,
            std::max<int64_t>(1, static_cast<int64_t>(static_cast<double>(durationSec) * sampleRate)))
        : 0;
    int32_t lastPct = -1;
    bool failed = false;

    while (totalRead < maxSamples) {
        const int32_t toRead = static_cast<int32_t>(
            std::min<int64_t>(kStreamChunkSamples, maxSamples - totalRead));
        const int32_t n = extDec
            ? kf_ios_decoder_read_mono(extDec, chunk, toRead)
            : static_cast<int32_t>(kf_mp3_read_mono(mp3Dec, chunk, toRead));
        if (n < 0) {
            failed = true;
            break;
        }
        if (n == 0) {
            break;
        }
        if (engine->pushPcm(chunk, static_cast<int>(n)) < 0) {
            failed = true;
            break;
        }
        totalRead += n;
        if (progress_cb && estTotalSamples > 0) {
            const int32_t pct = std::clamp(
                static_cast<int32_t>((totalRead * 100LL) / estTotalSamples),
                0,
                100);
            if (pct != lastPct) {
                lastPct = pct;
                progress_cb(static_cast<float>(pct) / 100.0f, user_data);
            }
        }
    }

    if (extDec) kf_ios_decoder_close(extDec);
    if (mp3Dec) kf_mp3_close(mp3Dec);

    if (failed || totalRead <= 0) {
        delete engine;
        return 0;
    }

    const keyfall::mir::MirDspResult* res = engine->finish();
    if (!res || res->frameCount <= 0) {
        delete engine;
        return 0;
    }
    fillResultView(reinterpret_cast<int64_t>(engine), res, out_view);
    if (durationSec > out_view->duration_sec) {
        out_view->duration_sec = durationSec;
    }
    return 1;
}

int64_t kf_ios_mp3_open(const char* file_path) {
    if (!file_path) {
        return 0;
    }
    return reinterpret_cast<int64_t>(kf_mp3_open(file_path));
}

int32_t kf_ios_mp3_read_mono(int64_t handle, float* out_mono, int32_t max_samples) {
    if (handle == 0 || !out_mono || max_samples <= 0) {
        return -1;
    }
    return static_cast<int32_t>(
        kf_mp3_read_mono(reinterpret_cast<KfMp3Decoder*>(handle), out_mono, max_samples));
}

int32_t kf_ios_mp3_get_sample_rate(int64_t handle) {
    if (handle == 0) {
        return 0;
    }
    return static_cast<int32_t>(kf_mp3_get_sample_rate(reinterpret_cast<KfMp3Decoder*>(handle)));
}

void kf_ios_mp3_close(int64_t handle) {
    if (handle == 0) {
        return;
    }
    kf_mp3_close(reinterpret_cast<KfMp3Decoder*>(handle));
}

int32_t kf_ios_pffft_real_spectrum(const float* input, int32_t input_len, float* out_mag, int32_t out_cap) {
    if (!input || !out_mag || input_len < 32 || (input_len & (input_len - 1)) != 0) {
        return 0;
    }
    const int32_t binCount = input_len / 2 + 1;
    if (out_cap < binCount) {
        return 0;
    }
    PFFFT_Setup* setup = pffft_new_setup(static_cast<int>(input_len), PFFFT_REAL);
    if (!setup) {
        return 0;
    }
    float* buf = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(input_len) * sizeof(float)));
    float* work = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(input_len) * sizeof(float)));
    if (!buf || !work) {
        if (buf) pffft_aligned_free(buf);
        if (work) pffft_aligned_free(work);
        pffft_destroy_setup(setup);
        return 0;
    }
    std::memcpy(buf, input, static_cast<size_t>(input_len) * sizeof(float));
    pffft_transform_ordered(setup, buf, buf, work, PFFFT_FORWARD);

    out_mag[0] = std::fabs(buf[0]);
    out_mag[input_len / 2] = std::fabs(buf[1]);
    for (int32_t k = 1; k < input_len / 2; ++k) {
        const float re = buf[2 * k];
        const float im = buf[2 * k + 1];
        out_mag[k] = std::sqrt(re * re + im * im);
    }

    pffft_aligned_free(buf);
    pffft_aligned_free(work);
    pffft_destroy_setup(setup);
    return binCount;
}

}  // extern "C"
