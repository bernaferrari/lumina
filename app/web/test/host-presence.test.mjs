import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { WebHost } from "../src/host.js";

const response = (status = 200, data = {}) => ({ ok: status >= 200 && status < 300, status, json: async () => data });
const deferred = () => {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
};
async function settle() { for (let count = 0; count < 12; count++) await new Promise(setImmediate); }

function captureFixture(t, fetchImpl) {
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval", "Date"], now: 1_000_000 });
  const saved = { fetch: globalThis.fetch, encoder: globalThis.VideoEncoder, media: navigator.mediaDevices };
  const tracks = [];
  const makeStream = () => {
    const track = { stopped: false, addEventListener() {}, getSettings: () => ({ width: 1280, height: 720 }), stop() { this.stopped = true; } };
    tracks.push(track);
    return { getVideoTracks: () => [track], getTracks: () => [track] };
  };
  globalThis.fetch = fetchImpl;
  globalThis.VideoEncoder = class {
    static async isConfigSupported(config) { return { supported: config.codec.startsWith("avc1") }; }
  };
  navigator.mediaDevices = { getDisplayMedia: async () => makeStream() };
  const statuses = [];
  const states = [];
  const host = new WebHost({ relayBaseUrl: "http://127.0.0.1:8080", onStatus: (...value) => statuses.push(value), onState: state => states.push(state) });
  // This fixture tests presence ownership, not SDP, authentication or media.
  host.resumeViewerPolling = () => {};
  t.after(() => {
    host.stop();
    globalThis.fetch = saved.fetch;
    globalThis.VideoEncoder = saved.encoder;
    if (saved.media === undefined) delete navigator.mediaDevices;
    else navigator.mediaDevices = saved.media;
  });
  return { host, tracks, statuses, states, makeStream };
}

test("registered browser capture owns private bounded heartbeats and retires them on stop", async t => {
  const calls = [];
  const fixture = captureFixture(t, async (url, options) => {
    calls.push({ url: String(url), options });
    return response(200, { deviceId: "123456789", token: "owner-registration" });
  });
  await fixture.host.registerDevice();
  t.mock.timers.tick(30_000);
  await settle();
  assert.equal(calls.filter(call => call.url.endsWith("/heartbeat")).length, 0, "registration without capture must not own presence");
  await fixture.host.startCapture();
  await settle();
  fixture.host.createInvitation();
  t.mock.timers.tick(30_000);
  await settle();
  const heartbeats = calls.filter(call => call.url.endsWith("/heartbeat"));
  assert.equal(heartbeats.length, 2, "capture starts an immediate refresh and repeats below the90s offline limit");
  for (const call of heartbeats) {
    assert.equal(call.options.method, "POST");
    assert.deepEqual(JSON.parse(call.options.body), { deviceId: "123456789", token: "owner-registration" });
    assert.equal(new URL(call.url).search, "", "owner credentials never enter URL queries");
    assert.ok(call.options.signal instanceof AbortSignal, "each refresh has owned cancellation");
    assert.ok(!call.options.body.includes(fixture.host.endpointCredential), "screen credential is independent of routing presence");
  }
  fixture.host.stop();
  t.mock.timers.tick(120_000);
  await settle();
  assert.equal(calls.filter(call => call.url.endsWith("/heartbeat")).length, 2);
  assert.equal(fixture.host.endpointCredential, null);
  assert.ok(fixture.tracks.every(track => track.stopped));
});

test("actual WebHost stays online beyond90s through an isolated loopback HTTP heartbeat contract", async t => {
  const realFetch = globalThis.fetch;
  let lastSeen = Date.now();
  const received = [];
  const server = createServer(async (request, reply) => {
    let body = "";
    for await (const chunk of request) body += chunk;
    const data = body ? JSON.parse(body) : {};
    reply.setHeader("content-type", "application/json");
    if (request.url === "/v1/devices/register") {
      lastSeen = Date.now();
      reply.end(JSON.stringify({ deviceId: "123456789", token: "loopback-owner" }));
    } else if (request.url === "/v1/devices/heartbeat") {
      received.push(data);
      assert.deepEqual(data, { deviceId: "123456789", token: "loopback-owner" });
      lastSeen = Date.now();
      reply.end('{"ok":true}');
    } else if (request.url === "/v1/devices/support-connect") {
      const online = Date.now() - lastSeen < 90_000;
      reply.statusCode = online ? 200 : 404;
      reply.end(JSON.stringify(online ? { deviceId: "123456789" } : { error: "device offline" }));
    } else { reply.statusCode = 404; reply.end("{}"); }
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  t.after(() => { server.closeAllConnections(); server.close(); });
  const fixture = captureFixture(t, realFetch);
  fixture.host.relayBaseUrl = `http://127.0.0.1:${server.address().port}`;
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  await settle();
  for (let count = 0; count < 3; count++) { t.mock.timers.tick(30_000); await settle(); }
  t.mock.timers.tick(5_000);
  const result = await realFetch(`${fixture.host.relayBaseUrl}/v1/devices/support-connect`, { method: "POST", body: '{"code":"123456"}' });
  assert.equal(result.status, 200, "real HTTP routing remains online beyond the relay's90s presence window");
  assert.ok(received.length >= 3, "routing success must result from actual owner heartbeat requests");
});

test("a late capture cannot resurrect stopped sharing or presence", async t => {
  const fixture = captureFixture(t, async () => response(200, { deviceId: "123456789", token: "owner" }));
  await fixture.host.registerDevice();
  const capture = deferred();
  navigator.mediaDevices.getDisplayMedia = () => capture.promise;
  const pending = fixture.host.startCapture();
  fixture.host.stop();
  capture.resolve(fixture.makeStream());
  await assert.rejects(pending, /stopped|replaced/i);
  assert.equal(fixture.host.capturing, false);
  assert.equal(fixture.host.displayStream, null);
  assert.ok(fixture.tracks.every(track => track.stopped));
  assert.ok(!fixture.states.includes("capturing"));
});

test("a late registration cannot publish a stopped identity", async t => {
  const registration = deferred();
  const fixture = captureFixture(t, () => registration.promise);
  const pending = fixture.host.registerDevice();
  fixture.host.stop();
  registration.resolve(response(200, { deviceId: "123456789", token: "stale-owner" }));
  await assert.rejects(pending, /stopped|replaced/i);
  assert.equal(fixture.host.deviceId, null);
  assert.equal(fixture.host.token, null);
});

test("replacement registration aborts old presence and old rejection cannot revoke fresh authorization", async t => {
  let registrations = 0;
  const oldRefresh = deferred();
  const calls = [];
  const fixture = captureFixture(t, async (url, options) => {
    if (String(url).endsWith("/register")) {
      registrations++;
      return response(200, { deviceId: registrations === 1 ? "123456789" : "987654321", token: `owner-${registrations}` });
    }
    calls.push(options);
    return calls.length === 1 ? oldRefresh.promise : response();
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  const previous = fixture.host.createInvitation().credential;
  await fixture.host.registerDevice();
  await settle();
  assert.ok(calls.length >= 2, "fresh capture registration owns a fresh heartbeat");
  assert.ok(calls[0].signal.aborted, "the old registration's in-flight HTTP request is retired");
  assert.equal(fixture.host.endpointCredential, null, "replacement routing registration never retains old viewer authorization");
  const fresh = fixture.host.createInvitation().credential;
  assert.notEqual(fresh, previous);
  oldRefresh.resolve(response(401));
  await settle();
  assert.equal(fixture.host.deviceId, "987654321");
  assert.equal(fixture.host.endpointCredential, fresh);
  assert.equal(fixture.host.capturing, true);
  assert.deepEqual(JSON.parse(calls.at(-1).body), { deviceId: "987654321", token: "owner-2" });
});

test("slow presence refresh is bounded, abortable and never overlaps a live request", async t => {
  const calls = [];
  const fixture = captureFixture(t, async (url, options) => {
    if (String(url).endsWith("/register")) return response(200, { deviceId: "123456789", token: "owner" });
    calls.push(options);
    return new Promise((resolve, reject) => options.signal.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")), { once: true }));
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  await settle();
  assert.equal(calls.length, 1);
  t.mock.timers.tick(9_999);
  await settle();
  assert.equal(calls.length, 1);
  assert.equal(calls[0].signal.aborted, false);
  t.mock.timers.tick(1);
  await settle();
  assert.equal(calls[0].signal.aborted, true, "a stalled refresh cannot hold presence forever");
  t.mock.timers.tick(30_000);
  await settle();
  assert.equal(calls.length, 2);
  fixture.host.stop();
  assert.equal(calls[1].signal.aborted, true);
  t.mock.timers.tick(90_000);
  await settle();
  assert.equal(calls.length, 2);
});

test("transient presence failure is truthful, retries and preserves the independent invitation", async t => {
  let refreshes = 0;
  const fixture = captureFixture(t, async url => {
    if (String(url).endsWith("/register")) return response(200, { deviceId: "123456789", token: "owner" });
    if (++refreshes === 1) throw new TypeError("network unavailable");
    return response();
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  const invitation = fixture.host.createInvitation().credential;
  await settle();
  assert.ok(fixture.statuses.some(([message, error]) => error && /relay.*unavailable|relay.*reconnect/i.test(message)));
  assert.equal(fixture.host.endpointCredential, invitation);
  t.mock.timers.tick(30_000);
  await settle();
  assert.equal(refreshes, 2);
  assert.ok(fixture.statuses.some(([message, error]) => !error && /relay.*restored|relay.*reconnected/i.test(message)));
  assert.equal(fixture.host.capturing, true);
  assert.equal(fixture.host.endpointCredential, invitation);
});

test("revoked registration retires capture and owner authorization without another refresh", async t => {
  let refreshes = 0;
  const revoked = deferred();
  const fixture = captureFixture(t, async url => {
    if (String(url).endsWith("/register")) return response(200, { deviceId: "123456789", token: "owner" });
    refreshes++;
    return revoked.promise;
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  fixture.host.createInvitation();
  revoked.resolve(response(403));
  await settle();
  assert.equal(fixture.host.capturing, false);
  assert.equal(fixture.host.endpointCredential, null);
  assert.ok(fixture.tracks.every(track => track.stopped));
  assert.ok(fixture.statuses.some(([message, error]) => error && /registration|start sharing again/i.test(message)));
  t.mock.timers.tick(120_000);
  await settle();
  assert.equal(refreshes, 1);
});

test("invitation rotation and expiry do not extend access or end still-owned capture presence", async t => {
  let refreshes = 0;
  const fixture = captureFixture(t, async url => {
    if (String(url).endsWith("/register")) return response(200, { deviceId: "123456789", token: "owner" });
    refreshes++;
    return response();
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  await settle();
  const first = fixture.host.createInvitation(1).credential;
  const fresh = fixture.host.createInvitation(1).credential;
  assert.notEqual(fresh, first);
  t.mock.timers.tick(1000);
  await settle();
  assert.equal(fixture.host.endpointCredential, null);
  assert.equal(fixture.host.capturing, true, "screen capture is still owned, but cannot authorize a viewer after expiry");
  t.mock.timers.tick(29_000);
  await settle();
  assert.equal(refreshes, 2, "presence follows capture ownership, never an invitation's credential");
});

test("visible resume refreshes presence promptly without overlapping or retaining listeners after stop", async t => {
  const savedDocument = globalThis.document;
  const savedWindow = globalThis.window;
  const documentEvents = new EventTarget();
  documentEvents.hidden = true;
  const windowEvents = new EventTarget();
  globalThis.document = documentEvents;
  globalThis.window = windowEvents;
  t.after(() => {
    if (savedDocument === undefined) delete globalThis.document;
    else globalThis.document = savedDocument;
    if (savedWindow === undefined) delete globalThis.window;
    else globalThis.window = savedWindow;
  });
  let refreshes = 0;
  const paused = deferred();
  const fixture = captureFixture(t, async url => {
    if (String(url).endsWith("/register")) return response(200, { deviceId: "123456789", token: "owner" });
    refreshes++;
    return refreshes === 2 ? paused.promise : response();
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  await settle();
  documentEvents.dispatchEvent(new Event("visibilitychange"));
  await settle();
  assert.equal(refreshes, 1, "hidden-page changes never start an extra refresh");
  documentEvents.hidden = false;
  documentEvents.dispatchEvent(new Event("visibilitychange"));
  windowEvents.dispatchEvent(new Event("pageshow"));
  await settle();
  assert.equal(refreshes, 2, "returning from suspension refreshes immediately, with one request in flight");
  paused.resolve(response());
  await settle();
  fixture.host.stop();
  documentEvents.dispatchEvent(new Event("visibilitychange"));
  windowEvents.dispatchEvent(new Event("pageshow"));
  t.mock.timers.tick(120_000);
  await settle();
  assert.equal(refreshes, 2, "retired sharing owns no resume listener or refresh timer");
});

test("stopping during encoder capability probing retires the captured track", async t => {
  const fixture = captureFixture(t, async () => response(200, { deviceId: "123456789", token: "owner" }));
  await fixture.host.registerDevice();
  const probe = deferred();
  globalThis.VideoEncoder.isConfigSupported = () => probe.promise;
  const pending = fixture.host.startCapture();
  await settle();
  fixture.host.stop();
  probe.resolve({ supported: true });
  await assert.rejects(pending, /stopped|replaced/i);
  assert.equal(fixture.host.capturing, false);
  assert.equal(fixture.host.displayStream, null);
  assert.ok(fixture.tracks.every(track => track.stopped));
});

test("registration body remains abortable and cannot install identity after stop", async t => {
  const body = deferred();
  let signal;
  const fixture = captureFixture(t, async (url, options) => {
    signal = options.signal;
    return { ...response(), json: () => body.promise };
  });
  const pending = fixture.host.registerDevice();
  await settle();
  fixture.host.stop();
  assert.equal(signal.aborted, true, "registration owns response body cancellation until JSON is complete");
  body.resolve({ deviceId: "123456789", token: "stale-owner" });
  await assert.rejects(pending, /stopped|replaced/i);
  assert.equal(fixture.host.deviceId, null);
  assert.equal(fixture.host.token, null);
});

test("restarting presence in the same registration retires older request callbacks", async t => {
  const oldRefresh = deferred();
  let refreshes = 0;
  const fixture = captureFixture(t, async url => {
    if (String(url).endsWith("/register")) return response(200, { deviceId: "123456789", token: "owner" });
    return ++refreshes === 1 ? oldRefresh.promise : response();
  });
  await fixture.host.registerDevice();
  await fixture.host.startCapture();
  fixture.host.startPresence();
  await settle();
  const invitation = fixture.host.createInvitation().credential;
  oldRefresh.resolve(response(403));
  await settle();
  assert.equal(fixture.host.capturing, true);
  assert.equal(fixture.host.endpointCredential, invitation);
  t.mock.timers.tick(30_000);
  await settle();
  assert.equal(refreshes, 3, "only the current refresh schedules the next timer");
});
