#include <jni.h>

#include <cmath>
#include <cstdint>
#include <new>
#include <vector>

#include "mir_dsp_engine.h"
#include "pffft/pffft.h"

namespace {

constexpr int kOutputTrackCount = 14;
constexpr int kPushChunkFloats = 1024;

inline bool setFloatArrayTrack(
    JNIEnv* env,
    jobjectArray outArray,
    jsize index,
    const std::vector<float>& data) noexcept {
    const jsize len = static_cast<jsize>(data.size());
    jfloatArray arr = env->NewFloatArray(len);
    if (!arr) {
        return false;
    }
    if (len > 0) {
        env->SetFloatArrayRegion(arr, 0, len, data.data());
    }
    env->SetObjectArrayElement(outArray, index, arr);
    env->DeleteLocalRef(arr);
    return !env->ExceptionCheck();
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeCreateDspSession(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jint inputSampleRate,
    jboolean emitBeatThisMel) {
    if (inputSampleRate <= 0) {
        return 0;
    }
    auto* engine = new (std::nothrow) keyfall::mir::MirDspEngine(
        static_cast<int>(inputSampleRate),
        emitBeatThisMel == JNI_TRUE);
    if (!engine || !engine->isValid()) {
        delete engine;
        return 0;
    }
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativePushPcm(
    JNIEnv* env,
    jclass /* clazz */,
    jlong handle,
    jfloatArray pcm,
    jint offset,
    jint count) {
    if (handle == 0 || !pcm || offset < 0 || count < 0) {
        return -1;
    }
    if (count == 0) {
        return 0;
    }
    const jsize arrLen = env->GetArrayLength(pcm);
    if (offset > arrLen - count) {
        return -1;
    }

    auto* engine = reinterpret_cast<keyfall::mir::MirDspEngine*>(handle);
    float chunk[kPushChunkFloats];
    jint remaining = count;
    jint pos = offset;
    int totalFrames = 0;

    while (remaining > 0) {
        const jint n = (remaining < kPushChunkFloats) ? remaining : kPushChunkFloats;
        env->GetFloatArrayRegion(pcm, pos, n, chunk);
        if (env->ExceptionCheck()) {
            return -1;
        }
        const int frames = engine->pushPcm(chunk, static_cast<int>(n));
        if (frames < 0) {
            return -1;
        }
        totalFrames += frames;
        pos += n;
        remaining -= n;
    }
    return static_cast<jint>(totalFrames);
}

JNIEXPORT jobjectArray JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeFinishDspSession(
    JNIEnv* env,
    jclass /* clazz */,
    jlong handle) {
    if (handle == 0) {
        return nullptr;
    }
    auto* engine = reinterpret_cast<keyfall::mir::MirDspEngine*>(handle);
    const keyfall::mir::MirDspResult* res = engine->finish();
    if (!res) {
        return nullptr;
    }

    jclass floatArrayClass = env->FindClass("[F");
    if (!floatArrayClass) {
        return nullptr;
    }
    jobjectArray out = env->NewObjectArray(kOutputTrackCount, floatArrayClass, nullptr);
    env->DeleteLocalRef(floatArrayClass);
    if (!out) {
        return nullptr;
    }

    const std::vector<float>* tracks[kOutputTrackCount] = {
        &res->onsetKick,
        &res->onsetSnare,
        &res->onsetHat,
        &res->onsetMelody,
        &res->harmonicEnergy,
        &res->percussiveEnergy,
        &res->spectralFlatness,
        &res->pitchMidi,
        &res->pitchConfidence,
        &res->visBass,
        &res->visMid,
        &res->visHigh,
        &res->chroma12,
        &res->beatThisMel128,
    };

    for (int i = 0; i < kOutputTrackCount; ++i) {
        if (!setFloatArrayTrack(env, out, static_cast<jsize>(i), *tracks[i])) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeDestroyDspSession(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jlong handle) {
    if (handle == 0) {
        return;
    }
    auto* engine = reinterpret_cast<keyfall::mir::MirDspEngine*>(handle);
    delete engine;
}

JNIEXPORT jlong JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeOpenMp3Decoder(
    JNIEnv* env,
    jclass /* clazz */,
    jstring filePath) {
    if (!filePath) {
        return 0;
    }
    const char* pathUtf = env->GetStringUTFChars(filePath, nullptr);
    if (!pathUtf) {
        return 0;
    }
    KfMp3Decoder* dec = kf_mp3_open(pathUtf);
    env->ReleaseStringUTFChars(filePath, pathUtf);
    return reinterpret_cast<jlong>(dec);
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeReadMp3Samples(
    JNIEnv* env,
    jclass /* clazz */,
    jlong handle,
    jfloatArray outMono,
    jint maxSamples) {
    if (handle == 0 || !outMono || maxSamples <= 0) {
        return 0;
    }
    const jsize arrLen = env->GetArrayLength(outMono);
    const jint capped = (maxSamples < arrLen) ? maxSamples : arrLen;
    if (capped <= 0) {
        return 0;
    }

    auto* dec = reinterpret_cast<KfMp3Decoder*>(handle);
    float chunk[kPushChunkFloats];
    jint totalRead = 0;

    while (totalRead < capped) {
        const jint ask = ((capped - totalRead) < kPushChunkFloats)
            ? (capped - totalRead)
            : kPushChunkFloats;
        const int got = kf_mp3_read_mono(dec, chunk, static_cast<int>(ask));
        if (got <= 0) {
            break;
        }
        env->SetFloatArrayRegion(outMono, totalRead, static_cast<jsize>(got), chunk);
        if (env->ExceptionCheck()) {
            return totalRead;
        }
        totalRead += static_cast<jint>(got);
        if (got < ask) {
            break;
        }
    }
    return totalRead;
}

JNIEXPORT jint JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeGetMp3SampleRate(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jlong handle) {
    if (handle == 0) {
        return 0;
    }
    const auto* dec = reinterpret_cast<const KfMp3Decoder*>(handle);
    return static_cast<jint>(kf_mp3_get_sample_rate(dec));
}

JNIEXPORT void JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeCloseMp3Decoder(
    JNIEnv* /* env */,
    jclass /* clazz */,
    jlong handle) {
    if (handle == 0) {
        return;
    }
    auto* dec = reinterpret_cast<KfMp3Decoder*>(handle);
    kf_mp3_close(dec);
}

JNIEXPORT jfloatArray JNICALL
Java_com_keyfall_app_mir_NativeDspBridge_nativeTestPffftRealSpectrum(
    JNIEnv* env,
    jclass /* clazz */,
    jfloatArray input) {
    if (!input) {
        return env->NewFloatArray(0);
    }
    const jsize n = env->GetArrayLength(input);
    if (n <= 0 || !pffft_is_valid_size(static_cast<int>(n), PFFFT_REAL)) {
        return env->NewFloatArray(0);
    }

    PFFFT_Setup* setup = pffft_new_setup(static_cast<int>(n), PFFFT_REAL);
    float* buf = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(n) * sizeof(float)));
    float* work = static_cast<float*>(pffft_aligned_malloc(static_cast<size_t>(n) * sizeof(float)));
    if (!setup || !buf || !work) {
        if (setup) pffft_destroy_setup(setup);
        if (buf) pffft_aligned_free(buf);
        if (work) pffft_aligned_free(work);
        return env->NewFloatArray(0);
    }

    env->GetFloatArrayRegion(input, 0, n, buf);
    if (env->ExceptionCheck()) {
        pffft_destroy_setup(setup);
        pffft_aligned_free(buf);
        pffft_aligned_free(work);
        return nullptr;
    }

    pffft_transform_ordered(setup, buf, buf, work, PFFFT_FORWARD);

    const jsize nBins = n / 2 + 1;
    std::vector<float> mag(static_cast<size_t>(nBins));
    mag[0] = std::fabs(buf[0]);
    mag[static_cast<size_t>(nBins - 1)] = std::fabs(buf[1]);
    for (jsize k = 1; k < nBins - 1; ++k) {
        const float re = buf[2 * k];
        const float im = buf[2 * k + 1];
        mag[static_cast<size_t>(k)] = std::sqrt(re * re + im * im);
    }

    pffft_destroy_setup(setup);
    pffft_aligned_free(buf);
    pffft_aligned_free(work);

    jfloatArray out = env->NewFloatArray(nBins);
    if (out) {
        env->SetFloatArrayRegion(out, 0, nBins, mag.data());
    }
    return out;
}

}  // extern "C"
