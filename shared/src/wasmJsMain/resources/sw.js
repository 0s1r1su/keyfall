const APP_CACHE = 'keyfall-shell-v3.0.0';
const MODEL_CACHE = 'keyfall-models-v1';

const PRECACHE_URLS = [
  './',
  './index.html',
  './manifest.webmanifest',
  './keyfall-pwa.js',
  './keyfall-host.js',
  './mir-dsp-worker.js',
  './onnx-worker.js',
  './icons/apple-touch-icon.png',
  './icons/icon-192.png',
  './icons/icon-512.png',
  './icons/icon-maskable-512.png',
  './icons/favicon.svg',
  './fonts/NotoSans-Regular.ttf',
  './fonts/NotoSans-Medium.ttf',
  './fonts/NotoSans-Bold.ttf',
];

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(APP_CACHE).then((cache) =>
      Promise.allSettled(PRECACHE_URLS.map((u) => cache.add(u)))
    )
  );
});

self.addEventListener('message', (event) => {
  if (event.data && event.data.type === 'SKIP_WAITING') {
    self.skipWaiting();
  }
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys().then((keys) =>
      Promise.all(
        keys
          .filter((k) => k !== APP_CACHE && k !== MODEL_CACHE)
          .map((k) => caches.delete(k))
      )
    ).then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;

  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  const path = url.pathname;

  // Heavy ONNX model weights: dedicated CacheFirst bucket
  if (path.endsWith('.onnx')) {
    event.respondWith(cacheFirst(req, MODEL_CACHE));
    return;
  }

  // HTML navigations, manifest, and unhashed shell JS: NetworkFirst so updates propagate promptly
  if (
    req.mode === 'navigate' ||
    path.endsWith('/index.html') ||
    path.endsWith('.webmanifest') ||
    path.endsWith('/keyfall-pwa.js') ||
    path.endsWith('/keyfall-host.js') ||
    path.endsWith('/mir-dsp-worker.js') ||
    path.endsWith('/onnx-worker.js')
  ) {
    event.respondWith(networkFirst(req, APP_CACHE));
    return;
  }

  // Static JS, Wasm, MJS, fonts, icons: CacheFirst
  if (
    path.endsWith('.wasm') ||
    path.endsWith('.js') ||
    path.endsWith('.mjs') ||
    path.endsWith('.ttf') ||
    path.endsWith('.png') ||
    path.endsWith('.svg') ||
    path.endsWith('.txt')
  ) {
    event.respondWith(cacheFirst(req, APP_CACHE));
  }
});

async function cacheFirst(req, cacheName) {
  const cache = await caches.open(cacheName);
  const hit = await cache.match(req);
  if (hit) return hit;
  const resp = await fetch(req);
  if (resp && resp.ok && resp.type === 'basic') {
    cache.put(req, resp.clone()).catch(() => {});
  }
  return resp;
}

async function networkFirst(req, cacheName) {
  const cache = await caches.open(cacheName);
  try {
    const resp = await fetch(req);
    if (resp && resp.ok && resp.type === 'basic') {
      cache.put(req, resp.clone()).catch(() => {});
    }
    return resp;
  } catch {
    const hit = await cache.match(req);
    if (hit) return hit;
    if (req.mode === 'navigate') {
      const shell = await cache.match('./index.html');
      if (shell) return shell;
    }
    return new Response('Offline and not cached', {
      status: 503,
      statusText: 'Service Unavailable',
      headers: { 'Content-Type': 'text/plain; charset=utf-8' },
    });
  }
}
