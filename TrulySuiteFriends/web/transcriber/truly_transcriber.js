// The transcriber in the browser (the user asked, 2026-10-28: "get the base
// 60MB model; on web put the transcriber download front and center").
//
// whisper.cpp built for WebAssembly (@fugood/node-whisper-wasm 1.1.3, MIT,
// kept beside this file in ./whisper/ because a page may only start a
// worker from its own site), with the same model the phones use: base,
// quantised q5_1, whisper.cpp's own file from Hugging Face (59,707,625
// bytes). The model is downloaded once into the browser's Cache Storage
// and read from there by the worker; all the work runs in that worker, so
// the page never freezes.
//
// Threads (2026-10-28): on a cross-origin isolated page (COOP same-origin +
// COEP, as trulysuite.com sends for /friends3/), the browser gives shared
// memory, and the package's pthread build (wasm/whisper-node.threads.*)
// runs on min(8, cores - 1) threads, several times faster. Anywhere else
// (/friends/, Safari without credentialless COEP) the single-thread build,
// as before: the same code for both.
//
// A recording (WebM/Opus, MP4/AAC, a video's sound) is decoded by the
// browser itself (Web Audio's decodeAudioData) at 16 kHz mono, the piece
// asked for cut out, and that handed to the worker: no ffmpeg here.
//
// Loaded by the app (truly_transcriber's web engine) with import() only
// when the transcriber is first wanted; nothing here runs before.

const LIB_URL = new URL('./whisper/index.js', import.meta.url).href;

export const MODEL_URL =
  'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin';
export const MODEL_BYTES = 59707625;
const CACHE_NAME = 'truly.transcriber.models';
const RATE = 16000;

// ---------------------------------------------------------------------------
// What the browser can do

export function supported() {
  try {
    return (
      typeof WebAssembly === 'object' &&
      typeof Worker === 'function' &&
      typeof caches === 'object' &&
      !!(self.OfflineAudioContext || self.webkitOfflineAudioContext ||
        self.AudioContext || self.webkitAudioContext)
    );
  } catch (_) {
    return false;
  }
}

/// The threads whisper.cpp runs on here: min(8, cores - 1) on a cross-origin
/// isolated page (shared memory), else 1 (the single-thread build). Two or
/// more take the pthread build.
export function threads() {
  try {
    const cores = Number(navigator.hardwareConcurrency) || 1;
    if (
      self.crossOriginIsolated === true &&
      typeof SharedArrayBuffer === 'function' &&
      typeof Atomics === 'object' &&
      cores > 1
    ) {
      return Math.max(1, Math.min(8, cores - 1));
    }
  } catch (_) {}
  return 1;
}

/// Asks the browser to keep the site's storage (the model) when space runs
/// short; Safari may still clear it for a site not opened in weeks, unless
/// it was added to the home screen.
export async function persist() {
  try {
    if (navigator.storage && navigator.storage.persist) {
      if (await navigator.storage.persisted()) return true;
      return await navigator.storage.persist();
    }
  } catch (_) {}
  return false;
}

// ---------------------------------------------------------------------------
// The model: downloaded once into Cache Storage

export async function isInstalled() {
  try {
    const cache = await caches.open(CACHE_NAME);
    const hit = await cache.match(MODEL_URL);
    if (!hit) return false;
    const size = Number(hit.headers.get('x-truly-bytes') || 0);
    // A download cut short never takes the model's name; this only catches
    // one put there some other way.
    return size === 0 || size > 1000000;
  } catch (_) {
    return false;
  }
}

let downloading = null; // { promise, controller, listeners, received, total }

export function installing() {
  return downloading !== null;
}

/// Downloads the model (or joins the download under way). [onProgress] hears
/// (received, total) bytes.
export function install(onProgress) {
  if (downloading) {
    if (onProgress) downloading.listeners.push(onProgress);
    return downloading.promise;
  }
  const controller = new AbortController();
  const state = {
    controller,
    listeners: onProgress ? [onProgress] : [],
    received: 0,
    total: MODEL_BYTES,
    promise: null,
  };
  const hear = () => {
    for (const h of state.listeners.slice()) {
      try {
        h(state.received, state.total);
      } catch (_) {}
    }
  };
  state.promise = (async () => {
    if (await isInstalled()) return;
    // Asked first, while the tap that started it still counts as the
    // user's (Chrome grants it more readily then).
    persist();
    const response = await fetch(MODEL_URL, { signal: controller.signal });
    if (!response.ok) {
      throw new Error('HTTP ' + response.status + ' fetching the model');
    }
    state.total = Number(response.headers.get('content-length') || 0) || MODEL_BYTES;
    const reader = response.body.getReader();
    const chunks = [];
    let lastTold = 0;
    for (;;) {
      const next = await reader.read();
      if (next.done) break;
      chunks.push(next.value);
      state.received += next.value.byteLength;
      const now = Date.now();
      if (now - lastTold > 150) {
        lastTold = now;
        hear();
      }
    }
    hear();
    if (state.received < state.total) {
      throw new Error(
        'The download ended after ' + state.received + ' of ' + state.total + ' bytes');
    }
    const blob = new Blob(chunks, { type: 'application/octet-stream' });
    const cache = await caches.open(CACHE_NAME);
    await cache.put(
      MODEL_URL,
      new Response(blob, {
        headers: {
          'content-type': 'application/octet-stream',
          'content-length': String(blob.size),
          'x-truly-bytes': String(blob.size),
        },
      }),
    );
  })().finally(() => {
    downloading = null;
  });
  downloading = state;
  return state.promise;
}

/// Stops the download under way; its promise rejects with an AbortError.
export function cancelInstall() {
  if (downloading) downloading.controller.abort();
}

export async function remove() {
  await release();
  try {
    const cache = await caches.open(CACHE_NAME);
    await cache.delete(MODEL_URL);
  } catch (_) {}
}

// ---------------------------------------------------------------------------
// The engine: whisper.cpp in its worker, made once

let lib = null;
let context = null; // Promise of the WhisperContext

async function whisper() {
  if (!context) {
    context = (async () => {
      if (!(await isInstalled())) throw new Error('Download the base model first.');
      if (!lib) {
        lib = await import(LIB_URL);
        // The pthread build only with shared memory and two threads or
        // more (threads()). The worker reads the model from the cache this
        // file filled.
        lib.configureWasm({ threads: threads() > 1, modelCacheName: CACHE_NAME });
      }
      return lib.initWhisper({
        filePath: MODEL_URL,
        cacheModel: true,
        modelCacheName: CACHE_NAME,
      });
    })();
    context.catch(() => {
      context = null;
    });
  }
  return context;
}

async function release() {
  const c = context;
  context = null;
  if (!c) return;
  try {
    await (await c).release();
  } catch (_) {}
}

/// Loads the model into the worker ahead of the first recording.
export async function warmUp() {
  await whisper();
}

// ---------------------------------------------------------------------------
// Audio: decoded by the browser, 16 kHz mono

// The last recordings decoded, so a long one's pieces are not decoded again
// for each piece.
const decoded = []; // [{ key, pcm }]
const KEEP = 2;

function keyOf(source) {
  if (typeof source === 'string') return 's:' + source;
  // Bytes: their length and a few of them, enough to tell recordings apart.
  const b = source;
  let h = 2166136261;
  const step = Math.max(1, Math.floor(b.length / 4096));
  for (let i = 0; i < b.length; i += step) {
    h ^= b[i];
    h = Math.imul(h, 16777619);
  }
  return 'b:' + b.length + ':' + (h >>> 0).toString(16);
}

async function bytesOf(source) {
  if (typeof source === 'string') {
    const r = await fetch(source);
    if (!r.ok) throw new Error('Could not read the recording: HTTP ' + r.status);
    return await r.arrayBuffer();
  }
  return source.buffer.slice(source.byteOffset, source.byteOffset + source.byteLength);
}

function mixToMono(buffer) {
  const n = buffer.numberOfChannels;
  if (n === 1) return buffer.getChannelData(0).slice();
  const out = new Float32Array(buffer.length);
  for (let c = 0; c < n; c++) {
    const d = buffer.getChannelData(c);
    for (let i = 0; i < d.length; i++) out[i] += d[i] / n;
  }
  return out;
}

function resample(input, from) {
  if (from === RATE || input.length === 0) return input;
  const length = Math.max(1, Math.round((input.length * RATE) / from));
  const out = new Float32Array(length);
  const ratio = from / RATE;
  for (let i = 0; i < length; i++) {
    const p = i * ratio;
    const l = Math.floor(p);
    const r = Math.min(l + 1, input.length - 1);
    const w = p - l;
    out[i] = input[l] * (1 - w) + input[r] * w;
  }
  return out;
}

async function decodeBuffer(data) {
  // An offline context at 16 kHz resamples as it decodes; one that will
  // not be made at that rate (older Safari) decodes at its own, and the
  // sound is resampled here.
  const Offline = self.OfflineAudioContext || self.webkitOfflineAudioContext;
  if (Offline) {
    for (const rate of [RATE, 44100, 48000]) {
      let ctx;
      try {
        ctx = new Offline(1, 1, rate);
      } catch (_) {
        continue;
      }
      const buffer = await new Promise((ok, no) => {
        const p = ctx.decodeAudioData(data.slice(0), ok, no);
        if (p && p.then) p.then(ok, no);
      });
      return resample(mixToMono(buffer), buffer.sampleRate);
    }
  }
  const Ctx = self.AudioContext || self.webkitAudioContext;
  const ctx = new Ctx();
  try {
    const buffer = await ctx.decodeAudioData(data.slice(0));
    return resample(mixToMono(buffer), buffer.sampleRate);
  } finally {
    try {
      ctx.close();
    } catch (_) {}
  }
}

async function pcmOf(source) {
  const key = keyOf(source);
  const hit = decoded.find((d) => d.key === key);
  if (hit) return hit.pcm;
  let pcm;
  try {
    pcm = await decodeBuffer(await bytesOf(source));
  } catch (e) {
    throw new Error(
      'This browser could not read the recording' + (e && e.message ? ': ' + e.message : ''));
  }
  decoded.unshift({ key, pcm });
  decoded.length = Math.min(decoded.length, KEEP);
  return pcm;
}

/// How long [source] (bytes or an address) runs, in seconds.
export async function duration(source) {
  const pcm = await pcmOf(source);
  return pcm.length / RATE;
}

/// Forgets the decoded sound of [source] (all of them with none), for its
/// memory back.
export function forget(source) {
  if (source === undefined || source === null) {
    decoded.length = 0;
    return;
  }
  const key = keyOf(source);
  const i = decoded.findIndex((d) => d.key === key);
  if (i >= 0) decoded.splice(i, 1);
}

// ---------------------------------------------------------------------------
// Transcribing

let queue = Promise.resolve();

/// The words of [source] (bytes or an address) from [start] seconds for
/// [length] seconds (0 or less: to the end), timed in milliseconds from the
/// start of the whole recording: [{ start, end, text }]. [language] is a
/// code such as 'en', or 'auto'. [onProgress] hears 0..100. One at a time:
/// a second waits for the first.
export function transcribe(source, start, length, language, onProgress) {
  const run = queue.then(() => transcribeNow(source, start, length, language, onProgress));
  queue = run.catch(() => {});
  return run;
}

async function transcribeNow(source, start, length, language, onProgress) {
  const pcm = await pcmOf(source);
  const from = Math.max(0, Math.floor((start || 0) * RATE));
  const to = length > 0 ? Math.min(pcm.length, from + Math.ceil(length * RATE)) : pcm.length;
  if (to - from < RATE / 10) return []; // under a tenth of a second
  const piece = pcm.slice(from, to);
  const ctx = await whisper();
  const op = ctx.transcribeData(piece, {
    language: language || 'auto',
    maxThreads: threads(),
    onProgress: (p) => {
      if (onProgress) {
        try {
          onProgress(Math.max(0, Math.min(100, Math.round(p))));
        } catch (_) {}
      }
    },
  });
  const result = await op.promise;
  const segments = (result && result.segments) || [];
  // whisper.cpp times its parts in hundredths of a second; a build that
  // answered milliseconds would run far past the piece's end, and is read
  // as such.
  const pieceMs = ((to - from) / RATE) * 1000;
  const last = segments.reduce((m, s) => Math.max(m, Number(s.t1) || 0), 0);
  const scale = last * 10 > pieceMs * 1.5 + 1000 ? 1 : 10;
  const offset = Math.round((from / RATE) * 1000);
  const out = [];
  for (const s of segments) {
    const text = String(s.text || '').trim();
    if (!text) continue;
    out.push({
      start: offset + Math.round((Number(s.t0) || 0) * scale),
      end: offset + Math.round((Number(s.t1) || 0) * scale),
      text,
    });
  }
  return out;
}
