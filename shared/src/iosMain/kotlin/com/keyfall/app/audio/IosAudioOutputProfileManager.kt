@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.keyfall.app.audio

import com.keyfall.app.util.AppLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortAirPlay
import platform.AVFAudio.AVAudioSessionPortBluetoothA2DP
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBluetoothLE
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionPortHeadphones
import platform.AVFAudio.AVAudioSessionPortLineOut
import platform.AVFAudio.AVAudioSessionPortUSBAudio
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.currentRoute
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.darwin.NSObjectProtocol

/**
 * Tracks the active iOS audio output route via `AVAudioSession.currentRoute.outputs`
 * and `AVAudioSessionRouteChangeNotification`.
 */
class IosAudioOutputProfileManager {
    private companion object {
        const val TAG = "KeyfallAudio"
    }

    private val _activeProfile = MutableStateFlow(AudioOutputProfile.SPEAKER)
    val activeProfile: StateFlow<AudioOutputProfile> = _activeProfile.asStateFlow()

    private var routeObserver: NSObjectProtocol? = null

    fun register() {
        if (routeObserver != null) {
            refreshActiveProfile()
            return
        }
        routeObserver = NSNotificationCenter.defaultCenter.addObserverForName(
            name = AVAudioSessionRouteChangeNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { _ ->
            refreshActiveProfile()
        }
        refreshActiveProfile()
    }

    fun unregister() {
        routeObserver?.let { token ->
            NSNotificationCenter.defaultCenter.removeObserver(token)
        }
        routeObserver = null
    }

    fun refreshActiveProfile() {
        val next = try {
            val outputs = AVAudioSession.sharedInstance().currentRoute.outputs
            var hasBle = false
            var hasA2dp = false
            var resolved: AudioOutputProfile? = null
            for (raw in outputs) {
                val port = raw as? AVAudioSessionPortDescription ?: continue
                when (port.portType) {
                    AVAudioSessionPortHeadphones,
                    AVAudioSessionPortUSBAudio,
                    AVAudioSessionPortLineOut,
                    -> {
                        resolved = AudioOutputProfile.WIRED_USB
                        break
                    }
                    AVAudioSessionPortBluetoothLE -> hasBle = true
                    AVAudioSessionPortBluetoothA2DP,
                    AVAudioSessionPortBluetoothHFP,
                    AVAudioSessionPortAirPlay,
                    -> hasA2dp = true
                }
            }
            resolved ?: when {
                hasBle -> AudioOutputProfile.BLUETOOTH_LE_AUDIO
                hasA2dp -> AudioOutputProfile.BLUETOOTH_A2DP
                else -> AudioOutputProfile.SPEAKER
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to query AVAudioSession route", e)
            AudioOutputProfile.SPEAKER
        }

        if (_activeProfile.value != next) {
            AppLog.d(TAG, "Audio output profile changed: ${next.name} (defaultOffsetMs=${next.defaultOffsetMs})")
            _activeProfile.value = next
        }
    }
}
