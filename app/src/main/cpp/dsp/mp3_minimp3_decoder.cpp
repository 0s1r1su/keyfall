#define MINIMP3_IMPLEMENTATION
#define MINIMP3_ONLY_MP3
#define MINIMP3_FLOAT_OUTPUT
#include "minimp3.h"

#include "mir_dsp_engine.h"

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>

namespace {

constexpr size_t kInputBufferBytes = 65536;    // 64 KB (>= 32 KB, holds 10-60+ MP3 frames)
constexpr size_t kMinRefillThreshold = 32768;  // refill once buffered data drops below 32 KB
constexpr int kMaxStackedId3v2Tags = 4;

inline float sanitize_sample(float v) noexcept {
    // Preserve unclipped float headroom (lossy MP3 inter-sample peaks > 1.0f are valid);
    // only scrub NaN/Inf.
    return std::isfinite(v) ? v : 0.0f;
}

inline int64_t parse_id3v2_tag_size(const uint8_t header[10]) noexcept {
    if (header[0] != 'I' || header[1] != 'D' || header[2] != '3') {
        return -1;
    }
    const uint8_t b0 = header[6];
    const uint8_t b1 = header[7];
    const uint8_t b2 = header[8];
    const uint8_t b3 = header[9];
    if (((b0 | b1 | b2 | b3) & 0x80u) != 0u) {
        return -1;
    }
    const int64_t body = (static_cast<int64_t>(b0) << 21) |
                         (static_cast<int64_t>(b1) << 14) |
                         (static_cast<int64_t>(b2) << 7) |
                         static_cast<int64_t>(b3);
    const int64_t footer = (header[5] & 0x10u) ? 10 : 0;
    return 10 + body + footer;
}

inline int64_t get_file_size_64(FILE* fp) noexcept {
    if (fseeko(fp, 0, SEEK_END) != 0) {
        return -1;
    }
    const off_t end = ftello(fp);
    if (end < 0) {
        return -1;
    }
    return static_cast<int64_t>(end);
}

}  // namespace

struct KfMp3Decoder {
    FILE* file = nullptr;
    mp3dec_t dec{};
    int64_t file_pos = 0;
    int64_t data_start = 0;
    int64_t data_end = 0;
    bool eof_reached = false;

    uint8_t* in_buf = nullptr;
    size_t in_offset = 0;
    size_t in_size = 0;

    float frame_pcm[MINIMP3_MAX_SAMPLES_PER_FRAME]{};
    float pending_mono[1152]{};
    int pending_offset = 0;
    int pending_count = 0;

    int sample_rate = 0;
    int channels = 0;

    ~KfMp3Decoder() {
        if (file) {
            fclose(file);
            file = nullptr;
        }
        delete[] in_buf;
        in_buf = nullptr;
    }

    size_t available() const noexcept {
        return in_size - in_offset;
    }

    void refill() noexcept {
        if (eof_reached || !file || !in_buf) {
            return;
        }
        const size_t avail = available();
        if (avail >= kMinRefillThreshold) {
            return;
        }
        if (in_offset > 0 && avail > 0) {
            std::memmove(in_buf, in_buf + in_offset, avail);
        }
        in_offset = 0;
        in_size = avail;

        const int64_t remaining_file = data_end - file_pos;
        if (remaining_file <= 0) {
            eof_reached = true;
            return;
        }
        const size_t free_space = kInputBufferBytes - in_size;
        const size_t to_read = static_cast<size_t>(
            remaining_file < static_cast<int64_t>(free_space)
                ? remaining_file
                : static_cast<int64_t>(free_space));
        if (to_read == 0) {
            return;
        }
        const size_t got = std::fread(in_buf + in_size, 1, to_read, file);
        in_size += got;
        file_pos += static_cast<int64_t>(got);
        if (got < to_read || file_pos >= data_end) {
            eof_reached = true;
        }
    }

    void skip_tags_and_probe() noexcept {
        if (!file) {
            return;
        }
        const int64_t file_size = get_file_size_64(file);
        if (file_size <= 0) {
            eof_reached = true;
            return;
        }

        // Skip leading ID3v2 tag(s) without pulling large album art through minimp3 sync.
        int64_t start = 0;
        for (int iter = 0; iter < kMaxStackedId3v2Tags && start + 10 <= file_size; ++iter) {
            if (fseeko(file, static_cast<off_t>(start), SEEK_SET) != 0) {
                break;
            }
            uint8_t hdr[10]{};
            if (std::fread(hdr, 1, 10, file) != 10) {
                break;
            }
            const int64_t tag_bytes = parse_id3v2_tag_size(hdr);
            if (tag_bytes <= 0 || start + tag_bytes > file_size) {
                break;
            }
            start += tag_bytes;
        }

        // Trim trailing ID3v1 tag (128 bytes starting with "TAG") from readable span.
        int64_t end = file_size;
        if (end - start >= 128) {
            if (fseeko(file, static_cast<off_t>(end - 128), SEEK_SET) == 0) {
                uint8_t tail[3]{};
                if (std::fread(tail, 1, 3, file) == 3 &&
                    tail[0] == 'T' && tail[1] == 'A' && tail[2] == 'G') {
                    end -= 128;
                }
            }
        }

        data_start = start;
        data_end = end;
        file_pos = start;
        eof_reached = (data_start >= data_end);
        if (eof_reached) {
            return;
        }
        if (fseeko(file, static_cast<off_t>(data_start), SEEK_SET) != 0) {
            eof_reached = true;
            return;
        }

        refill();

        // Non-destructive header probe so callers can query sampleRate immediately after open.
        // Passing pcm == nullptr parses headers and verifies >= 10 consecutive sync frames
        // inside the 64 KB buffer without decoding audio or advancing the stream offset.
        mp3dec_t probe{};
        mp3dec_init(&probe);
        size_t probe_off = in_offset;
        int attempts = 0;
        while (probe_off < in_size && attempts < 64) {
            mp3dec_frame_info_t info{};
            const int samples = mp3dec_decode_frame(
                &probe,
                in_buf + probe_off,
                static_cast<int>(in_size - probe_off),
                nullptr,
                &info);
            if (samples > 0 && info.hz > 0 && info.layer == 3) {
                sample_rate = info.hz;
                channels = info.channels;
                break;
            }
            if (info.frame_bytes <= 0) {
                probe_off += 1;
            } else {
                probe_off += static_cast<size_t>(info.frame_bytes);
            }
            ++attempts;
        }
    }
};

extern "C" {

KfMp3Decoder* kf_mp3_open(const char* file_path) {
    if (!file_path || file_path[0] == '\0') {
        return nullptr;
    }
    FILE* fp = std::fopen(file_path, "rb");
    if (!fp) {
        return nullptr;
    }

    auto* holder = new (std::nothrow) KfMp3Decoder();
    if (!holder) {
        std::fclose(fp);
        return nullptr;
    }
    holder->in_buf = new (std::nothrow) uint8_t[kInputBufferBytes];
    if (!holder->in_buf) {
        std::fclose(fp);
        delete holder;
        return nullptr;
    }

    holder->file = fp;
    mp3dec_init(&holder->dec);
    holder->skip_tags_and_probe();
    return holder;
}

int kf_mp3_read_mono(KfMp3Decoder* ctx, float* out_mono, int max_samples) {
    if (!ctx || !out_mono || max_samples <= 0) {
        return 0;
    }

    int written = 0;
    while (written < max_samples) {
        // 1. Drain any buffered mono samples from the previous decoded MP3 frame.
        if (ctx->pending_offset < ctx->pending_count) {
            const int avail = ctx->pending_count - ctx->pending_offset;
            const int take = (max_samples - written < avail) ? (max_samples - written) : avail;
            std::memcpy(
                out_mono + written,
                ctx->pending_mono + ctx->pending_offset,
                static_cast<size_t>(take) * sizeof(float));
            ctx->pending_offset += take;
            written += take;
            continue;
        }

        // 2. Keep input buffer >= 32 KB before decoding so minimp3 always sees >= 10 MP3 frames.
        ctx->refill();
        const size_t avail_bytes = ctx->available();
        if (avail_bytes == 0) {
            break;
        }

        mp3dec_frame_info_t info{};
        const int samples = mp3dec_decode_frame(
            &ctx->dec,
            ctx->in_buf + ctx->in_offset,
            static_cast<int>(avail_bytes),
            ctx->frame_pcm,
            &info);

        if (info.frame_bytes <= 0) {
            if (!ctx->eof_reached) {
                // Force compaction/refill if the buffer was not full yet.
                if (ctx->in_offset > 0) {
                    const size_t rem = ctx->available();
                    std::memmove(ctx->in_buf, ctx->in_buf + ctx->in_offset, rem);
                    ctx->in_offset = 0;
                    ctx->in_size = rem;
                }
                if (ctx->in_size < kInputBufferBytes) {
                    ctx->refill();
                    if (ctx->available() > avail_bytes) {
                        continue;
                    }
                }
                // Advance 1 byte past corrupt sync data to guarantee forward progress.
                ctx->in_offset += 1;
                continue;
            }
            break;
        }

        const size_t advance = static_cast<size_t>(info.frame_bytes);
        ctx->in_offset += (advance <= avail_bytes) ? advance : avail_bytes;

        if (samples <= 0 || info.channels <= 0) {
            continue;
        }

        if (ctx->sample_rate <= 0 && info.hz > 0) {
            ctx->sample_rate = info.hz;
        }
        ctx->channels = info.channels;

        const int clamped_samples = (samples > 1152) ? 1152 : samples;
        const int ch = info.channels;
        if (ch == 1) {
            for (int i = 0; i < clamped_samples; ++i) {
                ctx->pending_mono[i] = sanitize_sample(ctx->frame_pcm[i]);
            }
        } else if (ch == 2) {
            for (int i = 0; i < clamped_samples; ++i) {
                const float l = ctx->frame_pcm[i * 2];
                const float r = ctx->frame_pcm[i * 2 + 1];
                ctx->pending_mono[i] = sanitize_sample(0.5f * (l + r));
            }
        } else {
            const float inv = 1.0f / static_cast<float>(ch);
            for (int i = 0; i < clamped_samples; ++i) {
                float sum = 0.0f;
                const int base = i * ch;
                for (int c = 0; c < ch; ++c) {
                    sum += ctx->frame_pcm[base + c];
                }
                ctx->pending_mono[i] = sanitize_sample(sum * inv);
            }
        }
        ctx->pending_offset = 0;
        ctx->pending_count = clamped_samples;
    }

    return written;
}

int kf_mp3_get_sample_rate(const KfMp3Decoder* ctx) {
    return ctx ? ctx->sample_rate : 0;
}

void kf_mp3_close(KfMp3Decoder* ctx) {
    delete ctx;
}

}  // extern "C"
