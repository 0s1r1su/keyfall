package com.keyfall.app.mir

/**
 * Raw beat, downbeat, and gameplay salience outputs returned by an optional on-device ML tracker
 * such as bundled Keyfall-Net (`Beat This! small0` backbone + 3-channel gameplay head).
 */
data class MlBeatPrediction(
    val beatTimesSec: FloatArray,
    val downbeatTimesSec: FloatArray,
    val inferenceMs: Long,
    val backendName: String,
    val beatProb50fps: FloatArray = FloatArray(0),
    val downbeatProb50fps: FloatArray = FloatArray(0),
    val noteOnsetProb50fps: FloatArray = FloatArray(0),
    val holdSustainProb50fps: FloatArray = FloatArray(0),
    val chordAccentProb50fps: FloatArray = FloatArray(0),
)

/**
 * Pluggable interface for on-device neural beat, downbeat & gameplay-salience tracking.
 * Implementations avoid deprecated NNAPI and prefer static-shape optimized ONNX graphs.
 */
interface BeatInferenceBackend {
    val isAvailable: Boolean
    val backendName: String

    /**
     * Runs inference over a 50 fps (`hop=441`, `sample_rate=22050`, `n_fft=1024`)
     * Slaney-scaled, frame_length-normalized log-mel spectrogram `ln(1 + 1000 * mel)`
     * flattened row-major with shape `[numFrames, 128]`.
     * Returns null if unavailable or inference fails so the caller falls back cleanly to DSP.
     */
    fun predictBeatsAndDownbeats(
        logMel128Frames: FloatArray,
        numFrames: Int,
    ): MlBeatPrediction?

    fun close() {}
}
