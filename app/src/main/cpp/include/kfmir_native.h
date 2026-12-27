#ifndef KFMIR_NATIVE_H
#define KFMIR_NATIVE_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Frozen Keyfall v2.0 MIR & binary schema constants
#define KFMIR_MAGIC_V2       0x324D464Bu  // "KFM2" little-endian
#define KFMIR_SCHEMA_VER     2u
#define KFCHART_MAGIC_V2     0x3243464Bu  // "KFC2" little-endian
#define KFCHART_SCHEMA_VER   2u

#define KFMIR_SAMPLE_RATE    22050
#define KFMIR_HOP_HZ         100
#define KFMIR_HOP_EVEN       220
#define KFMIR_HOP_ODD        221
#define KFMIR_FFT_SHORT      512
#define KFMIR_FFT_LONG       2048
#define KFMIR_MEL_BANDS      96
#define KFMIR_HPSS_TIME_LEN  31
#define KFMIR_HPSS_FREQ_LEN  17
#define KFMIR_HPSS_MARGIN    2.0f
#define KFMIR_LOG_GAMMA      100.0f
#define KFMIR_NUM_TRACKS     12
#define KFMIR_CHROMA_BINS    12
#define KFMIR_BT_FFT         1024
#define KFMIR_BT_HOP         441
#define KFMIR_BT_MELS        128
#define KFMIR_BT_LOG_MULT    1000.0f

// Binary .kfmir v2 header (uncompressed stream inside GZIP wrapper, little-endian)
#pragma pack(push, 1)
typedef struct KfMirFileHeader {
    uint32_t magic;            // KFMIR_MAGIC_V2 ("KFM2")
    uint16_t schema_version;   // 2
    uint16_t flags;            // bit 0 = proMlUsed
    uint32_t sample_rate;      // 22050
    uint16_t hop_hz;           // 100
    uint16_t num_tracks;       // 12 (float16 arrays)
    uint32_t frame_count;
    float    duration_sec;
    float    primary_bpm;
    uint8_t  time_sig_num;     // 4, 3, or 6
    uint8_t  time_sig_den;     // 4 or 8
    uint16_t reserved;
    float    swing_alpha;      // 0.5f for straight, 0.55..0.72 for swing
    uint32_t beat_count;
    uint32_t section_count;
    uint32_t motif_link_count;
    uint32_t gold_count;
    uint32_t crc32_payload;    // CRC32 over all bytes following this header
} KfMirFileHeader;
#pragma pack(pop)

// Inline helper guaranteeing exact 220.5 samples/frame (0.000 ms drift on 1200 s)
static inline int kfmir_hop_for_frame(int frame_index) {
    return (frame_index & 1) == 0 ? KFMIR_HOP_EVEN : KFMIR_HOP_ODD;
}

#ifdef __cplusplus
}
#endif

#endif // KFMIR_NATIVE_H
