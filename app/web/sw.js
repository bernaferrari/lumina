// Only public application resources belong in the offline cache. Live relay
// state and authorization must always reach the network unchanged.
// The production image embeds the complete graph's content hashes.
const ASSET_HASHES = null;
const CACHE = ASSET_HASHES ? "lumina-web-" + ASSET_HASHES.version : "lumina-web-dev-v20";
const STORAGE_DEADLINE_MS = 2000;
const PUBLIC_STATIC = new Set([
  '/',
  '/index.html',
  '/install.html',
  '/vnc.html',
  '/styles/main.css',
  '/styles/connect.css',
  '/styles/vnc.css',
  '/fonts/dm-sans.css',
  '/fonts/dm-sans-latin.woff2',
  '/fonts/dm-sans-latin-ext.woff2',
  '/fonts/dm-sans-italic-latin.woff2',
  '/fonts/dm-sans-italic-latin-ext.woff2',
  '/manifest.webmanifest',
  '/icons/wordmark.png',
  '/icons/remote-computer.png',
  '/icons/icon-128.png',
  '/icons/icon-16.png',
  '/icons/icon-192.png',
  '/icons/icon-32.png',
  '/icons/icon-48.png',
  '/icons/icon-512.png',
  '/src/theme.js',
  '/src/app.js',
  '/src/audio.js',
  '/src/canvas.js',
  '/src/chacha20-poly1305.js',
  '/src/connect-form.js',
  '/src/connect.js',
  '/src/control-records.js',
  '/src/control.js',
  '/src/credentials.js',
  '/src/crypto-probe.js',
  '/src/crypto.js',
  '/src/decoder.js',
  '/src/errors.js',
  '/src/gateway-e2ee.js',
  '/src/host.js',
  '/src/host-panel.js',
  '/src/host-relay.js',
  '/src/host-signaling.js',
  '/src/host-video.js',
  '/src/held-input.js',
  '/src/text-draft.js',
  '/src/remote-clipboard.js',
  '/src/touch-input.js',
  '/src/keyboard.js',
  '/src/latest-slot.js',
  '/src/ml-kem-768.js',
  '/src/native-handshake.js',
  '/src/pairing.js',
  '/src/protocol.js',
  '/src/qr.js',
  '/src/reconnect.js',
  '/src/relay.js',
  '/src/relay-totp-prompt.js',
  '/src/session-audio.js',
  '/src/session-collab.js',
  '/src/session-control.js',
  '/src/session-displays.js',
  '/src/session-files.js',
  '/src/session-intent.js',
  '/src/session-key.js',
  '/src/session-state.js',
  '/src/sso.js',
  '/src/vendor/novnc-rfb-bundle.js',
  '/src/vendor/novnc-rfb.js',
  '/src/video-fragment.js',
  '/src/viewer-chrome.js',
  '/src/viewer-dom.js',
  '/src/viewer-events.js',
  '/src/viewer-gateway.js',
  '/src/viewer-health.js',
  '/src/viewer-input.js',
  '/src/viewer-session.js',
  '/src/viewer-shortcuts.js',
  '/src/viewer-transport.js',
  '/src/viewer-video.js',
  '/src/vnc-gateway.js',
  '/src/vnc.js',
  '/src/webrtc.js',
  '/src/wormhole.js',
  '/src/support-verification.js',
]);
const PRECACHE = [...PUBLIC_STATIC];

async function verifyReleaseAsset(path, response) {
  if (!ASSET_HASHES) return;
  const expected = ASSET_HASHES.files[path === "/" ? "/index.html" : path];
  const digest = await crypto.subtle.digest("SHA-256", await response.clone().arrayBuffer());
  const actual = Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, "0")).join("");
  if (actual !== expected) throw new Error(`Release asset changed during installation: ${path}`);
}

function publicCacheKey(url) {
  if (url.hash) return null;
  // These two literal public variants are present in the tracked manifest and
  // app shell. No other query is normalized or admitted to CacheStorage.
  if (url.pathname === "/" && url.search === "?source=pwa") return new URL("/", url.origin).href;
  if (url.pathname === "/styles/main.css" && url.search === "?v=4") return new URL(url.pathname, url.origin).href;
  if (url.search || !PUBLIC_STATIC.has(url.pathname)) return null;
  return url.href;
}

function reusablePublicResponse(response) {
  return response?.ok && response.type !== "opaque"
    && !/(?:^|,)\s*(?:private|no-store)(?:\s*(?:=|,)|\s*$)/i.test(response.headers.get("Cache-Control") || "");
}

async function boundedStorage(task) {
  let timer;
  try {
    return await Promise.race([
      task,
      new Promise(resolve => { timer = setTimeout(() => resolve(undefined), STORAGE_DEADLINE_MS); }),
    ]);
  } catch {
    // Cache availability/quota must not replace a successful network response.
    return undefined;
  } finally {
    clearTimeout(timer);
  }
}

function readPublic(key) {
  return boundedStorage((async () => {
    const cache = await caches.open(CACHE);
    const response = await cache.match(key);
    if (reusablePublicResponse(response)) return response;
    if (response) await cache.delete(key);
    return undefined;
  })());
}

function storePublic(key, response) {
  return boundedStorage((async () => {
    const cache = await caches.open(CACHE);
    if (reusablePublicResponse(response)) await cache.put(key, response);
    else await cache.delete(key);
  })());
}

function retainPublicWrite(event, key, response) {
  // Clone before returning the network body. All storage errors are contained
  // and the fetch event owns the bounded storage lifetime.
  try {
    event.waitUntil(storePublic(key, response.clone()));
  } catch {
    // Body cloning or an expired event lifetime cannot invalidate a fresh
    // network response. CacheStorage operations themselves remain best effort.
  }
}

function offlineUnavailable() {
  return new Response("Offline and public resource not cached.", {
    status: 504,
    headers: { "Content-Type": "text/plain; charset=utf-8" },
  });
}

async function networkFirst(event, key) {
  let response;
  try {
    response = await fetch(event.request, { cache: "no-cache" });
  } catch {
    return await readPublic(key) || offlineUnavailable();
  }
  retainPublicWrite(event, key, response);
  return response;
}

async function cacheFirst(event, key, request = event.request) {
  const cached = await readPublic(key);
  if (cached) return cached;
  let response;
  try {
    response = await fetch(request, { cache: "no-cache" });
    if (ASSET_HASHES) await verifyReleaseAsset(new URL(key).pathname, response);
  } catch {
    return offlineUnavailable();
  }
  retainPublicWrite(event, key, response);
  return response;
}

self.addEventListener("install", event => {
  event.waitUntil((async () => {
    // Cache.addAll ignores HTTP private/no-store directives. Inspect each
    // public response before admission, including initial installation.
    const cache = await caches.open(CACHE);
    const requests = PRECACHE.map(async path => {
      const key = new URL(path, self.location.origin).href;
      const response = await fetch(key, { cache: "no-cache" });
      if (!reusablePublicResponse(response)) throw new Error(`Could not cache public asset ${path}`);
      await verifyReleaseAsset(path, response);
      await cache.put(key, response);
    });
    await Promise.all(requests);
    // Keep the old graph serving its existing pages until they close. A
    // worker replacement during an import could otherwise mix releases.
    if (!ASSET_HASHES) await self.skipWaiting();
  })());
});

self.addEventListener("activate", event => {
  event.waitUntil((async () => {
    await boundedStorage((async () => {
      const names = await caches.keys();
      await Promise.all(names.filter(name => name.startsWith("lumina-web-") && name !== CACHE)
        .map(name => caches.delete(name)));
    })());
    if (!ASSET_HASHES) await self.clients.claim();
  })());
});

self.addEventListener("fetch", event => {
  if (event.request.method !== "GET") return;
  const url = new URL(event.request.url);
  if (url.origin !== self.location.origin) return;

  if (ASSET_HASHES && event.request.mode === "navigate" &&
      ["/", "/index.html"].includes(url.pathname) && !event.request.headers.has("Authorization")) {
    // Query parameters stay in the address bar for the app to consume. Load
    // the shell from the same verified release graph as its scripts and CSS.
    const shell = new URL("/", url.origin).href;
    event.respondWith(cacheFirst(event, shell, shell));
    return;
  }

  const key = event.request.headers.has("Authorization") || url.pathname.startsWith("/v1/")
    ? null : publicCacheKey(url);
  if (!key) {
    // Preserve the original request, credentials and cancellation. A failed
    // authenticated/live request stays failed; neither cache may replay it.
    event.respondWith(fetch(event.request, { cache: "no-store" }));
    return;
  }
  // Icons, the manifest and the unmodified upstream font files are immutable
  // public assets; everything else (pages, scripts, stylesheets) is network-first.
  if (ASSET_HASHES) {
    event.respondWith(cacheFirst(event, key));
    return;
  }
  const staticFirst = url.pathname.startsWith("/icons/") || url.pathname === "/manifest.webmanifest"
    || (url.pathname.startsWith("/fonts/") && url.pathname.endsWith(".woff2"));
  event.respondWith(staticFirst ? cacheFirst(event, key) : networkFirst(event, key));
});
