package com.keyfall.app.audio

/**
 * Active audio output route classification with sensible default latency offsets (ms).
 */
enum class AudioOutputProfile(val label: String, val defaultOffsetMs: Int) {
    SPEAKER("Динамик", 0),
    WIRED_USB("Провод / USB", 0),
    BLUETOOTH_LE_AUDIO("BT LE Audio", 30),
    BLUETOOTH_A2DP("Bluetooth A2DP", 120),
}
