@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package com.keyfall.app.util

import com.keyfall.app.mir.MirDspFrameFeatures
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

// ---------------------------------------------------------------------------
// JS TypedArray helpers (zero external webgl dependency, Kotlin/Wasm safe)
// ---------------------------------------------------------------------------
private fun jsU8New(len: Int): JsAny = js("new Uint8Array(len)")
private fun jsU8Len(arr: JsAny): Int = js("arr.length | 0")
private fun jsU8Get(arr: JsAny, idx: Int): Int = js("arr[idx] | 0")
private fun jsU8Set(arr: JsAny, idx: Int, value: Int): Unit = js("{ arr[idx] = value & 0xFF; }")

private fun jsF32New(len: Int): JsAny = js("new Float32Array(len)")
private fun jsF32Len(arr: JsAny): Int = js("arr.length | 0")
private fun jsF32Get(arr: JsAny, idx: Int): Float = js("arr[idx]")
private fun jsF32Set(arr: JsAny, idx: Int, value: Float): Unit = js("{ arr[idx] = value; }")

private fun jsI32Len(arr: JsAny): Int = js("arr.length | 0")
private fun jsI32Get(arr: JsAny, idx: Int): Int = js("arr[idx] | 0")

private fun jsObjInt(obj: JsAny, key: String): Int = js("(obj && obj[key]) ? (obj[key] | 0) : 0")
private fun jsObjDouble(obj: JsAny, key: String): Double = js("(obj && typeof obj[key] === 'number') ? obj[key] : 0")
private fun jsObjF32(obj: JsAny, key: String): JsAny? = js("(obj && obj[key] instanceof Float32Array) ? obj[key] : null")

internal fun ByteArray.toJsUint8Array(): JsAny {
    val out = jsU8New(size)
    for (i in indices) jsU8Set(out, i, this[i].toInt() and 0xFF)
    return out
}

internal fun JsAny.toByteArray(): ByteArray {
    val n = jsU8Len(this)
    if (n <= 0) return ByteArray(0)
    val out = ByteArray(n)
    for (i in 0 until n) out[i] = jsU8Get(this, i).toByte()
    return out
}

internal fun FloatArray.toJsFloat32Array(): JsAny {
    val out = jsF32New(size)
    for (i in indices) jsF32Set(out, i, this[i])
    return out
}

internal fun JsAny.toFloatArray(): FloatArray {
    val n = jsF32Len(this)
    if (n <= 0) return FloatArray(0)
    val out = FloatArray(n)
    for (i in 0 until n) out[i] = jsF32Get(this, i)
    return out
}

internal fun JsAny.toIntArray(): IntArray {
    val n = jsI32Len(this)
    if (n <= 0) return IntArray(0)
    val out = IntArray(n)
    for (i in 0 until n) out[i] = jsI32Get(this, i)
    return out
}

// ---------------------------------------------------------------------------
// Console & time helpers
// ---------------------------------------------------------------------------
private fun jsLogWarn(msg: String): Unit = js("console.warn(msg)")
private fun jsLogDebug(msg: String): Unit = js("console.debug(msg)")
private fun jsNowMs(): Double = js("window.KeyfallHost.nowMs()")
private fun jsPerfNowMs(): Double = js("window.KeyfallHost.perfNowMs()")
private fun jsMonth1Based(): Int = js("window.KeyfallHost.currentMonth1Based() | 0")

// ---------------------------------------------------------------------------
// VFS helpers
// ---------------------------------------------------------------------------
private fun jsInitVfs(cb: (Boolean) -> Unit): Unit = js("window.KeyfallHost.initVfs(cb)")
private fun jsVfsExists(path: String): Boolean = js("!!window.KeyfallHost.vfsExists(path)")
private fun jsVfsIsFile(path: String): Boolean = js("!!window.KeyfallHost.vfsIsFile(path)")
private fun jsVfsLength(path: String): Double = js("window.KeyfallHost.vfsLength(path)")
private fun jsVfsMkdirs(dirPath: String): Unit = js("window.KeyfallHost.vfsMkdirs(dirPath)")
private fun jsVfsReadBytes(path: String): JsAny? = js("window.KeyfallHost.vfsReadBytes(path)")
private fun jsVfsWriteBytes(path: String, bytes: JsAny): Unit = js("window.KeyfallHost.vfsWriteBytes(path, bytes)")
private fun jsVfsDelete(path: String): Boolean = js("!!window.KeyfallHost.vfsDelete(path)")
private fun jsVfsMove(src: String, dst: String): Boolean = js("!!window.KeyfallHost.vfsMove(src, dst)")
private fun jsVfsList(dirPath: String): String = js("String(window.KeyfallHost.vfsList(dirPath) || '')")

// ---------------------------------------------------------------------------
// Synth & audio playback helpers
// ---------------------------------------------------------------------------
private fun jsStartSynth(): Boolean = js("!!window.KeyfallHost.startSynth()")
private fun jsStopSynth(): Unit = js("window.KeyfallHost.stopSynth()")
private fun jsGetSynthSampleRate(): Int = js("window.KeyfallHost.getSynthSampleRate() | 0")
private fun jsSetSynthMuted(muted: Boolean): Unit = js("window.KeyfallHost.setSynthMuted(muted)")
private fun jsPlayNote(freqHz: Float, gain: Float, decayRate: Float): Unit = js("window.KeyfallHost.playNote(freqHz, gain, decayRate)")
private fun jsStartSustained(id: Int, freqHz: Float, gain: Float, decayRate: Float): Unit = js("window.KeyfallHost.startSustained(id, freqHz, gain, decayRate)")
private fun jsStopSustained(id: Int): Unit = js("window.KeyfallHost.stopSustained(id)")
private fun jsPlayError(): Unit = js("window.KeyfallHost.playError()")
private fun jsClearSynth(): Unit = js("window.KeyfallHost.clearSynth()")
private fun jsLiveBass(): Float = js("window.KeyfallHost.getLiveBass()")
private fun jsLiveMid(): Float = js("window.KeyfallHost.getLiveMid()")
private fun jsLiveHigh(): Float = js("window.KeyfallHost.getLiveHigh()")

private fun jsPrepareTrack(filePath: String, muted: Boolean, cb: (Boolean, String) -> Unit): Unit =
    js("window.KeyfallHost.prepareTrack(filePath, muted, cb)")
private fun jsStartTrack(): Boolean = js("!!window.KeyfallHost.startTrack()")
private fun jsSetTrackMuted(muted: Boolean): Unit = js("window.KeyfallHost.setTrackMuted(muted)")
private fun jsPauseTrack(): Unit = js("window.KeyfallHost.pauseTrack()")
private fun jsResumeTrack(): Unit = js("window.KeyfallHost.resumeTrack()")
private fun jsStopTrack(): Unit = js("window.KeyfallHost.stopTrack()")
private fun jsGetTrackTimeSec(): Double = js("window.KeyfallHost.getTrackTimeSec()")
private fun jsIsTrackPlaying(): Boolean = js("!!window.KeyfallHost.isTrackPlaying()")
private fun jsIsTrackCompleted(): Boolean = js("!!window.KeyfallHost.isTrackCompleted()")
private fun jsPrepareStandby(filePath: String, muted: Boolean): Unit = js("window.KeyfallHost.prepareStandby(filePath, muted)")
private fun jsActivateStandby(): Boolean = js("!!window.KeyfallHost.activateStandby()")
private fun jsStartPreviewClip(filePath: String, startSec: Float, durationSec: Float, onEnded: () -> Unit): Unit =
    js("window.KeyfallHost.startPreviewClip(filePath, startSec, durationSec, onEnded)")
private fun jsStopPreviewClip(): Unit = js("window.KeyfallHost.stopPreviewClip()")

// ---------------------------------------------------------------------------
// File picker, audio decoder, ONNX worker, storage, lifecycle
// ---------------------------------------------------------------------------
private fun jsPickAndStage(destTrackId: String, cb: (String, JsAny?, JsAny?, JsAny?, String?) -> Unit): Unit =
    js("window.KeyfallHost.pickAndStageAudioFile(destTrackId, cb)")
private fun jsStageDropped(file: JsAny, destTrackId: String, cb: (String, JsAny?, JsAny?, JsAny?, String?) -> Unit): Unit =
    js("window.KeyfallHost.stageDroppedFile(file, destTrackId, cb)")
private fun jsOnFileDropped(cb: (JsAny) -> Unit): Unit =
    js("window.KeyfallHost.onFileDropped(cb)")
private fun jsRunMirDspWorker(
    pcm: JsAny,
    sampleRate: Int,
    emitBeatThisMel: Boolean,
    onProgress: (Float) -> Unit,
    onDone: (Boolean, JsAny?) -> Unit,
): Unit = js("window.KeyfallHost.runMirDspWorker(pcm, sampleRate, emitBeatThisMel, onProgress, onDone)")
private fun jsDecodeAudioFromVfs(filePath: String, cb: (Boolean, JsAny?, Int, Double) -> Unit): Unit =
    js("window.KeyfallHost.decodeAudioFromVfs(filePath, cb)")
private fun jsRunOnnx(
    mel: JsAny,
    numFrames: Int,
    cb: (Boolean, Boolean, Int, JsAny?, JsAny?, JsAny?, JsAny?, JsAny?) -> Unit,
): Unit = js("window.KeyfallHost.runOnnxBeatWorker(mel, numFrames, cb)")
private fun jsFetchBinary(url: String, cb: (JsAny?) -> Unit): Unit = js("window.KeyfallHost.fetchBinary(url, cb)")
private fun jsYieldToMain(cb: () -> Unit): Unit = js("window.KeyfallHost.yieldToMain(cb)")
private fun jsVibrate(csv: String): Unit = js("window.KeyfallHost.vibrate(csv)")
private fun jsOnAppBackground(cb: () -> Unit): Unit = js("window.KeyfallHost.onAppBackground(cb)")
private fun jsNotifyAppReady(): Unit = js("window.KeyfallHost.notifyAppReady()")
private fun jsLsGet(key: String): String? = js("window.KeyfallHost.lsGet(key)")
private fun jsLsSet(key: String, valStr: String): Unit = js("window.KeyfallHost.lsSet(key, valStr)")
private fun jsExportJsonDownload(filename: String, jsonText: String): Unit =
    js("window.KeyfallHost.exportJsonDownload(filename, jsonText)")
private fun jsClearFileDropped(): Unit = js("window.KeyfallHost.onFileDropped(null)")

private fun jsPickJsonText(cb: (String?) -> Unit): Unit =
    js("window.KeyfallHost.pickJsonText(cb)")

// ---------------------------------------------------------------------------
// Public Kotlin-friendly wrappers
// ---------------------------------------------------------------------------
data class PickedAudioPayload(
    val metaJson: String,
    val pcm22050: FloatArray?,
    val artJpegBytes: ByteArray?,
    val artArgbPixels: IntArray?,
    val externalChartsJson: String? = null,
)

data class DecodedVfsAudio(
    val pcm22050: FloatArray,
    val sampleRate: Int,
    val durationSec: Float,
)

data class OnnxWorkerOutput(
    val ok: Boolean,
    val hasGameplayHeads: Boolean,
    val inferenceMs: Long,
    val beatLogits: FloatArray?,
    val downbeatLogits: FloatArray?,
    val noteLogits: FloatArray?,
    val holdLogits: FloatArray?,
    val chordLogits: FloatArray?,
)

object WebHost {
    fun logWarn(msg: String) = jsLogWarn(msg)
    fun logDebug(msg: String) = jsLogDebug(msg)
    fun nowMs(): Long = jsNowMs().toLong()
    fun perfNowNs(): Long = (jsPerfNowMs() * 1_000_000.0).toLong()
    fun currentMonth1Based(): Int = jsMonth1Based()

    suspend fun initVfs(): Boolean = suspendCoroutine { cont ->
        jsInitVfs { ok -> cont.resume(ok) }
    }

    fun vfsExists(path: String): Boolean = jsVfsExists(path)
    fun vfsIsFile(path: String): Boolean = jsVfsIsFile(path)
    fun vfsLength(path: String): Long = jsVfsLength(path).toLong()
    fun vfsMkdirs(dirPath: String) = jsVfsMkdirs(dirPath)
    fun vfsReadBytes(path: String): ByteArray? = jsVfsReadBytes(path)?.toByteArray()
    fun vfsWriteBytes(path: String, bytes: ByteArray) = jsVfsWriteBytes(path, bytes.toJsUint8Array())
    fun vfsDelete(path: String): Boolean = jsVfsDelete(path)
    fun vfsMove(src: String, dst: String): Boolean = jsVfsMove(src, dst)
    fun vfsList(dirPath: String): List<String> =
        jsVfsList(dirPath).split('\n').filter { it.isNotBlank() }

    fun startSynth(): Boolean = jsStartSynth()
    fun stopSynth() = jsStopSynth()
    fun getSynthSampleRate(): Int = jsGetSynthSampleRate()
    fun setSynthMuted(muted: Boolean) = jsSetSynthMuted(muted)
    fun playNote(freqHz: Float, gain: Float, decayRate: Float) = jsPlayNote(freqHz, gain, decayRate)
    fun startSustained(id: Int, freqHz: Float, gain: Float, decayRate: Float) =
        jsStartSustained(id, freqHz, gain, decayRate)
    fun stopSustained(id: Int) = jsStopSustained(id)
    fun playError() = jsPlayError()
    fun clearSynth() = jsClearSynth()
    fun pollSpectrum(out: FloatArray) {
        if (out.size >= 3) {
            out[0] = jsLiveBass()
            out[1] = jsLiveMid()
            out[2] = jsLiveHigh()
        }
    }

    fun prepareTrack(filePath: String, muted: Boolean, onDone: (Boolean, String) -> Unit) =
        jsPrepareTrack(filePath, muted, onDone)
    fun startTrack(): Boolean = jsStartTrack()
    fun setTrackMuted(muted: Boolean) = jsSetTrackMuted(muted)
    fun pauseTrack() = jsPauseTrack()
    fun resumeTrack() = jsResumeTrack()
    fun stopTrack() = jsStopTrack()
    fun getTrackTimeSec(): Float = jsGetTrackTimeSec().toFloat()
    fun isTrackPlaying(): Boolean = jsIsTrackPlaying()
    fun isTrackCompleted(): Boolean = jsIsTrackCompleted()
    fun prepareStandby(filePath: String, muted: Boolean) = jsPrepareStandby(filePath, muted)
    fun activateStandby(): Boolean = jsActivateStandby()
    fun startPreviewClip(filePath: String, startSec: Float, durationSec: Float, onEnded: () -> Unit) =
        jsStartPreviewClip(filePath, startSec, durationSec, onEnded)
    fun stopPreviewClip() = jsStopPreviewClip()

    suspend fun pickAndStageAudioFile(destTrackId: String): PickedAudioPayload =
        suspendCoroutine { cont ->
            jsPickAndStage(destTrackId) { metaJson, pcm, jpeg, argb, chartsJson ->
                cont.resume(
                    PickedAudioPayload(
                        metaJson = metaJson,
                        pcm22050 = pcm?.toFloatArray(),
                        artJpegBytes = jpeg?.toByteArray(),
                        artArgbPixels = argb?.toIntArray(),
                        externalChartsJson = chartsJson,
                    ),
                )
            }
        }

    suspend fun stageDroppedFile(file: JsAny, destTrackId: String): PickedAudioPayload =
        suspendCoroutine { cont ->
            jsStageDropped(file, destTrackId) { metaJson, pcm, jpeg, argb, chartsJson ->
                cont.resume(
                    PickedAudioPayload(
                        metaJson = metaJson,
                        pcm22050 = pcm?.toFloatArray(),
                        artJpegBytes = jpeg?.toByteArray(),
                        artArgbPixels = argb?.toIntArray(),
                        externalChartsJson = chartsJson,
                    ),
                )
            }
        }

    fun onFileDropped(cb: ((JsAny) -> Unit)?) {
        if (cb != null) {
            jsOnFileDropped(cb)
        } else {
            jsClearFileDropped()
        }
    }

    suspend fun runMirDspWorker(
        pcmMono: FloatArray,
        sampleRate: Int,
        emitBeatThisMel: Boolean,
        onProgress: (Float) -> Unit = {},
    ): MirDspFrameFeatures? = suspendCoroutine { cont ->
        if (pcmMono.isEmpty()) {
            cont.resume(null)
            return@suspendCoroutine
        }
        jsRunMirDspWorker(
            pcm = pcmMono.toJsFloat32Array(),
            sampleRate = sampleRate,
            emitBeatThisMel = emitBeatThisMel,
            onProgress = onProgress,
        ) { ok, obj ->
            if (!ok || obj == null) {
                cont.resume(null)
                return@jsRunMirDspWorker
            }
            val frameCount = jsObjInt(obj, "frameCount")
            val durationSec = jsObjDouble(obj, "durationSec").toFloat()
            if (frameCount <= 0 || !durationSec.isFinite()) {
                cont.resume(null)
                return@jsRunMirDspWorker
            }
            fun readArr(key: String, expectedLen: Int): FloatArray? {
                val arr = jsObjF32(obj, key)?.toFloatArray() ?: return null
                if (arr.size != expectedLen) return null
                for (i in arr.indices) {
                    if (!arr[i].isFinite()) arr[i] = 0f
                }
                return arr
            }
            val onsetKick = readArr("onsetKick", frameCount)
            val onsetSnare = readArr("onsetSnare", frameCount)
            val onsetHat = readArr("onsetHat", frameCount)
            val onsetMelody = readArr("onsetMelody", frameCount)
            val harmonicEnergy = readArr("harmonicEnergy", frameCount)
            val percussiveEnergy = readArr("percussiveEnergy", frameCount)
            val spectralFlatness = readArr("spectralFlatness", frameCount)
            val pitchMidi = readArr("pitchMidi", frameCount)
            val pitchConfidence = readArr("pitchConfidence", frameCount)
            val visBass = readArr("visBass", frameCount)
            val visMid = readArr("visMid", frameCount)
            val visHigh = readArr("visHigh", frameCount)
            val chroma12 = readArr("chroma12", frameCount * 12)
            if (onsetKick == null || onsetSnare == null || onsetHat == null || onsetMelody == null ||
                harmonicEnergy == null || percussiveEnergy == null || spectralFlatness == null ||
                pitchMidi == null || pitchConfidence == null || visBass == null ||
                visMid == null || visHigh == null || chroma12 == null
            ) {
                cont.resume(null)
                return@jsRunMirDspWorker
            }
            val btFrames = jsObjInt(obj, "beatThisMelFrames").coerceAtLeast(0)
            val btMel = if (emitBeatThisMel && btFrames > 0) {
                readArr("beatThisMel128", btFrames * 128) ?: FloatArray(0)
            } else {
                FloatArray(0)
            }
            cont.resume(
                MirDspFrameFeatures(
                    frameCount = frameCount,
                    durationSec = durationSec,
                    onsetKick = onsetKick,
                    onsetSnare = onsetSnare,
                    onsetHat = onsetHat,
                    onsetMelody = onsetMelody,
                    harmonicEnergy = harmonicEnergy,
                    percussiveEnergy = percussiveEnergy,
                    spectralFlatness = spectralFlatness,
                    pitchMidi = pitchMidi,
                    pitchConfidence = pitchConfidence,
                    visBass = visBass,
                    visMid = visMid,
                    visHigh = visHigh,
                    chroma12 = chroma12,
                    beatThisMelFrames = if (btMel.isNotEmpty()) btFrames else 0,
                    beatThisMel128 = btMel,
                ),
            )
        }
    }

    suspend fun decodeAudioFromVfs(filePath: String): DecodedVfsAudio? =
        suspendCoroutine { cont ->
            jsDecodeAudioFromVfs(filePath) { ok, pcm, sr, dur ->
                if (ok && pcm != null) {
                    cont.resume(DecodedVfsAudio(pcm.toFloatArray(), sr, dur.toFloat()))
                } else {
                    cont.resume(null)
                }
            }
        }

    suspend fun runOnnxBeatWorker(mel128: FloatArray, numFrames: Int): OnnxWorkerOutput =
        suspendCoroutine { cont ->
            jsRunOnnx(mel128.toJsFloat32Array(), numFrames) { ok, gameplay, ms, beat, down, note, hold, chord ->
                cont.resume(
                    OnnxWorkerOutput(
                        ok = ok,
                        hasGameplayHeads = gameplay,
                        inferenceMs = ms.toLong(),
                        beatLogits = beat?.toFloatArray(),
                        downbeatLogits = down?.toFloatArray(),
                        noteLogits = note?.toFloatArray(),
                        holdLogits = hold?.toFloatArray(),
                        chordLogits = chord?.toFloatArray(),
                    ),
                )
            }
        }

    suspend fun fetchBinary(url: String): ByteArray? = suspendCoroutine { cont ->
        jsFetchBinary(url) { raw -> cont.resume(raw?.toByteArray()) }
    }

    suspend fun yieldToMain() = suspendCoroutine<Unit> { cont ->
        jsYieldToMain { cont.resume(Unit) }
    }

    fun vibrate(patternCsv: String) = jsVibrate(patternCsv)
    fun onAppBackground(cb: () -> Unit) = jsOnAppBackground(cb)
    fun notifyAppReady() = jsNotifyAppReady()
    fun lsGet(key: String): String? = jsLsGet(key)
    fun lsSet(key: String, value: String) = jsLsSet(key, value)
    fun exportJsonDownload(filename: String, jsonText: String) = jsExportJsonDownload(filename, jsonText)
    suspend fun pickJsonText(): String? = suspendCoroutine { cont ->
        jsPickJsonText { text -> cont.resume(text) }
    }
}
