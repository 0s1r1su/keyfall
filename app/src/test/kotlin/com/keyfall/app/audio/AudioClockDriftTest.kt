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
    fun largeNegativeDrift_neverRollsTimeBackward() {
        val currentSmooth = 10.0f
        val dt = 0.016f
        val actualPosSec = 4.25f // 5.75s backward jump (e.g. VBR MP3 frame estimation glitch)
        val next = computeNextSmoothAudioTimeSec(
            currentSmoothSec = currentSmooth,
            dt = dt,
            appliedSpeed = 1.0f,
            actualPosSec = actualPosSec,
        )

        assertTrue("Time must never roll backward below $currentSmooth, got $next", next >= currentSmooth)
        assertEquals(currentSmooth + dt, next, 1e-5f)
    }

    @Test
    fun moderateNegativeDriftAtHighRefreshRate_clampsAtCurrentSmoothAndNeverRollsBack() {
        val currentSmooth = 10.0f
        val dt = 0.008f // 120 Hz frame
        val actualPosSec = 9.40f // -0.608s negative drift -> -0.015s correction > dt
        val next = computeNextSmoothAudioTimeSec(
            currentSmoothSec = currentSmooth,
            dt = dt,
            appliedSpeed = 1.0f,
            actualPosSec = actualPosSec,
        )

        assertTrue("Even when negative PLL correction exceeds dt at 120Hz, time must never decrease", next >= currentSmooth)
        assertEquals(currentSmooth, next, 1e-6f)
    }

    @Test
    fun vbrMp3ChaoticPositionJumps_maintainStrictMonotonicityWithZeroRollbacks() {
        var smoothSec = 0f
        val dt = 1f / 60f
        var actualSec = 0f

        for (frame in 0 until 6000) { // 100 seconds of simulated VBR MP3 playback
            actualSec += dt
            val reportedPos = when {
                frame % 120 == 45 -> actualSec - 2.4f   // large VBR MP3 backward seek spike
                frame % 40 == 12 -> actualSec - 0.18f   // moderate backward VBR jitter
                frame % 55 == 20 -> actualSec + 0.09f   // moderate forward VBR jitter
                frame in 1500..1530 -> 24.0f            // temporary MediaPlayer stall
                else -> actualSec
            }

            val next = computeNextSmoothAudioTimeSec(
                currentSmoothSec = smoothSec,
                dt = dt,
                appliedSpeed = 1.0f,
                actualPosSec = reportedPos,
            )
            assertTrue(
                "Frame $frame rolled backward: $next < $smoothSec (reportedPos=$reportedPos)",
                next >= smoothSec,
            )
            smoothSec = next
        }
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
