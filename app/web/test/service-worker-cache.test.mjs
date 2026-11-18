import assert from "node:assert/strict";
import { createHash, webcrypto } from "node:crypto";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { runInNewContext } from "node:vm";

// Executes the actual production worker listener. CacheStorage and network
// responses are controlled fixtures; this is not browser/relay/media evidence.
const workerSource = await readFile(new URL("../sw.js", import.meta.url), "utf8");
const origin = "http://127.0.0.1:63616";
const ownerAuthorization = "Bearer controlled-owner";
const pendingPath = "/v1/devices/pending?deviceId=controlled-device&all=true";
const json = (body, status = 200, headers = {}) => new Response(JSON.stringify(body), {
  status, headers: { "Content-Type": "application/json", ...headers },
});

function workerFixture(network, { waitUntilFailure, source = workerSource } = {}) {
  const listeners = new Map();
  const stores = new Map();
  const requests = [];
  const writes = [];
  const toRequest = value => value instanceof Request
    ? value : new Request(new URL(String(value), origin));
  const key = value => {
    const request = toRequest(value);
    return `${request.method} ${request.url}`;
  };
  const fetch = async (input, options) => {
    const request = toRequest(input);
    requests.push({ request, cache: options?.cache ?? request.cache });
    return network(request, options);
  };
  const cacheHandle = name => ({
    async match(request) { return stores.get(name)?.get(key(request))?.response.clone(); },
    async put(input, response) {
      const request = toRequest(input);
      // Real CacheStorage does not enforce HTTP private/no-store directives.
      stores.get(name).set(key(request), { request: request.clone(), response: response.clone() });
      writes.push({ name, request });
    },
    async keys() { return [...stores.get(name).values()].map(value => value.request.clone()); },
    async delete(request) { return stores.get(name).delete(key(request)); },
    async addAll(inputs) {
      for (const input of inputs) await this.put(input, await fetch(toRequest(input)));
    },
  });
  const caches = {
    async keys() { return [...stores.keys()]; },
    async open(name) {
      if (!stores.has(name)) stores.set(name, new Map());
      return cacheHandle(name);
    },
    async delete(name) { return stores.delete(name); },
    async match(request, options = {}) {
      const names = options.cacheName ? [options.cacheName] : [...stores.keys()];
      for (const name of names) {
        const response = await cacheHandle(name).match(request);
        if (response) return response;
      }
    },
  };
  const self = {
    location: { origin },
    addEventListener(kind, handler) { listeners.set(kind, handler); },
    async skipWaiting() {},
    clients: { async claim() {} },
  };
  runInNewContext(source, { self, caches, fetch, URL, Request, Response, console, setTimeout, clearTimeout, crypto: webcrypto });
  return {
    caches, stores, requests, writes,
    request(path, authorization) {
      return new Request(new URL(path, origin), {
        headers: authorization ? { Authorization: authorization } : {},
      });
    },
    async dispatch(request) {
      let responsePromise;
      const lifetimes = [];
      listeners.get("fetch")({ request,
        respondWith(value) { responsePromise = Promise.resolve(value); },
        waitUntil(value) {
          if (waitUntilFailure) throw waitUntilFailure;
          lifetimes.push(Promise.resolve(value));
        },
      });
      const response = await (responsePromise ?? fetch(request));
      await Promise.all(lifetimes);
      return response;
    },
    async lifecycle(kind) {
      const lifetimes = [];
      listeners.get(kind)({ waitUntil(value) { lifetimes.push(Promise.resolve(value)); } });
      await Promise.all(lifetimes);
    },
    async seed(name, request, response) {
      await (await caches.open(name)).put(request, response);
    },
  };
}

test("actual worker refreshes an empty pending list after a viewer room appears", async () => {
  let roomAppeared = false;
  const worker = workerFixture(request => {
    assert.equal(request.headers.get("Authorization"), ownerAuthorization);
    return json({ sessions: roomAppeared ? [{ sessionId: "controlled-room", sessionToken: "controlled-token" }] : [] });
  });
  const request = worker.request(pendingPath, ownerAuthorization);
  assert.equal((await (await worker.dispatch(request)).json()).sessions.length, 0);
  roomAppeared = true;
  assert.equal((await (await worker.dispatch(request)).json()).sessions.length, 1,
    "the worker must consult live relay state instead of replaying cached empty rooms");
  assert.equal(worker.requests.length, 2);
  assert.equal(worker.writes.length, 0, "authenticated API payloads must not enter CacheStorage");
});

for (const authorization of [undefined, "Bearer controlled-wrong-owner"]) {
  test(`actual worker never replays cached owner credentials for ${authorization ? "wrong" : "missing"} authorization`, async () => {
    const worker = workerFixture(request => request.headers.get("Authorization") === ownerAuthorization
      ? json({ sessions: [{ sessionToken: "controlled-private-session-token" }] })
      : json({ error: "denied" }, 401));
    await worker.dispatch(worker.request(pendingPath, ownerAuthorization));
    const response = await worker.dispatch(worker.request(pendingPath, authorization));
    assert.equal(response.status, 401, "cached successful owner response must not replace authorization");
    assert.equal(worker.requests.length, 2);
  });
}

test("actual worker reads fresh signaling rather than replaying an old offer", async () => {
  let offer = "controlled-first-offer";
  const worker = workerFixture(() => json({ sdp: offer }));
  const request = worker.request("/v1/webrtc/signal?sessionId=controlled-room&role=offer", ownerAuthorization);
  await worker.dispatch(request);
  offer = "controlled-next-offer";
  assert.equal((await (await worker.dispatch(request)).json()).sdp, offer);
  assert.equal(worker.writes.length, 0);
});

test("historical cached API data is never an offline success fallback", async () => {
  const worker = workerFixture(() => { throw new TypeError("Controlled network offline"); });
  const request = worker.request(pendingPath, ownerAuthorization);
  await worker.seed("lumina-web-v4", request, json({ sessions: [{ sessionToken: "historical-controlled-secret" }] }));
  await assert.rejects(worker.dispatch(request), TypeError);
});

test("authenticated static requests bypass a cached public resource and HTTP cache", async () => {
  const worker = workerFixture(request => json({ value: request.headers.has("Authorization") ? "private-current" : "public" }));
  const path = "/manifest.webmanifest";
  await worker.dispatch(worker.request(path));
  const response = await worker.dispatch(worker.request(path, ownerAuthorization));
  assert.equal((await response.json()).value, "private-current");
  assert.equal(worker.requests.at(-1).cache, "no-store");
});

test("authenticated static requests cannot use a cached public resource offline", async () => {
  let offline = false;
  const worker = workerFixture(() => {
    if (offline) throw new TypeError("Controlled network offline");
    return new Response("controlled-public-manifest");
  });
  await worker.dispatch(worker.request("/manifest.webmanifest"));
  const writesBefore = worker.writes.length;
  offline = true;
  await assert.rejects(worker.dispatch(worker.request("/manifest.webmanifest", ownerAuthorization)), TypeError);
  assert.equal(worker.writes.length, writesBefore);
});

test("arbitrary queries on allowlisted public paths stay network-only", async () => {
  for (const path of ["/?token=controlled", "/manifest.webmanifest?session=controlled", "/styles/main.css?v=controlled"]) {
    let offline = false;
    const worker = workerFixture(() => {
      if (offline) throw new TypeError("Controlled network offline");
      return new Response("controlled-current-response");
    });
    const request = worker.request(path);
    await worker.dispatch(request);
    assert.equal(worker.writes.length, 0);
    assert.equal(worker.requests[0].cache, "no-store");
    offline = true;
    await assert.rejects(worker.dispatch(request), TypeError);
  }
});

for (const directive of ["no-store", "private, max-age=300"]) {
  test(`public resource responses marked ${directive} are not cached`, async () => {
    let value = 1;
    const worker = workerFixture(() => json({ value }, 200, { "Cache-Control": directive }));
    const request = worker.request("/manifest.webmanifest");
    await worker.dispatch(request);
    value = 2;
    assert.equal((await (await worker.dispatch(request)).json()).value, 2);
    assert.equal(worker.writes.length, 0);
  });
}

test("unlisted same-origin HTML has no private offline cache fallback", async () => {
  let offline = false;
  const worker = workerFixture(() => {
    if (offline) throw new TypeError("Controlled network offline");
    return new Response("controlled-private-dialog");
  });
  const request = worker.request("/private-session.html");
  await worker.dispatch(request);
  offline = true;
  await assert.rejects(worker.dispatch(request), TypeError);
});

test("dynamic request preserves owner authorization and uses HTTP no-store", async () => {
  const worker = workerFixture(request => {
    assert.equal(request.headers.get("Authorization"), ownerAuthorization);
    return json({ sessions: [] });
  });
  await worker.dispatch(worker.request(pendingPath, ownerAuthorization));
  assert.equal(worker.requests[0].cache, "no-store");
});

test("a public static icon remains available from the owned offline cache", async () => {
  let offline = false;
  const worker = workerFixture(() => {
    if (offline) throw new TypeError("Controlled network offline");
    return new Response("controlled-public-icon");
  });
  const request = worker.request("/icons/icon-192.png");
  await worker.dispatch(request);
  offline = true;
  assert.equal(await (await worker.dispatch(request)).text(), "controlled-public-icon");
  assert.equal(worker.requests.length, 1);
});

test("installed public app shell supports the manifest PWA start URL offline", async () => {
  let offline = false;
  const worker = workerFixture(() => {
    if (offline) throw new TypeError("Controlled network offline");
    return new Response("controlled-public-shell");
  });
  await worker.lifecycle("install");
  offline = true;
  const response = await worker.dispatch(worker.request("/?source=pwa"));
  assert.equal(response.status, 200);
  assert.equal(await response.text(), "controlled-public-shell");
});

test("installed public stylesheet supports the tracked CSS version offline", async () => {
  let offline = false;
  const worker = workerFixture(() => {
    if (offline) throw new TypeError("Controlled network offline");
    return new Response("controlled-public-stylesheet");
  });
  await worker.lifecycle("install");
  offline = true;
  assert.equal(await (await worker.dispatch(worker.request("/styles/main.css?v=4"))).text(), "controlled-public-stylesheet");
});

test("activation retires historical credential-bearing API cache entries", async () => {
  const worker = workerFixture(() => json({ sessions: [] }));
  const request = worker.request(pendingPath, ownerAuthorization);
  await worker.seed("lumina-web-v4", request, json({ sessions: [{ sessionToken: "historical-controlled-secret" }] }));
  await worker.lifecycle("activate");
  assert.equal(await worker.caches.match(request), undefined);
});

test("activation preserves caches belonging to another same-origin project", async () => {
  const worker = workerFixture(() => new Response("public"));
  const request = worker.request("/icons/icon-192.png");
  await worker.seed("unrelated-project-cache", request, new Response("unrelated-public-icon"));
  await worker.lifecycle("activate");
  const response = await worker.caches.match(request, { cacheName: "unrelated-project-cache" });
  assert.ok(response, "activation must preserve the other project's cache");
  assert.equal(await response.text(), "unrelated-public-icon");
});

test("an unrelated cache cannot override the owned public icon", async () => {
  const worker = workerFixture(() => new Response("owned-public-icon"));
  const request = worker.request("/icons/icon-192.png");
  await worker.seed("unrelated-project-cache", request, new Response("unrelated-icon"));
  assert.equal(await (await worker.dispatch(request)).text(), "owned-public-icon");
});

test("install does not persist successful shell responses marked private or no-store", async () => {
  const worker = workerFixture(() => new Response("controlled-private-shell", {
    headers: { "Cache-Control": "private, no-store" },
  }));
  await assert.rejects(worker.lifecycle("install"), /Could not cache public asset/);
  assert.equal(worker.writes.length, 0);
});

test("a successful fresh public response survives CacheStorage failure", async () => {
  const worker = workerFixture(() => new Response("fresh-public-shell"));
  worker.caches.open = async () => { throw new Error("Controlled cache quota failure"); };
  assert.equal(await (await worker.dispatch(worker.request("/"))).text(), "fresh-public-shell");
});

test("a successful fresh public response survives cache-body cloning failure", async () => {
  // Controlled resource-boundary failure in the actual listener, not a claim
  // that a real browser/relay fetch has reached this condition.
  const worker = workerFixture(() => {
    const response = new Response("fresh-public-shell");
    response.clone = () => { throw new TypeError("Controlled cache-body clone failure"); };
    return response;
  });
  assert.equal(await (await worker.dispatch(worker.request("/"))).text(), "fresh-public-shell");
  assert.equal(worker.writes.length, 0);
});

test("a successful fresh public response survives a retired fetch-event lifetime", async () => {
  // Model the standard waitUntil InvalidStateError boundary without changing
  // production dispatch or treating the fixture as real browser evidence.
  const worker = workerFixture(() => new Response("fresh-public-shell"), {
    waitUntilFailure: new DOMException("Controlled retired fetch-event lifetime", "InvalidStateError"),
  });
  assert.equal(await (await worker.dispatch(worker.request("/"))).text(), "fresh-public-shell");
});


test("production caches one verified startup graph and serves it without network requests", async () => {
  const paths = [...workerSource.matchAll(/^  '(\/[^']*)',$/gm)].map(match => match[1]);
  const fileBody = name => name === "/" ? "/index.html" : name;
  const files = Object.fromEntries(paths.map(path => [path, createHash("sha256").update(fileBody(path)).digest("hex")]));
  const source = workerSource.replace("const ASSET_HASHES = null;", `const ASSET_HASHES = ${JSON.stringify({ version: "release-1", files })};`);
  let mixedDeployment = true;
  const worker = workerFixture(request => {
    const path = new URL(request.url).pathname;
    return new Response(mixedDeployment && path === "/src/app.js" ? "new release" : fileBody(path));
  }, { source });
  await assert.rejects(worker.lifecycle("install"), /Release asset changed/);
  mixedDeployment = false;
  await worker.lifecycle("install");
  const installedRequests = worker.requests.length;
  for (const path of ["/?source=pwa", "/src/app.js", "/styles/main.css?v=4"]) {
    const response = await worker.dispatch(worker.request(path));
    const normalizedPath = new URL(path, origin).pathname;
    assert.equal(await response.text(), fileBody(normalizedPath));
  }
  mixedDeployment = true;
  const launch = worker.request("/?connect=1&host=example.test");
  Object.defineProperty(launch, "mode", { value: "navigate" });
  assert.equal(await (await worker.dispatch(launch)).text(), "/index.html");
  assert.equal(new URL(launch.url).searchParams.get("host"), "example.test");
  assert.equal(worker.requests.length, installedRequests);
});
