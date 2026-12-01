import assert from "node:assert/strict";
import test from "node:test";
import { LatestVideoSlot } from "../src/latest-slot.js";
import { createViewerSession } from "../src/viewer-session.js";

function deferred() { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; }
function fixture() {
  const probes = [], sockets = [], messages = [], statuses = [];
  class Socket {
    constructor(url) { this.url = url; this.events = new Map(); sockets.push(this); }
    addEventListener(name, callback) { this.events.set(name, callback); }
    close() { this.closed = true; }
    emit(name, data) { return this.events.get(name)?.(data); }
  }
  const state = {};
  const els = { wsUrl: { value: "" }, canvas: {} };
  const session = createViewerSession({
    els,
    state,
    sessionUi: { collabCursors: new Map() },
    view: {
      setStatus: text => statuses.push(text),
      setGatewayPending() {}, showSession() {},
      showOverlay() {},
      setPathChip() {},
    },
    stream: { dispose() {} },
    decoder: { close() {} },
    latestVideoSlot: { clear() {} },
    remoteAudio: { stop() {} },
    remoteClipboard: { clear() {}, receive: event => messages.push(event) },
    sessionAudio: { resetAudioState() {}, enableAudioSupport() {} },
    sessionCollab: { collabEnabled: false, renderCollabCursors() {} },
    sessionFiles: { clearFileTransfers() {} },
    sessionDisplays: { resetDisplays() {} },
    sendControlFrame() {},
    relayTotpPrompt: { cancel() {} },
    health: { start() {}, stop() {}, updateMetrics() {} },
    getInput: () => ({ releaseHeldInput() {}, resetTrackpadPosition() {} }),
    probeDecoderSupportFn() { const pending = deferred(); probes.push(pending); return pending.promise; },
    WebSocketClass: Socket,
    setupDragDropFn() {},
    rememberHostFn() {},
    readSessionCredentialFn: () => null,
    storage: { setItem() {} },
  });
  return { session, state, els, probes, sockets, messages, statuses };
}

test("an older connection's delayed codec probe cannot replace the newer gateway", async () => {
  const f = fixture();
  const first = f.session.connect("wss://a.example", "A");
  const second = f.session.connect("wss://b.example", "B");
  f.probes[1].resolve(["H264"]);
  await second;
  f.probes[0].resolve(["H264"]);
  await first;
  assert.deepEqual(f.sockets.map(socket => socket.url), ["wss://b.example"]);
  assert.equal(f.state.socket, f.sockets[0]);
});

test("late open and data callbacks from an old socket cannot mutate its replacement", async () => {
  const f = fixture();
  const first = f.session.connect("wss://a.example", "A");
  f.probes[0].resolve(["H264"]); await first;
  const prior = f.sockets[0];
  const second = f.session.connect("wss://b.example", "B");
  f.probes[1].resolve(["H264"]); await second;
  prior.emit("open");
  assert.equal(f.els.wsUrl.value, "");
  await prior.emit("message", { data: JSON.stringify({ type: "clipboard", text: "retired" }) });
  assert.deepEqual(f.messages, []);
  await f.sockets[1].emit("message", { data: JSON.stringify({ type: "clipboard", text: "current" }) });
  assert.equal(f.messages.length, 1);
  assert.equal(f.messages[0].type, "clipboard");
  assert.equal(f.messages[0].text, "current");
});

test("clearing a queued video frame keeps its old drain from consuming the new session's frame", async () => {
  const slot = new LatestVideoSlot(), shown = [];
  slot.publish("old", frame => shown.push(`old:${frame}`));
  slot.clear();
  slot.publish("new", frame => shown.push(`new:${frame}`));
  await Promise.resolve();
  assert.deepEqual(shown, ["new:new"]);
});
