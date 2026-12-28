#ifndef KEYFALL_IOS_AUDIO_DECODE_H
#define KEYFALL_IOS_AUDIO_DECODE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct KfIosAudioDecoder KfIosAudioDecoder;

/**
 * Opens an audio file via Apple ExtAudioFile (MP3, M4A, AAC, WAV, FLAC, ALAC, AIFF, CAF)
 * configured to output non-interleaved mono 32-bit float PCM at the file's native sample rate.
 */
KfIosAudioDecoder* kf_ios_decoder_open(const char* file_path);

int32_t kf_ios_decoder_get_sample_rate(const KfIosAudioDecoder* dec);

float kf_ios_decoder_get_duration_sec(const KfIosAudioDecoder* dec);

/**
 * Reads up to max_samples mono float PCM frames into out_mono.
 * Returns number of samples read, 0 on EOF, or -1 on error.
 */
int32_t kf_ios_decoder_read_mono(KfIosAudioDecoder* dec, float* out_mono, int32_t max_samples);

void kf_ios_decoder_close(KfIosAudioDecoder* dec);

#ifdef __cplusplus
}
#endif

#endif  // KEYFALL_IOS_AUDIO_DECODE_H
