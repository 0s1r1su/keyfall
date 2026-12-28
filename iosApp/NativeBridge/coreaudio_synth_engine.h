#ifndef KEYFALL_COREAUDIO_SYNTH_ENGINE_H
#define KEYFALL_COREAUDIO_SYNTH_ENGINE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Low-latency CoreAudio RemoteIO polyphonic wavetable piano synthesizer (14+4 steal-tail voices)
 * with lock-free SPSC command ring and 512-pt live FFT spectrum analyzer.
 * Ported directly from Keyfall Android's OboeSynthEngine DSP core.
 */
int32_t kf_ios_synth_start(void);
void kf_ios_synth_stop(void);
int32_t kf_ios_synth_get_sample_rate(void);
void kf_ios_synth_set_muted(int32_t muted);
void kf_ios_synth_play_note(float freq_hz, float gain, float decay_rate);
void kf_ios_synth_start_sustained(int32_t voice_id, float freq_hz, float gain, float decay_rate);
void kf_ios_synth_stop_sustained(int32_t voice_id);
void kf_ios_synth_play_error(void);
void kf_ios_synth_clear(void);
void kf_ios_synth_poll_spectrum(float out_bands[3]);

#ifdef __cplusplus
}
#endif

#endif  // KEYFALL_COREAUDIO_SYNTH_ENGINE_H
