/* Keyfall PWA Browser Host Runtime (window.KeyfallHost)
 * - IndexedDB VFS (small_files hydrated in RAM, audio_blobs kept lazy on disk + size index)
 * - WebAudio AudioWorklet 14+4 voice wavetable piano synth + 512-pt live FFT (ScriptProcessor fallback)
 * - Sample-accurate dual-deck AudioBufferSourceNode player + 10s preview clip player
 * - Audio file picker + ID3v2 / MP4 ilst / FLAC VORBIS_COMMENT+PICTURE parser + <canvas> cover resizer
 * - OfflineAudioContext 22,050 Hz mono decoder
 * - Dedicated Classic Web Worker client for Keyfall-Net ONNX Runtime Web
 * - Safe haptics, scheduler.yield() slicing, lifecycle hooks, splash dismissal
 */
'use strict';

(function () {
  const DB_NAME = 'keyfall_vfs_db';
  const DB_VERSION = 1;
  const SMALL_STORE = 'small_files';
  const AUDIO_STORE = 'audio_blobs';
  const AUDIO_META_STORE = 'audio_meta';
  const MAX_ANALYZE_SEC = 1200;
  const TARGET_SR = 22050;
  const MAX_THUMB_PX = 384;
  const PALETTE_PX = 64;

  // ---------------------------------------------------------------------------
  // IndexedDB VFS
  // ---------------------------------------------------------------------------
  let db = null;
  let vfsReady = false;
  const smallFiles = new Map(); // path -> Uint8Array
  const audioLengths = new Map(); // path -> number
  const knownDirs = new Set(['', 'custom_tracks', 'custom_tracks/charts']);

  function normPath(p) {
    if (!p) return '';
    return String(p).replace(/\\/g, '/').replace(/\/+/g, '/').replace(/^\/+/, '').replace(/\/+$/, '');
  }

  function isAudioBlobPath(p) {
    const n = normPath(p);
    if (!n.startsWith('custom_tracks/')) return false;
    return /\.(mp3|m4a|aac|wav|flac|ogg|opus|aiff|aif|webm|caf)$/i.test(n);
  }

  function addParents(p) {
    let idx = p.lastIndexOf('/');
    while (idx > 0) {
      const dir = p.slice(0, idx);
      knownDirs.add(dir);
      idx = dir.lastIndexOf('/');
    }
  }

  function openVfsDb() {
    return new Promise((resolve, reject) => {
      if (typeof indexedDB === 'undefined') {
        reject(new Error('IndexedDB unavailable'));
        return;
      }
      const req = indexedDB.open(DB_NAME, DB_VERSION);
      req.onupgradeneeded = () => {
        const d = req.result;
        if (!d.objectStoreNames.contains(SMALL_STORE)) d.createObjectStore(SMALL_STORE);
        if (!d.objectStoreNames.contains(AUDIO_STORE)) d.createObjectStore(AUDIO_STORE);
        if (!d.objectStoreNames.contains(AUDIO_META_STORE)) d.createObjectStore(AUDIO_META_STORE);
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error || new Error('Failed to open IndexedDB'));
    });
  }

  function idbGet(storeName, key) {
    return new Promise((resolve, reject) => {
      if (!db) { resolve(null); return; }
      const tx = db.transaction(storeName, 'readonly');
      const req = tx.objectStore(storeName).get(key);
      req.onsuccess = () => resolve(req.result !== undefined ? req.result : null);
      req.onerror = () => reject(req.error);
    });
  }

  function idbPut(storeName, key, val) {
    if (!db) return Promise.resolve();
    return new Promise((resolve) => {
      try {
        const tx = db.transaction(storeName, 'readwrite');
        tx.objectStore(storeName).put(val, key);
        tx.oncomplete = () => resolve();
        tx.onerror = () => resolve();
      } catch {
        resolve();
      }
    });
  }

  function idbDelete(storeName, key) {
    if (!db) return Promise.resolve();
    return new Promise((resolve) => {
      try {
        const tx = db.transaction(storeName, 'readwrite');
        tx.objectStore(storeName).delete(key);
        tx.oncomplete = () => resolve();
        tx.onerror = () => resolve();
      } catch {
        resolve();
      }
    });
  }

  function idbReadAllEntries(storeName) {
    return new Promise((resolve) => {
      if (!db) { resolve([]); return; }
      const out = [];
      const tx = db.transaction(storeName, 'readonly');
      const req = tx.objectStore(storeName).openCursor();
      req.onsuccess = (ev) => {
        const cursor = ev.target.result;
        if (cursor) {
          out.push([String(cursor.key), cursor.value]);
          cursor.continue();
        } else {
          resolve(out);
        }
      };
      req.onerror = () => resolve(out);
    });
  }

  function initVfs(callback) {
    if (vfsReady) {
      callback(true);
      return;
    }
    openVfsDb()
      .then(async (opened) => {
        db = opened;
        const [smallEntries, metaEntries] = await Promise.all([
          idbReadAllEntries(SMALL_STORE),
          idbReadAllEntries(AUDIO_META_STORE),
        ]);
        for (const [k, v] of smallEntries) {
          const nk = normPath(k);
          const bytes = v instanceof Uint8Array ? v : new Uint8Array(v);
          smallFiles.set(nk, bytes);
          addParents(nk);
        }
        for (const [k, len] of metaEntries) {
          const nk = normPath(k);
          audioLengths.set(nk, Number(len) || 0);
          addParents(nk);
        }
        vfsReady = true;
        if (navigator.storage && typeof navigator.storage.persist === 'function') {
          navigator.storage.persist().catch(() => {});
        }
        callback(true);
      })
      .catch(() => {
        // Fallback to RAM-only VFS if IndexedDB is blocked (e.g., restricted private mode)
        vfsReady = true;
        callback(false);
      });
  }

  function vfsExists(path) {
    const n = normPath(path);
    return smallFiles.has(n) || audioLengths.has(n) || knownDirs.has(n);
  }

  function vfsIsFile(path) {
    const n = normPath(path);
    return smallFiles.has(n) || audioLengths.has(n);
  }

  function vfsLength(path) {
    const n = normPath(path);
    const s = smallFiles.get(n);
    if (s) return s.byteLength;
    const a = audioLengths.get(n);
    if (a !== undefined) return a;
    return 0;
  }

  function vfsMkdirs(dirPath) {
    const n = normPath(dirPath);
    if (!n) return;
    knownDirs.add(n);
    addParents(n);
  }

  function vfsReadBytes(path) {
    const n = normPath(path);
    return smallFiles.get(n) || null;
  }

  function vfsWriteBytes(path, bytes) {
    const n = normPath(path);
    const copy = bytes instanceof Uint8Array ? new Uint8Array(bytes) : new Uint8Array(bytes || 0);
    addParents(n);
    if (isAudioBlobPath(n)) {
      audioLengths.set(n, copy.byteLength);
      idbPut(AUDIO_STORE, n, copy);
      idbPut(AUDIO_META_STORE, n, copy.byteLength);
    } else {
      smallFiles.set(n, copy);
      idbPut(SMALL_STORE, n, copy);
    }
  }

  function vfsDelete(path) {
    const n = normPath(path);
    let removed = false;
    if (smallFiles.delete(n)) {
      removed = true;
      idbDelete(SMALL_STORE, n);
    }
    if (audioLengths.delete(n)) {
      removed = true;
      idbDelete(AUDIO_STORE, n);
      idbDelete(AUDIO_META_STORE, n);
      decodedCache.delete(n);
    }
    return removed;
  }

  function vfsMove(src, dst) {
    const s = normPath(src);
    const d = normPath(dst);
    if (!s || !d) return false;
    if (smallFiles.has(s)) {
      const data = smallFiles.get(s);
      smallFiles.delete(s);
      idbDelete(SMALL_STORE, s);
      smallFiles.set(d, data);
      addParents(d);
      idbPut(SMALL_STORE, d, data);
      return true;
    }
    if (audioLengths.has(s)) {
      const len = audioLengths.get(s);
      audioLengths.delete(s);
      audioLengths.set(d, len);
      addParents(d);
      idbGet(AUDIO_STORE, s).then((blob) => {
        if (blob) {
          idbPut(AUDIO_STORE, d, blob);
          idbPut(AUDIO_META_STORE, d, len);
        }
        idbDelete(AUDIO_STORE, s);
        idbDelete(AUDIO_META_STORE, s);
      }).catch(() => {});
      return true;
    }
    return false;
  }

  function vfsList(dirPath) {
    const base = normPath(dirPath);
    const prefix = base ? base + '/' : '';
    const seen = new Set();
    const collect = (k) => {
      if (!k.startsWith(prefix)) return;
      const rest = k.slice(prefix.length);
      if (!rest) return;
      const slash = rest.indexOf('/');
      const name = slash >= 0 ? rest.slice(0, slash) : rest;
      if (name) seen.add(prefix + name);
    };
    for (const k of smallFiles.keys()) collect(k);
    for (const k of audioLengths.keys()) collect(k);
    return Array.from(seen).join('\n');
  }

  // ---------------------------------------------------------------------------
  // WebAudio Context, Playback Session & AudioWorklet Wavetable Synth (14 + 4)
  // ---------------------------------------------------------------------------
  let audioCtx = null;
  let synthNode = null;
  let synthStarted = false;
  let synthStarting = false;
  let synthMuted = false;
  let synthSampleRate = 48000;
  let liveBass = 0;
  let liveMid = 0;
  let liveHigh = 0;
  const pendingSynthCmds = [];
  let scriptProcessorFallback = null;

  // Embedded AudioWorklet code mirroring CommonWavetableSynthEngine / OboeSynthEngine 1:1
  const SYNTH_WORKLET_SOURCE = `
    class KeyfallSynthProcessor extends AudioWorkletProcessor {
      constructor() {
        super();
        this.sr = sampleRate || 48000;
        this.maxVoices = 14;
        this.totalSlots = 18;
        this.tableSize = 2048;
        this.tableMask = 2047;
        this.sine = new Float32Array(2048);
        for (let i = 0; i < 2048; i++) this.sine[i] = Math.sin((2 * Math.PI * i) / 2048);
        this.stealStep = 1 / Math.max(1, this.sr * 0.005);
        this.damperStep = 1 / Math.max(1, this.sr * 0.14);
        this.muted = false;
        this.timbre = 0;
        this.slots = [];
        for (let i = 0; i < this.totalSlots; i++) {
          this.slots.push({
            active: false, dead: true, id: 0, phase: 0, inc: 0, isError: false, timbre: 0,
            elapsed: 0, attack: 1, gain: 0, env: 0, decay: 1, bright: 1, brightDecay: 1,
            released: false, relGain: 1, relStep: 0, stealing: false
          });
        }
        // 512-pt Hann FFT state
        this.fftSize = 512;
        this.ring = new Float32Array(512);
        this.ringWrite = 0;
        this.hopCounter = 0;
        this.hopSize = Math.max(128, Math.min(512, Math.floor(this.sr / 60)));
        this.win = new Float32Array(512);
        this.bitRev = new Int32Array(512);
        this.re = new Float32Array(512);
        this.im = new Float32Array(512);
        this.tCos = new Float32Array(256);
        this.tSin = new Float32Array(256);
        for (let i = 0; i < 512; i++) {
          this.win[i] = 0.5 - 0.5 * Math.cos((2 * Math.PI * i) / 511);
          let r = 0, x = i;
          for (let b = 0; b < 9; b++) { r = (r << 1) | (x & 1); x >>= 1; }
          this.bitRev[i] = r;
        }
        for (let i = 0; i < 256; i++) {
          const a = (-2 * Math.PI * i) / 512;
          this.tCos[i] = Math.cos(a);
          this.tSin[i] = Math.sin(a);
        }
        this.agcB = 0.12; this.agcM = 0.10; this.agcH = 0.06;
        this.errorFreqs = [123.47, 130.81, 185.0];

        this.port.onmessage = (ev) => {
          const m = ev.data;
          if (!m) return;
          switch (m.t) {
            case 'mute':
              this.muted = !!m.v;
              if (this.muted) this.clearSlots();
              break;
            case 'timbre':
              this.timbre = (m.v | 0) & 3;
              break;
            case 'note':
              if (!this.muted) this.trigger(0, m.f, false, m.g, m.d);
              break;
            case 'sus_on':
              if (!this.muted) this.trigger(m.id, m.f, false, m.g, m.d);
              break;
            case 'sus_off':
              for (let s = 0; s < this.totalSlots; s++) {
                const sl = this.slots[s];
                if (sl.active && !sl.dead && sl.id === m.id && !sl.released) {
                  sl.released = true;
                  sl.relStep = this.damperStep;
                }
              }
              break;
            case 'err':
              if (!this.muted) {
                for (let k = 0; k < 3; k++) this.trigger(0, this.errorFreqs[k], true, 0.18, 7.5);
              }
              break;
            case 'clear':
              this.clearSlots();
              break;
          }
        };
      }
      clearSlots() {
        for (let s = 0; s < this.totalSlots; s++) {
          this.slots[s].active = false;
          this.slots[s].dead = true;
        }
      }
      acquireSlot() {
        let q = this.slots[0], qLvl = Infinity;
        for (let i = 0; i < this.maxVoices; i++) {
          const sl = this.slots[i];
          if (!sl.active || sl.dead) return sl;
          const lvl = sl.env * sl.gain * sl.relGain;
          if (lvl < qLvl) { qLvl = lvl; q = sl; }
        }
        let tail = this.slots[this.maxVoices], tLvl = Infinity;
        for (let i = this.maxVoices; i < this.totalSlots; i++) {
          const sl = this.slots[i];
          if (!sl.active || sl.dead) { tail = sl; break; }
          const lvl = sl.env * sl.gain * sl.relGain;
          if (lvl < tLvl) { tLvl = lvl; tail = sl; }
        }
        Object.assign(tail, q, { released: true, relStep: this.stealStep, stealing: true, active: true, dead: false });
        return q;
      }
      trigger(id, freq, isError, gain, decayRate) {
        const sl = this.acquireSlot();
        sl.active = true; sl.dead = false; sl.id = id | 0;
        sl.phase = 0;
        sl.inc = Math.max(0, Math.min(0.49, (isFinite(freq) ? freq : 0) / this.sr));
        sl.isError = !!isError;
        sl.timbre = this.timbre;
        sl.elapsed = 0;
        sl.attack = Math.max(1, Math.floor(this.sr * 0.005));
        sl.gain = isFinite(gain) && gain > 0 ? gain : 0;
        sl.env = 1;
        sl.decay = Math.exp(-(isFinite(decayRate) ? decayRate : 4.6) / this.sr);
        sl.bright = 1;
        sl.brightDecay = Math.exp(-6.5 / this.sr);
        sl.released = false; sl.relGain = 1; sl.relStep = 0; sl.stealing = false;
      }
      sampleSine(p) {
        const w = p - Math.floor(p);
        const sc = w * 2048;
        const i0 = sc | 0;
        const a = this.sine[i0 & 2047];
        const b = this.sine[(i0 + 1) & 2047];
        return a + (b - a) * (sc - i0);
      }
      computeFft() {
        for (let i = 0; i < 512; i++) {
          const rev = this.bitRev[i];
          this.re[rev] = this.ring[(this.ringWrite + i) & 511] * this.win[i];
          this.im[rev] = 0;
        }
        for (let sz = 2; sz <= 512; sz <<= 1) {
          const half = sz >> 1, step = 512 / sz;
          for (let bs = 0; bs < 512; bs += sz) {
            let ti = 0;
            for (let k = 0; k < half; k++) {
              const e = bs + k, o = e + half;
              const wr = this.tCos[ti], wi = this.tSin[ti];
              const tr = wr * this.re[o] - wi * this.im[o];
              const tI = wr * this.im[o] + wi * this.re[o];
              this.re[o] = this.re[e] - tr; this.im[o] = this.im[e] - tI;
              this.re[e] += tr; this.im[e] += tI;
              ti += step;
            }
          }
        }
        const binHz = this.sr / 512;
        const b0 = Math.max(1, Math.min(252, (20 / binHz) | 0));
        const bMax = Math.max(b0, Math.min(253, (250 / binHz) | 0));
        const mMax = Math.max(bMax + 1, Math.min(254, (4000 / binHz) | 0));
        const hMax = Math.max(mMax + 1, Math.min(255, (16000 / binHz) | 0));
        let sb = 0, sm = 0, sh = 0;
        for (let k = b0; k <= hMax; k++) {
          const m = Math.hypot(this.re[k], this.im[k]) * (2 / 512);
          if (k <= bMax) sb += m; else if (k <= mMax) sm += m; else sh += m;
        }
        const rb = Math.log(1 + (sb / Math.max(1, bMax - b0 + 1)) * 24);
        const rm = Math.log(1 + (sm / Math.max(1, mMax - bMax)) * 24);
        const rh = Math.log(1 + (sh / Math.max(1, hMax - mMax)) * 24);
        this.agcB = Math.max(0.06, Math.max(rb, this.agcB * 0.992));
        this.agcM = Math.max(0.05, Math.max(rm, this.agcM * 0.992));
        this.agcH = Math.max(0.03, Math.max(rh, this.agcH * 0.992));
        this.port.postMessage([
          Math.max(0, Math.min(1, rb / this.agcB)),
          Math.max(0, Math.min(1, rm / this.agcM)),
          Math.max(0, Math.min(1, rh / this.agcH)),
        ]);
      }
      process(inputs, outputs) {
        const out = outputs[0];
        if (!out || !out[0]) return true;
        const ch0 = out[0];
        const ch1 = out[1];
        const n = ch0.length;
        if (this.muted) {
          ch0.fill(0);
          if (ch1) ch1.fill(0);
          return true;
        }
        let any = false;
        for (let s = 0; s < this.totalSlots; s++) {
          if (this.slots[s].active && !this.slots[s].dead) { any = true; break; }
        }
        if (!any) {
          ch0.fill(0);
          if (ch1) ch1.fill(0);
          return true;
        }
        for (let i = 0; i < n; i++) {
          let mix = 0;
          for (let s = 0; s < this.totalSlots; s++) {
            const sl = this.slots[s];
            if (!sl.active || sl.dead) continue;
            const atk = sl.elapsed < sl.attack ? sl.elapsed / sl.attack : 1;
            let env = atk * sl.env;
            if (sl.released) {
              sl.relGain = Math.max(0, sl.relGain - sl.relStep);
              env *= sl.relGain;
            }
            if ((sl.released && sl.relGain <= 0) ||
                (!sl.stealing && env < 0.0012 && sl.elapsed > sl.attack)) {
              sl.dead = true; sl.active = false; continue;
            }
            const p = sl.phase;
            let smp;
            if (sl.isError) {
              smp = (this.sampleSine(p) + 0.5 * this.sampleSine(p * 2) + 0.35 * this.sampleSine(p * 3)) * 0.6;
            } else {
              const b = sl.bright;
              switch (sl.timbre) {
                case 1: // RHODES_EP
                  smp = this.sampleSine(p) * 0.72 +
                        this.sampleSine(p * 2) * 0.19 * b +
                        this.sampleSine(p * 3) * 0.06 * b * b +
                        this.sampleSine(p * 7) * 0.03 * b;
                  break;
                case 2: // MUSIC_BOX
                  smp = this.sampleSine(p) * 0.52 +
                        this.sampleSine(p * 2) * 0.24 +
                        this.sampleSine(p * 3) * 0.14 * b +
                        this.sampleSine(p * 5.4) * 0.10 * b;
                  break;
                case 3: // NEON_SYNTH
                  smp = this.sampleSine(p) * 0.46 +
                        this.sampleSine(p * 2) * 0.24 +
                        this.sampleSine(p * 3) * 0.15 +
                        this.sampleSine(p * 4) * 0.10 * b +
                        this.sampleSine(p * 5) * 0.05 * b;
                  break;
                default: // GRAND_PIANO
                  smp = this.sampleSine(p) * 0.62 +
                        this.sampleSine(p * 2) * 0.24 * (0.4 + 0.6 * b) +
                        this.sampleSine(p * 3) * 0.10 * b +
                        this.sampleSine(p * 4) * 0.04 * b;
                  break;
              }
            }
            mix += smp * env * sl.gain;
            sl.phase += sl.inc;
            if (sl.phase >= 1) sl.phase -= 1;
            sl.env *= sl.decay;
            sl.bright *= sl.brightDecay;
            if (sl.bright < 1e-5) sl.bright = 0;
            sl.elapsed++;
          }
          const shaped = Math.tanh((isFinite(mix) ? mix : 0) * 1.15) * 0.92;
          ch0[i] = shaped;
          if (ch1) ch1[i] = shaped;
          this.ring[this.ringWrite] = shaped;
          this.ringWrite = (this.ringWrite + 1) & 511;
          if (++this.hopCounter >= this.hopSize) {
            this.hopCounter = 0;
            this.computeFft();
          }
        }
        return true;
      }
    }
    registerProcessor('keyfall-synth', KeyfallSynthProcessor);
  `;

  function ensureAudioContext() {
    if (audioCtx) return audioCtx;
    try {
      if (navigator.audioSession && navigator.audioSession.type !== 'playback') {
        navigator.audioSession.type = 'playback';
      }
    } catch {}
    const Ctx = window.AudioContext || window.webkitAudioContext;
    if (!Ctx) return null;
    try {
      audioCtx = new Ctx({ latencyHint: 'interactive' });
    } catch {
      audioCtx = new Ctx();
    }
    synthSampleRate = audioCtx.sampleRate || 48000;
    return audioCtx;
  }

  function unlockAudio() {
    const ctx = ensureAudioContext();
    if (!ctx) return;
    if (ctx.state === 'suspended') {
      ctx.resume().catch(() => {});
    }
    if (synthStarted || synthStarting) return;
    startSynth();
  }

  ['pointerdown', 'touchstart', 'keydown'].forEach((evName) => {
    window.addEventListener(evName, unlockAudio, { passive: true });
  });

  function sendSynthCmd(msg) {
    if (synthNode && synthNode.port) {
      synthNode.port.postMessage(msg);
    } else if (scriptProcessorFallback) {
      scriptProcessorFallback.handleMsg(msg);
    } else {
      if (pendingSynthCmds.length < 128) pendingSynthCmds.push(msg);
    }
  }

  function flushPendingSynth() {
    while (pendingSynthCmds.length > 0) {
      sendSynthCmd(pendingSynthCmds.shift());
    }
  }

  function initScriptProcessorFallback(ctx) {
    const sr = ctx.sampleRate || 48000;
    const sine = new Float32Array(2048);
    for (let i = 0; i < 2048; i++) sine[i] = Math.sin((2 * Math.PI * i) / 2048);
    const slots = [];
    for (let i = 0; i < 18; i++) {
      slots.push({ active: false, dead: true, id: 0, phase: 0, inc: 0, isError: false, elapsed: 0, attack: 1, gain: 0, env: 0, decay: 1, bright: 1, brightDecay: 1, released: false, relGain: 1, relStep: 0 });
    }
    let muted = synthMuted;
    const handleMsg = (m) => {
      if (m.t === 'mute') { muted = !!m.v; if (muted) slots.forEach((s) => { s.active = false; s.dead = true; }); }
      else if (m.t === 'clear') slots.forEach((s) => { s.active = false; s.dead = true; });
      else if (m.t === 'sus_off') slots.forEach((s) => { if (s.active && !s.dead && s.id === m.id) { s.released = true; s.relStep = 1 / (sr * 0.14); } });
      else if ((m.t === 'note' || m.t === 'sus_on') && !muted) {
        const sl = slots.find((s) => !s.active || s.dead) || slots[0];
        sl.active = true; sl.dead = false; sl.id = m.id || 0; sl.phase = 0;
        sl.inc = Math.min(0.49, m.f / sr); sl.isError = false; sl.elapsed = 0;
        sl.attack = Math.max(1, (sr * 0.005) | 0); sl.gain = m.g; sl.env = 1;
        sl.decay = Math.exp(-m.d / sr); sl.bright = 1; sl.brightDecay = Math.exp(-6.5 / sr);
        sl.released = false; sl.relGain = 1; sl.relStep = 0;
      } else if (m.t === 'err' && !muted) {
        [123.47, 130.81, 185.0].forEach((f) => {
          const sl = slots.find((s) => !s.active || s.dead) || slots[0];
          sl.active = true; sl.dead = false; sl.id = 0; sl.phase = 0;
          sl.inc = f / sr; sl.isError = true; sl.elapsed = 0;
          sl.attack = Math.max(1, (sr * 0.005) | 0); sl.gain = 0.28; sl.env = 1;
          sl.decay = Math.exp(-7.5 / sr); sl.bright = 1; sl.brightDecay = Math.exp(-6.5 / sr);
          sl.released = false; sl.relGain = 1; sl.relStep = 0;
        });
      }
    };
    const sp = ctx.createScriptProcessor(512, 0, 1);
    sp.onaudioprocess = (ev) => {
      const out = ev.outputBuffer.getChannelData(0);
      if (muted) { out.fill(0); liveBass = liveMid = liveHigh = 0; return; }
      let peak = 0;
      for (let i = 0; i < out.length; i++) {
        let mix = 0;
        for (let s = 0; s < 18; s++) {
          const sl = slots[s];
          if (!sl.active || sl.dead) continue;
          let env = (sl.elapsed < sl.attack ? sl.elapsed / sl.attack : 1) * sl.env;
          if (sl.released) { sl.relGain = Math.max(0, sl.relGain - sl.relStep); env *= sl.relGain; }
          if ((sl.released && sl.relGain <= 0) || env < 0.0012 && sl.elapsed > sl.attack) { sl.dead = true; sl.active = false; continue; }
          const idx = ((sl.phase - Math.floor(sl.phase)) * 2048) | 0;
          mix += sine[idx & 2047] * env * sl.gain;
          sl.phase += sl.inc; sl.env *= sl.decay; sl.elapsed++;
        }
        const v = Math.tanh(mix * 1.15) * 0.92;
        out[i] = v;
        if (Math.abs(v) > peak) peak = Math.abs(v);
      }
      liveBass = liveBass * 0.8 + peak * 0.2;
      liveMid = liveMid * 0.78 + peak * 0.22;
      liveHigh = liveHigh * 0.82 + peak * 0.14;
    };
    sp.connect(ctx.destination);
    scriptProcessorFallback = { node: sp, handleMsg };
    synthStarted = true;
    synthStarting = false;
    flushPendingSynth();
  }

  function startSynth() {
    const ctx = ensureAudioContext();
    if (!ctx || synthStarted || synthStarting) return synthStarted;
    synthStarting = true;
    if (ctx.state === 'suspended') {
      ctx.resume().catch(() => {});
    }
    if (ctx.audioWorklet && typeof Blob !== 'undefined' && typeof URL !== 'undefined') {
      const blob = new Blob([SYNTH_WORKLET_SOURCE], { type: 'application/javascript' });
      const workletUrl = URL.createObjectURL(blob);
      ctx.audioWorklet
        .addModule(workletUrl)
        .then(() => {
          URL.revokeObjectURL(workletUrl);
          synthNode = new AudioWorkletNode(ctx, 'keyfall-synth', {
            numberOfInputs: 0,
            numberOfOutputs: 1,
            outputChannelCount: [2],
          });
          synthNode.port.onmessage = (ev) => {
            const b = ev.data;
            if (b && b.length >= 3) {
              liveBass = b[0];
              liveMid = b[1];
              liveHigh = b[2];
            }
          };
          synthNode.connect(ctx.destination);
          synthStarted = true;
          synthStarting = false;
          sendSynthCmd({ t: 'mute', v: synthMuted });
          flushPendingSynth();
        })
        .catch(() => {
          URL.revokeObjectURL(workletUrl);
          initScriptProcessorFallback(ctx);
        });
    } else {
      initScriptProcessorFallback(ctx);
    }
    return true;
  }

  // ---------------------------------------------------------------------------
  // Dual-Deck WebAudio Custom Song Player & 10s Preview Player
  // ---------------------------------------------------------------------------
  const decodedCache = new Map(); // path -> AudioBuffer (keep max 3)
  let activeDeck = null;
  let standbyDeck = null;
  let standbyReqGen = 0;
  let previewSource = null;
  let previewTimer = null;

  // Screen Wake Lock (active playback only)
  let wakeLockSentinel = null;
  let wakeLockDesired = false;
  let wakeLockRequestInFlight = false;

  function getAudioOutputLatencySec(ctx) {
    if (!ctx) return 0;
    const base = Number(ctx.baseLatency);
    const out = Number(ctx.outputLatency);
    const total = (Number.isFinite(base) ? Math.max(0, base) : 0) + (Number.isFinite(out) ? Math.max(0, out) : 0);
    return Number.isFinite(total) ? Math.max(0, Math.min(1.0, total)) : 0;
  }

  async function acquireWakeLock() {
    wakeLockDesired = true;
    if (wakeLockSentinel || wakeLockRequestInFlight) return;
    if (typeof navigator === 'undefined' || !navigator.wakeLock || typeof navigator.wakeLock.request !== 'function') {
      return;
    }
    if (typeof document !== 'undefined' && document.hidden) return;
    wakeLockRequestInFlight = true;
    try {
      const sentinel = await navigator.wakeLock.request('screen');
      if (!wakeLockDesired || (typeof document !== 'undefined' && document.hidden)) {
        try { await sentinel.release(); } catch {}
        return;
      }
      wakeLockSentinel = sentinel;
      if (sentinel && typeof sentinel.addEventListener === 'function') {
        sentinel.addEventListener('release', () => {
          if (wakeLockSentinel === sentinel) {
            wakeLockSentinel = null;
          }
        });
      }
    } catch {
      // Ignored: battery saver, unsupported context, or denied permission
    } finally {
      wakeLockRequestInFlight = false;
    }
  }

  function releaseWakeLock() {
    wakeLockDesired = false;
    const sentinel = wakeLockSentinel;
    wakeLockSentinel = null;
    if (sentinel) {
      try {
        const p = sentinel.release();
        if (p && typeof p.catch === 'function') p.catch(() => {});
      } catch {}
    }
  }

  if (typeof document !== 'undefined' && typeof document.addEventListener === 'function') {
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) {
        const sentinel = wakeLockSentinel;
        wakeLockSentinel = null;
        if (sentinel) {
          try {
            const p = sentinel.release();
            if (p && typeof p.catch === 'function') p.catch(() => {});
          } catch {}
        }
      } else if (activeDeck && activeDeck.playing) {
        acquireWakeLock();
      }
    });
  }

  function cacheDecodedBuffer(path, audioBuffer) {
    if (decodedCache.has(path)) decodedCache.delete(path);
    decodedCache.set(path, audioBuffer);
    while (decodedCache.size > 3) {
      const firstKey = decodedCache.keys().next().value;
      decodedCache.delete(firstKey);
    }
  }

  async function loadAudioBuffer(path) {
    const n = normPath(path);
    if (decodedCache.has(n)) return decodedCache.get(n);
    const ctx = ensureAudioContext();
    if (!ctx) throw new Error('WebAudio недоступен');
    const raw = await idbGet(AUDIO_STORE, n);
    if (!raw) throw new Error('Аудиофайл не найден в памяти браузера');
    const bytes = raw instanceof Uint8Array ? raw : new Uint8Array(raw);
    const copy = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
    const buf = await ctx.decodeAudioData(copy);
    cacheDecodedBuffer(n, buf);
    return buf;
  }

  function stopDeckSource(deck) {
    if (!deck) return;
    if (deck.source) {
      try {
        deck.source.onended = null;
        deck.source.stop();
        deck.source.disconnect();
      } catch {}
      deck.source = null;
    }
    deck.playing = false;
  }

  function startDeckFromOffset(deck, offsetSec) {
    const ctx = ensureAudioContext();
    if (!ctx || !deck || !deck.buffer) return false;
    if (ctx.state === 'suspended') ctx.resume().catch(() => {});
    stopDeckSource(deck);

    const src = ctx.createBufferSource();
    src.buffer = deck.buffer;
    const rate = Number.isFinite(deck.playbackRate) ? Math.max(0.5, Math.min(1.5, deck.playbackRate)) : 1.0;
    deck.playbackRate = rate;
    src.playbackRate.value = rate;

    if (!deck.gainNode) {
      deck.gainNode = ctx.createGain();
      deck.gainNode.connect(ctx.destination);
    }
    deck.gainNode.gain.value = deck.muted ? 0 : 1;
    src.connect(deck.gainNode);

    const clampedOffset = Math.max(0, Math.min(deck.buffer.duration - 0.01, offsetSec));
    deck.pausedOffsetSec = clampedOffset;
    deck.startedAtCtxTime = ctx.currentTime;
    deck.startMediaOffsetSec = clampedOffset;
    deck.smoothedLatencySec = getAudioOutputLatencySec(ctx);
    deck.lastReportedTimeSec = clampedOffset;
    deck.completed = false;
    deck.playing = true;
    deck.source = src;

    src.onended = () => {
      if (deck.source === src && deck.playing) {
        deck.playing = false;
        deck.completed = true;
        deck.pausedOffsetSec = deck.buffer.duration;
        deck.lastReportedTimeSec = deck.buffer.duration;
        deck.source = null;
        if (activeDeck === deck) releaseWakeLock();
      }
    };
    try {
      src.start(0, clampedOffset);
      if (activeDeck === deck) acquireWakeLock();
      return true;
    } catch {
      deck.playing = false;
      deck.source = null;
      if (activeDeck === deck) releaseWakeLock();
      return false;
    }
  }

  function prepareTrack(filePath, muted, callback) {
    stopDeckSource(activeDeck);
    releaseWakeLock();
    activeDeck = { filePath: normPath(filePath), buffer: null, source: null, gainNode: null, startedAtCtxTime: 0, pausedOffsetSec: 0, lastReportedTimeSec: 0, smoothedLatencySec: 0, playing: false, completed: false, muted: !!muted };
    const targetDeck = activeDeck;
    loadAudioBuffer(filePath)
      .then((buf) => {
        if (activeDeck !== targetDeck) return;
        targetDeck.buffer = buf;
        if (callback) callback(true, '');
      })
      .catch((err) => {
        if (activeDeck !== targetDeck) return;
        if (callback) callback(false, err && err.message ? err.message : 'Ошибка декодирования');
      });
  }

  function setTrackMuted(m) {
    const muted = !!m;
    if (activeDeck) {
      activeDeck.muted = muted;
      if (activeDeck.gainNode) {
        activeDeck.gainNode.gain.value = muted ? 0 : 1;
      }
    }
    if (standbyDeck) {
      standbyDeck.muted = muted;
      if (standbyDeck.gainNode) {
        standbyDeck.gainNode.gain.value = muted ? 0 : 1;
      }
    }
  }

  function startTrack(offsetSec) {
    if (!activeDeck || !activeDeck.buffer) return false;
    const startOff = Number.isFinite(offsetSec) ? Math.max(0, offsetSec) : 0;
    return startDeckFromOffset(activeDeck, startOff);
  }

  function pauseTrack() {
    if (!activeDeck || !activeDeck.playing) return;
    activeDeck.pausedOffsetSec = getTrackTimeSec();
    stopDeckSource(activeDeck);
    releaseWakeLock();
  }

  function seekTrack(posSec) {
    if (!activeDeck) return;
    const target = Number.isFinite(posSec) ? Math.max(0, posSec) : 0;
    const clamped = activeDeck.buffer ? Math.min(activeDeck.buffer.duration - 0.01, target) : target;
    activeDeck.pausedOffsetSec = Math.max(0, clamped);
    activeDeck.startMediaOffsetSec = activeDeck.pausedOffsetSec;
    activeDeck.lastReportedTimeSec = activeDeck.pausedOffsetSec;
    activeDeck.completed = false;
    if (activeDeck.playing && activeDeck.buffer) {
      startDeckFromOffset(activeDeck, activeDeck.pausedOffsetSec);
    }
  }

  function setTrackRate(rate) {
    const r = Number.isFinite(rate) ? Math.max(0.5, Math.min(1.5, rate)) : 1.0;
    if (activeDeck) {
      const curPos = getTrackTimeSec();
      const ctx = ensureAudioContext();
      activeDeck.playbackRate = r;
      if (activeDeck.source) {
        activeDeck.source.playbackRate.value = r;
      }
      if (activeDeck.playing && ctx) {
        activeDeck.startMediaOffsetSec = curPos;
        activeDeck.startedAtCtxTime = ctx.currentTime;
        activeDeck.smoothedLatencySec = getAudioOutputLatencySec(ctx);
      }
    }
  }

  function resumeTrack() {
    if (!activeDeck || !activeDeck.buffer || activeDeck.completed) return;
    startDeckFromOffset(activeDeck, activeDeck.pausedOffsetSec);
  }

  function stopTrack() {
    if (!activeDeck) return;
    stopDeckSource(activeDeck);
    releaseWakeLock();
    activeDeck.pausedOffsetSec = 0;
    activeDeck.lastReportedTimeSec = 0;
    activeDeck.smoothedLatencySec = 0;
    activeDeck.completed = false;
  }

  function getTrackTimeSec() {
    if (!activeDeck) return 0;
    if (activeDeck.completed && activeDeck.buffer) return activeDeck.buffer.duration;
    if (!activeDeck.playing) return activeDeck.pausedOffsetSec;
    const ctx = ensureAudioContext();
    if (!ctx) return activeDeck.pausedOffsetSec;
    const targetLatency = getAudioOutputLatencySec(ctx);
    const prevLatency = Number.isFinite(activeDeck.smoothedLatencySec)
      ? activeDeck.smoothedLatencySec
      : targetLatency;
    const smoothedLatency = prevLatency + (targetLatency - prevLatency) * 0.1;
    activeDeck.smoothedLatencySec = smoothedLatency;
    const baseOffset = Number.isFinite(activeDeck.startMediaOffsetSec) ? activeDeck.startMediaOffsetSec : 0;
    const rate = Number.isFinite(activeDeck.playbackRate) ? activeDeck.playbackRate : 1.0;
    const rawSec = baseOffset + (ctx.currentTime - activeDeck.startedAtCtxTime - smoothedLatency) * rate;
    const clampedSec = Math.max(0, rawSec);
    const prevReported = Number.isFinite(activeDeck.lastReportedTimeSec)
      ? activeDeck.lastReportedTimeSec
      : 0;
    const monotonicSec = Math.max(prevReported, clampedSec);
    const boundedSec = activeDeck.buffer
      ? Math.min(activeDeck.buffer.duration, monotonicSec)
      : monotonicSec;
    activeDeck.lastReportedTimeSec = boundedSec;
    return boundedSec;
  }

  function prepareStandby(filePath, muted) {
    const gen = ++standbyReqGen;
    const n = normPath(filePath);
    if (standbyDeck && standbyDeck.filePath === n && standbyDeck.buffer) {
      standbyDeck.muted = !!muted;
      return;
    }
    standbyDeck = { filePath: n, buffer: null, source: null, gainNode: null, startedAtCtxTime: 0, pausedOffsetSec: 0, lastReportedTimeSec: 0, smoothedLatencySec: 0, playing: false, completed: false, muted: !!muted };
    loadAudioBuffer(n)
      .then((buf) => {
        if (standbyReqGen === gen && standbyDeck && standbyDeck.filePath === n) {
          standbyDeck.buffer = buf;
        }
      })
      .catch(() => {});
  }

  function activateStandby() {
    stopDeckSource(activeDeck);
    releaseWakeLock();
    if (standbyDeck && standbyDeck.buffer) {
      activeDeck = standbyDeck;
      standbyDeck = null;
      return startDeckFromOffset(activeDeck, 0);
    }
    if (standbyDeck) {
      const path = standbyDeck.filePath;
      const muted = standbyDeck.muted;
      standbyDeck = null;
      prepareTrack(path, muted, (ok) => { if (ok) startTrack(); });
    }
    return false;
  }

  let previewReqGen = 0;

  function stopPreviewClip() {
    previewReqGen++;
    if (previewTimer) {
      clearTimeout(previewTimer);
      previewTimer = null;
    }
    if (previewSource) {
      try {
        previewSource.onended = null;
        previewSource.stop();
        previewSource.disconnect();
      } catch {}
      previewSource = null;
    }
  }

  function startPreviewClip(filePath, startSec, durationSec, onEnded) {
    stopPreviewClip();
    const gen = previewReqGen;
    const ctx = ensureAudioContext();
    if (!ctx) { if (onEnded) onEnded(); return; }
    if (ctx.state === 'suspended') ctx.resume().catch(() => {});
    loadAudioBuffer(filePath)
      .then((buf) => {
        if (gen !== previewReqGen) return;
        const src = ctx.createBufferSource();
        src.buffer = buf;
        src.connect(ctx.destination);
        const offset = Math.max(0, Math.min(Math.max(0, buf.duration - 1), startSec || 0));
        const dur = Math.min(durationSec || 10, Math.max(0.5, buf.duration - offset));
        previewSource = src;
        src.onended = () => {
          if (previewSource === src) {
            previewSource = null;
            if (onEnded) onEnded();
          }
        };
        src.start(0, offset, dur);
        previewTimer = setTimeout(() => {
          if (gen !== previewReqGen) return;
          stopPreviewClip();
          if (onEnded) onEnded();
        }, Math.ceil((dur + 0.1) * 1000));
      })
      .catch(() => {
        if (gen === previewReqGen && onEnded) onEnded();
      });
  }

  // ---------------------------------------------------------------------------
  // Metadata (ID3v2, MP4 ilst, FLAC VORBIS_COMMENT + PICTURE) & Cover Resizer
  // ---------------------------------------------------------------------------
  function readU32BE(b, o) {
    return (((b[o] << 24) >>> 0) | (b[o + 1] << 16) | (b[o + 2] << 8) | b[o + 3]) >>> 0;
  }

  function readSyncSafe(b, o) {
    return ((b[o] & 0x7F) << 21) | ((b[o + 1] & 0x7F) << 14) | ((b[o + 2] & 0x7F) << 7) | (b[o + 3] & 0x7F);
  }

  function decodeId3Text(bytes, encoding) {
    try {
      if (encoding === 0) return new TextDecoder('iso-8859-1').decode(bytes).replace(/\0/g, '').trim();
      if (encoding === 3) return new TextDecoder('utf-8').decode(bytes).replace(/\0/g, '').trim();
      if (encoding === 1) {
        if (bytes.length >= 2 && bytes[0] === 0xFF && bytes[1] === 0xFE) {
          return new TextDecoder('utf-16le').decode(bytes.subarray(2)).replace(/\0/g, '').trim();
        }
        if (bytes.length >= 2 && bytes[0] === 0xFE && bytes[1] === 0xFF) {
          return new TextDecoder('utf-16be').decode(bytes.subarray(2)).replace(/\0/g, '').trim();
        }
        return new TextDecoder('utf-16le').decode(bytes).replace(/\0/g, '').trim();
      }
      if (encoding === 2) return new TextDecoder('utf-16be').decode(bytes).replace(/\0/g, '').trim();
    } catch {}
    return '';
  }

  function parseId3v2(b) {
    const out = { title: '', artist: '', cover: null };
    if (b.length < 10 || b[0] !== 0x49 || b[1] !== 0x44 || b[2] !== 0x33) return out;
    const ver = b[3];
    const tagSize = Math.min(b.length - 10, readSyncSafe(b, 6));
    let pos = 10;
    const end = 10 + tagSize;
    if (b[5] & 0x40) {
      if (pos + 4 <= end) {
        const extSize = ver === 4 ? readSyncSafe(b, pos) : readU32BE(b, pos);
        pos += ver === 4 ? extSize : (4 + extSize);
      }
    }
    while (pos + (ver === 2 ? 6 : 10) <= end) {
      if (b[pos] === 0) break;
      let id, size, hdr;
      if (ver === 2) {
        id = String.fromCharCode(b[pos], b[pos + 1], b[pos + 2]);
        size = (b[pos + 3] << 16) | (b[pos + 4] << 8) | b[pos + 5];
        hdr = 6;
      } else {
        id = String.fromCharCode(b[pos], b[pos + 1], b[pos + 2], b[pos + 3]);
        size = ver === 4 ? readSyncSafe(b, pos + 4) : readU32BE(b, pos + 4);
        hdr = 10;
      }
      if (size <= 0 || pos + hdr + size > end) break;
      const payload = b.subarray(pos + hdr, pos + hdr + size);
      if ((id === 'TIT2' || id === 'TT2') && !out.title && payload.length > 1) {
        out.title = decodeId3Text(payload.subarray(1), payload[0]);
      } else if ((id === 'TPE1' || id === 'TP1') && !out.artist && payload.length > 1) {
        out.artist = decodeId3Text(payload.subarray(1), payload[0]);
      } else if ((id === 'APIC' || id === 'PIC') && !out.cover && payload.length > 10) {
        const enc = payload[0];
        let p = 1;
        if (id === 'PIC') {
          p += 3; // 3-byte image format
        } else {
          while (p < payload.length && payload[p] !== 0) p++;
          p++; // null byte after mime
        }
        p++; // picture type
        if (enc === 1 || enc === 2) {
          while (p + 1 < payload.length && !(payload[p] === 0 && payload[p + 1] === 0)) p += 2;
          p += 2;
        } else {
          while (p < payload.length && payload[p] !== 0) p++;
          p++;
        }
        if (p < payload.length) out.cover = payload.subarray(p);
      }
      pos += hdr + size;
    }
    return out;
  }

  function parseFlac(b) {
    const out = { title: '', artist: '', cover: null };
    if (b.length < 4 || b[0] !== 0x66 || b[1] !== 0x4C || b[2] !== 0x61 || b[3] !== 0x43) return out;
    let pos = 4;
    const dec = new TextDecoder('utf-8');
    while (pos + 4 <= b.length) {
      const hdr = b[pos];
      const isLast = (hdr & 0x80) !== 0;
      const type = hdr & 0x7F;
      const len = (b[pos + 1] << 16) | (b[pos + 2] << 8) | b[pos + 3];
      pos += 4;
      if (pos + len > b.length) break;
      const blk = b.subarray(pos, pos + len);
      if (type === 4 && len > 8) {
        const dv = new DataView(blk.buffer, blk.byteOffset, blk.byteLength);
        let q = 0;
        const vLen = dv.getUint32(q, true); q += 4 + vLen;
        if (q + 4 <= len) {
          const count = dv.getUint32(q, true); q += 4;
          for (let i = 0; i < count && q + 4 <= len; i++) {
            const cLen = dv.getUint32(q, true); q += 4;
            if (q + cLen > len) break;
            const s = dec.decode(blk.subarray(q, q + cLen));
            q += cLen;
            const eq = s.indexOf('=');
            if (eq > 0) {
              const key = s.slice(0, eq).toUpperCase();
              const val = s.slice(eq + 1).trim();
              if (key === 'TITLE' && !out.title) out.title = val;
              else if (key === 'ARTIST' && !out.artist) out.artist = val;
            }
          }
        }
      } else if (type === 6 && !out.cover && len > 32) {
        let q = 4;
        const mimeLen = readU32BE(blk, q); q += 4 + mimeLen;
        if (q + 4 <= len) {
          const descLen = readU32BE(blk, q); q += 4 + descLen + 16;
          if (q + 4 <= len) {
            const imgLen = readU32BE(blk, q); q += 4;
            if (q + imgLen <= len && imgLen > 0) out.cover = blk.subarray(q, q + imgLen);
          }
        }
      }
      pos += len;
      if (isLast) break;
    }
    return out;
  }

  function parseMp4(b) {
    const out = { title: '', artist: '', cover: null };
    const dec = new TextDecoder('utf-8');
    function walk(start, end) {
      let pos = start;
      while (pos + 8 <= end) {
        let size = readU32BE(b, pos);
        const type = String.fromCharCode(b[pos + 4], b[pos + 5], b[pos + 6], b[pos + 7]);
        let hdr = 8;
        if (size === 1 && pos + 16 <= end) {
          size = readU32BE(b, pos + 12);
          hdr = 16;
        } else if (size === 0) {
          size = end - pos;
        }
        if (size < hdr || pos + size > end) break;
        const body = pos + hdr;
        const next = pos + size;
        if (type === 'moov' || type === 'udta' || type === 'ilst') {
          walk(body, next);
        } else if (type === 'meta') {
          walk(body + 4, next);
        } else if (type === '\u00a9nam' || type === '\u00a9ART' || type === 'covr') {
          let p = body;
          while (p + 16 <= next) {
            const dSize = readU32BE(b, p);
            const dType = String.fromCharCode(b[p + 4], b[p + 5], b[p + 6], b[p + 7]);
            if (dSize < 16 || p + dSize > next) break;
            if (dType === 'data') {
              const data = b.subarray(p + 16, p + dSize);
              if (type === '\u00a9nam' && !out.title) out.title = dec.decode(data).trim();
              else if (type === '\u00a9ART' && !out.artist) out.artist = dec.decode(data).trim();
              else if (type === 'covr' && !out.cover && data.length > 8) out.cover = data;
            }
            p += dSize;
          }
        }
        pos = next;
      }
    }
    walk(0, b.length);
    return out;
  }

  function parseAudioMetadata(bytes) {
    const id3 = parseId3v2(bytes);
    if (id3.title || id3.artist || id3.cover) return id3;
    const flac = parseFlac(bytes);
    if (flac.title || flac.artist || flac.cover) return flac;
    return parseMp4(bytes);
  }

  async function renderCoverArt(coverBytes) {
    if (!coverBytes || coverBytes.length < 16) return null;
    try {
      let mime = 'image/jpeg';
      if (coverBytes[0] === 0x89 && coverBytes[1] === 0x50) mime = 'image/png';
      else if (coverBytes[0] === 0x52 && coverBytes[1] === 0x49) mime = 'image/webp';
      const blob = new Blob([coverBytes], { type: mime });
      const url = URL.createObjectURL(blob);
      const img = await new Promise((resolve, reject) => {
        const el = new Image();
        el.onload = () => { URL.revokeObjectURL(url); resolve(el); };
        el.onerror = (err) => { URL.revokeObjectURL(url); reject(err); };
        el.src = url;
      });

      const maxDim = Math.max(img.naturalWidth || 1, img.naturalHeight || 1);
      const scale = maxDim > MAX_THUMB_PX ? MAX_THUMB_PX / maxDim : 1;
      const w = Math.max(1, Math.round((img.naturalWidth || 1) * scale));
      const h = Math.max(1, Math.round((img.naturalHeight || 1) * scale));

      const canvas = document.createElement('canvas');
      canvas.width = w;
      canvas.height = h;
      const ctx = canvas.getContext('2d');
      ctx.drawImage(img, 0, 0, w, h);

      const jpegBlob = await new Promise((resolve) => canvas.toBlob(resolve, 'image/jpeg', 0.9));
      const jpegBytes = jpegBlob ? new Uint8Array(await jpegBlob.arrayBuffer()) : null;

      // 64x64 pixel sample for fast AlbumArtMath quantization
      const pCanvas = document.createElement('canvas');
      pCanvas.width = PALETTE_PX;
      pCanvas.height = PALETTE_PX;
      const pCtx = pCanvas.getContext('2d');
      pCtx.drawImage(img, 0, 0, PALETTE_PX, PALETTE_PX);
      const rgba = pCtx.getImageData(0, 0, PALETTE_PX, PALETTE_PX).data;
      const argb = new Int32Array(PALETTE_PX * PALETTE_PX);
      for (let i = 0, j = 0; i < argb.length; i++, j += 4) {
        argb[i] = ((rgba[j + 3] & 0xFF) << 24) | ((rgba[j] & 0xFF) << 16) | ((rgba[j + 1] & 0xFF) << 8) | (rgba[j + 2] & 0xFF);
      }
      return { jpegBytes, argb };
    } catch {
      return null;
    }
  }

  // ---------------------------------------------------------------------------
  // OfflineAudioContext 22,050 Hz Mono PCM Decoder
  // ---------------------------------------------------------------------------
  async function decodeToMono22050(rawBytes) {
    const ctx = ensureAudioContext();
    if (!ctx) throw new Error('WebAudio недоступен в этом браузере');
    const copy = rawBytes.buffer.slice(rawBytes.byteOffset, rawBytes.byteOffset + rawBytes.byteLength);
    const decoded = await ctx.decodeAudioData(copy);
    const durationSec = Math.min(decoded.duration, MAX_ANALYZE_SEC);
    const targetLen = Math.max(1, Math.ceil(durationSec * TARGET_SR));

    // Prefer OfflineAudioContext for high-quality anti-aliased resampling
    if (typeof OfflineAudioContext !== 'undefined') {
      try {
        const offline = new OfflineAudioContext(1, targetLen, TARGET_SR);
        const src = offline.createBufferSource();
        src.buffer = decoded;
        src.connect(offline.destination);
        src.start(0);
        const rendered = await offline.startRendering();
        const ch = rendered.getChannelData(0);
        return { pcm: new Float32Array(ch), sampleRate: TARGET_SR, durationSec: decoded.duration };
      } catch {
        // Fall through to linear downmix
      }
    }

    const srcSr = decoded.sampleRate;
    const chCount = decoded.numberOfChannels;
    const channels = [];
    for (let c = 0; c < chCount; c++) channels.push(decoded.getChannelData(c));
    const out = new Float32Array(targetLen);
    const step = srcSr / TARGET_SR;
    for (let i = 0; i < targetLen; i++) {
      const pos = i * step;
      const i0 = Math.floor(pos);
      const i1 = Math.min(decoded.length - 1, i0 + 1);
      const frac = pos - i0;
      let s = 0;
      for (let c = 0; c < chCount; c++) {
        const ch = channels[c];
        const v0 = ch[i0] || 0;
        const v1 = ch[i1] || 0;
        s += v0 + (v1 - v0) * frac;
      }
      out[i] = s / chCount;
    }
    return { pcm: out, sampleRate: TARGET_SR, durationSec: decoded.duration };
  }

  // ---------------------------------------------------------------------------
  // Audio File Picker, Safe ZIP (.osz) Extractor & Drag-and-Drop
  // ---------------------------------------------------------------------------
  const MAX_ZIP_SOURCE_BYTES = 100 * 1024 * 1024;
  const MAX_ZIP_ENTRIES = 512;
  const MAX_ZIP_UNCOMPRESSED_BYTES = 120 * 1024 * 1024;
  const MAX_ZIP_ENTRY_BYTES = 80 * 1024 * 1024;
  const MAX_CHART_FILE_BYTES = 4 * 1024 * 1024;
  const MAX_COVER_FILE_BYTES = 8 * 1024 * 1024;

  const AUDIO_EXT_SET = new Set(['mp3', 'flac', 'wav', 'ogg', 'm4a', 'aac', 'opus', 'aiff', 'aif']);
  const CHART_EXT_SET = new Set(['osu', 'sm', 'ssc']);
  const IMAGE_EXT_SET = new Set(['jpg', 'jpeg', 'png', 'webp']);

  function isZipMagic(bytes) {
    return bytes && bytes.byteLength >= 4 &&
      bytes[0] === 0x50 && bytes[1] === 0x4B && bytes[2] === 0x03 && bytes[3] === 0x04;
  }

  function fileExtLower(name) {
    const s = String(name || '');
    const dot = s.lastIndexOf('.');
    if (dot < 0 || dot === s.length - 1) return '';
    return s.slice(dot + 1).toLowerCase().replace(/[^a-z0-9]/g, '').slice(0, 8);
  }

  function baseNameLower(path) {
    const s = String(path || '').replace(/\\/g, '/');
    const slash = s.lastIndexOf('/');
    return (slash >= 0 ? s.slice(slash + 1) : s).toLowerCase();
  }

  function sanitizeZipEntryPath(rawName) {
    if (typeof rawName !== 'string' || !rawName || rawName.indexOf('\0') >= 0) {
      throw new Error('Небезопасное имя файла в архиве');
    }
    const normalized = rawName.replace(/\\/g, '/');
    if (normalized.startsWith('/') || /^[a-zA-Z]:/.test(normalized)) {
      throw new Error('Небезопасный путь в архиве (Zip Slip): ' + rawName);
    }
    const parts = normalized.split('/');
    const clean = [];
    for (let i = 0; i < parts.length; i++) {
      const part = parts[i];
      if (!part || part === '.') continue;
      if (part === '..') {
        throw new Error('Небезопасный путь в архиве (Zip Slip): ' + rawName);
      }
      clean.push(part);
    }
    return clean.join('/');
  }

  async function inflateRawWithCap(compressedSlice, maxBytes) {
    if (typeof DecompressionStream === 'undefined') {
      throw new Error('Браузер не поддерживает DecompressionStream для распаковки .osz');
    }
    const ds = new DecompressionStream('deflate-raw');
    const writer = ds.writable.getWriter();
    const writePromise = writer.write(compressedSlice).then(() => writer.close(), (err) => {
      try { writer.abort(err); } catch {}
      throw err;
    });
    writePromise.catch(() => {});
    const reader = ds.readable.getReader();
    const chunks = [];
    let total = 0;
    try {
      while (true) {
        const { value, done } = await reader.read();
        if (done) break;
        if (value && value.byteLength > 0) {
          total += value.byteLength;
          if (total > maxBytes) {
            try { await reader.cancel(); } catch {}
            throw new Error('Файл в архиве превышает допустимый размер');
          }
          chunks.push(value);
        }
      }
      await writePromise;
    } catch (err) {
      try { await reader.cancel(); } catch {}
      throw err;
    }
    const out = new Uint8Array(total);
    let offset = 0;
    for (let i = 0; i < chunks.length; i++) {
      out.set(chunks[i], offset);
      offset += chunks[i].byteLength;
    }
    return out;
  }

  function findZipEocdOffset(bytes) {
    const minOffset = Math.max(0, bytes.byteLength - 65557);
    for (let i = bytes.byteLength - 22; i >= minOffset; i--) {
      if (bytes[i] === 0x50 && bytes[i + 1] === 0x4B && bytes[i + 2] === 0x05 && bytes[i + 3] === 0x06) {
        return i;
      }
    }
    return -1;
  }

  function parseOsuHintFilenames(text) {
    let audio = '';
    let bg = '';
    let section = '';
    const lines = String(text || '').split(/\r?\n/);
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i].trim();
      if (!line || line.startsWith('//')) continue;
      if (line.startsWith('[') && line.endsWith(']')) {
        section = line.slice(1, -1).toLowerCase();
        continue;
      }
      if (section === 'general' && !audio) {
        const m = /^audiofilename\s*:\s*(.+)$/i.exec(line);
        if (m) audio = m[1].trim();
      } else if (section === 'events' && !bg) {
        const m = /^0\s*,\s*0\s*,\s*"([^"]+)"/.exec(line);
        if (m) bg = m[1].trim();
      }
    }
    return { audio, bg };
  }

  function parseStepManiaHintFilenames(text) {
    let audio = '';
    let bg = '';
    const mMusic = /#MUSIC\s*:\s*([^;\r\n]+)/i.exec(text || '');
    if (mMusic) audio = mMusic[1].trim();
    const mJacket = /#JACKET\s*:\s*([^;\r\n]+)/i.exec(text || '');
    if (mJacket) bg = mJacket[1].trim();
    if (!bg) {
      const mBg = /#BACKGROUND\s*:\s*([^;\r\n]+)/i.exec(text || '');
      if (mBg) bg = mBg[1].trim();
    }
    return { audio, bg };
  }

  async function extractOszArchiveBytes(zipBytes) {
    if (zipBytes.byteLength > MAX_ZIP_SOURCE_BYTES) {
      throw new Error('Архив .osz превышает допустимый размер (100 МБ)');
    }
    const dv = new DataView(zipBytes.buffer, zipBytes.byteOffset, zipBytes.byteLength);
    const eocdOff = findZipEocdOffset(zipBytes);
    if (eocdOff < 0) {
      throw new Error('Повреждённый или неподдерживаемый .osz/.zip архив');
    }

    const totalEntries = dv.getUint16(eocdOff + 10, true);
    const cdSize = dv.getUint32(eocdOff + 12, true);
    const cdOffset = dv.getUint32(eocdOff + 16, true);
    if (totalEntries > MAX_ZIP_ENTRIES) {
      throw new Error('В архиве слишком много файлов (максимум ' + MAX_ZIP_ENTRIES + ')');
    }
    if (cdOffset + cdSize > zipBytes.byteLength) {
      throw new Error('Повреждённый каталог .osz/.zip архива');
    }

    const utf8 = new TextDecoder('utf-8');
    const audioCandidates = [];
    const chartCandidates = [];
    const imageCandidates = [];
    let totalUncompressed = 0;
    let totalChartBytes = 0;
    const MAX_TOTAL_CHART_BYTES = 16 * 1024 * 1024;

    let pos = cdOffset;
    const cdEnd = cdOffset + cdSize;
    for (let idx = 0; idx < totalEntries; idx++) {
      if (pos + 46 > cdEnd || dv.getUint32(pos, true) !== 0x02014b50) {
        throw new Error('Повреждённая запись в .osz/.zip архиве');
      }
      const method = dv.getUint16(pos + 10, true);
      const compSize = dv.getUint32(pos + 20, true);
      const uncompSize = dv.getUint32(pos + 24, true);
      const nameLen = dv.getUint16(pos + 28, true);
      const extraLen = dv.getUint16(pos + 30, true);
      const commentLen = dv.getUint16(pos + 32, true);
      const localHdrOff = dv.getUint32(pos + 42, true);
      const nameStart = pos + 46;
      const nameEnd = nameStart + nameLen;
      if (nameEnd > cdEnd) {
        throw new Error('Повреждённое имя файла в архиве');
      }
      const rawName = utf8.decode(zipBytes.subarray(nameStart, nameEnd));
      pos = nameEnd + extraLen + commentLen;

      if (rawName.endsWith('/') || rawName.endsWith('\\')) continue;
      const safePath = sanitizeZipEntryPath(rawName);
      if (!safePath) continue;

      const ext = fileExtLower(safePath);
      const isAudio = AUDIO_EXT_SET.has(ext);
      const isChart = CHART_EXT_SET.has(ext);
      const isImage = IMAGE_EXT_SET.has(ext);
      if (!isAudio && !isChart && !isImage) continue;

      const remainingTotal = MAX_ZIP_UNCOMPRESSED_BYTES - totalUncompressed;
      if (remainingTotal <= 0) {
        throw new Error('Распакованный архив превышает допустимый размер');
      }
      const entryCap = isChart
        ? Math.min(MAX_ZIP_ENTRY_BYTES, MAX_CHART_FILE_BYTES, Math.max(0, MAX_TOTAL_CHART_BYTES - totalChartBytes), remainingTotal)
        : (isImage ? Math.min(MAX_ZIP_ENTRY_BYTES, MAX_COVER_FILE_BYTES, remainingTotal) : Math.min(MAX_ZIP_ENTRY_BYTES, remainingTotal));
      if (entryCap <= 0) {
        throw new Error('Файлы чартов в архиве превышают допустимый размер');
      }

      if (uncompSize > entryCap) {
        throw new Error('Файл в архиве превышает допустимый размер: ' + safePath);
      }
      if (localHdrOff + 30 > zipBytes.byteLength || dv.getUint32(localHdrOff, true) !== 0x04034b50) {
        throw new Error('Повреждённый заголовок файла в архиве: ' + safePath);
      }
      const lhNameLen = dv.getUint16(localHdrOff + 26, true);
      const lhExtraLen = dv.getUint16(localHdrOff + 28, true);
      const dataStart = localHdrOff + 30 + lhNameLen + lhExtraLen;
      const dataEnd = dataStart + compSize;
      if (dataEnd > zipBytes.byteLength) {
        throw new Error('Файл в архиве обрезан: ' + safePath);
      }

      const compSlice = zipBytes.subarray(dataStart, dataEnd);
      let entryBytes;
      if (method === 0) {
        if (compSlice.byteLength > entryCap) {
          throw new Error('Файл в архиве превышает допустимый размер: ' + safePath);
        }
        entryBytes = new Uint8Array(compSlice);
      } else if (method === 8) {
        entryBytes = await inflateRawWithCap(compSlice, entryCap);
      } else {
        // Skip unsupported compression methods safely
        continue;
      }

      totalUncompressed += entryBytes.byteLength;
      if (totalUncompressed > MAX_ZIP_UNCOMPRESSED_BYTES) {
        throw new Error('Распакованный архив превышает допустимый размер');
      }

      if (isAudio) {
        audioCandidates.push({ path: safePath, ext, bytes: entryBytes });
      } else if (isChart) {
        totalChartBytes += entryBytes.byteLength;
        chartCandidates.push({ name: baseNameLower(safePath) ? safePath.split('/').pop() : safePath, text: utf8.decode(entryBytes) });
      } else if (isImage) {
        imageCandidates.push({ path: safePath, bytes: entryBytes });
      }
    }

    if (audioCandidates.length === 0) {
      throw new Error('В архиве .osz не найден поддерживаемый аудиофайл');
    }

    // Collect hints from parsed chart headers
    let hintAudio = '';
    let hintBg = '';
    for (let i = 0; i < chartCandidates.length; i++) {
      const c = chartCandidates[i];
      const ext = fileExtLower(c.name);
      const h = ext === 'osu' ? parseOsuHintFilenames(c.text) : parseStepManiaHintFilenames(c.text);
      if (!hintAudio && h.audio) hintAudio = baseNameLower(h.audio);
      if (!hintBg && h.bg) hintBg = baseNameLower(h.bg);
    }

    let chosenAudio = null;
    if (hintAudio) {
      chosenAudio = audioCandidates.find((a) => baseNameLower(a.path) === hintAudio) || null;
    }
    if (!chosenAudio) {
      chosenAudio = audioCandidates.reduce((best, cur) =>
        (cur.bytes.byteLength > best.bytes.byteLength ? cur : best), audioCandidates[0]);
    }

    let chosenCover = null;
    if (hintBg) {
      chosenCover = imageCandidates.find((im) => baseNameLower(im.path) === hintBg) || null;
    }
    if (!chosenCover && imageCandidates.length > 0) {
      chosenCover = imageCandidates.find((im) => /(cover|jacket|bg|background)/i.test(im.path)) || imageCandidates[0];
    }

    return {
      audioBytes: chosenAudio.bytes,
      audioExt: chosenAudio.ext || 'mp3',
      externalChartFiles: chartCandidates,
      coverBytes: chosenCover ? chosenCover.bytes : null,
    };
  }

  async function stageFileObject(file, destTrackId, callback) {
    let destPath = null;
    try {
      if (!file) {
        callback(JSON.stringify({ status: 'cancelled' }), null, null, null, null);
        return;
      }
      if (typeof file.size === 'number' && file.size > MAX_ZIP_SOURCE_BYTES) {
        callback(JSON.stringify({ status: 'error', message: 'Файл превышает допустимый размер (100 МБ)' }), null, null, null, null);
        return;
      }
      const rawBuf = new Uint8Array(await file.arrayBuffer());
      if (rawBuf.byteLength === 0) {
        callback(JSON.stringify({ status: 'error', message: 'Выбранный файл пуст' }), null, null, null, null);
        return;
      }
      const rawExt = fileExtLower(file.name) || 'mp3';
      if (CHART_EXT_SET.has(rawExt)) {
        callback(JSON.stringify({
          status: 'error',
          message: 'Для импорта .osu/.sm/.ssc без аудио используйте архив .osz или .zip',
        }), null, null, null, null);
        return;
      }

      const isArchive = rawExt === 'osz' || rawExt === 'zip' || isZipMagic(rawBuf);
      let audioBytes = rawBuf;
      let audioExt = rawExt.slice(0, 6) || 'mp3';
      let externalChartFiles = [];
      let coverBytes = null;

      if (isArchive) {
        const bundle = await extractOszArchiveBytes(rawBuf);
        audioBytes = bundle.audioBytes;
        audioExt = bundle.audioExt.slice(0, 6) || 'mp3';
        externalChartFiles = bundle.externalChartFiles;
        coverBytes = bundle.coverBytes;
      }

      destPath = 'custom_tracks/' + destTrackId + '.' + audioExt;
      const meta = parseAudioMetadata(audioBytes);
      const effectiveCover = coverBytes || meta.cover;
      const [artRes, pcmRes] = await Promise.all([
        renderCoverArt(effectiveCover),
        decodeToMono22050(audioBytes),
      ]);
      vfsWriteBytes(destPath, audioBytes);

      const chartsJson = externalChartFiles.length > 0 ? JSON.stringify(externalChartFiles) : null;
      callback(
        JSON.stringify({
          status: 'ok',
          destPath,
          displayName: file.name || ('track.' + audioExt),
          title: meta.title || '',
          artist: meta.artist || '',
          sampleRate: pcmRes.sampleRate,
          durationSec: pcmRes.durationSec,
          isArchive,
        }),
        pcmRes.pcm,
        artRes ? artRes.jpegBytes : null,
        artRes ? artRes.argb : null,
        chartsJson
      );
    } catch (err) {
      try {
        if (typeof destPath === 'string') vfsDelete(destPath);
      } catch {}
      callback(JSON.stringify({
        status: 'error',
        message: err && err.message ? err.message : 'Не удалось декодировать аудиофайл',
      }), null, null, null, null);
    }
  }

  function pickAndStageAudioFile(destTrackId, callback) {
    const input = document.createElement('input');
    input.type = 'file';
    input.accept = 'audio/*,.mp3,.m4a,.aac,.wav,.flac,.ogg,.opus,.aiff,.aif,.osz,.zip,.osu,.sm,.ssc';
    input.style.position = 'fixed';
    input.style.left = '-9999px';
    document.body.appendChild(input);

    let finished = false;
    const done = (json, pcm, jpeg, argb, chartsJson) => {
      if (finished) return;
      finished = true;
      input.remove();
      callback(json, pcm || null, jpeg || null, argb || null, chartsJson || null);
    };

    input.addEventListener('cancel', () => {
      done(JSON.stringify({ status: 'cancelled' }));
    });

    input.addEventListener('change', () => {
      const file = input.files && input.files[0];
      if (!file) {
        done(JSON.stringify({ status: 'cancelled' }));
        return;
      }
      stageFileObject(file, destTrackId, done);
    });

    input.click();
  }

  function stageDroppedFile(file, destTrackId, callback) {
    stageFileObject(file, destTrackId, callback);
  }

  // Global drag-and-drop overlay & callback
  let fileDroppedCb = null;
  let dragDepth = 0;

  function setDropOverlayVisible(visible) {
    const el = typeof document !== 'undefined' ? document.getElementById('dropOverlay') : null;
    if (!el) return;
    if (visible) el.classList.add('visible');
    else el.classList.remove('visible');
  }

  function hasDraggedFiles(ev) {
    if (!ev || !ev.dataTransfer || !ev.dataTransfer.types) return false;
    const types = ev.dataTransfer.types;
    for (let i = 0; i < types.length; i++) {
      if (types[i] === 'Files') return true;
    }
    return false;
  }

  if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
    window.addEventListener('dragenter', (ev) => {
      if (!hasDraggedFiles(ev)) return;
      ev.preventDefault();
      dragDepth++;
      setDropOverlayVisible(true);
    });
    window.addEventListener('dragover', (ev) => {
      if (!hasDraggedFiles(ev)) return;
      ev.preventDefault();
      if (ev.dataTransfer) ev.dataTransfer.dropEffect = 'copy';
      setDropOverlayVisible(true);
    });
    window.addEventListener('dragleave', (ev) => {
      if (dragDepth > 0) dragDepth--;
      if (dragDepth === 0 || (ev && ev.clientX <= 0 && ev.clientY <= 0)) {
        dragDepth = 0;
        setDropOverlayVisible(false);
      }
    });
    window.addEventListener('dragend', () => {
      dragDepth = 0;
      setDropOverlayVisible(false);
    });
    window.addEventListener('blur', () => {
      dragDepth = 0;
      setDropOverlayVisible(false);
    });
    window.addEventListener('drop', (ev) => {
      ev.preventDefault();
      dragDepth = 0;
      setDropOverlayVisible(false);
      const files = ev.dataTransfer && ev.dataTransfer.files;
      if (files && files.length > 0 && typeof fileDroppedCb === 'function') {
        fileDroppedCb(files[0]);
      }
    });
  }

  function onFileDropped(cb) {
    fileDroppedCb = typeof cb === 'function' ? cb : null;
  }

  // ---------------------------------------------------------------------------
  // MIR DSP Dedicated Web Worker Client
  // ---------------------------------------------------------------------------
  let mirReqCounter = 1;

  function runMirDspWorker(pcmFloat32, sampleRate, emitBeatThisMel, onProgress, onDone) {
    if (typeof Worker === 'undefined' || !pcmFloat32 || pcmFloat32.length === 0) {
      if (onDone) onDone(false, null);
      return;
    }
    let worker = null;
    let settled = false;
    let timer = null;
    const requestId = mirReqCounter++;
    const sr = Number(sampleRate) > 0 ? Number(sampleRate) : TARGET_SR;
    const durationSec = pcmFloat32.length / sr;
    const timeoutMs = Math.max(45000, Math.ceil(durationSec / 60) * 30000);

    const cleanup = () => {
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
      if (worker) {
        try { worker.terminate(); } catch {}
        worker = null;
      }
    };

    const finish = (ok, payload) => {
      if (settled) return;
      settled = true;
      cleanup();
      if (onDone) onDone(ok, payload || null);
    };

    try {
      worker = new Worker('./mir-dsp-worker.js');
    } catch {
      finish(false, null);
      return;
    }

    timer = setTimeout(() => {
      finish(false, null);
    }, timeoutMs);

    worker.addEventListener('message', (ev) => {
      const d = ev.data;
      if (!d || (d.requestId && d.requestId !== requestId)) return;
      if (d.type === 'progress') {
        if (typeof onProgress === 'function' && Number.isFinite(d.p)) {
          onProgress(Math.max(0, Math.min(1, d.p)));
        }
        return;
      }
      if (d.type === 'done' && d.ok) {
        finish(true, d);
      } else if (d.type === 'error' || d.ok === false) {
        finish(false, null);
      }
    });

    worker.addEventListener('error', () => {
      finish(false, null);
    });

    try {
      // Always clone into a fresh Float32Array so caller buffers are never detached on fallback
      const copy = new Float32Array(pcmFloat32);
      worker.postMessage(
        {
          type: 'analyze',
          requestId,
          pcmBuffer: copy.buffer,
          sampleRate: sr,
          emitBeatThisMel: !!emitBeatThisMel,
        },
        [copy.buffer]
      );
    } catch {
      finish(false, null);
    }
  }

  // ---------------------------------------------------------------------------
  // Service Worker Update Banner Registration
  // ---------------------------------------------------------------------------
  function initServiceWorkerUpdates() {
    if (typeof navigator === 'undefined' || !('serviceWorker' in navigator)) return;
    const hadController = !!navigator.serviceWorker.controller;
    let refreshing = false;
    navigator.serviceWorker.addEventListener('controllerchange', () => {
      if (!hadController || refreshing) return;
      refreshing = true;
      window.location.reload();
    });

    const showUpdateBanner = (waitingWorker) => {
      const banner = document.getElementById('updateBanner');
      const btn = document.getElementById('updateBannerBtn');
      if (!banner || !btn || !waitingWorker) return;
      banner.classList.add('visible');
      btn.onclick = () => {
        btn.disabled = true;
        btn.textContent = 'Обновление…';
        try {
          waitingWorker.postMessage({ type: 'SKIP_WAITING' });
        } catch {
          window.location.reload();
        }
      };
    };

    const registerSw = () => {
      navigator.serviceWorker.register('./sw.js', { scope: './' })
        .then((reg) => {
          if (reg.waiting && navigator.serviceWorker.controller) {
            showUpdateBanner(reg.waiting);
          }
          reg.addEventListener('updatefound', () => {
            const installing = reg.installing;
            if (!installing) return;
            installing.addEventListener('statechange', () => {
              if (installing.state === 'installed' && navigator.serviceWorker.controller) {
                showUpdateBanner(reg.waiting || installing);
              }
            });
          });
        })
        .catch(() => {});
    };

    if (document.readyState === 'complete') {
      registerSw();
    } else {
      window.addEventListener('load', registerSw, { once: true });
    }
  }

  initServiceWorkerUpdates();

  // ---------------------------------------------------------------------------
  // ONNX Worker Client
  // ---------------------------------------------------------------------------
  let onnxWorker = null;
  let onnxReqCounter = 1;
  const onnxPending = new Map();

  function ensureOnnxWorker() {
    if (onnxWorker) return onnxWorker;
    if (typeof Worker === 'undefined') return null;
    try {
      onnxWorker = new Worker('./onnx-worker.js');
      onnxWorker.addEventListener('message', (ev) => {
        const d = ev.data;
        if (!d) return;
        const entry = onnxPending.get(d.requestId);
        if (!entry) return;
        if (d.type === 'progress') {
          if (typeof entry.onProgress === 'function' && d.totalChunks > 0) {
            entry.onProgress(d.doneChunks / d.totalChunks);
          }
          return;
        }
        if (d.type !== 'result') return;
        onnxPending.delete(d.requestId);
        clearTimeout(entry.timer);
        entry.callback(d);
      });
      onnxWorker.addEventListener('error', () => {
        for (const [, entry] of onnxPending) {
          clearTimeout(entry.timer);
          entry.callback({ ok: false, error: 'ONNX worker crashed' });
        }
        onnxPending.clear();
        onnxWorker = null;
      });
      return onnxWorker;
    } catch {
      return null;
    }
  }

  function runOnnxBeatWorker(melFloat32, numFrames, callback) {
    const worker = ensureOnnxWorker();
    if (!worker || !melFloat32 || numFrames <= 0) {
      callback(false, false, 0, null, null, null, null, null);
      return;
    }
    const requestId = onnxReqCounter++;
    const canTransferDirect =
      melFloat32 instanceof Float32Array &&
      melFloat32.byteOffset === 0 &&
      melFloat32.byteLength === melFloat32.buffer.byteLength;
    const payload = canTransferDirect ? melFloat32 : new Float32Array(melFloat32);
    const timeoutMs = Math.max(120000, Math.ceil(numFrames / 1200) * 15000);
    const timer = setTimeout(() => {
      if (onnxPending.has(requestId)) {
        onnxPending.delete(requestId);
        callback(false, false, 0, null, null, null, null, null);
        // Terminate hung singleton worker so future imports recover cleanly
        for (const [, other] of onnxPending) {
          clearTimeout(other.timer);
          other.callback({ ok: false, error: 'ONNX worker timed out' });
        }
        onnxPending.clear();
        try { onnxWorker && onnxWorker.terminate(); } catch {}
        onnxWorker = null;
      }
    }, timeoutMs);

    onnxPending.set(requestId, {
      timer,
      onProgress: null,
      callback: (res) => {
        if (!res || !res.ok) {
          callback(false, false, 0, null, null, null, null, null);
          return;
        }
        callback(
          true,
          !!res.hasGameplayHeads,
          res.inferenceMs | 0,
          res.beatLogits ? new Float32Array(res.beatLogits) : null,
          res.downbeatLogits ? new Float32Array(res.downbeatLogits) : null,
          res.noteLogits ? new Float32Array(res.noteLogits) : null,
          res.holdLogits ? new Float32Array(res.holdLogits) : null,
          res.chordLogits ? new Float32Array(res.chordLogits) : null
        );
      },
    });

    worker.postMessage(
      { type: 'infer', requestId, melBuffer: payload.buffer, numFrames: numFrames | 0 },
      [payload.buffer]
    );
  }

  // ---------------------------------------------------------------------------
  // Utilities
  // ---------------------------------------------------------------------------
  function fetchBinary(url, callback) {
    fetch(url)
      .then((resp) => (resp.ok ? resp.arrayBuffer() : null))
      .then((buf) => callback(buf ? new Uint8Array(buf) : null))
      .catch(() => callback(null));
  }

  function yieldToMain(callback) {
    if (typeof scheduler !== 'undefined' && typeof scheduler.yield === 'function') {
      scheduler.yield().then(callback, () => setTimeout(callback, 0));
    } else {
      setTimeout(callback, 0);
    }
  }

  function vibrate(patternCsv) {
    try {
      if (!navigator.vibrate) return;
      const parts = String(patternCsv).split(',').map((s) => Math.max(0, parseInt(s, 10) || 0));
      navigator.vibrate(parts.length === 1 ? parts[0] : parts);
    } catch {}
  }

  function onAppBackground(callback) {
    document.addEventListener('visibilitychange', () => {
      if (document.hidden) callback();
    });
    window.addEventListener('pagehide', () => callback());
  }

  function notifyAppReady() {
    const el = document.getElementById('splash');
    if (el) {
      el.classList.add('hidden');
      setTimeout(() => { if (el.parentNode) el.parentNode.removeChild(el); }, 350);
    }
  }

  function lsGet(key) {
    try { return window.localStorage.getItem(key); } catch { return null; }
  }
  function lsSet(key, val) {
    try { window.localStorage.setItem(key, val); } catch {}
  }
  function lsRemove(key) {
    try { window.localStorage.removeItem(key); } catch {}
  }

  function exportJsonDownload(filename, jsonStr) {
    try {
      const safeName = String(filename || 'keyfall-backup.json').replace(/[/\\?%*:|"<>]/g, '_');
      const blob = new Blob([String(jsonStr != null ? jsonStr : '')], { type: 'application/json;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = safeName;
      a.style.position = 'fixed';
      a.style.left = '-9999px';
      document.body.appendChild(a);
      a.click();
      setTimeout(() => {
        try { a.remove(); } catch {}
        try { URL.revokeObjectURL(url); } catch {}
      }, 250);
      return true;
    } catch {
      return false;
    }
  }

  function pickJsonText(callback) {
    const cb = typeof callback === 'function' ? callback : () => {};
    try {
      const input = document.createElement('input');
      input.type = 'file';
      input.accept = '.json,application/json,text/plain';
      input.style.position = 'fixed';
      input.style.left = '-9999px';
      document.body.appendChild(input);

      let finished = false;
      const done = (text) => {
        if (finished) return;
        finished = true;
        try { input.remove(); } catch {}
        cb(text);
      };

      input.addEventListener('cancel', () => done(null));
      input.addEventListener('change', async () => {
        const file = input.files && input.files[0];
        if (!file || file.size > 2 * 1024 * 1024) {
          done(null);
          return;
        }
        try {
          const text = await file.text();
          done(text);
        } catch {
          done(null);
        }
      });

      input.click();
    } catch {
      cb(null);
    }
  }

  // ---------------------------------------------------------------------------
  // Public Host Bridge
  // ---------------------------------------------------------------------------
  window.KeyfallHost = {
    initVfs,
    vfsExists,
    vfsIsFile,
    vfsLength,
    vfsMkdirs,
    vfsReadBytes,
    vfsWriteBytes,
    vfsDelete,
    vfsMove,
    vfsList,

    startSynth,
    stopSynth: () => { sendSynthCmd({ t: 'clear' }); },
    getSynthSampleRate: () => synthSampleRate | 0,
    setSynthMuted: (m) => { synthMuted = !!m; sendSynthCmd({ t: 'mute', v: synthMuted }); },
    setSynthTimbre: (id) => { sendSynthCmd({ t: 'timbre', v: id | 0 }); },
    playNote: (freqHz, gain, decayRate) => { unlockAudio(); sendSynthCmd({ t: 'note', f: freqHz, g: gain, d: decayRate }); },
    startSustained: (id, freqHz, gain, decayRate) => { unlockAudio(); sendSynthCmd({ t: 'sus_on', id: id | 0, f: freqHz, g: gain, d: decayRate }); },
    stopSustained: (id) => { sendSynthCmd({ t: 'sus_off', id: id | 0 }); },
    playError: () => { unlockAudio(); sendSynthCmd({ t: 'err' }); },
    clearSynth: () => { sendSynthCmd({ t: 'clear' }); },
    getLiveBass: () => (synthMuted ? 0 : liveBass),
    getLiveMid: () => (synthMuted ? 0 : liveMid),
    getLiveHigh: () => (synthMuted ? 0 : liveHigh),

    prepareTrack,
    startTrack,
    setTrackMuted,
    seekTrack,
    setTrackRate,
    pauseTrack,
    resumeTrack,
    stopTrack,
    getTrackTimeSec,
    isTrackPlaying: () => !!(activeDeck && activeDeck.playing),
    isTrackCompleted: () => !!(activeDeck && activeDeck.completed),
    prepareStandby,
    activateStandby,

    startPreviewClip,
    stopPreviewClip,

    pickAndStageAudioFile,
    stageDroppedFile,
    onFileDropped,
    runMirDspWorker,
    decodeAudioFromVfs: async (filePath, callback) => {
      try {
        const raw = await idbGet(AUDIO_STORE, normPath(filePath));
        if (!raw) { callback(false, null, 0, 0); return; }
        const bytes = raw instanceof Uint8Array ? raw : new Uint8Array(raw);
        const res = await decodeToMono22050(bytes);
        callback(true, res.pcm, res.sampleRate, res.durationSec);
      } catch {
        callback(false, null, 0, 0);
      }
    },
    runOnnxBeatWorker,

    fetchBinary,
    yieldToMain,
    vibrate,
    onAppBackground,
    notifyAppReady,
    lsGet,
    lsSet,
    lsRemove,
    exportJsonDownload,
    pickJsonText,
    nowMs: () => Date.now(),
    perfNowMs: () => (typeof performance !== 'undefined' ? performance.now() : Date.now()),
    currentMonth1Based: () => new Date().getMonth() + 1,
  };
})();
