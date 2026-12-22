package com.keyfall.app.audio

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PianoSynthRenderTest {

    @Test
    fun denseFourteenVoiceChord_producesBoundedPcmWithSoftClippedHeadroom() {
        val renderer = SynthRenderer(sampleRate = 44100)
        val chordNotes = intArrayOf(48, 52, 55, 59, 60, 64, 67, 71, 72, 76, 79, 83, 84, 88)
        for (midi in chordNotes) {
            renderer.enqueueNote(midi, velocity = 1.1)
        }

        val block = ShortArray(512)
        var maxSample = 0
        for (b in 0 until 20) {
            renderer.renderBlock(block, muted = false)
            for (s in block) {
                val iVal = s.toInt()
                assertTrue(
                    "PCM sample out of Short bounds: $iVal",
                    iVal in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt(),
                )
                val mag = abs(iVal)
                if (mag > maxSample) maxSample = mag
            }
        }

        assertTrue("Expected audible chord output, got peak=$maxSample", maxSample > 5000)
        val headroomLimit = (Short.MAX_VALUE * 0.93f).toInt()
        assertTrue(
            "Expected soft-clipped headroom <= $headroomLimit, got $maxSample",
            maxSample <= headroomLimit,
        )
    }

    @Test
    fun voiceStealing_beyondFourteenVoices_fadesSmoothlyWithoutClickDiscontinuity() {
        val renderer = SynthRenderer(sampleRate = 44100)

        // Start 14 sustained voices and let them pass the 5ms attack so they are ringing loudly
        for (i in 0 until SynthRenderer.MAX_VOICES) {
            renderer.enqueueStartSustained(48 + i)
        }

        val block = ShortArray(512)
        var prevSample = 0
        for (b in 0 until 10) {
            renderer.renderBlock(block, muted = false)
            prevSample = block.last().toInt()
        }

        // Trigger 6 additional notes to force click-free voice stealing on 6 active slots
        for (j in 0 until 6) {
            renderer.enqueueNote(60 + j, velocity = 1.0)
        }

        var maxStepDelta = 0
        for (b in 0 until 12) {
            renderer.renderBlock(block, muted = false)
            for (s in block) {
                val cur = s.toInt()
                val delta = abs(cur - prevSample)
                if (delta > maxStepDelta) maxStepDelta = delta
                prevSample = cur
            }
        }

        assertTrue(
            "Expected smooth voice stealing without click discontinuity (maxStepDelta=$maxStepDelta)",
            maxStepDelta < 5000,
        )
    }

    @Test
    fun mutedRender_producesSilenceAndDrainsCommands() {
        val renderer = SynthRenderer(sampleRate = 44100)
        renderer.enqueueNote(60, velocity = 1.0)
        renderer.enqueueNote(64, velocity = 1.0)

        val block = ShortArray(512) { 123 }
        renderer.renderBlock(block, muted = true)
        assertTrue("Muted block must be all zeros", block.all { it == 0.toShort() })

        // Unmuting afterwards must not replay stale pre-mute notes
        renderer.renderBlock(block, muted = false)
        assertTrue("Drained pre-mute notes should not replay after unmuting", block.all { it == 0.toShort() })
    }

    @Test
    fun overCapacitySimultaneousNotes_saturatingPrimaryAndStealTails_remainsBounded() {
        val renderer = SynthRenderer(sampleRate = 44100)

        // Saturate all 14 primary slots with sustained voices and let them pass the 5 ms attack
        for (i in 0 until SynthRenderer.MAX_VOICES) {
            renderer.enqueueStartSustained(48 + i)
        }
        val block = ShortArray(512)
        for (b in 0 until 5) {
            renderer.renderBlock(block, muted = false)
        }

        // Trigger 10 more notes simultaneously (>18 total active/steal slots -> saturates all 4 steal-tail slots too)
        for (i in 0 until 10) {
            renderer.enqueueNote(62 + i, velocity = 1.1)
        }
        // Also test a 24-note burst (> TOTAL_SLOTS = 18) drained in a single renderBlock
        for (i in 0 until SynthRenderer.TOTAL_SLOTS + 6) {
            renderer.enqueueNote(40 + (i % 36), velocity = 1.1)
        }

        var maxSample = 0
        val headroomLimit = (Short.MAX_VALUE * 0.93f).toInt()
        for (b in 0 until 20) {
            renderer.renderBlock(block, muted = false)
            for (s in block) {
                val iVal = s.toInt()
                assertTrue(
                    "PCM sample out of Short bounds: $iVal",
                    iVal in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt(),
                )
                val mag = abs(iVal)
                if (mag > maxSample) maxSample = mag
            }
        }

        assertTrue("Expected audible PCM output during saturation, got peak=$maxSample", maxSample > 1000)
        assertTrue("Expected soft-clipped headroom <= $headroomLimit, got $maxSample", maxSample <= headroomLimit)
    }

    @Test
    fun clearWhileSustainedVoicesActive_producesImmediateSilence() {
        val renderer = SynthRenderer(sampleRate = 44100)
        for (i in 0 until 6) {
            renderer.enqueueStartSustained(60 + i * 2)
        }

        val activeBlock = ShortArray(512)
        var peakBeforeClear = 0
        for (b in 0 until 5) {
            renderer.renderBlock(activeBlock, muted = false)
            for (s in activeBlock) {
                val mag = abs(s.toInt())
                if (mag > peakBeforeClear) peakBeforeClear = mag
            }
        }
        assertTrue("Expected sustained voices to be audible before clear(), peak=$peakBeforeClear", peakBeforeClear > 1000)

        renderer.clear()

        val clearedBlock = ShortArray(512) { 123 }
        renderer.renderBlock(clearedBlock, muted = false)
        assertTrue("Expected immediate silence after clear()", clearedBlock.all { it == 0.toShort() })

        val followUpBlock = ShortArray(512) { 123 }
        renderer.renderBlock(followUpBlock, muted = false)
        assertTrue("Expected continued silence after clear()", followUpBlock.all { it == 0.toShort() })
    }

    @Test
    fun extremeMidiNotes_produceBoundedFinitePcm() {
        val lowFreq = SynthRenderer.midiToFreq(-100)
        val highFreq = SynthRenderer.midiToFreq(200)
        assertTrue("Expected finite non-negative frequency for MIDI -100, got $lowFreq", lowFreq.isFinite() && lowFreq >= 0f)
        assertTrue("Expected finite non-negative frequency for MIDI 200, got $highFreq", highFreq.isFinite() && highFreq >= 0f)

        val renderer = SynthRenderer(sampleRate = 44100)
        renderer.enqueueNote(-100, velocity = 1.1)
        renderer.enqueueNote(200, velocity = 1.1)
        renderer.enqueueStartSustained(-100)
        renderer.enqueueStartSustained(200)

        val block = ShortArray(512)
        for (b in 0 until 12) {
            renderer.renderBlock(block, muted = false)
            for (s in block) {
                val iVal = s.toInt()
                assertTrue(
                    "PCM sample out of Short bounds for extreme MIDI notes: $iVal",
                    iVal in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt(),
                )
            }
        }
    }
}
