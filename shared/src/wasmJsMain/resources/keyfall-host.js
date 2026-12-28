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
        this.slots = [];
        for (let i = 0; i < this.totalSlots; i++) {
          this.slots.push({
            active: false, dead: true, id: 0, phase: 0, inc: 0, isError: false,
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
                for (let k = 0; k < 3; k++) this.trigger(0, this.errorFreqs[k], true, 0.28, 7.5);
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
              smp = this.sampleSine(p) * 0.62 +
                    this.sampleSine(p * 2) * 0.24 * (0.4 + 0.6 * b) +
                    this.sampleSine(p * 3) * 0.10 * b +
                    this.sampleSine(p * 4) * 0.04 * b;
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
    src.playbackRate.value = 1.0;

    if (!deck.gainNode) {
      deck.gainNode = ctx.createGain();
      deck.gainNode.connect(ctx.destination);
    }
    deck.gainNode.gain.value = deck.muted ? 0 : 1;
    src.connect(deck.gainNode);

    const clampedOffset = Math.max(0, Math.min(deck.buffer.duration - 0.01, offsetSec));
    deck.pausedOffsetSec = clampedOffset;
    deck.startedAtCtxTime = ctx.currentTime - clampedOffset;
    deck.completed = false;
    deck.playing = true;
    deck.source = src;

    src.onended = () => {
      if (deck.source === src && deck.playing) {
        deck.playing = false;
        deck.completed = true;
        deck.pausedOffsetSec = deck.buffer.duration;
        deck.source = null;
      }
    };
    try {
      src.start(0, clampedOffset);
      return true;
    } catch {
      deck.playing = false;
      deck.source = null;
      return false;
    }
  }

  function prepareTrack(filePath, muted, callback) {
    stopDeckSource(activeDeck);
    activeDeck = { filePath: normPath(filePath), buffer: null, source: null, gainNode: null, startedAtCtxTime: 0, pausedOffsetSec: 0, playing: false, completed: false, muted: !!muted };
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

  function startTrack() {
    if (!activeDeck || !activeDeck.buffer) return false;
    return startDeckFromOffset(activeDeck, 0);
  }

  function pauseTrack() {
    if (!activeDeck || !activeDeck.playing) return;
    const ctx = ensureAudioContext();
    if (ctx) {
      activeDeck.pausedOffsetSec = Math.max(0, ctx.currentTime - activeDeck.startedAtCtxTime);
    }
    stopDeckSource(activeDeck);
  }

  function resumeTrack() {
    if (!activeDeck || !activeDeck.buffer || activeDeck.completed) return;
    startDeckFromOffset(activeDeck, activeDeck.pausedOffsetSec);
  }

  function stopTrack() {
    if (!activeDeck) return;
    stopDeckSource(activeDeck);
    activeDeck.pausedOffsetSec = 0;
    activeDeck.completed = false;
  }

  function getTrackTimeSec() {
    if (!activeDeck) return 0;
    if (activeDeck.completed && activeDeck.buffer) return activeDeck.buffer.duration;
    if (!activeDeck.playing) return activeDeck.pausedOffsetSec;
    const ctx = ensureAudioContext();
    if (!ctx) return activeDeck.pausedOffsetSec;
    return Math.max(0, ctx.currentTime - activeDeck.startedAtCtxTime);
  }

  function prepareStandby(filePath, muted) {
    const gen = ++standbyReqGen;
    const n = normPath(filePath);
    if (standbyDeck && standbyDeck.filePath === n && standbyDeck.buffer) {
      standbyDeck.muted = !!muted;
      return;
    }
    standbyDeck = { filePath: n, buffer: null, source: null, gainNode: null, startedAtCtxTime: 0, pausedOffsetSec: 0, playing: false, completed: false, muted: !!muted };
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

  function stopPreviewClip() {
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
    const ctx = ensureAudioContext();
    if (!ctx) { if (onEnded) onEnded(); return; }
    if (ctx.state === 'suspended') ctx.resume().catch(() => {});
    loadAudioBuffer(filePath)
      .then((buf) => {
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
          stopPreviewClip();
          if (onEnded) onEnded();
        }, Math.ceil((dur + 0.1) * 1000));
      })
      .catch(() => {
        if (onEnded) onEnded();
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
        el.onload = () => resolve(el);
        el.onerror = reject;
        el.src = url;
      });
      URL.revokeObjectURL(url);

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
  // Audio File Picker
  // ---------------------------------------------------------------------------
  function pickAndStageAudioFile(destTrackId, callback) {
    const input = document.createElement('input');
    input.type = 'file';
    input.accept = 'audio/*,.mp3,.m4a,.aac,.wav,.flac,.ogg,.opus,.aiff,.aif';
    input.style.position = 'fixed';
    input.style.left = '-9999px';
    document.body.appendChild(input);

    let finished = false;
    const done = (json, pcm, jpeg, argb) => {
      if (finished) return;
      finished = true;
      input.remove();
      callback(json, pcm || null, jpeg || null, argb || null);
    };

    input.addEventListener('cancel', () => {
      done(JSON.stringify({ status: 'cancelled' }));
    });

    input.addEventListener('change', async () => {
      const file = input.files && input.files[0];
      if (!file) {
        done(JSON.stringify({ status: 'cancelled' }));
        return;
      }
      try {
        const rawBuf = new Uint8Array(await file.arrayBuffer());
        if (rawBuf.byteLength === 0) {
          done(JSON.stringify({ status: 'error', message: 'Выбранный аудиофайл пуст' }));
          return;
        }
        const rawExt = (file.name.includes('.') ? file.name.split('.').pop() : 'mp3')
          .toLowerCase()
          .replace(/[^a-z0-9]/g, '')
          .slice(0, 6) || 'mp3';
        const destPath = 'custom_tracks/' + destTrackId + '.' + rawExt;
        vfsWriteBytes(destPath, rawBuf);

        const meta = parseAudioMetadata(rawBuf);
        const [artRes, pcmRes] = await Promise.all([
          renderCoverArt(meta.cover),
          decodeToMono22050(rawBuf),
        ]);

        done(
          JSON.stringify({
            status: 'ok',
            destPath,
            displayName: file.name,
            title: meta.title || '',
            artist: meta.artist || '',
            sampleRate: pcmRes.sampleRate,
            durationSec: pcmRes.durationSec,
          }),
          pcmRes.pcm,
          artRes ? artRes.jpegBytes : null,
          artRes ? artRes.argb : null
        );
      } catch (err) {
        done(JSON.stringify({
          status: 'error',
          message: err && err.message ? err.message : 'Не удалось декодировать аудиофайл',
        }));
      }
    });

    input.click();
  }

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
        if (!d || d.type !== 'result') return;
        const entry = onnxPending.get(d.requestId);
        if (!entry) return;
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
    const copy = new Float32Array(melFloat32);
    const timer = setTimeout(() => {
      if (onnxPending.has(requestId)) {
        onnxPending.delete(requestId);
        callback(false, false, 0, null, null, null, null, null);
      }
    }, 120000);

    onnxPending.set(requestId, {
      timer,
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
      { type: 'infer', requestId, melBuffer: copy.buffer, numFrames: numFrames | 0 },
      [copy.buffer]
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
    nowMs: () => Date.now(),
    perfNowMs: () => (typeof performance !== 'undefined' ? performance.now() : Date.now()),
    currentMonth1Based: () => new Date().getMonth() + 1,
  };
})();
