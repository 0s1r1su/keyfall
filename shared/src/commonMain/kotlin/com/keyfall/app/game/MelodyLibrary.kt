package com.keyfall.app.game

import androidx.compose.runtime.Immutable
import com.keyfall.app.audio.TimedBeatNote
import com.keyfall.app.data.AlbumPalette

/**
 * Single note event in a melody track.
 * @param midiNote MIDI note number (60 = C4, 69 = A4).
 * @param beats Relative length; >= 1.6f renders as a hold (long) tile.
 */
@Immutable
data class MelodyNote(
    val midiNote: Int,
    val beats: Float = 1.0f,
) {
    val isLong: Boolean get() = beats >= 1.6f
}

enum class Difficulty(val label: String) {
    EASY("Лёгкий"),
    MEDIUM("Средний"),
    HARD("Сложный"),
    ENDLESS("Бесконечный"),
    EXPERT("Эксперт"),
}

@Immutable
data class Track(
    val id: String,
    val title: String,
    val composer: String,
    val difficulty: Difficulty,
    val baseSpeed: Float,        // Normalized screen heights per second
    val maxSpeed: Float,
    val speedStepPerLap: Float,
    val notes: List<MelodyNote>,
    val previewNoteCount: Int = 22,
    val isEndless: Boolean = false,
    val isHoliday: Boolean = false,
    val audioFilePath: String? = null,
    val durationSec: Float = 0f,
    val timedNotes: List<TimedBeatNote> = emptyList(),
    val albumArtPath: String? = null,
    val albumPalette: AlbumPalette? = null,
) {
    val isCustomAudio: Boolean get() = audioFilePath != null && timedNotes.isNotEmpty()

    /**
     * Returns a copy of this track tuned for [selectedDifficulty], scaling synth speed
     * bounds relative to its authored difficulty (or using audio speed defaults for custom tracks).
     */
    fun withDifficulty(selectedDifficulty: Difficulty): Track {
        if (selectedDifficulty == difficulty) return this
        if (isCustomAudio) {
            val audioBase = ChartGenerator.defaultAudioBaseSpeed(selectedDifficulty)
            return copy(
                difficulty = selectedDifficulty,
                baseSpeed = audioBase,
                maxSpeed = audioBase * 1.6f,
            )
        }
        val ratio = TrackLibrary.synthSpeedFactor(selectedDifficulty) /
            TrackLibrary.synthSpeedFactor(difficulty)
        val scaledBase = (baseSpeed * ratio).coerceIn(0.46f, 1.05f)
        val scaledMax = maxOf(scaledBase + 0.50f, (maxSpeed * ratio).coerceIn(1.20f, 2.10f))
        val scaledStep = (speedStepPerLap * ratio).coerceIn(0.08f, 0.22f)
        return copy(
            difficulty = selectedDifficulty,
            baseSpeed = scaledBase,
            maxSpeed = scaledMax,
            speedStepPerLap = scaledStep,
        )
    }
}

object TrackLibrary {

    internal fun synthSpeedFactor(difficulty: Difficulty): Float = when (difficulty) {
        Difficulty.EASY -> 1.00f
        Difficulty.MEDIUM -> 1.12f
        Difficulty.ENDLESS -> 1.12f
        Difficulty.HARD -> 1.28f
        Difficulty.EXPERT -> 1.44f
    }

    // Helper MIDI constants
    private const val C3 = 48; private const val D3 = 50; private const val E3 = 52; private const val F3 = 53; private const val Fs3 = 54
    private const val G3 = 55; private const val Gs3 = 56; private const val A3 = 57; private const val As3 = 58; private const val B3 = 59
    private const val C4 = 60; private const val Cs4 = 61; private const val D4 = 62; private const val Ds4 = 63
    private const val E4 = 64; private const val F4 = 65; private const val Fs4 = 66; private const val G4 = 67
    private const val Gs4 = 68; private const val A4 = 69; private const val As4 = 70; private const val B4 = 71
    private const val C5 = 72; private const val Cs5 = 73; private const val D5 = 74; private const val Ds5 = 75
    private const val E5 = 76; private const val F5 = 77; private const val Fs5 = 78; private const val G5 = 79
    private const val Gs5 = 80; private const val A5 = 81; private const val As5 = 82; private const val B5 = 83
    private const val C6 = 84; private const val D6 = 86; private const val E6 = 88

    private fun n(midi: Int, beats: Float = 1.0f) = MelodyNote(midi, beats)

    private fun buildJingleBells(): List<MelodyNote> {
        val chorus = listOf(
            n(E5), n(E5), n(E5, 1.9f),
            n(E5), n(E5), n(E5, 1.9f),
            n(E5), n(G5), n(C5), n(D5), n(E5, 2.2f),
            n(F5), n(F5), n(F5), n(F5), n(F5), n(E5), n(E5), n(E5),
            n(E5), n(D5), n(D5), n(E5), n(D5, 1.8f), n(G5, 1.8f),
            n(E5), n(E5), n(E5, 1.9f),
            n(E5), n(E5), n(E5, 1.9f),
            n(E5), n(G5), n(C5), n(D5), n(E5, 2.2f),
            n(F5), n(F5), n(F5), n(F5), n(F5), n(E5), n(E5), n(E5),
            n(G5), n(G5), n(F5), n(D5), n(C5, 2.4f),
        )
        val verse = listOf(
            n(G4), n(E5), n(D5), n(C5), n(G4, 2.0f),
            n(G4), n(E5), n(D5), n(C5), n(A4, 2.0f),
            n(A4), n(F5), n(E5), n(D5), n(B4, 2.0f),
            n(G5), n(G5), n(F5), n(D5), n(E5, 2.0f),
            n(G4), n(E5), n(D5), n(C5), n(G4, 2.0f),
            n(G4), n(E5), n(D5), n(C5), n(A4, 2.0f),
            n(A4), n(F5), n(E5), n(D5), n(G5), n(G5), n(G5), n(G5),
            n(A5), n(G5), n(F5), n(D5), n(C5, 2.2f),
        )
        return chorus + verse + chorus
    }

    private fun buildCarolOfTheBells(): List<MelodyNote> {
        val ostinato = listOf(
            n(C5), n(B4), n(C5), n(A4, 1.7f),
        )
        val motifHigh = listOf(
            n(E5), n(D5), n(E5), n(C5, 1.7f),
        )
        val cascade = listOf(
            n(A5), n(A5), n(A5), n(G5), n(F5), n(E5),
            n(E5), n(E5), n(D5), n(C5), n(D5), n(D5), n(D5), n(E5), n(D5), n(A4, 1.9f),
        )
        val bridge = listOf(
            n(E4), n(Fs4), n(Gs4), n(A4), n(B4), n(C5), n(D5), n(E5), n(D5), n(C5, 1.8f),
            n(E4), n(Fs4), n(Gs4), n(A4), n(B4), n(C5), n(D5), n(E5), n(D5), n(C5, 1.8f),
        )
        return ostinato + ostinato + ostinato + ostinato +
            motifHigh + motifHigh +
            cascade + bridge +
            ostinato + ostinato +
            listOf(n(E5), n(A5, 2.4f))
    }

    private fun buildWeWishYou(): List<MelodyNote> {
        val chorus = listOf(
            n(G4), n(C5), n(C5), n(D5), n(C5), n(B4), n(A4), n(A4),
            n(A4), n(D5), n(D5), n(E5), n(D5), n(C5), n(B4), n(G4),
            n(G4), n(E5), n(E5), n(F5), n(E5), n(D5), n(C5), n(A4),
            n(G4), n(G4), n(A4), n(D5), n(B4), n(C5, 2.2f),
        )
        val verse = listOf(
            n(G4), n(C5), n(C5), n(C5), n(B4, 1.8f),
            n(B4), n(C5), n(B4), n(A4), n(G4, 1.8f),
            n(D5), n(E5), n(D5), n(D5), n(C5), n(C5), n(G5),
            n(G4), n(G4), n(G4), n(A4), n(D5), n(B4), n(C5, 2.2f),
        )
        return chorus + verse + chorus
    }

    private fun buildYolochka(): List<MelodyNote> {
        val verse = listOf(
            n(G4), n(E5), n(E5), n(D5), n(E5), n(C5), n(G4), n(G4),
            n(G4), n(E5), n(E5), n(F5), n(D5), n(G5, 2.0f),
            n(G5), n(A4), n(A4), n(F5), n(F5), n(E5), n(D5), n(C5),
            n(G4), n(E5), n(E5), n(D5), n(E5), n(C5, 2.2f),
        )
        val upper = listOf(
            n(G4), n(E5), n(E5), n(D5), n(E5), n(C5), n(G4), n(G4),
            n(G4), n(E5), n(E5), n(F5), n(D5), n(G5, 2.0f),
            n(G5), n(A5), n(A5), n(F5), n(F5), n(E5), n(D5), n(C5),
            n(G4), n(E5), n(E5), n(D5), n(E5), n(C5, 2.5f),
        )
        return verse + upper
    }

    private fun buildFurElise(): List<MelodyNote> {
        val themeA = listOf(
            n(E5), n(Ds5), n(E5), n(Ds5), n(E5), n(B4), n(D5), n(C5), n(A4, 2.0f),
            n(C4), n(E4), n(A4), n(B4, 2.0f),
            n(E4), n(Gs4), n(B4), n(C5, 2.0f),
            n(E4), n(E5), n(Ds5), n(E5), n(Ds5), n(E5), n(B4), n(D5), n(C5), n(A4, 2.0f),
            n(C4), n(E4), n(A4), n(B4, 2.0f),
            n(E4), n(C5), n(B4), n(A4, 2.2f),
        )
        val sectionB = listOf(
            n(B4), n(C5), n(D5), n(E5, 1.9f),
            n(G4), n(F5), n(E5), n(D5, 1.9f),
            n(F4), n(E5), n(D5), n(C5, 1.9f),
            n(E4), n(D5), n(C5), n(B4, 2.0f),
            n(E4), n(E5), n(E4), n(E5), n(E5), n(Ds5), n(E5), n(Ds5),
            n(E5), n(Ds5), n(E5), n(B4), n(D5), n(C5), n(A4, 2.0f),
            n(C4), n(E4), n(A4), n(B4, 2.0f),
            n(E4), n(Gs4), n(B4), n(C5, 2.0f),
            n(E4), n(E5), n(Ds5), n(E5), n(Ds5), n(E5), n(B4), n(D5), n(C5), n(A4, 2.0f),
            n(C4), n(E4), n(A4), n(B4, 2.0f),
            n(E4), n(C5), n(B4), n(A4, 2.2f),
        )
        // Bright C-major / F-major middle episode
        val sectionC = listOf(
            n(C5, 1.8f), n(F5), n(E5), n(E5), n(D5), n(As5), n(A5), n(A5), n(G5), n(F5), n(E5), n(D5), n(C5, 1.9f),
            n(D5), n(C5), n(C5), n(D5), n(E5), n(F5), n(G5), n(A5), n(G5), n(F5), n(E5), n(D5), n(C5, 1.8f),
            n(G4), n(G5), n(F5), n(E5), n(D5), n(C5), n(B4), n(A4), n(G4), n(F4), n(E4), n(D4),
            n(E4), n(Gs4), n(B4), n(E5), n(Ds5), n(E5), n(Ds5),
        )
        return themeA + sectionB + sectionC + themeA
    }

    private fun buildMoonlightSonata(): List<MelodyNote> {
        val intro = listOf(
            n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(E4),
            n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(E4), n(Gs4, 1.8f), n(Gs4),
        )
        val phrase1 = listOf(
            n(Gs4, 2.0f), n(Gs3), n(Cs4), n(E4), n(Gs4, 1.9f), n(Gs4), n(Gs4, 2.0f),
            n(A3), n(Cs4), n(E4), n(A3), n(Cs4), n(E4), n(A3), n(D4), n(Fs4), n(A4, 2.0f),
            n(Gs3), n(C4), n(Fs4), n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(Ds4), n(Fs3), n(C4), n(Ds4),
            n(E3), n(Gs3), n(Cs4), n(E4), n(Gs4, 2.0f), n(Gs3), n(Cs4), n(E4),
        )
        val phrase2 = listOf(
            n(G3), n(B3), n(E4), n(G4), n(B4, 1.9f), n(B4), n(B4, 1.9f),
            n(A3), n(C4), n(E4), n(A4), n(C5, 2.0f), n(B4), n(A4), n(Gs4, 1.8f),
            n(Fs3), n(A3), n(D4), n(Fs4), n(A4, 1.9f), n(Gs4), n(Fs4), n(E4, 1.8f),
            n(Gs3), n(Cs4), n(E4), n(Gs4), n(Cs5, 2.0f), n(B4), n(A4), n(Gs4, 1.8f),
            n(Fs4), n(E4), n(Ds4), n(Cs4), n(B3), n(A3), n(Gs3, 2.0f),
        )
        val coda = listOf(
            n(Gs3), n(Cs4), n(E4), n(Gs4), n(Cs5), n(E5, 2.0f), n(Ds5), n(Cs5),
            n(B4), n(A4), n(Gs4), n(Fs4), n(E4), n(Ds4), n(Cs4, 2.2f),
            n(Gs3), n(Cs4), n(E4), n(Gs3), n(Cs4), n(E4), n(Cs4, 2.4f),
        )
        return intro + phrase1 + phrase2 + phrase1 + coda
    }

    private fun buildInterstellar(): List<MelodyNote> {
        val ostinato1 = listOf(
            n(A4), n(E5), n(A4), n(E5), n(A4), n(E5),
            n(B4), n(E5), n(B4), n(E5), n(B4), n(E5),
            n(C5), n(E5), n(C5), n(E5), n(C5), n(E5),
            n(D5), n(E5), n(D5), n(E5), n(C5), n(B4, 1.9f),
        )
        val ostinato2 = listOf(
            n(A4), n(E5), n(A5), n(E5), n(A4), n(E5),
            n(B4), n(E5), n(G5), n(E5), n(B4), n(E5),
            n(C5), n(E5), n(A5, 1.9f), n(G5), n(E5),
            n(D5), n(E5), n(G5), n(E5), n(C5, 1.8f), n(B4, 2.0f),
        )
        val buildUp = listOf(
            n(F4), n(A4), n(C5), n(E5), n(A5), n(E5),
            n(G4), n(B4), n(D5), n(G5), n(B5), n(G5),
            n(A4), n(C5), n(E5), n(A5), n(C6), n(A5),
            n(G4), n(B4), n(E5), n(G5), n(B5), n(G5),
            n(F4), n(A4), n(C5), n(F5), n(A5), n(C6, 2.0f),
            n(G4), n(B4), n(D5), n(G5), n(B5), n(D6, 2.0f),
        )
        val climax = listOf(
            n(A5), n(E5), n(A5), n(E5), n(C6), n(E5),
            n(B5), n(E5), n(B5), n(E5), n(D6), n(E5),
            n(C6), n(E5), n(C6), n(E5), n(E6, 2.0f), n(D6),
            n(C6), n(B5), n(A5), n(G5), n(E5), n(A5, 2.2f),
        )
        val outro = listOf(
            n(A4), n(E5), n(A4), n(E5), n(B4), n(E5),
            n(C5), n(E5), n(D5), n(E5), n(C5), n(B4),
            n(A4, 2.4f),
        )
        return ostinato1 + ostinato2 + buildUp + climax + ostinato2 + outro
    }

    private fun buildRiverFlows(): List<MelodyNote> {
        val intro = listOf(
            n(A5), n(Gs5), n(A5), n(Gs5), n(A5), n(E5), n(A5), n(D5, 2.0f),
            n(A4), n(Cs5), n(A5), n(Gs5), n(A5), n(Gs5), n(A5), n(E5), n(A5), n(D5, 2.0f),
            n(A4), n(Cs5), n(A5), n(Gs5), n(A5), n(E5), n(Fs5), n(Gs5), n(A5), n(B5), n(Cs5, 1.8f),
            n(B4), n(A4), n(Gs4, 2.0f),
        )
        val verse = listOf(
            n(A4), n(B4), n(Cs5), n(Cs5), n(B4), n(A4), n(Gs4), n(A4), n(B4, 1.8f),
            n(E4), n(A4), n(B4), n(Cs5), n(D5), n(Cs5), n(B4), n(A4, 2.0f),
            n(A4), n(E5), n(D5), n(Cs5), n(B4), n(A4), n(B4), n(Cs5, 1.8f),
            n(E4), n(A4), n(Cs5), n(E5), n(D5), n(Cs5), n(B4, 2.0f),
        )
        val flowingChorus = listOf(
            n(A5), n(E5), n(A5), n(Gs5), n(E5), n(Gs5), n(A5), n(E5), n(A5), n(B5), n(Cs5), n(D5),
            n(Cs5), n(B4), n(A4), n(Gs4), n(A4), n(B4), n(E5, 1.9f),
            n(A5), n(Gs5), n(A5), n(E5), n(A5), n(D5), n(Cs5), n(D5), n(E5), n(Fs5), n(Gs5), n(A5, 2.0f),
            n(B5), n(A5), n(Gs5), n(Fs5), n(E5), n(D5), n(Cs5), n(B4), n(A4, 2.0f),
        )
        val bridge = listOf(
            n(Fs4), n(A4), n(Cs5), n(Fs5), n(E5), n(D5), n(Cs5), n(B4),
            n(D4), n(Fs4), n(A4), n(D5), n(Cs5), n(B4), n(A4), n(Gs4),
            n(A4), n(Cs5), n(E5), n(A5), n(Gs5), n(Fs5), n(E5), n(D5),
            n(E4), n(Gs4), n(B4), n(E5), n(D5), n(Cs5), n(B4, 2.0f),
        )
        return intro + verse + flowingChorus + bridge + intro
    }

    private fun buildOdeToJoy(): List<MelodyNote> {
        val partA1 = listOf(
            n(E4), n(E4), n(F4), n(G4), n(G4), n(F4), n(E4), n(D4),
            n(C4), n(C4), n(D4), n(E4), n(E4, 1.8f), n(D4), n(D4, 2.0f),
        )
        val partA2 = listOf(
            n(E4), n(E4), n(F4), n(G4), n(G4), n(F4), n(E4), n(D4),
            n(C4), n(C4), n(D4), n(E4), n(D4, 1.8f), n(C4), n(C4, 2.0f),
        )
        val partB = listOf(
            n(D4), n(D4), n(E4), n(C4), n(D4), n(E4), n(F4), n(E4), n(C4),
            n(D4), n(E4), n(F4), n(E4), n(D4), n(C4), n(D4), n(G3, 2.0f),
        )
        val highOctaveA1 = listOf(
            n(E5), n(E5), n(F5), n(G5), n(G5), n(F5), n(E5), n(D5),
            n(C5), n(C5), n(D5), n(E5), n(E5, 1.8f), n(D5), n(D5, 2.0f),
        )
        val highOctaveA2 = listOf(
            n(E5), n(E5), n(F5), n(G5), n(G5), n(F5), n(E5), n(D5),
            n(C5), n(C5), n(D5), n(E5), n(D5, 1.8f), n(C5), n(C5, 2.2f),
        )
        val highPartB = listOf(
            n(D5), n(D5), n(E5), n(C5), n(D5), n(E5), n(F5), n(E5), n(C5),
            n(D5), n(E5), n(F5), n(E5), n(D5), n(C5), n(D5), n(G4, 2.0f),
        )
        return partA1 + partA2 + partB + partA2 + highOctaveA1 + highOctaveA2 + highPartB + highOctaveA2
    }

    private fun buildCanonInD(): List<MelodyNote> {
        val theme1 = listOf(
            n(Fs5, 1.8f), n(E5, 1.8f), n(D5, 1.8f), n(Cs5, 1.8f),
            n(B4, 1.8f), n(A4, 1.8f), n(B4, 1.8f), n(Cs5, 1.8f),
        )
        val var1 = listOf(
            n(D5), n(Fs5), n(A5), n(G5), n(Fs5), n(D5), n(Fs5), n(E5),
            n(D5), n(B4), n(D5), n(A5), n(G5), n(B5), n(A5), n(G5),
            n(Fs5), n(D5), n(E5), n(Cs5), n(D5), n(Fs5), n(A5), n(A4),
            n(B4), n(G5), n(A5), n(Fs5), n(D5, 1.9f), n(D5), n(Cs5), n(D5, 1.9f),
        )
        val var2 = listOf(
            n(Fs5), n(E5), n(Fs5), n(D5), n(E5), n(Cs5), n(A4), n(E5),
            n(D5), n(Cs5), n(D5), n(B4), n(Cs5), n(A4), n(Fs4), n(A4),
            n(G4), n(B4), n(D5), n(G5), n(Fs5), n(D5), n(A4), n(Fs5),
            n(G5), n(B5), n(A5), n(G5), n(Fs5), n(E5), n(D5), n(Cs5, 1.9f),
        )
        val var3 = listOf(
            n(A5), n(Fs5), n(G5), n(A5), n(Fs5), n(G5), n(A5), n(A4),
            n(B4), n(Cs5), n(D5), n(E5), n(Fs5), n(G5), n(Fs5), n(D5),
            n(E5), n(Fs5), n(Fs4), n(G4), n(A4), n(B4), n(A4), n(G4),
            n(A4), n(Fs4), n(G4), n(A4), n(G4), n(B4), n(A4), n(G4),
            n(Fs4), n(E4), n(Fs4), n(E4), n(D4), n(E4), n(Fs4), n(G4),
            n(A4), n(B4), n(G4), n(B4), n(A4), n(B4), n(Cs5), n(D5, 2.0f),
        )
        return theme1 + var1 + var2 + var3 + theme1 + var1
    }

    private fun buildTurkishMarch(): List<MelodyNote> {
        val partA = listOf(
            n(B4), n(A4), n(Gs4), n(A4), n(C5, 1.8f),
            n(D5), n(C5), n(B4), n(C5), n(E5, 1.8f),
            n(F5), n(E5), n(Ds5), n(E5),
            n(B5), n(A5), n(Gs5), n(A5), n(B5), n(A5), n(Gs5), n(A5), n(C6, 2.0f),
            n(A5), n(C6), n(B5), n(A5), n(G5), n(A5), n(B5), n(A5), n(G5), n(A5),
            n(B5), n(A5), n(G5), n(Fs5), n(E5, 2.0f),
        )
        val partB = listOf(
            n(E5), n(F5), n(G5), n(G5), n(A5), n(G5), n(F5), n(E5), n(D5, 1.8f),
            n(E5), n(F5), n(G5), n(G5), n(A5), n(G5), n(F5), n(E5), n(D5, 1.8f),
            n(C5), n(D5), n(E5), n(E5), n(F5), n(E5), n(D5), n(C5), n(B4, 1.8f),
            n(C5), n(D5), n(E5), n(E5), n(F5), n(E5), n(D5), n(C5), n(B4, 2.0f),
        )
        val partC = listOf(
            n(A5), n(B5), n(Cs5), n(Cs5), n(D5), n(Cs5), n(B4), n(A4),
            n(Gs4), n(A4), n(B4), n(Gs4), n(A4), n(B4), n(Cs5), n(A4),
            n(E5), n(Fs5), n(Gs5), n(A5), n(B5), n(A5), n(Gs5), n(Fs5),
            n(E5), n(D5), n(Cs5), n(B4), n(A4, 2.0f),
        )
        return partA + partB + partA + partC + partA
    }

    private fun buildMegalovania(): List<MelodyNote> {
        val riff = listOf(
            // D phrase
            n(D4), n(D4), n(D5, 1.7f), n(A4, 1.7f), n(Gs4), n(G4), n(F4), n(D4), n(F4), n(G4),
            // C phrase
            n(C4), n(C4), n(D5, 1.7f), n(A4, 1.7f), n(Gs4), n(G4), n(F4), n(D4), n(F4), n(G4),
            // B phrase
            n(B3), n(B3), n(D5, 1.7f), n(A4, 1.7f), n(Gs4), n(G4), n(F4), n(D4), n(F4), n(G4),
            // Bb phrase
            n(As3), n(As3), n(D5, 1.7f), n(A4, 1.7f), n(Gs4), n(G4), n(F4), n(D4), n(F4), n(G4),
        )
        val bridge = listOf(
            n(F4), n(F4), n(F4), n(F4), n(F4), n(D4), n(D4, 1.8f),
            n(F4), n(F4), n(F4), n(G4), n(Gs4), n(G4), n(F4), n(D4), n(F4), n(G4),
            n(F4), n(F4), n(F4), n(G4), n(Gs4), n(A4), n(C5), n(A4), n(D5, 1.9f),
            n(D5), n(D5), n(A4), n(D5), n(C5, 2.0f),
        )
        val highRiff = listOf(
            n(D5), n(D5), n(D6, 1.7f), n(A5, 1.7f), n(Gs5), n(G5), n(F5), n(D5), n(F5), n(G5),
            n(C5), n(C5), n(D6, 1.7f), n(A5, 1.7f), n(Gs5), n(G5), n(F5), n(D5), n(F5), n(G5),
            n(B4), n(B4), n(D6, 1.7f), n(A5, 1.7f), n(Gs5), n(G5), n(F5), n(D5), n(F5), n(G5),
            n(As4), n(As4), n(D6, 1.7f), n(A5, 1.7f), n(Gs5), n(G5), n(F5), n(D5), n(F5), n(G5),
        )
        return riff + bridge + highRiff + riff
    }

    val tracks: List<Track> = listOf(
        Track(
            id = "fur_elise",
            title = "К Элизе",
            composer = "Л. ван Бетховен",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.56f,
            maxSpeed = 1.42f,
            speedStepPerLap = 0.14f,
            notes = buildFurElise(),
            previewNoteCount = 24,
        ),
        Track(
            id = "moonlight_sonata",
            title = "Лунная соната",
            composer = "Л. ван Бетховен",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.54f,
            maxSpeed = 1.38f,
            speedStepPerLap = 0.13f,
            notes = buildMoonlightSonata(),
            previewNoteCount = 24,
        ),
        Track(
            id = "interstellar",
            title = "Интерстеллар",
            composer = "Г. Циммер · Cornfield Chase",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.56f,
            speedStepPerLap = 0.15f,
            notes = buildInterstellar(),
            previewNoteCount = 24,
        ),
        Track(
            id = "river_flows",
            title = "River Flows in You",
            composer = "Ирума (Yiruma)",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.62f,
            maxSpeed = 1.50f,
            speedStepPerLap = 0.14f,
            notes = buildRiverFlows(),
            previewNoteCount = 22,
        ),
        Track(
            id = "ode_to_joy",
            title = "Ода к радости",
            composer = "Л. ван Бетховен",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.64f,
            maxSpeed = 1.50f,
            speedStepPerLap = 0.14f,
            notes = buildOdeToJoy(),
            previewNoteCount = 22,
        ),
        Track(
            id = "canon_in_d",
            title = "Канон в ре мажоре",
            composer = "И. Пахельбель",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.60f,
            maxSpeed = 1.48f,
            speedStepPerLap = 0.14f,
            notes = buildCanonInD(),
            previewNoteCount = 20,
        ),
        Track(
            id = "turkish_march",
            title = "Турецкий марш",
            composer = "В. А. Моцарт",
            difficulty = Difficulty.HARD,
            baseSpeed = 0.74f,
            maxSpeed = 1.68f,
            speedStepPerLap = 0.15f,
            notes = buildTurkishMarch(),
            previewNoteCount = 24,
        ),
        Track(
            id = "megalovania",
            title = "Megalovania",
            composer = "Тоби Фокс",
            difficulty = Difficulty.HARD,
            baseSpeed = 0.78f,
            maxSpeed = 1.80f,
            speedStepPerLap = 0.16f,
            notes = buildMegalovania(),
            previewNoteCount = 22,
        ),
        Track(
            id = "jingle_bells",
            title = "Jingle Bells",
            composer = "Дж. Л. Пьерпонт",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.54f,
            maxSpeed = 1.40f,
            speedStepPerLap = 0.12f,
            notes = buildJingleBells(),
            previewNoteCount = 24,
            isHoliday = true,
        ),
        Track(
            id = "carol_of_the_bells",
            title = "Carol of the Bells",
            composer = "Н. Леонтович (Щедрик)",
            difficulty = Difficulty.MEDIUM,
            baseSpeed = 0.66f,
            maxSpeed = 1.56f,
            speedStepPerLap = 0.14f,
            notes = buildCarolOfTheBells(),
            previewNoteCount = 24,
            isHoliday = true,
        ),
        Track(
            id = "we_wish_you_merry",
            title = "We Wish You a Merry Christmas",
            composer = "Традиционная колядка",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.56f,
            maxSpeed = 1.42f,
            speedStepPerLap = 0.12f,
            notes = buildWeWishYou(),
            previewNoteCount = 22,
            isHoliday = true,
        ),
        Track(
            id = "yolochka",
            title = "В лесу родилась ёлочка",
            composer = "Л. Бекман",
            difficulty = Difficulty.EASY,
            baseSpeed = 0.52f,
            maxSpeed = 1.38f,
            speedStepPerLap = 0.12f,
            notes = buildYolochka(),
            previewNoteCount = 20,
            isHoliday = true,
        ),
        Track(
            id = "endless_flow",
            title = "Бесконечный поток",
            composer = "Генеративная пентатоника",
            difficulty = Difficulty.ENDLESS,
            baseSpeed = 0.62f,
            maxSpeed = 1.75f,
            speedStepPerLap = 0.08f,
            isEndless = true,
            previewNoteCount = 14,
            notes = listOf(
                n(C4), n(D4), n(E4), n(G4), n(A4),
                n(C5), n(D5), n(E5), n(G5), n(A5), n(C6),
            ),
        ),
    )

    fun byId(id: String): Track = tracks.firstOrNull { it.id == id } ?: tracks.first()
}
