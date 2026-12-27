cmake_minimum_required(VERSION 3.22.1)
project(keyfall_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)

# 16 KB page alignment for Android 15+ (required for arm64-v8a & flexible page sizes)
set(KEYFALL_PAGE_ALIGN_FLAGS "-Wl,-z,max-page-size=16384")

# ----------------------------------------------------------------------------
# libkeyfall_dsp.so : PFFFT Dual-STFT + Mel + HPSS + SuperFlux + minimp3 MP3
# ----------------------------------------------------------------------------
set(PFFFT_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/pffft")
set(MINIMP3_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/minimp3")

add_library(keyfall_dsp SHARED
    "${CMAKE_CURRENT_SOURCE_DIR}/dsp/mir_dsp_engine.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/dsp/mp3_minimp3_decoder.cpp"
    "${CMAKE_CURRENT_SOURCE_DIR}/dsp/dsp_jni.cpp"
    "${PFFFT_DIR}/src/pffft.c"
    "${PFFFT_DIR}/src/pffft_common.c"
)

target_include_directories(keyfall_dsp PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/dsp"
    "${PFFFT_DIR}/include"
    "${PFFFT_DIR}/include/pffft"
    "${PFFFT_DIR}/src"
    "${MINIMP3_DIR}"
)

target_compile_definitions(keyfall_dsp PRIVATE
    _FILE_OFFSET_BITS=64
    PFFFT_ENABLE_FLOAT
    PFFFT_COMMON_NO_DOUBLE
)

target_compile_options(keyfall_dsp PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-O3>
    $<$<COMPILE_LANGUAGE:C>:-O3>
)

find_library(log-lib log)
find_library(m-lib m)

target_link_libraries(keyfall_dsp PRIVATE
    ${log-lib}
    ${m-lib}
)

target_link_options(keyfall_dsp PRIVATE ${KEYFALL_PAGE_ALIGN_FLAGS})

# ----------------------------------------------------------------------------
# libkeyfall_audio.so : Google Oboe Low-Latency Wavetable Piano Synth
# ----------------------------------------------------------------------------
find_package(oboe REQUIRED CONFIG)
include("${CMAKE_CURRENT_SOURCE_DIR}/audio/audio_sources.cmake")

add_library(keyfall_audio SHARED ${KEYFALL_AUDIO_SOURCES})

target_include_directories(keyfall_audio PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/include"
    ${KEYFALL_AUDIO_INCLUDE_DIRS}
)

target_compile_options(keyfall_audio PRIVATE
    $<$<COMPILE_LANGUAGE:CXX>:-O3>
)

target_link_libraries(keyfall_audio PRIVATE
    oboe::oboe
    ${log-lib}
)

target_link_options(keyfall_audio PRIVATE ${KEYFALL_PAGE_ALIGN_FLAGS})
