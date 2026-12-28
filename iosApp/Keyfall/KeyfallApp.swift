import Foundation
import KeyfallShared
import SwiftUI

private final class ProgressBox {
    let callback: (KotlinFloat) -> Void
    init(_ callback: @escaping (KotlinFloat) -> Void) {
        self.callback = callback
    }
}

private func cProgressTrampoline(progress: Float, userData: UnsafeMutableRawPointer?) {
    guard let userData else { return }
    let box = Unmanaged<ProgressBox>.fromOpaque(userData).takeUnretainedValue()
    box.callback(KotlinFloat(value: progress))
}

private func copyFloatArray(_ ptr: UnsafePointer<Float>?, count: Int) -> KotlinFloatArray {
    let arr = KotlinFloatArray(size: Int32(max(0, count)))
    guard let ptr, count > 0 else { return arr }
    for i in 0..<count {
        arr.set(index: Int32(i), value: ptr[i])
    }
    return arr
}

private func buildMirFeatures(from view: KfIosMirResultView) -> MirDspFrameFeatures {
    let frames = Int(view.frame_count)
    let btFrames = Int(view.bt_frame_count)
    return MirDspFrameFeatures(
        frameCount: view.frame_count,
        durationSec: view.duration_sec,
        onsetKick: copyFloatArray(view.onset_kick, count: frames),
        onsetSnare: copyFloatArray(view.onset_snare, count: frames),
        onsetHat: copyFloatArray(view.onset_hat, count: frames),
        onsetMelody: copyFloatArray(view.onset_melody, count: frames),
        harmonicEnergy: copyFloatArray(view.harmonic_energy, count: frames),
        percussiveEnergy: copyFloatArray(view.percussive_energy, count: frames),
        spectralFlatness: copyFloatArray(view.spectral_flatness, count: frames),
        pitchMidi: copyFloatArray(view.pitch_midi, count: frames),
        pitchConfidence: copyFloatArray(view.pitch_confidence, count: frames),
        visBass: copyFloatArray(view.vis_bass, count: frames),
        visMid: copyFloatArray(view.vis_mid, count: frames),
        visHigh: copyFloatArray(view.vis_high, count: frames),
        chroma12: copyFloatArray(view.chroma12, count: frames * 12),
        beatThisMelFrames: view.bt_frame_count,
        beatThisMel128: copyFloatArray(view.beat_this_mel128, count: btFrames * 128)
    )
}

private final class SwiftIosDspProvider: NSObject, IosNativeDspProvider {
    func createDspSession(inputSampleRate: Int32, emitBeatThisMel: Bool) -> Int64 {
        kf_ios_dsp_create(inputSampleRate, emitBeatThisMel ? 1 : 0)
    }

    func pushPcm(handle: Int64, pcm: KotlinFloatArray, offset: Int32, count: Int32) -> Int32 {
        let n = Int(count)
        let off = Int(offset)
        if handle == 0 || n <= 0 || off < 0 || off + n > Int(pcm.size) { return 0 }
        var buf = [Float](repeating: 0, count: n)
        for i in 0..<n {
            buf[i] = pcm.get(index: Int32(off + i))
        }
        return buf.withUnsafeBufferPointer { ptr in
            kf_ios_dsp_push_pcm(handle, ptr.baseAddress, 0, count)
        }
    }

    func finishDspSession(handle: Int64) -> MirDspFrameFeatures? {
        var view = KfIosMirResultView()
        guard kf_ios_dsp_finish(handle, &view) != 0 else { return nil }
        return buildMirFeatures(from: view)
    }

    func destroyDspSession(handle: Int64) {
        kf_ios_dsp_destroy(handle)
    }

    func analyzeAudioFile(
        filePath: String,
        maxSeconds: Float,
        emitBeatThisMel: Bool,
        onProgress: @escaping (KotlinFloat) -> Void
    ) -> MirDspFrameFeatures? {
        var view = KfIosMirResultView()
        let box = ProgressBox(onProgress)
        let userData = Unmanaged.passUnretained(box).toOpaque()
        let ok = filePath.withCString { cPath in
            kf_ios_dsp_analyze_file(
                cPath,
                maxSeconds,
                emitBeatThisMel ? 1 : 0,
                cProgressTrampoline,
                userData,
                &view
            )
        }
        guard ok != 0, view.engine_handle != 0 else {
            return nil
        }
        defer { kf_ios_dsp_destroy(view.engine_handle) }
        return buildMirFeatures(from: view)
    }

    func openMp3Decoder(filePath: String) -> Int64 {
        filePath.withCString { kf_ios_mp3_open($0) }
    }

    func readMp3Samples(handle: Int64, outMono: KotlinFloatArray, maxSamples: Int32) -> Int32 {
        let cap = min(Int(maxSamples), Int(outMono.size))
        guard handle != 0, cap > 0 else { return 0 }
        var buf = [Float](repeating: 0, count: cap)
        let read = buf.withUnsafeMutableBufferPointer { ptr in
            kf_ios_mp3_read_mono(handle, ptr.baseAddress, Int32(cap))
        }
        if read > 0 {
            for i in 0..<Int(read) {
                outMono.set(index: Int32(i), value: buf[i])
            }
        }
        return read
    }

    func getMp3SampleRate(handle: Int64) -> Int32 {
        kf_ios_mp3_get_sample_rate(handle)
    }

    func closeMp3Decoder(handle: Int64) {
        kf_ios_mp3_close(handle)
    }

    func testPffftRealSpectrum(input: KotlinFloatArray) -> KotlinFloatArray {
        let n = Int(input.size)
        guard n >= 32 else { return KotlinFloatArray(size: 0) }
        var inBuf = [Float](repeating: 0, count: n)
        for i in 0..<n { inBuf[i] = input.get(index: Int32(i)) }
        let outCap = n / 2 + 1
        var outBuf = [Float](repeating: 0, count: outCap)
        let written = inBuf.withUnsafeBufferPointer { inPtr in
            outBuf.withUnsafeMutableBufferPointer { outPtr in
                kf_ios_pffft_real_spectrum(inPtr.baseAddress, Int32(n), outPtr.baseAddress, Int32(outCap))
            }
        }
        let result = KotlinFloatArray(size: max(0, written))
        for i in 0..<Int(max(0, written)) {
            result.set(index: Int32(i), value: outBuf[i])
        }
        return result
    }
}

private final class SwiftIosSynthProvider: NSObject, IosNativeSynthProvider {
    func start() -> Bool { kf_ios_synth_start() != 0 }
    func stop() { kf_ios_synth_stop() }
    func getSampleRate() -> Int32 { kf_ios_synth_get_sample_rate() }
    func setMuted(muted: Bool) { kf_ios_synth_set_muted(muted ? 1 : 0) }
    func playNote(freqHz: Float, gain: Float, decayRate: Float) {
        kf_ios_synth_play_note(freqHz, gain, decayRate)
    }
    func startSustained(voiceId: Int32, freqHz: Float, gain: Float, decayRate: Float) {
        kf_ios_synth_start_sustained(voiceId, freqHz, gain, decayRate)
    }
    func stopSustained(voiceId: Int32) { kf_ios_synth_stop_sustained(voiceId) }
    func playError() { kf_ios_synth_play_error() }
    func clear() { kf_ios_synth_clear() }
    func pollSpectrum(outBands: KotlinFloatArray) {
        guard outBands.size >= 3 else { return }
        var bands: [Float] = [0, 0, 0]
        kf_ios_synth_poll_spectrum(&bands)
        outBands.set(index: 0, value: bands[0])
        outBands.set(index: 1, value: bands[1])
        outBands.set(index: 2, value: bands[2])
    }
}

private final class SwiftIosDecoderProvider: NSObject, IosAudioDecoderProvider {
    func openDecoder(filePath: String) -> Int64 {
        let ptr = filePath.withCString { kf_ios_decoder_open($0) }
        guard let ptr else { return 0 }
        return Int64(Int(bitPattern: ptr))
    }

    func getSampleRate(handle: Int64) -> Int32 {
        guard handle != 0, let ptr = OpaquePointer(bitPattern: Int(handle)) else { return 0 }
        return kf_ios_decoder_get_sample_rate(ptr)
    }

    func getDurationSec(handle: Int64) -> Float {
        guard handle != 0, let ptr = OpaquePointer(bitPattern: Int(handle)) else { return 0 }
        return kf_ios_decoder_get_duration_sec(ptr)
    }

    func readMonoFloat(handle: Int64, outBuffer: KotlinFloatArray, maxSamples: Int32) -> Int32 {
        let cap = min(Int(maxSamples), Int(outBuffer.size))
        guard handle != 0, cap > 0, let ptr = OpaquePointer(bitPattern: Int(handle)) else { return 0 }
        var buf = [Float](repeating: 0, count: cap)
        let read = buf.withUnsafeMutableBufferPointer { outPtr in
            kf_ios_decoder_read_mono(ptr, outPtr.baseAddress, Int32(cap))
        }
        if read > 0 {
            for i in 0..<Int(read) {
                outBuffer.set(index: Int32(i), value: buf[i])
            }
        }
        return read
    }

    func closeDecoder(handle: Int64) {
        guard handle != 0, let ptr = OpaquePointer(bitPattern: Int(handle)) else { return }
        kf_ios_decoder_close(ptr)
    }
}

private struct ComposeHostView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

@main
struct KeyfallApp: App {
    private let dspProvider = SwiftIosDspProvider()
    private let synthProvider = SwiftIosSynthProvider()
    private let decoderProvider = SwiftIosDecoderProvider()
    private let mlBackend = IosOnnxBeatBackend()

    init() {
        MainViewControllerKt.registerHostBridges(
            dspProvider: dspProvider,
            synthProvider: synthProvider,
            decoderProvider: decoderProvider,
            mlBackend: mlBackend
        )
    }

    var body: some Scene {
        WindowGroup {
            ComposeHostView()
                .ignoresSafeArea()
        }
    }
}
