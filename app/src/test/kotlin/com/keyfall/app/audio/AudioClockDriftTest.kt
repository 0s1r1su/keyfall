package com.keyfall.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class AudioClockDriftTest {

    @Test
    fun smallDrift_appliesBoundedSlewAndDoesNotHardSnap() {
        val currentSmooth = 10.0f
        val dt = 0.016f
        val speed = 1.0f
        val predicted = currentSmooth + dt * speed // 10.016f
        val actualPosSec = predicted + 0.1f // 0.1s positive drift

        val next = computeNextSmoothAudioTimeSec(
            currentSmoothSec = currentSmooth,
            dt = dt,
            appliedSpeed = speed,
            actualPosSec = actualPosSec,
        )

        val deltaFromPredicted = next - predicted
        assertTrue("Expected bounded positive slew <= 0.015s, got $deltaFromPredicted", deltaFromPredicted in 0.0149f..0.0151f)
        assertTrue("0.1s drift must not hard-snap immediately", next < actualPosSec)
        assertEquals(predicted + 0.015f, next, 1e-5f)
    }

    @Test
    fun moderateNegativeDrift_appliesBoundedNegativeSlew() {
        val currentSmooth = 10.0f
        val dt = 0.016f
        val speed = 1.0f
        val predicted = currentSmooth + dt * speed
        val actualPosSec = predicted - 0.05f // -0.05s drift -> -0.009s slew

        val next = computeNextSmoothAudioTimeSec(
            currentSmoothSec = currentSmooth,
            dt = dt,
            appliedSpeed = speed,
            actualPosSec = actualPosSec,
        )

        assertEquals(predicted - 0.009f, next, 1e-5f)
        assertTrue(abs(next - predicted) <= 0.015f + 1e-6f)
    }

    @Test
    fun largeDrift_exceedingHardSnapThreshold_snapsDirectlyToActualPosition() {
        val currentSmooth = 10.0f
        val dt = 0.016f
        val speed = 1.0f
        val predicted = currentSmooth + dt * speed
        val actualPosSec = predicted + 3.0f // 3.0s > 1.2s threshold

        val next = computeNextSmoothAudioTimeSec(
            currentSmoothSec = currentSmooth,
            dt = dt,
            appliedSpeed = speed,
            actualPosSec = actualPosSec,
        )

        assertEquals(actualPosSec, next, 1e-5f)
    }

    @Test
    fun largeNegativeDrift_snapsDirectlyToActualPosition() {
        val actualPosSec = 4.25f
        val next = computeNextSmoothAudioTimeSec(
            currentSmoothSec = 10.0f,
            dt = 0.016f,
            appliedSpeed = 1.2f,
            actualPosSec = actualPosSec,
        )

        assertEquals(actualPosSec, next, 1e-5f)
    }

    @Test
    fun nullOrNegativeActualPosition_advancesOnlyByDtAndAppliedSpeed() {
        val nextNull = computeNextSmoothAudioTimeSec(
            currentSmoothSec = 5.0f,
            dt = 0.020f,
            appliedSpeed = 1.25f,
            actualPosSec = null,
        )
        assertEquals(5.025f, nextNull, 1e-5f)

        val nextNegative = computeNextSmoothAudioTimeSec(
            currentSmoothSec = 5.0f,
            dt = 0.020f,
            appliedSpeed = 1.25f,
            actualPosSec = -1.0f,
        )
        assertEquals(5.025f, nextNegative, 1e-5f)
    }
}
