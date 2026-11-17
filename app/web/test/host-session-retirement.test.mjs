import { test } from "node:test";
import assert from "node:assert/strict";
import { WebHost } from "../src/host.js";

const reply = (data = {}, status = 200) => ({ ok: status >= 200 && status < 300, status, json: async () => data });
const deferred = () => { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; };
async function settle() { for (let count = 0; count < 8; count++) await new Promise(setImmediate); }
const room = (sessionId, sessionToken = `${sessionId}-routing-token`) => ({ sessionId, sessionToken, iceServers: [] });

function fixture(t, fetchImpl) {
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval"] });
  const saved = { fetch: globalThis.fetch, rtc: globalThis.RTCPeerConnection, warn: console.warn };
  const warnings = [];
  globalThis.fetch = fetchImpl;
  globalThis.RTCPeerConnection = class { connectionState = "new"; remoteDescription = null; close() { this.connectionState = "closed"; } };
  console.warn = (...args) => warnings.push(args);
  const states = [];
  const statuses = [];
  const host = new WebHost({ relayBaseUrl: "https://relay.example.test", onState: value => states.push(value), onStatus: (...value) => statuses.push(value) });
  host.deviceId = "123456789"; host.token = "registration-owner-token"; host.capturing = true;
  // The fixture boundary is captured pixels; polling/retirement production methods are unchanged.
  host.resumeViewerPolling = () => {};
  t.after(() => { host.stop(); globalThis.fetch = saved.fetch; globalThis.RTCPeerConnection = saved.rtc; console.warn = saved.warn; });
  return { host, states, statuses, warnings };
}

test("approved browser enrollment sends the credential only to the chosen relay", async t => {
  const requests = [];
  const { host } = fixture(t, async (url, options) => {
    requests.push({ url, options });
    return reply({ deviceId: "987654321", token: "device-owner" });
  });
  host.capturing = false;
  await host.registerDevice({ enrollmentToken: "fixture-enrollment-token" });
  await host.registerDevice({ ssoToken: "fixture-sso-token" });
  assert.equal(requests.length, 2);
  assert.equal(requests[0].url, "https://relay.example.test/v1/devices/register");
  assert.equal(requests[0].options.redirect, "error");
  assert.equal(requests[0].options.headers.Authorization, "Bearer fixture-enrollment-token");
  assert.equal(JSON.parse(requests[0].options.body).oidcToken, undefined);
  assert.equal(requests[1].options.headers.Authorization, undefined);
  assert.equal(JSON.parse(requests[1].options.body).oidcToken, "fixture-sso-token");
  assert.equal(host.capturing, false);
});

test("two retired relay rooms cannot mask a fresh pending viewer", async t => {
  const requests = [];
  const { host } = fixture(t, async (url, options) => {
    requests.push({ url: String(url), options });
    return reply({ sessions: [room("old-one"), room("old-two"), room("fresh")] });
  });
  host.retiredSessions.add("old-one"); host.retiredSessions.add("old-two");
  let selected;
  const waiting = host.waitForViewer().then(value => { selected = value; }, () => {});
  t.mock.timers.tick(1000); await settle();
  assert.equal(selected?.sessionId, "fresh", "the production poll must select the nonretired room from the real all-sessions envelope");
  await waiting;
  const poll = requests.find(value => value.url.includes("/pending"));
  assert.equal(new URL(poll.url).searchParams.get("all"), "true");
  assert.equal(poll.options.headers.Authorization, "Bearer registration-owner-token");
});

test("accepting a selected pending room does not retire it before transport admission", async t => {
  const closed = [];
  const { host } = fixture(t, async (url, options) => {
    if (String(url).includes("/pending")) return reply({ sessions: [room("fresh")] });
    if (String(url).endsWith("/close")) closed.push({ url: String(url), body: JSON.parse(options.body) });
    return reply();
  });
  let selected;
  const waiting = host.waitForViewer().then(value => { selected = value; }, () => {});
  t.mock.timers.tick(1000); await settle();
  assert.ok(selected, "the actual pending-room selection must complete");
  await waiting;
  await host.acceptSession(selected); await settle();
  assert.equal(closed.length, 0, "admission must not close its freshly claimed room");
  assert.equal(host.currentSessionId, "fresh");
  assert.equal(host.retiredSessions.has("fresh"), false);
  host.retireViewerTransport(); await settle();
  assert.deepEqual(closed, [{ url: "https://relay.example.test/v1/sessions/fresh/close", body: { token: "fresh-routing-token" } }]);
});

test("stopped registration poll cannot overwrite or clear a replacement viewer wait", async t => {
  const old = deferred();
  let firstSignal;
  const requests = [];
  const { host } = fixture(t, async (url, options) => {
    if (String(url).endsWith("/close")) return reply();
    requests.push({ url: String(url), owner: options.headers.Authorization });
    if (requests.length === 1) { firstSignal = options.signal; return old.promise; }
    return reply({ sessions: [room("replacement")] });
  });
  const first = host.waitForViewer(); const firstOutcome = first.catch(error => error);
  t.mock.timers.tick(1000); await settle();
  host.stop();
  host.deviceId = "987654321"; host.token = "replacement-owner"; host.capturing = true;
  let replacement;
  const second = host.waitForViewer().then(value => { replacement = value; }, () => {});
  old.resolve(reply({ sessions: [room("stale")] })); await settle();
  assert.ok(await firstOutcome instanceof Error);
  assert.equal(firstSignal?.aborted, true, "retirement must abort the old owner's HTTP poll");
  t.mock.timers.tick(1000); await settle();
  assert.equal(replacement?.sessionId, "replacement"); await second;
  assert.equal(host.retiredSessions.has("replacement"), false);
  assert.equal(requests.at(-1).owner, "Bearer replacement-owner");
  assert.equal(new URL(requests.at(-1).url).searchParams.get("deviceId"), "987654321");
});

test("invitation rotation retires same-registration polling before a fresh wait", async t => {
  const old = deferred(); let polls = 0;
  const { host } = fixture(t, async url => {
    if (String(url).endsWith("/close")) return reply();
    return ++polls === 1 ? old.promise : reply({ sessions: [room("fresh-owner-invitation")] });
  });
  let firstError;
  const firstOutcome = host.waitForViewer().catch(error => { firstError = error; });
  t.mock.timers.tick(1000); await settle();
  const newCredential = host.createInvitation(30).credential;
  let fresh;
  const second = host.waitForViewer().then(value => { fresh = value; }, () => {});
  old.resolve(reply({ sessions: [room("old-invitation")] })); await settle();
  assert.ok(firstError instanceof Error, "rotation cancels the previous poll even without a registration change");
  await firstOutcome;
  t.mock.timers.tick(1000); await settle();
  assert.equal(fresh?.sessionId, "fresh-owner-invitation"); await second;
  assert.equal(host.endpointCredential, newCredential);
});

test("old close rejection cannot mutate fresh session or expose routing credentials", async t => {
  const close = deferred(); const requests = [];
  const { host, warnings } = fixture(t, async (url, options) => {
    requests.push({ url: String(url), options });
    return String(url).endsWith("old/close") ? close.promise : reply();
  });
  const credential = host.createInvitation(30).credential;
  await host.acceptSession(room("old", "old-exact-session-token"));
  host.retireViewerTransport(); await settle();
  await host.acceptSession(room("fresh", "fresh-exact-session-token"));
  const freshPeer = host.pc;
  close.resolve(reply({}, 403)); await settle();
  assert.equal(host.currentSessionId, "fresh");
  assert.equal(host.currentSessionToken, "fresh-exact-session-token");
  assert.equal(host.pc, freshPeer);
  assert.equal(host.endpointCredential, credential);
  const oldClose = requests.find(value => value.url.endsWith("old/close"));
  assert.ok(oldClose, "retirement must release the actual old relay room");
  assert.deepEqual(JSON.parse(oldClose.options.body), { token: "old-exact-session-token" });
  assert.equal(new URL(oldClose.url).search, "");
  assert.equal(oldClose.options.redirect, "error");
  assert.equal(oldClose.options.body.includes(credential), false);
  assert.equal(oldClose.options.body.includes("registration-owner-token"), false);
  assert.ok(warnings.length > 0, "rejected cleanup is a truthful generic diagnostic");
  assert.ok(!JSON.stringify(warnings).includes("old-exact-session-token"));
  assert.ok(!JSON.stringify(warnings).includes(credential));
});

test("retired room close is bounded and duplicate retirement sends no overlapping request", async t => {
  const closes = [];
  const { host } = fixture(t, async (url, options) => {
    if (!String(url).endsWith("/close")) return reply();
    closes.push(options);
    return new Promise((resolve, reject) => options.signal.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")), { once: true }));
  });
  await host.acceptSession(room("owned"));
  host.retireViewerTransport(); host.retireViewerTransport(); await settle();
  assert.equal(closes.length, 1, "one captured room owns one close request");
  assert.equal(closes[0].signal.aborted, false);
  t.mock.timers.tick(10_000); await settle();
  assert.equal(closes[0].signal.aborted, true);
  assert.equal(host.relayCloseRequests.size, 0);
  assert.equal(host.pc, null);
  assert.equal(host.currentSessionId, null);
});

test("owner expiry and stop release pending room and leave no active polling", async t => {
  const closes = []; let polls = 0;
  const { host } = fixture(t, async (url, options) => {
    if (String(url).endsWith("/close")) { closes.push({ url: String(url), body: JSON.parse(options.body) }); return reply(); }
    polls++; return reply({ sessions: [room("claimed")] });
  });
  host.createInvitation(2);
  let selected;
  const waiting = host.waitForViewer().then(value => { selected = value; }, () => {});
  t.mock.timers.tick(1000); await settle();
  assert.ok(selected); await waiting;
  t.mock.timers.tick(1000); await settle();
  assert.deepEqual(closes, [{ url: "https://relay.example.test/v1/sessions/claimed/close", body: { token: "claimed-routing-token" } }]);
  assert.equal(host.endpointCredential, null);
  host.stop(); t.mock.timers.tick(30_000); await settle();
  assert.equal(polls, 1);
  assert.equal(closes.length, 1);
  assert.equal(host.viewerWaitPromise, null);
});

test("rejected pending owner authorization stops sharing before any admission", async t => {
  let polls = 0;
  const { host, statuses } = fixture(t, async () => { polls++; return reply({}, 401); });
  host.createInvitation(30);
  const outcome = host.waitForViewer().catch(error => error);
  t.mock.timers.tick(1000); await settle();
  assert.equal(host.capturing, false, "a rejected owner token cannot leave the browser appearing ready for a viewer");
  assert.ok(await outcome instanceof Error);
  assert.equal(host.endpointCredential, null);
  assert.equal(host.pc, null);
  assert.ok(statuses.some(([message, error]) => error && /registration|sharing again/i.test(message)));
  t.mock.timers.tick(30_000); await settle(); assert.equal(polls, 1);
});

test("slow pending poll is abortable, bounded and never overlaps another request", async t => {
  const requests = [];
  const { host } = fixture(t, async (url, options) => {
    requests.push(options);
    return new Promise((resolve, reject) => options.signal.addEventListener("abort", () => reject(new DOMException("Aborted", "AbortError")), { once: true }));
  });
  const outcome = host.waitForViewer().catch(error => error);
  t.mock.timers.tick(1000); await settle();
  t.mock.timers.tick(9000); await settle();
  assert.equal(requests.length, 1);
  assert.equal(requests[0].signal.aborted, false);
  t.mock.timers.tick(1000); await settle();
  assert.equal(requests[0].signal.aborted, true);
  t.mock.timers.tick(1000); await settle();
  assert.equal(requests.length, 2);
  host.stop(); await settle();
  assert.equal(requests[1].signal.aborted, true);
  assert.ok(await outcome instanceof Error);
  t.mock.timers.tick(30_000); await settle();
  assert.equal(requests.length, 2);
});

test("resolved old invitation descriptor cannot be admitted after rotation", async t => {
  const closes = [];
  const { host } = fixture(t, async (url, options) => {
    if (String(url).endsWith("/close")) { closes.push(JSON.parse(options.body)); return reply(); }
    return reply({ sessions: [room("old-claimed")] });
  });
  host.createInvitation(30);
  let selected;
  const waiting = host.waitForViewer().then(value => { selected = value; }, () => {});
  t.mock.timers.tick(1000); await settle();
  assert.ok(selected); await waiting;
  host.createInvitation(30); await settle();
  const credential = host.endpointCredential;
  await assert.rejects(host.acceptSession(selected), /no longer current/);
  assert.equal(host.pc, null);
  assert.equal(host.currentSessionId, null);
  assert.equal(host.endpointCredential, credential);
  assert.deepEqual(closes, [{ token: "old-claimed-routing-token" }]);
});

test("late pending response body cannot claim a stopped registration room", async t => {
  const body = deferred(); const closes = [];
  const { host } = fixture(t, async (url, options) => {
    if (String(url).endsWith("/close")) { closes.push(options); return reply(); }
    return { ok: true, status: 200, json: () => body.promise };
  });
  const outcome = host.waitForViewer().catch(error => error);
  t.mock.timers.tick(1000); await settle();
  host.stop();
  body.resolve({ sessions: [room("never-claimed")] }); await settle();
  assert.ok(await outcome instanceof Error);
  assert.equal(host.pendingViewerSession, null);
  assert.equal(host.pc, null);
  assert.equal(host.viewerWaitPromise, null);
  assert.equal(closes.length, 0, "an obsolete response does not confer ownership of an unclaimed room");
});

test("all-pending selection requires a room credential and excludes retired aliases", async t => {
  const { host } = fixture(t, async () => reply({ sessions: [
    { sessionId: "missing-token" }, null,
    { session_id: "retired-alias", session_token: "retired-token" },
    { session_id: "fresh-alias", session_token: "fresh-token" },
  ] }));
  host.retiredSessions.add("retired-alias");
  let selected;
  const waiting = host.waitForViewer().then(value => { selected = value; }, () => {});
  t.mock.timers.tick(1000); await settle();
  assert.equal(selected?.session_id, "fresh-alias"); await waiting;
  assert.equal(host.pendingViewerSession.sessionToken, "fresh-token");
});

// Execute the production app entry points with UI/media at the fixture boundary;
// this is not a DOM, WebRTC network or decoded-media acceptance claim.
async function appJourney(t, fetchImpl) {
  const { readFile } = await import("node:fs/promises");
  const { runInNewContext } = await import("node:vm");
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval"] });
  const saved = { fetch: globalThis.fetch, rtc: globalThis.RTCPeerConnection, encoder: globalThis.VideoEncoder, media: navigator.mediaDevices, warn: console.warn };
  globalThis.fetch = fetchImpl;
  globalThis.RTCPeerConnection = class { connectionState = "new"; remoteDescription = null; close() { this.connectionState = "closed"; } };
  globalThis.VideoEncoder = class { static async isConfigSupported() { return { supported: true }; } };
  const track = { getSettings: () => ({ width: 640, height: 480 }), addEventListener() {}, stop() {} };
  navigator.mediaDevices = { getDisplayMedia: async () => ({ getVideoTracks: () => [track], getTracks: () => [track] }) };
  console.warn = () => {};
  const statuses = []; const states = []; const cards = [];
  const context = {
    WebHost, console, navigator, setStatus() {}, relayBaseUrl: () => "https://relay.example.test",
    setHostStatus: (...args) => statuses.push(args), updateHostUI: state => states.push(state),
    showHostQuality() {}, showHostCard: id => cards.push(id),
    els: { hostCard: { hidden: true }, connectCard: { hidden: false }, btnScreenShare: { disabled: false } },
  };
  const appSource = await readFile(new URL("../src/app.js", import.meta.url), "utf8");
  const start = appSource.indexOf("let webHost = null;");
  const end = appSource.indexOf("function showHostCard(", start);
  assert.ok(start >= 0 && end > start);
  runInNewContext(appSource.slice(start, end) + "\nglobalThis.actions = { startScreenShare, stopScreenShare, getHost: () => webHost };", context);
  t.after(() => {
    context.actions.stopScreenShare();
    globalThis.fetch = saved.fetch; globalThis.RTCPeerConnection = saved.rtc;
    globalThis.VideoEncoder = saved.encoder; navigator.mediaDevices = saved.media; console.warn = saved.warn;
  });
  return { actions: context.actions, statuses, states, cards };
}

test("production app sharing remains owned when the first invitation starts and rotates polling", async t => {
  let polls = 0;
  const { actions, statuses, states, cards } = await appJourney(t, async url => {
    const path = new URL(url).pathname;
    if (path.endsWith("/register")) return reply({ deviceId: "123456789", token: "owner-token" });
    if (path.endsWith("/pending")) { polls++; return reply({ sessions: [room(`viewer-${polls}`)] }); }
    return reply();
  });
  await actions.startScreenShare();
  assert.equal(actions.getHost().capturing, false);
  const started = actions.startScreenShare();
  await settle();
  const host = actions.getHost();
  assert.equal(host?.capturing, true);
  assert.deepEqual(cards, ["123456789"]);
  assert.equal(polls, 0, "the app must not poll before owner invitation authorization");
  host.createInvitation(30); await settle();
  assert.equal(actions.getHost(), host, "first invitation cancellation must not stop app sharing");
  await started;
  t.mock.timers.tick(1000); await settle();
  assert.equal(host.currentSessionId, "viewer-1");
  assert.ok(host.pc);
  const firstCredential = host.endpointCredential;
  host.createInvitation(30); await settle();
  assert.notEqual(host.endpointCredential, firstCredential);
  t.mock.timers.tick(1000); await settle();
  assert.equal(host.currentSessionId, "viewer-2");
  assert.equal(actions.getHost(), host);
  assert.equal(host.capturing, true);
  assert.ok(states.includes("waiting"));
  assert.equal(statuses.some(([, error]) => error), false);
  actions.stopScreenShare(); await settle();
  assert.equal(actions.getHost(), null);
  assert.equal(host.capturing, false);
});

test("late cancelled app start cannot stop or overwrite a newer sharing owner", async t => {
  const old = deferred(); let registrations = 0;
  const { actions, statuses, cards } = await appJourney(t, async url => {
    if (new URL(url).pathname.endsWith("/register")) {
      if (++registrations === 1) return old.promise;
      return reply({ deviceId: "987654321", token: "new-owner-token" });
    }
    return reply();
  });
  const oldStart = actions.startScreenShare(); await settle();
  const oldHost = actions.getHost();
  actions.stopScreenShare();
  await actions.startScreenShare();
  const newStart = actions.startScreenShare(); await settle();
  const newHost = actions.getHost();
  assert.notEqual(newHost, oldHost);
  assert.equal(newHost?.capturing, true);
  old.resolve(reply({}, 401)); await settle();
  await oldStart;
  assert.equal(actions.getHost(), newHost, "an obsolete app catch has no stop authority over a replacement host");
  assert.equal(newHost.capturing, true);
  assert.deepEqual(cards, ["987654321"]);
  assert.equal(statuses.some(([, error]) => error), false);
  actions.stopScreenShare(); await newStart;
});

test("browser discovery keeps the device owner token bound to its original relay", async () => {
  const { readFile } = await import("node:fs/promises");
  const { runInNewContext } = await import("node:vm");
  const source = await readFile(new URL("../src/app.js", import.meta.url), "utf8");
  const listing = source.match(/^async function loadRelayDeviceList\(\) \{[\s\S]*?^\}/m);
  assert.ok(listing);
  const relay = "https://relay.example.test";
  const owner = { relayBaseUrl: relay, deviceId: "123456789", token: "fixture-owner-token" };
  const requests = [];
  let rendered = 0;
  const response = deferred();
  const context = {
    webHost: owner,
    relay: "https://other.example.test",
    relayBaseUrl: () => context.relay,
    discoveredRelayDevices: [],
    listRelayDevices: (destination, credentials) => {
      requests.push([destination, credentials.token]);
      return response.promise;
    },
    renderRelayDevices: () => { rendered += 1; },
  };
  runInNewContext(listing[0], context);
  await context.loadRelayDeviceList();
  assert.deepEqual(requests, []);

  context.relay = relay;
  const pending = context.loadRelayDeviceList();
  assert.deepEqual(requests, [[relay, owner.token]]);
  context.relay = "https://other.example.test";
  response.resolve([{ id: "987654321", online: true }]);
  await pending;
  assert.equal(rendered, 0);
});

test("a relay answer is retried with the original SDP after a transient failure", async t => {
  const published = [];
  let offers = 0;
  let created = 0;
  const { host } = fixture(t, async (url, options) => {
    if (String(url).endsWith("/close")) return reply();
    if (options.method === "POST") {
      published.push(JSON.parse(options.body));
      return reply({}, published.length === 1 ? 503 : 200);
    }
    offers++;
    return reply({ sdp: "viewer-offer" });
  });
  await host.acceptSession(room("retry"));
  const peer = host.pc;
  peer.setRemoteDescription = async description => { peer.remoteDescription = description; };
  peer.createAnswer = async () => ({ type: "answer", sdp: "host-answer-" + ++created });
  peer.setLocalDescription = async description => { peer.localDescription = description; };

  t.mock.timers.tick(200); await settle();
  assert.equal(published.length, 1);
  t.mock.timers.tick(200); await settle();
  assert.equal(published.length, 2);
  assert.deepEqual(published[1], published[0]);
  assert.equal(offers, 1);
  assert.equal(created, 1);
});

test("retiring browser sharing aborts active offer lookup", async t => {
  let signal;
  const { host } = fixture(t, async (url, options) => {
    if (String(url).endsWith("/close")) return reply();
    signal = options.signal;
    return new Promise((resolve, reject) => {
      signal.addEventListener("abort", () => reject(signal.reason), { once: true });
    });
  });
  await host.acceptSession(room("abort"));
  t.mock.timers.tick(200); await settle();
  assert.equal(signal?.aborted, false);
  host.retireViewerTransport(); await settle();
  assert.equal(signal?.aborted, true);
  assert.equal(host.pc, null);
});


test("rejected room authorization stops retrying and resumes viewer admission", async t => {
  let requests = 0;
  let resumed = false;
  const { host, statuses } = fixture(t, async url => {
    if (String(url).endsWith("/close")) return reply();
    requests++;
    return reply({}, 401);
  });
  host.resumeViewerPolling = () => { resumed = true; };
  await host.acceptSession(room("expired"));
  t.mock.timers.tick(200); await settle();
  t.mock.timers.tick(1000); await settle();
  assert.equal(requests, 1);
  assert.equal(host.pc, null);
  assert.equal(resumed, true);
  assert.ok(statuses.some(([message, error]) => error && /expired/.test(message)));
});
