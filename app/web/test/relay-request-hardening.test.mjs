import test from "node:test";
import assert from "node:assert/strict";
import { refreshHostPresence, waitForHostViewer } from "../src/host-relay.js";
import { createSupportCode, connectSupportCode } from "../src/wormhole.js";
import { listRelayDevices, connectToRelayDevice } from "../src/relay.js";
import { fetchSsoConfig } from "../src/sso.js";

function jsonResponse(data = {}) {
  return { ok: true, status: 200, json: async () => data };
}

function mockFetch(t, calls, response = jsonResponse()) {
  const savedFetch = globalThis.fetch;
  globalThis.fetch = async (url, options) => {
    calls.push({ url: String(url), options });
    return response;
  };
  t.after(() => { globalThis.fetch = savedFetch; });
}

test("host presence and pending-viewer relay requests forbid redirects", async t => {
  const calls = [];
  mockFetch(t, calls, jsonResponse({ sessions: [] }));
  const host = {
    registrationGeneration: 1,
    capturing: true,
    deviceId: "123456789",
    token: "owner-token",
    relayBaseUrl: "https://relay.example",
    presenceTimer: null,
    presenceRequest: null,
    presenceFailed: false,
    retiredSessions: new Set(),
    viewerSessionOwners: new WeakMap(),
    endpointCredential: "endpoint-secret",
    viewerWait: null,
    viewerWaitPromise: null,
    sessionPollTimer: null,
    refreshPresence() {},
    stop() {},
    onStatus() {},
    onState() {},
    viewerOwnerIsCurrent() { return true; },
  };

  await refreshHostPresence(host, 1);
  assert.equal(calls.at(-1).options.redirect, "error");
  clearTimeout(host.presenceTimer);

  t.mock.timers.enable({ apis: ["setTimeout"], now: 1_000_000 });
  const waiting = waitForHostViewer(host);
  t.mock.timers.tick(1_000);
  await new Promise(setImmediate);
  assert.equal(calls.at(-1).options.redirect, "error");
  host.cancelViewerWait();
  await assert.rejects(waiting, /stopped|replaced/i);
});

test("wormhole support requests forbid redirects and are always time bounded", async t => {
  const calls = [];
  mockFetch(t, calls, jsonResponse({ code: "123456" }));
  await createSupportCode("https://relay.example", "123456789", "owner-token");
  assert.equal(calls[0].options.redirect, "error");
  assert.ok(calls[0].options.signal instanceof AbortSignal);

  await connectSupportCode("https://relay.example", "123456");
  assert.equal(calls[1].options.redirect, "error");
  assert.ok(calls[1].options.signal instanceof AbortSignal);
});

test("relay device requests are time bounded even without caller cancellation", async t => {
  const calls = [];
  mockFetch(t, calls, jsonResponse({ devices: [] }));
  await listRelayDevices("https://relay.example", { deviceId: "123456789", token: "owner-token" });
  assert.equal(calls[0].options.redirect, "error");
  assert.ok(calls[0].options.signal instanceof AbortSignal);

  await connectToRelayDevice("123456789", "password", "https://relay.example");
  assert.equal(calls[1].options.redirect, "error");
  assert.ok(calls[1].options.signal instanceof AbortSignal);
});

test("SSO config forbids redirects and is time bounded", async t => {
  const calls = [];
  mockFetch(t, calls, jsonResponse({ enabled: false }));
  const savedWindow = globalThis.window;
  globalThis.window = { location: { origin: "https://relay.example" } };
  t.after(() => {
    if (savedWindow === undefined) delete globalThis.window;
    else globalThis.window = savedWindow;
  });
  await fetchSsoConfig("https://relay.example");
  assert.equal(calls[0].options.redirect, "error");
  assert.ok(calls[0].options.signal instanceof AbortSignal);
});
