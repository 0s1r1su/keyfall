#ifndef KEYFALL_IOS_DSP_BRIDGE_H
#define KEYFALL_IOS_DSP_BRIDGE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Borrowed read-only view into the finalized MirDspResult arrays held by an engine handle.
 * Valid until kf_ios_dsp_destroy(engine_handle) is called.
 */
typedef struct KfIosMirResultView {
    int64_t engine_handle;
    int32_t frame_count;
    int32_t bt_frame_count;
    float duration_sec;
    const float* onset_kick;
    const float* onset_snare;
    const float* onset_hat;
    const float* onset_melody;
    const float* harmonic_energy;
    const float* percussive_energy;
    const float* spectral_flatness;
    const float* pitch_midi;
    const float* pitch_confidence;
    const float* vis_bass;
    const float* vis_mid;
    const float* vis_high;
    const float* chroma12;
    const float* beat_this_mel128;
} KfIosMirResultView;

typedef void (*KfIosProgressCallback)(float progress, void* user_data);

int64_t kf_ios_dsp_create(int32_t input_sample_rate, int32_t emit_beat_this_mel);

int32_t kf_ios_dsp_push_pcm(int64_t handle, const float* pcm, int32_t offset, int32_t count);

int32_t kf_ios_dsp_finish(int64_t handle, KfIosMirResultView* out_view);

void kf_ios_dsp_destroy(int64_t handle);

/**
 * Zero-copy fast path: opens file_path via ExtAudioFile (with minimp3 fallback for MP3),
 * streams 4096-sample float chunks straight into MirDspEngine::pushPcm, and fills out_view.
 * Caller MUST call kf_ios_dsp_destroy(out_view->engine_handle) after copying the arrays.
 * Returns 1 on success, 0 on failure.
 */
int32_t kf_ios_dsp_analyze_file(
    const char* file_path,
    float max_seconds,
    int32_t emit_beat_this_mel,
    KfIosProgressCallback progress_cb,
    void* user_data,
    KfIosMirResultView* out_view);

int64_t kf_ios_mp3_open(const char* file_path);

int32_t kf_ios_mp3_read_mono(int64_t handle, float* out_mono, int32_t max_samples);

int32_t kf_ios_mp3_get_sample_rate(int64_t handle);

void kf_ios_mp3_close(int64_t handle);

/**
 * Computes real-FFT magnitude spectrum using PFFFT (input_len must be valid power-of-2 >= 32).
 * Writes (input_len / 2 + 1) magnitude bins into out_mag. Returns bin count or 0 on error.
 */
int32_t kf_ios_pffft_real_spectrum(const float* input, int32_t input_len, float* out_mag, int32_t out_cap);

#ifdef __cplusplus
}
#endif

#endif  // KEYFALL_IOS_DSP_BRIDGE_H
