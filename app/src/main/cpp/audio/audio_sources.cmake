# Keyfall v2.0 — Native Oboe Low-Latency Audio source list
# Include from app/src/main/cpp/CMakeLists.txt:
#   find_package(oboe REQUIRED CONFIG)
#   include(${CMAKE_CURRENT_SOURCE_DIR}/audio/audio_sources.cmake)
#   add_library(keyfall_audio SHARED ${KEYFALL_AUDIO_SOURCES})
#   target_include_directories(keyfall_audio PRIVATE ${KEYFALL_AUDIO_INCLUDE_DIRS})
#   target_link_libraries(keyfall_audio PRIVATE oboe::oboe log)
#   target_link_options(keyfall_audio PRIVATE "-Wl,-z,max-page-size=16384")

set(KEYFALL_AUDIO_SOURCES
    "${CMAKE_CURRENT_LIST_DIR}/oboe_synth_engine.cpp"
)

set(KEYFALL_AUDIO_INCLUDE_DIRS
    "${CMAKE_CURRENT_LIST_DIR}"
)
