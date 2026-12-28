package com.keyfall.app.ui

import com.keyfall.app.game.HapticCue
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UINotificationFeedbackGenerator
import platform.UIKit.UINotificationFeedbackType

/**
 * Low-latency CoreHaptics/UIKit feedback driver mirroring Android's `VibrationEffect` cues.
 */
class IosHaptics {
    private val light = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
    private val medium = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleMedium)
    private val heavy = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleHeavy)
    private val notification = UINotificationFeedbackGenerator()

    fun prepare() {
        light.prepare()
        medium.prepare()
        heavy.prepare()
        notification.prepare()
    }

    fun play(cue: HapticCue) {
        when (cue) {
            HapticCue.LIGHT_TAP -> light.impactOccurredWithIntensity(0.65)
            HapticCue.HOLD_PULSE -> light.impactOccurredWithIntensity(0.45)
            HapticCue.PERFECT -> medium.impactOccurredWithIntensity(0.85)
            HapticCue.MILESTONE_DOUBLE -> notification.notificationOccurred(
                UINotificationFeedbackType.UINotificationFeedbackTypeSuccess,
            )
            HapticCue.ERROR -> notification.notificationOccurred(
                UINotificationFeedbackType.UINotificationFeedbackTypeError,
            )
        }
    }
}
