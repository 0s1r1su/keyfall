package com.keyfall.app.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.keyfall.app.util.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Active audio output route classification with sensible default latency offsets (ms).
 */
enum class AudioOutputProfile(val label: String, val defaultOffsetMs: Int) {
    SPEAKER("Динамик", 0),
    WIRED_USB("Провод / USB", 0),
    BLUETOOTH_LE_AUDIO("BT LE Audio", 30),
    BLUETOOTH_A2DP("Bluetooth A2DP", 120),
}

/**
 * Tracks the active Android audio output route via [AudioManager.registerAudioDeviceCallback]
 * using priority: wired/USB > BLE Audio > Bluetooth A2DP > speaker.
 */
class AudioOutputProfileManager(context: Context) {

    companion object {
        private const val TAG = "KeyfallAudio"

        internal fun resolveProfileFromDeviceTypes(deviceTypes: IntArray): AudioOutputProfile {
            var hasBleAudio = false
            var hasBluetoothA2dp = false

            for (type in deviceTypes) {
                when (type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_USB_ACCESSORY,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_LINE_ANALOG -> {
                        return AudioOutputProfile.WIRED_USB
                    }
                    else -> {
                        if (isBleAudioDeviceType(type)) {
                            hasBleAudio = true
                        } else if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                            hasBluetoothA2dp = true
                        }
                    }
                }
            }

            return when {
                hasBleAudio -> AudioOutputProfile.BLUETOOTH_LE_AUDIO
                hasBluetoothA2dp -> AudioOutputProfile.BLUETOOTH_A2DP
                else -> AudioOutputProfile.SPEAKER
            }
        }

        private fun isBleAudioDeviceType(type: Int): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                ) {
                    return true
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (type == AudioDeviceInfo.TYPE_BLE_BROADCAST) {
                    return true
                }
            }
            return false
        }
    }

    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val _activeProfile = MutableStateFlow(AudioOutputProfile.SPEAKER)
    val activeProfile: StateFlow<AudioOutputProfile> = _activeProfile.asStateFlow()

    @Volatile
    private var registered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshActiveProfile()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshActiveProfile()
        }
    }

    fun register() {
        synchronized(lock) {
            val manager = audioManager ?: return
            if (registered) {
                refreshActiveProfile()
                return
            }
            try {
                manager.registerAudioDeviceCallback(deviceCallback, mainHandler)
                registered = true
                refreshActiveProfile()
            } catch (e: RuntimeException) {
                AppLog.w(TAG, "Failed to register AudioDeviceCallback", e)
            }
        }
    }

    fun unregister() {
        synchronized(lock) {
            if (!registered) return
            registered = false
            val manager = audioManager ?: return
            try {
                manager.unregisterAudioDeviceCallback(deviceCallback)
            } catch (e: RuntimeException) {
                AppLog.w(TAG, "Failed to unregister AudioDeviceCallback", e)
            }
        }
    }

    private fun refreshActiveProfile() {
        val manager = audioManager ?: return
        val next = try {
            val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            val types = IntArray(outputs.size)
            var count = 0
            for (device in outputs) {
                if (device.isSink) {
                    types[count++] = device.type
                }
            }
            if (count == types.size) {
                resolveProfileFromDeviceTypes(types)
            } else {
                resolveProfileFromDeviceTypes(types.copyOf(count))
            }
        } catch (e: RuntimeException) {
            AppLog.w(TAG, "Failed to query audio output devices", e)
            AudioOutputProfile.SPEAKER
        }
        if (_activeProfile.value != next) {
            AppLog.d(TAG, "Audio output profile changed: ${next.name} (defaultOffsetMs=${next.defaultOffsetMs})")
            _activeProfile.value = next
        }
    }
}
