// Service worker for LuminaFlex web viewer.
//
// Cache strategy:
//  - Network-first for the app shell, styles, and source modules
//    so deploys ship immediately instead of serving stale code.
//  - Cache-first for everything else (icons and manifest) — these are
//    static and safe to serve from cache.
//
// >>> INVALIDATE ON EVERY DEPLOY: bump CACHE below (e.g. v2 -> v3). <<<
// The activate handler then purges every older cache, so clients drop stale
// /src/*.js and index.html on the next load. (There is no build/hashing step,
// so the version string is the cache-buster.)
const CACHE = "lumina-web-v4";
const PRECACHE = ["/", "/index.html", "/styles/main.css", "/manifest.webmanifest"];

/** App code & shell — must always reflect the latest deploy. */
function isNetworkFirst(pathname) {
  return pathname === "/"
    || pathname.endsWith(".html")
    || pathname.startsWith("/src/")
    || pathname.startsWith("/styles/");
}

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches
      .open(CACHE)
      .then((cache) => cache.addAll(PRECACHE))
      .then(() => self.skipWaiting()),
  );
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((key) => key !== CACHE).map((key) => caches.delete(key))))
      .then(() => self.clients.claim()),
  );
});

async function networkFirst(request) {
  try {
    const response = await fetch(request);
    if (response.ok && response.type !== "opaque") {
      const copy = response.clone();
      caches.open(CACHE).then((cache) => cache.put(request, copy));
    }
    return response;
  } catch {
    const cached = await caches.match(request);
    if (cached) return cached;
    return new Response("Offline and resource not cached.", {
      status: 504,
      headers: { "Content-Type": "text/plain; charset=utf-8" },
    });
  }
}

async function cacheFirst(request) {
  const cached = await caches.match(request);
  if (cached) return cached;
  try {
    const response = await fetch(request);
    if (!response.ok || response.type === "opaque") return response;
    const copy = response.clone();
    caches.open(CACHE).then((cache) => cache.put(request, copy));
    return response;
  } catch {
    return new Response("Offline and resource not cached.", {
      status: 504,
      headers: { "Content-Type": "text/plain; charset=utf-8" },
    });
  }
}

self.addEventListener("fetch", (event) => {
  if (event.request.method !== "GET") return;
  const url = new URL(event.request.url);
  if (url.origin !== self.location.origin) return;

  event.respondWith(isNetworkFirst(url.pathname) ? networkFirst(event.request) : cacheFirst(event.request));
});
