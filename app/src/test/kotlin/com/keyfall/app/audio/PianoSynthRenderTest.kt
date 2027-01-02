package com.keyfall.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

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

    @Test
    fun allFourTimbres_renderBoundedFiniteDistinctAudioAndSafeErrorChord() {
        val headroomLimit = (Short.MAX_VALUE * 0.93f).toInt()
        val expectedLabels = mapOf(
            SynthTimbre.GRAND_PIANO to "Рояль",
            SynthTimbre.RHODES_EP to "Rhodes EP",
            SynthTimbre.MUSIC_BOX to "Шкатулка",
            SynthTimbre.NEON_SYNTH to "Неон-синт",
        )
        assertEquals(4, SynthTimbre.entries.size)
        for ((timbre, label) in expectedLabels) {
            assertEquals(label, timbre.label)
        }

        val signatures = mutableMapOf<SynthTimbre, FloatArray>()
        for (timbre in SynthTimbre.entries) {
            // Verify Android SynthRenderer
            val renderer = SynthRenderer(sampleRate = 44100).apply { this.timbre = timbre }
            renderer.enqueueNote(60, velocity = 1.0)
            renderer.enqueueNote(64, velocity = 0.9)
            renderer.enqueueNote(67, velocity = 0.85)
            val pcmBlock = ShortArray(512)
            var peak = 0
            var energy = 0.0
            for (b in 0 until 16) {
                renderer.renderBlock(pcmBlock, muted = false)
                for (s in pcmBlock) {
                    val v = s.toInt()
                    assertTrue("$timbre PCM out of bounds: $v", v in Short.MIN_VALUE.toInt()..Short.MAX_VALUE.toInt())
                    val mag = abs(v)
                    if (mag > peak) peak = mag
                    val norm = v / 32768.0
                    energy += norm * norm
                }
            }
            assertTrue("$timbre expected audible SynthRenderer output, peak=$peak", peak > 3000)
            assertTrue("$timbre exceeded headroom <= $headroomLimit, peak=$peak", peak <= headroomLimit)

            // Verify multiplatform CommonWavetableSynthEngine
            val common = CommonWavetableSynthEngine(sampleRate = 48000).apply { this.timbre = timbre }
            common.enqueueNote(60, velocity = 1.0)
            val fBlock = FloatArray(512)
            var maxF = 0f
            val firstWindow = FloatArray(2048)
            var captured = 0
            for (b in 0 until 16) {
                common.renderBlockFloats(fBlock, muted = false)
                for (f in fBlock) {
                    assertTrue("$timbre produced NaN/Inf sample: $f", f.isFinite())
                    val mag = abs(f)
                    assertTrue("$timbre clipped sample: $f", mag <= 0.93f)
                    if (mag > maxF) maxF = mag
                    if (captured < firstWindow.size) firstWindow[captured++] = f
                }
            }
            assertTrue("$timbre expected audible CommonWavetableSynthEngine output, maxF=$maxF, rms=${sqrt(energy / (16 * 512))}", maxF > 0.08f)
            signatures[timbre] = firstWindow
        }

        // All 4 timbres must produce measurably distinct waveforms
        val list = SynthTimbre.entries
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                val a = signatures.getValue(list[i])
                val b = signatures.getValue(list[j])
                var diffSum = 0.0
                for (k in a.indices) diffSum += abs(a[k] - b[k])
                val meanDiff = diffSum / a.size
                assertTrue(
                    "Timbres ${list[i]} and ${list[j]} waveforms are too similar (meanDiff=$meanDiff)",
                    meanDiff > 0.005,
                )
            }
        }

        // Error chord must stay well below clipping at reduced gain 0.18f
        val errRenderer = SynthRenderer(sampleRate = 44100)
        errRenderer.enqueueErrorSound()
        val errBlock = ShortArray(512)
        var errPeak = 0
        for (b in 0 until 10) {
            errRenderer.renderBlock(errBlock, muted = false)
            for (s in errBlock) {
                val mag = abs(s.toInt())
                if (mag > errPeak) errPeak = mag
            }
        }
        assertTrue("Error chord must be audible, peak=$errPeak", errPeak > 2000)
        assertTrue("Error chord must remain unclipped with headroom (peak=$errPeak)", errPeak < (Short.MAX_VALUE * 0.70f).toInt())

        val errCommon = CommonWavetableSynthEngine(sampleRate = 48000)
        errCommon.enqueueErrorSound()
        val errFBlock = FloatArray(512)
        var errPeakF = 0f
        for (b in 0 until 10) {
            errCommon.renderBlockFloats(errFBlock, muted = false)
            for (f in errFBlock) {
                assertTrue("Error chord sample must be finite: $f", f.isFinite())
                val mag = abs(f)
                if (mag > errPeakF) errPeakF = mag
            }
        }
        assertTrue("Common error chord must be audible, peak=$errPeakF", errPeakF > 0.08f)
        assertTrue("Common error chord must remain unclipped (peak=$errPeakF)", errPeakF < 0.70f)
    }

    @Test
    fun frequencyDependentDecay_bassSingsLongerThanTreble() {
        val bass = CommonWavetableSynthEngine(sampleRate = 48000)
        val treble = CommonWavetableSynthEngine(sampleRate = 48000)
        bass.enqueueNote(36, velocity = 1.0)   // C2
        treble.enqueueNote(88, velocity = 1.0) // E6

        val buf = FloatArray(512)
        // Skip first ~80 ms attack/transient
        for (b in 0 until 8) {
            bass.renderBlockFloats(buf, muted = false)
            treble.renderBlockFloats(buf, muted = false)
        }
        fun measureRms(engine: CommonWavetableSynthEngine, blocks: Int): Double {
            var sumSq = 0.0
            var count = 0
            for (b in 0 until blocks) {
                engine.renderBlockFloats(buf, muted = false)
                for (f in buf) {
                    sumSq += f * f
                    count++
                }
            }
            return sqrt(sumSq / count)
        }
        val bassEarly = measureRms(bass, 6)
        val trebleEarly = measureRms(treble, 6)
        for (b in 0 until 32) {
            bass.renderBlockFloats(buf, muted = false)
            treble.renderBlockFloats(buf, muted = false)
        }
        val bassLate = measureRms(bass, 6)
        val trebleLate = measureRms(treble, 6)

        val bassRatio = bassLate / bassEarly.coerceAtLeast(1e-6)
        val trebleRatio = trebleLate / trebleEarly.coerceAtLeast(1e-6)
        assertTrue(
            "Expected bass to sustain longer than treble (bassRatio=$bassRatio, trebleRatio=$trebleRatio)",
            bassRatio > trebleRatio * 1.4,
        )
    }

    @Test
    fun pollSpectrum_computesOffRenderPathCachesShortHopsAndClearsWhenMuted() {
        val renderer = SynthRenderer(sampleRate = 44100)
        val bands = FloatArray(3)
        val cachedBands = FloatArray(3)

        // Initial silence -> zeros
        renderer.pollSpectrum(bands)
        assertEquals(0f, bands[0], 1e-6f)
        assertEquals(0f, bands[1], 1e-6f)
        assertEquals(0f, bands[2], 1e-6f)

        // Render bass note (>512 samples) and verify pollSpectrum analyzes the ring buffer
        renderer.enqueueNote(40, velocity = 1.0) // E2 (~82 Hz)
        val block = ShortArray(512)
        renderer.renderBlock(block, muted = false)
        renderer.renderBlock(block, muted = false)
        renderer.pollSpectrum(bands)
        for (v in bands) {
            assertTrue("Spectrum band must be finite and in 0..1, got $v", v.isFinite() && v in 0f..1f)
        }
        assertTrue("Expected non-zero bass spectrum energy, got ${bands.contentToString()}", bands[0] > 0.1f)

        // Calling pollSpectrum with too few new samples must return cached values unchanged
        val tinyBlock = ShortArray(64)
        renderer.renderBlock(tinyBlock, muted = false)
        renderer.pollSpectrum(cachedBands)
        assertEquals(bands[0], cachedBands[0], 1e-6f)
        assertEquals(bands[1], cachedBands[1], 1e-6f)
        assertEquals(bands[2], cachedBands[2], 1e-6f)

        // Muting must immediately zero polled spectrum bands
        renderer.renderBlock(block, muted = true)
        renderer.pollSpectrum(bands)
        assertEquals(0f, bands[0], 1e-6f)
        assertEquals(0f, bands[1], 1e-6f)
        assertEquals(0f, bands[2], 1e-6f)

        // Also test CommonWavetableSynthEngine.pollSpectrum with a high note
        val common = CommonWavetableSynthEngine(sampleRate = 48000)
        common.timbre = SynthTimbre.MUSIC_BOX
        common.enqueueNote(96, velocity = 1.0) // C7 + crystalline overtones
        val fBlock = FloatArray(512)
        common.renderBlockFloats(fBlock, muted = false)
        common.renderBlockFloats(fBlock, muted = false)
        common.pollSpectrum(bands)
        for (v in bands) {
            assertTrue("Common spectrum band must be finite and in 0..1, got $v", v.isFinite() && v in 0f..1f)
        }
        assertFalse("Expected non-zero spectrum energy on MUSIC_BOX note", bands[0] == 0f && bands[1] == 0f && bands[2] == 0f)
        val tinyFBlock = FloatArray(64)
        common.renderBlockFloats(tinyFBlock, muted = false)
        common.pollSpectrum(cachedBands)
        assertEquals(bands[0], cachedBands[0], 1e-6f)
        assertEquals(bands[1], cachedBands[1], 1e-6f)
        assertEquals(bands[2], cachedBands[2], 1e-6f)

        // Silence blocks should decay cached spectrum down smoothly
        common.clear()
        val prevSum = bands[0] + bands[1] + bands[2]
        for (b in 0 until 8) {
            common.renderBlockFloats(fBlock, muted = false)
            common.pollSpectrum(bands)
        }
        val decayedSum = bands[0] + bands[1] + bands[2]
        assertTrue("Expected silence decay ($decayedSum < $prevSum)", decayedSum < prevSum)
    }
}
