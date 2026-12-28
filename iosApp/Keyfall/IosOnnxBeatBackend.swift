import Foundation
import KeyfallShared

#if canImport(onnxruntime_objc)
import onnxruntime_objc

/// On-device Keyfall-Net (`Beat This! small0` backbone + 3-channel gameplay head)
/// backed by `onnxruntime-objc` 1.22.0 static-shape `[1, 1500, 128]` inference.
/// Shares chunk-blending weights, sigmoid conversion, peak picking, and downbeat snapping
/// with Android via `KeyfallNetPostProcessor.shared`.
final class IosOnnxBeatBackend: NSObject, BeatInferenceBackend {
    private static let inputName = "input_spectrogram"
    private static let outBeat = "beat"
    private static let outDownbeat = "downbeat"
    private static let outNote = "note_onset"
    private static let outHold = "hold_sustain"
    private static let outChord = "chord_accent"

    private static let melBins = Int(KeyfallNetPostProcessor.shared.MEL_BINS)
    private static let chunkFrames = Int(KeyfallNetPostProcessor.shared.CHUNK_FRAMES)
    private static let overlapFrames = Int(KeyfallNetPostProcessor.shared.OVERLAP_FRAMES)

    private let lock = NSLock()
    private var env: ORTEnv?
    private var session: ORTSession?
    private var hasGameplayHeads = false
    private var initAttempted = false
    private var closed = false

    let backendName: String = KeyfallNetPostProcessor.shared.BACKEND_NAME

    var isAvailable: Bool {
        lock.lock()
        defer { lock.unlock() }
        return !closed && ensureInitializedLocked()
    }

    func predictBeatsAndDownbeats(
        logMel128Frames: KotlinFloatArray,
        numFrames: Int32
    ) -> MlBeatPrediction? {
        let frames = Int(numFrames)
        let needed = frames * Self.melBins
        if frames <= 0 || needed > Int(logMel128Frames.size) {
            return nil
        }

        let startNs = DispatchTime.now().uptimeNanoseconds

        var beatSum = [Float](repeating: 0, count: frames)
        var downSum = [Float](repeating: 0, count: frames)
        var weightSum = [Float](repeating: 0, count: frames)
        var noteSum: [Float]? = nil
        var holdSum: [Float]? = nil
        var chordSum: [Float]? = nil
        var withGameplay = false

        lock.lock()
        guard !closed, ensureInitializedLocked(), let ortSession = session else {
            lock.unlock()
            return nil
        }
        withGameplay = hasGameplayHeads
        if withGameplay {
            noteSum = [Float](repeating: 0, count: frames)
            holdSum = [Float](repeating: 0, count: frames)
            chordSum = [Float](repeating: 0, count: frames)
        }

        let requestedOutputs: Set<String> = withGameplay
            ? [Self.outBeat, Self.outDownbeat, Self.outNote, Self.outHold, Self.outChord]
            : [Self.outBeat, Self.outDownbeat]
        let inputShape: [NSNumber] = [1, NSNumber(value: Self.chunkFrames), NSNumber(value: Self.melBins)]
        let chunkTotalFloats = Self.chunkFrames * Self.melBins
        var chunkBuf = [Float](repeating: 0, count: chunkTotalFloats)

        let step = Self.chunkFrames - Self.overlapFrames
        var startFrame = 0
        var inferenceFailed = false

        while startFrame < frames {
            let validFrames = min(Self.chunkFrames, frames - startFrame)
            let isFirst = (startFrame == 0)
            let isLast = (startFrame + Self.chunkFrames >= frames)

            let copyCount = validFrames * Self.melBins
            let baseOffset = startFrame * Self.melBins
            for i in 0..<copyCount {
                chunkBuf[i] = logMel128Frames.get(index: Int32(baseOffset + i))
            }
            if copyCount < chunkTotalFloats {
                for i in copyCount..<chunkTotalFloats {
                    chunkBuf[i] = 0
                }
            }

            do {
                let rawData = chunkBuf.withUnsafeBufferPointer { Data(buffer: $0) }
                let inputTensor = try ORTValue(
                    tensorData: NSMutableData(data: rawData),
                    elementType: .float,
                    shape: inputShape
                )
                let outputs = try ortSession.run(
                    withInputs: [Self.inputName: inputTensor],
                    outputNames: requestedOutputs,
                    runOptions: nil
                )

                try Self.blendOutput(
                    outputs: outputs,
                    name: Self.outBeat,
                    validFrames: validFrames,
                    isFirst: isFirst,
                    isLast: isLast,
                    dstOffset: startFrame,
                    accumulator: &beatSum
                )
                try Self.blendOutput(
                    outputs: outputs,
                    name: Self.outDownbeat,
                    validFrames: validFrames,
                    isFirst: isFirst,
                    isLast: isLast,
                    dstOffset: startFrame,
                    accumulator: &downSum
                )
                if withGameplay,
                   var ns = noteSum,
                   var hs = holdSum,
                   var cs = chordSum {
                    try Self.blendOutput(
                        outputs: outputs,
                        name: Self.outNote,
                        validFrames: validFrames,
                        isFirst: isFirst,
                        isLast: isLast,
                        dstOffset: startFrame,
                        accumulator: &ns
                    )
                    try Self.blendOutput(
                        outputs: outputs,
                        name: Self.outHold,
                        validFrames: validFrames,
                        isFirst: isFirst,
                        isLast: isLast,
                        dstOffset: startFrame,
                        accumulator: &hs
                    )
                    try Self.blendOutput(
                        outputs: outputs,
                        name: Self.outChord,
                        validFrames: validFrames,
                        isFirst: isFirst,
                        isLast: isLast,
                        dstOffset: startFrame,
                        accumulator: &cs
                    )
                    noteSum = ns
                    holdSum = hs
                    chordSum = cs
                }

                for i in 0..<validFrames {
                    weightSum[startFrame + i] += KeyfallNetPostProcessor.shared.chunkBlendWeight(
                        localIdx: Int32(i),
                        validFrames: Int32(validFrames),
                        isFirst: isFirst,
                        isLast: isLast,
                        overlapFrames: Int32(Self.overlapFrames)
                    )
                }
            } catch {
                NSLog("W/IosOnnxBeatBackend: inference failed: %@", error.localizedDescription)
                inferenceFailed = true
                break
            }

            if isLast { break }
            startFrame += step
        }

        lock.unlock()
        if inferenceFailed { return nil }

        let beatLogits = Self.toNormalizedKotlinArray(sum: beatSum, weights: weightSum)
        let downLogits = Self.toNormalizedKotlinArray(sum: downSum, weights: weightSum)
        let noteLogits = noteSum.map { Self.toNormalizedKotlinArray(sum: $0, weights: weightSum) }
        let holdLogits = holdSum.map { Self.toNormalizedKotlinArray(sum: $0, weights: weightSum) }
        let chordLogits = chordSum.map { Self.toNormalizedKotlinArray(sum: $0, weights: weightSum) }

        let elapsedMs = Int64((DispatchTime.now().uptimeNanoseconds - startNs) / 1_000_000)
        return KeyfallNetPostProcessor.shared.buildPredictionFromLogits(
            beatLogits: beatLogits,
            downbeatLogits: downLogits,
            noteLogits: noteLogits,
            holdLogits: holdLogits,
            chordLogits: chordLogits,
            inferenceMs: elapsedMs,
            withGameplayHeads: withGameplay
        )
    }

    func close() {
        lock.lock()
        closed = true
        session = nil
        env = nil
        hasGameplayHeads = false
        lock.unlock()
    }

    private func ensureInitializedLocked() -> Bool {
        if session != nil && env != nil {
            return true
        }
        if initAttempted {
            return false
        }
        initAttempted = true

        guard let modelPath = Bundle.main.path(forResource: "keyfall_net_v1", ofType: "onnx") else {
            NSLog("W/IosOnnxBeatBackend: keyfall_net_v1.onnx not found in app bundle")
            return false
        }

        do {
            let ortEnv = try ORTEnv(loggingLevel: .warning)
            let options = try ORTSessionOptions()
            try options.setIntraOpNumThreads(4)
            try options.setGraphOptimizationLevel(.extended)

            let ortSession = try ORTSession(env: ortEnv, modelPath: modelPath, sessionOptions: options)
            let inputs = Set(try ortSession.inputNames())
            let outputs = Set(try ortSession.outputNames())
            guard inputs.contains(Self.inputName),
                  outputs.contains(Self.outBeat),
                  outputs.contains(Self.outDownbeat) else {
                NSLog("W/IosOnnxBeatBackend: unexpected model IO signature")
                return false
            }

            hasGameplayHeads = outputs.contains(Self.outNote) &&
                outputs.contains(Self.outHold) &&
                outputs.contains(Self.outChord)
            env = ortEnv
            session = ortSession
            NSLog("D/IosOnnxBeatBackend: initialized keyfall_net_v1.onnx (gameplayHeads=%d)", hasGameplayHeads ? 1 : 0)
            return true
        } catch {
            NSLog("W/IosOnnxBeatBackend: failed to initialize ONNX Runtime: %@", error.localizedDescription)
            session = nil
            env = nil
            return false
        }
    }

    private static func blendOutput(
        outputs: [String: ORTValue],
        name: String,
        validFrames: Int,
        isFirst: Bool,
        isLast: Bool,
        dstOffset: Int,
        accumulator: inout [Float]
    ) throws {
        guard let value = outputs[name] else {
            throw NSError(domain: "IosOnnxBeatBackend", code: 1, userInfo: [
                NSLocalizedDescriptionKey: "Missing ONNX output '\(name)'"
            ])
        }
        let data = try value.tensorData() as Data
        let floatCount = data.count / MemoryLayout<Float>.stride
        guard floatCount >= validFrames else {
            throw NSError(domain: "IosOnnxBeatBackend", code: 2, userInfo: [
                NSLocalizedDescriptionKey: "Output '\(name)' too small: \(floatCount) < \(validFrames)"
            ])
        }
        data.withUnsafeBytes { rawBuf in
            guard let ptr = rawBuf.bindMemory(to: Float.self).baseAddress else { return }
            for i in 0..<validFrames {
                let w = KeyfallNetPostProcessor.shared.chunkBlendWeight(
                    localIdx: Int32(i),
                    validFrames: Int32(validFrames),
                    isFirst: isFirst,
                    isLast: isLast,
                    overlapFrames: Int32(Self.overlapFrames)
                )
                accumulator[dstOffset + i] += ptr[i] * w
            }
        }
    }

    private static func toNormalizedKotlinArray(sum: [Float], weights: [Float]) -> KotlinFloatArray {
        let out = KotlinFloatArray(size: Int32(sum.count))
        for i in 0..<sum.count {
            let w = weights[i]
            out.set(index: Int32(i), value: w > 1e-6 ? (sum[i] / w) : 0)
        }
        return out
    }
}

#else

/// Stub used when `onnxruntime-objc` pod is absent (falls back cleanly to pure DSP grid).
final class IosOnnxBeatBackend: NSObject, BeatInferenceBackend {
    let backendName: String = "dsp_fallback"
    let isAvailable: Bool = false

    func predictBeatsAndDownbeats(
        logMel128Frames: KotlinFloatArray,
        numFrames: Int32
    ) -> MlBeatPrediction? {
        nil
    }

    func close() {}
}

#endif
