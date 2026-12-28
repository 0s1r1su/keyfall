#include "kf_ios_audio_decode.h"

#ifdef __APPLE__
#include <AudioToolbox/AudioToolbox.h>
#include <AudioToolbox/ExtendedAudioFile.h>
#include <CoreFoundation/CoreFoundation.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <new>

struct KfIosAudioDecoder {
    ExtAudioFileRef extFile = nullptr;
    int32_t sampleRate = 44100;
    float durationSec = 0.0f;
};

extern "C" {

KfIosAudioDecoder* kf_ios_decoder_open(const char* file_path) {
    if (!file_path || file_path[0] == '\0') {
        return nullptr;
    }

    CFStringRef pathStr = CFStringCreateWithCString(kCFAllocatorDefault, file_path, kCFStringEncodingUTF8);
    if (!pathStr) {
        return nullptr;
    }
    CFURLRef fileUrl = CFURLCreateWithFileSystemPath(
        kCFAllocatorDefault,
        pathStr,
        kCFURLPOSIXPathStyle,
        false);
    CFRelease(pathStr);
    if (!fileUrl) {
        return nullptr;
    }

    ExtAudioFileRef extFile = nullptr;
    OSStatus status = ExtAudioFileOpenURL(fileUrl, &extFile);
    CFRelease(fileUrl);
    if (status != noErr || !extFile) {
        return nullptr;
    }

    AudioStreamBasicDescription fileFmt{};
    UInt32 propSize = sizeof(fileFmt);
    status = ExtAudioFileGetProperty(extFile, kExtAudioFileProperty_FileDataFormat, &propSize, &fileFmt);
    if (status != noErr || fileFmt.mSampleRate <= 0.0) {
        ExtAudioFileDispose(extFile);
        return nullptr;
    }

    const double sr = std::clamp(fileFmt.mSampleRate, 8000.0, 192000.0);

    SInt64 totalFrames = 0;
    propSize = sizeof(totalFrames);
    if (ExtAudioFileGetProperty(extFile, kExtAudioFileProperty_FileLengthFrames, &propSize, &totalFrames) != noErr) {
        totalFrames = 0;
    }

    AudioStreamBasicDescription clientFmt{};
    clientFmt.mSampleRate = sr;
    clientFmt.mFormatID = kAudioFormatLinearPCM;
    clientFmt.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    clientFmt.mBitsPerChannel = 32;
    clientFmt.mChannelsPerFrame = 1;
    clientFmt.mFramesPerPacket = 1;
    clientFmt.mBytesPerFrame = sizeof(float);
    clientFmt.mBytesPerPacket = sizeof(float);

    status = ExtAudioFileSetProperty(extFile, kExtAudioFileProperty_ClientDataFormat, sizeof(clientFmt), &clientFmt);
    if (status != noErr) {
        ExtAudioFileDispose(extFile);
        return nullptr;
    }

    auto* dec = new (std::nothrow) KfIosAudioDecoder();
    if (!dec) {
        ExtAudioFileDispose(extFile);
        return nullptr;
    }
    dec->extFile = extFile;
    dec->sampleRate = static_cast<int32_t>(std::llround(sr));
    dec->durationSec = (totalFrames > 0)
        ? static_cast<float>(static_cast<double>(totalFrames) / sr)
        : 0.0f;
    return dec;
}

int32_t kf_ios_decoder_get_sample_rate(const KfIosAudioDecoder* dec) {
    return dec ? dec->sampleRate : 0;
}

float kf_ios_decoder_get_duration_sec(const KfIosAudioDecoder* dec) {
    return dec ? dec->durationSec : 0.0f;
}

int32_t kf_ios_decoder_read_mono(KfIosAudioDecoder* dec, float* out_mono, int32_t max_samples) {
    if (!dec || !dec->extFile || !out_mono || max_samples <= 0) {
        return -1;
    }

    UInt32 numFrames = static_cast<UInt32>(max_samples);
    AudioBufferList bufferList{};
    bufferList.mNumberBuffers = 1;
    bufferList.mBuffers[0].mNumberChannels = 1;
    bufferList.mBuffers[0].mDataByteSize = numFrames * static_cast<UInt32>(sizeof(float));
    bufferList.mBuffers[0].mData = out_mono;

    const OSStatus status = ExtAudioFileRead(dec->extFile, &numFrames, &bufferList);
    if (status != noErr) {
        return -1;
    }
    for (UInt32 i = 0; i < numFrames; ++i) {
        if (!std::isfinite(out_mono[i])) {
            out_mono[i] = 0.0f;
        }
    }
    return static_cast<int32_t>(numFrames);
}

void kf_ios_decoder_close(KfIosAudioDecoder* dec) {
    if (!dec) {
        return;
    }
    if (dec->extFile) {
        ExtAudioFileDispose(dec->extFile);
        dec->extFile = nullptr;
    }
    delete dec;
}

}  // extern "C"
#else
// Non-Apple stub so header/source tooling remains safe outside macOS/iOS SDKs.
extern "C" {
KfIosAudioDecoder* kf_ios_decoder_open(const char*) { return nullptr; }
int32_t kf_ios_decoder_get_sample_rate(const KfIosAudioDecoder*) { return 0; }
float kf_ios_decoder_get_duration_sec(const KfIosAudioDecoder*) { return 0.0f; }
int32_t kf_ios_decoder_read_mono(KfIosAudioDecoder*, float*, int32_t) { return -1; }
void kf_ios_decoder_close(KfIosAudioDecoder*) {}
}
#endif
