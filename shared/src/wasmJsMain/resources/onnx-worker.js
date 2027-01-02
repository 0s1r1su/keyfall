/* Classic Web Worker for Keyfall-Net ONNX Runtime Web inference.
 * Uses self-hosted onnxruntime-web@1.22.0 with numThreads=1 + SIMD so
 * GitHub Pages hosting works without COOP/COEP cross-origin isolation headers.
 */
'use strict';

const MODEL_CACHE = 'keyfall-models-v1';
const MODEL_URL = new URL('./models/keyfall_net_v1.onnx', self.location.href).href;
const ORT_DIR = new URL('./ort/', self.location.href).href;
const CHUNK_FRAMES = 1500;
const OVERLAP_FRAMES = 300;
const MEL_BINS = 128;

let sessionPromise = null;
let ortLoaded = false;

function ensureOrt() {
  if (ortLoaded) return;
  try {
    importScripts('./ort/ort.wasm.min.js');
    ort.env.wasm.wasmPaths = ORT_DIR;
  } catch (err) {
    throw new Error('Failed to load bundled ONNX Runtime (./ort/ort.wasm.min.js): ' + (err && err.message ? err.message : String(err)));
  }
  ort.env.wasm.numThreads = 1;
  ort.env.wasm.simd = true;
  ortLoaded = true;
}

async function fetchModelBytes() {
  if (typeof caches !== 'undefined') {
    try {
      const cache = await caches.open(MODEL_CACHE);
      const cached = await cache.match(MODEL_URL);
      if (cached && cached.ok) {
        return new Uint8Array(await cached.arrayBuffer());
      }
      const resp = await fetch(MODEL_URL);
      if (!resp.ok) throw new Error('HTTP ' + resp.status);
      await cache.put(MODEL_URL, resp.clone()).catch(() => {});
      return new Uint8Array(await resp.arrayBuffer());
    } catch (e) {
      // Fall through to plain fetch
    }
  }
  const resp = await fetch(MODEL_URL);
  if (!resp.ok) throw new Error('Failed to fetch ONNX model: HTTP ' + resp.status);
  return new Uint8Array(await resp.arrayBuffer());
}

async function getSession() {
  if (!sessionPromise) {
    sessionPromise = (async () => {
      ensureOrt();
      const bytes = await fetchModelBytes();
      const session = await ort.InferenceSession.create(bytes, {
        executionProviders: ['wasm'],
        graphOptimizationLevel: 'extended',
      });
      const inputNames = session.inputNames || [];
      const outputNames = session.outputNames || [];
      if (!inputNames.includes('input_spectrogram') ||
          !outputNames.includes('beat') ||
          !outputNames.includes('downbeat')) {
        throw new Error('Unexpected ONNX model IO signature');
      }
      const hasGameplayHeads =
        outputNames.includes('note_onset') &&
        outputNames.includes('hold_sustain') &&
        outputNames.includes('chord_accent');
      return { session, hasGameplayHeads };
    })().catch((err) => {
      sessionPromise = null;
      throw err;
    });
  }
  return sessionPromise;
}

function chunkBlendWeight(localIdx, validFrames, isFirst, isLast) {
  if (OVERLAP_FRAMES <= 1) return 1.0;
  let w = 1.0;
  if (!isFirst && localIdx < OVERLAP_FRAMES) {
    w = Math.min(w, 0.05 + 0.95 * (localIdx / (OVERLAP_FRAMES - 1)));
  }
  if (!isLast && localIdx >= validFrames - OVERLAP_FRAMES) {
    const distEnd = Math.max(0, validFrames - 1 - localIdx);
    w = Math.min(w, 0.05 + 0.95 * (distEnd / (OVERLAP_FRAMES - 1)));
  }
  return w;
}

function normalizeBlended(sum, weights) {
  const out = new Float32Array(sum.length);
  for (let i = 0; i < sum.length; i++) {
    out[i] = weights[i] > 1e-6 ? sum[i] / weights[i] : -10.0;
  }
  return out;
}

let queue = Promise.resolve();

self.addEventListener('message', (event) => {
  const data = event.data || {};
  if (data.type !== 'infer') return;
  queue = queue.then(() => runInference(data));
});

async function runInference({ requestId, melBuffer, numFrames }) {
  const t0 = performance.now();
  try {
    const { session, hasGameplayHeads } = await getSession();
    const mel = new Float32Array(melBuffer);
    if (numFrames <= 0 || numFrames * MEL_BINS > mel.length) {
      throw new Error('Invalid mel tensor dimensions');
    }

    const beatSum = new Float32Array(numFrames);
    const downSum = new Float32Array(numFrames);
    const weightSum = new Float32Array(numFrames);
    const noteSum = hasGameplayHeads ? new Float32Array(numFrames) : null;
    const holdSum = hasGameplayHeads ? new Float32Array(numFrames) : null;
    const chordSum = hasGameplayHeads ? new Float32Array(numFrames) : null;

    const chunkBuf = new Float32Array(CHUNK_FRAMES * MEL_BINS);
    const step = CHUNK_FRAMES - OVERLAP_FRAMES;
    const totalChunks = numFrames <= CHUNK_FRAMES
      ? 1
      : Math.ceil((numFrames - CHUNK_FRAMES) / step) + 1;
    let doneChunks = 0;
    let start = 0;

    while (start < numFrames) {
      const validFrames = Math.min(CHUNK_FRAMES, numFrames - start);
      const isFirst = start === 0;
      const isLast = start + CHUNK_FRAMES >= numFrames;

      const copyFloats = validFrames * MEL_BINS;
      chunkBuf.fill(0);
      chunkBuf.set(mel.subarray(start * MEL_BINS, start * MEL_BINS + copyFloats), 0);

      const inputTensor = new ort.Tensor('float32', chunkBuf, [1, CHUNK_FRAMES, MEL_BINS]);
      const outputs = await session.run({ input_spectrogram: inputTensor });

      const beatData = outputs.beat.data;
      const downData = outputs.downbeat.data;
      const noteData = hasGameplayHeads ? outputs.note_onset.data : null;
      const holdData = hasGameplayHeads ? outputs.hold_sustain.data : null;
      const chordData = hasGameplayHeads ? outputs.chord_accent.data : null;

      for (let i = 0; i < validFrames; i++) {
        const w = chunkBlendWeight(i, validFrames, isFirst, isLast);
        const dst = start + i;
        beatSum[dst] += beatData[i] * w;
        downSum[dst] += downData[i] * w;
        if (hasGameplayHeads) {
          noteSum[dst] += noteData[i] * w;
          holdSum[dst] += holdData[i] * w;
          chordSum[dst] += chordData[i] * w;
        }
        weightSum[dst] += w;
      }

      if (typeof inputTensor.dispose === 'function') inputTensor.dispose();
      for (const k of Object.keys(outputs)) {
        if (outputs[k] && typeof outputs[k].dispose === 'function') outputs[k].dispose();
      }
      doneChunks++;
      self.postMessage({
        type: 'progress',
        requestId,
        doneChunks,
        totalChunks,
      });
      if (isLast) break;
      start += step;
    }

    const beatLogits = normalizeBlended(beatSum, weightSum);
    const downbeatLogits = normalizeBlended(downSum, weightSum);
    const noteLogits = hasGameplayHeads ? normalizeBlended(noteSum, weightSum) : null;
    const holdLogits = hasGameplayHeads ? normalizeBlended(holdSum, weightSum) : null;
    const chordLogits = hasGameplayHeads ? normalizeBlended(chordSum, weightSum) : null;

    const transfers = [beatLogits.buffer, downbeatLogits.buffer];
    if (noteLogits) transfers.push(noteLogits.buffer);
    if (holdLogits) transfers.push(holdLogits.buffer);
    if (chordLogits) transfers.push(chordLogits.buffer);

    self.postMessage(
      {
        type: 'result',
        requestId,
        ok: true,
        hasGameplayHeads,
        inferenceMs: Math.max(0, Math.round(performance.now() - t0)),
        beatLogits: beatLogits.buffer,
        downbeatLogits: downbeatLogits.buffer,
        noteLogits: noteLogits ? noteLogits.buffer : null,
        holdLogits: holdLogits ? holdLogits.buffer : null,
        chordLogits: chordLogits ? chordLogits.buffer : null,
      },
      transfers
    );
  } catch (err) {
    self.postMessage({
      type: 'result',
      requestId,
      ok: false,
      error: err && err.message ? err.message : String(err),
    });
  }
}
