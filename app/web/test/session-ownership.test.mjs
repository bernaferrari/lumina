import { test } from "node:test";
import assert from "node:assert/strict";
import { createHostPanel } from "../src/host-panel.js";
import { createSessionControl } from "../src/session-control.js";
import { createSessionFiles, setupDragDrop } from "../src/session-files.js";
import { createSessionAudio } from "../src/session-audio.js";
import { createDefaultSessionUi } from "../src/session-state.js";
import { decodeControlMessage } from "../src/control.js";
import { FILE_CHUNK_SIZE, encodeControlFileStart, encodeControlMessage } from "../src/protocol.js";
import { parseControlEnvelope } from "../src/control.js";
import { videoSessionRequest, acceptedVideoSession, acknowledgeVideoSession, readVideoSessionRequest, DEFAULT_VIDEO_PROFILE, MSG_SESSION_OPEN_ACK } from "../src/session-intent.js";
import { LuminaWebRtcViewer } from "../src/webrtc.js";
import { screenshotCanvas } from "../src/viewer-shortcuts.js";
import { ProtocolVersionError } from "../src/errors.js";
import { createViewerSession } from "../src/viewer-session.js";

function deferred() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}

function fixture(t) {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const windowDescriptor = Object.getOwnPropertyDescriptor(globalThis, "window");
  Object.defineProperty(globalThis, "window", { configurable: true, value: { setTimeout } });
  t.after(() => {
    if (windowDescriptor) Object.defineProperty(globalThis, "window", windowDescriptor);
    else delete globalThis.window;
  });
  const sent = [];
  function endpoint(name) {
    return {
      sendControl(frame) { sent.push({ name, frame }); return true; },
      async sendControlWithBackpressure(frame, allowed) {
        return allowed() && this.sendControl(frame);
      },
    };
  }
  let state = { transport: "relay", connected: true, webrtc: endpoint("A") };
  const ui = createDefaultSessionUi();
  const status = { textContent: "", hidden: true };
  const errors = [];
  const control = createSessionControl({ getState: () => state });
  const files = createSessionFiles({
    getEls: () => ({ fileStatus: status }), getSessionUi: () => ui,
    captureTransport: control.captureTransport, setStatus: (...args) => errors.push(args),
  });
  return {
    files, ui, status, errors, sent, control,
    get state() { return state; },
    replace() { state = { ...state, connected: true, webrtc: endpoint("B") }; },
  };
}

const file = (data = [], name = "sample.bin") => {
  const blob = new Blob([Uint8Array.from(data)]);
  return { name, size: blob.size, arrayBuffer: () => blob.arrayBuffer(), slice: (start, end) => blob.slice(start, end) };
};
const pendingFile = (name, read) => ({ name, size: 2, arrayBuffer: read, slice: () => ({ arrayBuffer: read }) });

function dropFiles(files, controller) {
  const handlers = new Map();
  const canvas = {
    closest() { return this; }, classList: { add() {}, remove() {} },
    addEventListener(name, callback) { handlers.set(name, callback); },
  };
  setupDragDrop(canvas, controller);
  return handlers.get("drop")({ preventDefault() {}, dataTransfer: { files } });
}

test("a real multi-file drop cannot send remaining files to a replacement computer", async t => {
  const f = fixture(t);
  const read = deferred();
  let secondRead = false;
  const pending = dropFiles([
    pendingFile("first-private.bin", () => read.promise),
    pendingFile("second-private.bin", async () => { secondRead = true; return Uint8Array.of(2).buffer; }),
  ], f.files);
  f.files.clearFileTransfers();
  f.replace();
  read.resolve(Uint8Array.of(1).buffer);
  await pending;
  assert.equal(secondRead, false, "the remainder of the original gesture is cancelled");
  assert.equal(f.sent.length, 0);
  assert.deepEqual(f.errors, []);
});

test("clearing a real dropped batch cancels its remainder even on the same endpoint", async t => {
  const f = fixture(t);
  const read = deferred();
  const pending = dropFiles([
    pendingFile("first.bin", () => read.promise), file([2], "second.bin"),
  ], f.files);
  f.files.clearFileTransfers();
  read.resolve(Uint8Array.of(1).buffer);
  await pending;
  assert.equal(f.sent.length, 0);
});

test("a real dropped batch sends every file to its original computer while current", async t => {
  const f = fixture(t);
  await dropFiles([file([1], "first.bin"), file([2], "second.bin")], f.files);
  const starts = await Promise.all(f.sent.filter((_, index) => index % 2 === 0).map(sent => decodeControlMessage(sent.frame)));
  assert.deepEqual(starts.map(start => start.file_name), ["first.bin", "second.bin"]);
  assert.equal(f.sent.length, 4);
  assert.ok(f.sent.every(sent => sent.name === "A"));
});

test("browser viewer negotiates native file completion without claiming browser hosts implement it", () => {
  const request = videoSessionRequest();
  const payload = JSON.parse(new TextDecoder().decode(parseControlEnvelope(request).payload));
  assert.ok(payload.features.includes("file_transfer_status_v1"));
  const nativeAck = encodeControlMessage(MSG_SESSION_OPEN_ACK, new TextEncoder().encode(JSON.stringify({
    ...payload, video_codec: "H264",
  })));
  assert.equal(acceptedVideoSession(nativeAck, DEFAULT_VIDEO_PROFILE).codec, "H264");
  const browserAck = acknowledgeVideoSession(readVideoSessionRequest(request, DEFAULT_VIDEO_PROFILE).profile, "H264");
  const browserPayload = JSON.parse(new TextDecoder().decode(parseControlEnvelope(browserAck).payload));
  assert.equal(browserPayload.features.includes("file_transfer_status_v1"), false);
  assert.equal(acceptedVideoSession(browserAck, DEFAULT_VIDEO_PROFILE).codec, "H264");
});

test("file read that finishes after changing computers cannot start an upload", async t => {
  const f = fixture(t);
  const read = deferred();
  const upload = f.files.uploadSelectedFile(pendingFile("private.bin", () => read.promise));
  f.files.clearFileTransfers();
  f.replace();
  read.resolve(Uint8Array.of(1, 2).buffer);
  await upload;
  assert.equal(f.sent.length, 0);
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.equal(f.status.textContent, "");
  assert.deepEqual(f.errors, []);
});

test("a chooser opened for one computer cannot upload to a replacement", async t => {
  const f = fixture(t);
  const select = f.files.captureFileSelection();
  f.replace();
  await select(file([1]));
  assert.deepEqual(f.sent, []);
  await f.files.captureFileSelection()(file([2]));
  assert.equal(f.sent.length, 2);
  assert.ok(f.sent.every(sent => sent.name === "B"));
});

test("queued disk writes complete across same-endpoint recovery", async t => {
  const f = fixture(t);
  const written = [];
  let closed = false;
  const writer = {
    async write(chunk) { written.push(...chunk); },
    async close() { closed = true; },
    async abort() { assert.fail("the original endpoint still owns this download"); },
  };
  await f.files.prepareDownloadDestination(async () => ({ createWritable: async () => writer }));
  f.files.handleFileStart({ transfer_id: "one", direction: "DOWNLOAD", file_name: "sample.bin", total_bytes: 2 });
  const incoming = f.ui.incomingFiles.get("one");
  f.files.handleFileChunk({ transfer_id: "one", offset: 0, data: Uint8Array.of(1) });
  f.state.connected = false;
  await incoming.writeQueue;
  f.state.connected = true;
  f.files.handleFileChunk({ transfer_id: "one", offset: 1, data: Uint8Array.of(2), eof: true });
  await incoming.writeQueue;
  assert.deepEqual(written, [1, 2]);
  assert.equal(closed, true);
  assert.match(f.status.textContent, /^Saved sample\.bin/);
});

test("an upload interrupted while draining leaves a retryable error", async t => {
  const f = fixture(t);
  const started = deferred();
  const resume = deferred();
  const endpoint = f.state.webrtc;
  let sends = 0;
  endpoint.sendControlWithBackpressure = async (frame, allowed) => {
    if (++sends === 2) {
      started.resolve();
      await resume.promise;
    }
    return allowed() && endpoint.sendControl(frame);
  };
  const upload = f.files.uploadSelectedFile(file([1]));
  await started.promise;
  f.state.connected = false;
  resume.resolve();
  await upload;
  assert.equal(f.sent.length, 1);
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.match(f.errors.at(-1)[0], /interrupted/i);
});

test("clearing transfers cancels pending reads even on the same endpoint", async t => {
  const f = fixture(t);
  const read = deferred();
  const upload = f.files.uploadSelectedFile(pendingFile("private.bin", () => read.promise));
  f.files.clearFileTransfers();
  read.resolve(Uint8Array.of(1).buffer);
  await upload;
  assert.equal(f.sent.length, 0);
});

test("upload cancellation during backpressure does not send a stale chunk or change replacement UI", async t => {
  const f = fixture(t);
  const blocked = deferred();
  const draining = deferred();
  let sends = 0;
  const owner = f.state.webrtc;
  owner.sendControlWithBackpressure = async (frame, allowed) => {
    sends += 1;
    if (sends > 1) { draining.resolve(); await blocked.promise; }
    return allowed() && owner.sendControl(frame);
  };
  const upload = f.files.uploadSelectedFile(file([1, 2, 3]));
  await draining.promise;
  f.files.clearFileTransfers();
  f.replace();
  f.files.updateFileStatus("New session");
  blocked.resolve();
  await upload;
  assert.equal(f.sent.length, 1, "only the original host's start was sent");
  assert.equal(f.sent[0].name, "A");
  assert.equal(f.status.textContent, "New session");
  assert.deepEqual(f.errors, []);
});

test("production WebRTC sender rechecks cancellation after SCTP drain", async () => {
  const channel = new EventTarget();
  Object.assign(channel, { readyState: "open", bufferedAmount: 100_000_000, bufferedAmountLowThreshold: 0 });
  let active = true;
  let sent = 0;
  const viewer = { controlChannel: channel, closed: false, sendControl() { sent += 1; return true; } };
  const pending = LuminaWebRtcViewer.prototype.sendControlWithBackpressure.call(
    viewer, encodeControlFileStart({ transfer_id: "one", file_name: "sample.bin", total_bytes: 0, direction: "UPLOAD" }),
    () => active,
  );
  active = false;
  channel.bufferedAmount = 0;
  channel.dispatchEvent(new Event("bufferedamountlow"));
  assert.equal(await pending, false);
  assert.equal(sent, 0);
});

test("empty uploads send EOF and wait for explicit receiver completion", async t => {
  const f = fixture(t);
  await f.files.uploadSelectedFile(file());
  assert.equal(f.sent.length, 2);
  const start = await decodeControlMessage(f.sent[0].frame);
  const chunk = await decodeControlMessage(f.sent[1].frame);
  assert.equal(start.total_bytes, 0);
  assert.equal(chunk.offset, 0);
  assert.equal(chunk.eof, true);
  assert.equal(chunk.data.length, 0);
  const ack = { transfer_id: start.transfer_id, bytes_received: 0, total_bytes: 0 };
  for (const state of ["accepted", "progress", undefined]) {
    f.files.handleFileAck({ ...ack, state });
    assert.equal(f.ui.fileTransfers.size, 1, `${state} does not prove success`);
    assert.doesNotMatch(f.status.textContent, /^Sent /);
  }
  f.files.handleFileAck({ ...ack, state: "completed" });
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.equal(f.status.textContent, "Sent sample.bin");
});

test("receiver failure during start stops upload instead of sending chunks", async t => {
  const f = fixture(t);
  f.state.webrtc.sendControlWithBackpressure = async frame => {
    f.sent.push({ name: "A", frame });
    const start = await decodeControlMessage(frame);
    f.files.handleFileAck({ transfer_id: start.transfer_id, bytes_received: 0, total_bytes: 3,
      state: "failed", error: "permission_denied" });
    return true;
  };
  await f.files.uploadSelectedFile(file([1, 2, 3]));
  assert.equal(f.sent.length, 1);
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.equal(f.status.textContent, "Couldn’t send sample.bin");
});

test("a rejected backpressure send becomes a clean transfer error", async t => {
  const f = fixture(t);
  let sends = 0;
  f.state.webrtc.sendControlWithBackpressure = async () => {
    if (++sends > 1) throw new Error("data channel closed while draining");
    return true;
  };
  await assert.doesNotReject(f.files.uploadSelectedFile(file([1, 2, 3])));
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.equal(f.status.textContent, "Couldn’t send sample.bin");
  assert.deepEqual(f.errors, [["File transfer interrupted", "error"]]);
});

function microphone(t, f) {
  const permission = deferred();
  const descriptors = new Map(["navigator", "AudioContext"].map(name => [name, Object.getOwnPropertyDescriptor(globalThis, name)]));
  let stopped = 0;
  const contexts = [];
  const stream = { getTracks: () => [{ stop() { stopped += 1; } }] };
  Object.defineProperty(globalThis, "navigator", { configurable: true,
    value: { mediaDevices: { getUserMedia: () => permission.promise } } });
  class Context {
    constructor() { this.destination = {}; contexts.push(this); }
    createMediaStreamSource() { return { connect() {}, disconnect() {} }; }
    createScriptProcessor() { this.processor = { connect() {}, disconnect() {} }; return this.processor; }
    async close() { this.closed = true; }
  }
  Object.defineProperty(globalThis, "AudioContext", { configurable: true, value: Context });
  const audio = createSessionAudio({ remoteAudio: { stop() {} }, encodeControlAudioFrame: value => value,
    captureTransport: f.control.captureTransport, getEls: () => ({}), getState: () => f.state });
  audio.enableAudioSupport();
  t.after(() => {
    audio.resetAudioState();
    for (const [name, descriptor] of descriptors) {
      if (descriptor) Object.defineProperty(globalThis, name, descriptor);
      else delete globalThis[name];
    }
  });
  return { audio, permission, stream, contexts, get stopped() { return stopped; } };
}

test("speaker playback never requests or starts the microphone", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  let requests = 0;
  navigator.mediaDevices.getUserMedia = () => { requests += 1; return mic.permission.promise; };
  let starts = 0, stops = 0;
  await mic.audio.toggleAudio(() => { starts += 1; }, () => { stops += 1; });
  assert.equal(mic.audio.audioEnabled, true);
  assert.equal(mic.audio.microphoneEnabled, false);
  assert.equal(requests, 0);
  assert.equal(mic.contexts.length, 0);
  await mic.audio.toggleAudio(() => { starts += 1; }, () => { stops += 1; });
  assert.deepEqual({ starts, stops }, { starts: 1, stops: 1 });
});

test("cancelling a pending microphone request keeps the microphone off after permission arrives", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const pending = mic.audio.toggleMicrophone();
  assert.equal(mic.audio.microphoneEnabled, true);
  await mic.audio.toggleMicrophone();
  mic.permission.resolve(mic.stream);
  await pending;
  assert.equal(mic.audio.microphoneEnabled, false);
  assert.equal(mic.stopped, 1);
  assert.equal(mic.contexts.length, 0);
});

test("microphone permission granted after disconnect stops every track without creating audio processing", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const pending = mic.audio.toggleMicrophone();
  f.state.connected = false;
  mic.audio.resetAudioState();
  mic.permission.resolve(mic.stream);
  await pending;
  assert.equal(mic.stopped, 1);
  assert.equal(mic.contexts.length, 0);
  assert.equal(mic.audio.audioEnabled, false);
});

test("pending microphone permission belongs to its original computer", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const pending = mic.audio.toggleMicrophone();
  f.replace();
  mic.permission.resolve(mic.stream);
  await pending;
  assert.equal(mic.stopped, 1);
  assert.equal(mic.contexts.length, 0);
  assert.equal(f.sent.length, 0);
});

test("active microphone callback cannot send to a replacement computer", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const pending = mic.audio.toggleMicrophone();
  mic.permission.resolve(mic.stream);
  await pending;
  const callback = mic.contexts[0].processor.onaudioprocess;
  f.replace();
  callback({ inputBuffer: { getChannelData: () => Float32Array.of(0.1) } });
  assert.equal(mic.stopped, 1);
  assert.equal(f.sent.length, 0);
  assert.equal(mic.contexts[0].closed, true);
});

test("an already queued callback from a stopped microphone cannot stop its replacement", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const pending = mic.audio.toggleMicrophone();
  mic.permission.resolve(mic.stream);
  await pending;
  const oldCallback = mic.contexts[0].processor.onaudioprocess;
  await mic.audio.toggleMicrophone();
  let replacementStopped = false;
  navigator.mediaDevices.getUserMedia = async () => ({ getTracks: () => [{ stop() { replacementStopped = true; } }] });
  await mic.audio.toggleMicrophone();
  oldCallback({ inputBuffer: { getChannelData: () => Float32Array.of(0.1) } });
  assert.equal(replacementStopped, false);
  assert.equal(mic.contexts[1].closed, undefined);
  mic.contexts[1].processor.onaudioprocess({ inputBuffer: { getChannelData: () => Float32Array.of(0.1) } });
  assert.equal(f.sent.length, 1);
  assert.equal(f.sent[0].name, "A");
});

test("sharing uses the captured host registration issuer even if the viewer relay changes", async () => {
  const issuer = "https://screen-relay.example";
  let relay = issuer;
  const response = deferred();
  const requests = [];
  const shareDialog = { open: false, showModal() { this.open = true; } };
  const els = { shareDialog, shareQr: {}, shareUrl: {}, shareCodeText: {}, btnScreenShare: {} };
  const owner = {
    capturing: true, relayBaseUrl: issuer, deviceId: "123456789", token: "fixture-registration",
    invitation: null,
    getInvitation() { return this.invitation; },
    createInvitation(seconds, code) {
      return this.invitation = { code, expiresAt: Date.now() + seconds * 1000, credential: Buffer.alloc(32, 7).toString("base64") };
    },
    async registerDevice() {},
  };
  const panel = createHostPanel({
    els, setStatus() {},
    relayBaseUrl: () => relay,
    createHost: () => owner,
    listDevices: async () => [],
    pageUrl: () => "https://viewer.example/",
    issueSupportCode: (...args) => { requests.push(args); return response.promise; },
  });
  await panel.startScreenShare();
  const pending = panel.openShareDialog();
  relay = "https://viewer-relay.example";
  response.resolve({ code: "456123", expiresInSec: 60 });
  await pending;
  assert.deepEqual(requests, [[issuer, "123456789", "fixture-registration"]]);
  const invitation = new URL(els.shareUrl.value);
  assert.match(decodeURIComponent(invitation.hash), /screen-relay.example/);
  assert.doesNotMatch(decodeURIComponent(invitation.hash), /viewer-relay.example/);
  shareDialog.open = false;
  await panel.openShareDialog();
  assert.equal(els.shareUrl.value, invitation.href);
  assert.equal(requests.length, 1, "checking the code again must not replace an outstanding invitation");
});

test("screenshot export requires a presented frame from its current connection", () => {
  let owns = true;
  let pending;
  let downloads = 0;
  const stream = { presentedFrameUs: null };
  const capture = () => screenshotCanvas({
    canvas: { toBlob: callback => { pending = callback; } },
    sessionControl: { captureTransport: () => ({ isCurrent: () => owns }) },
    stream,
    urlApi: { createObjectURL: () => "fixture-image", revokeObjectURL() {} },
    doc: { body: { appendChild() {} }, createElement: () => ({ click() { downloads++; }, remove() {} }) },
    setStatus() {},
    scheduleTimeout: callback => callback(),
  });
  capture();
  assert.equal(pending, undefined);
  stream.presentedFrameUs = 42;
  capture();
  owns = false;
  pending({});
  assert.equal(downloads, 0);
  owns = true;
  capture();
  pending({});
  assert.equal(downloads, 1);
});

function appLifecycle(f, mic, overrides = {}) {
  return createViewerSession({
    els: { wsUrl: { value: "" }, canvas: {} },
    state: f.state,
    sessionUi: f.ui,
    view: { setStatus() {}, setGatewayPending() {}, showSession() {}, showOverlay() {}, setPathChip() {} },
    stream: { dispose() {} },
    decoder: { close() {} },
    latestVideoSlot: { clear() {} },
    remoteAudio: { stop() {} },
    remoteClipboard: { clear() {} },
    sessionAudio: mic ? mic.audio : { resetAudioState() {}, enableAudioSupport() {} },
    sessionCollab: { collabEnabled: false, renderCollabCursors() {} },
    sessionFiles: f.files,
    sessionDisplays: { resetDisplays() {} },
    sendControlFrame() {},
    relayTotpPrompt: { cancel() {} },
    health: { start() {}, stop() {}, updateMetrics() {} },
    getInput: () => ({ releaseHeldInput() {}, resetTrackpadPosition() {} }),
    setupDragDropFn() {},
    rememberHostFn() {},
    readSessionCredentialFn: () => null,
    storage: { setItem() {} },
    ...overrides,
  });
}

test("the real app reset retires pending file reads even when its transport is retained", async t => {
  const f = fixture(t);
  const read = deferred();
  const upload = f.files.uploadSelectedFile(pendingFile("private.bin", () => read.promise));
  appLifecycle(f).resetSessionUi();
  read.resolve(Uint8Array.of(1).buffer);
  await upload;
  assert.equal(f.sent.length, 0);
});

test("the real app teardown immediately retires microphone capture and pending uploads", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const capture = mic.audio.toggleMicrophone();
  mic.permission.resolve(mic.stream);
  await capture;
  const read = deferred();
  const upload = f.files.uploadSelectedFile(pendingFile("private.bin", () => read.promise));
  f.state.webrtc.disconnect = () => {};
  appLifecycle(f, mic).teardownTransports();
  assert.equal(f.state.connected, false);
  assert.equal(f.state.webrtc, null);
  assert.equal(mic.stopped, 1, "capture stops without waiting for another audio callback");
  assert.equal(mic.audio.audioEnabled, false);
  assert.equal(mic.audio.audioSupported, false);
  read.resolve(Uint8Array.of(1).buffer);
  await upload;
  assert.equal(f.sent.length, 0);
});

test("an incompatible relay handshake ends retries and leaves a way back to computers", async t => {
  const f = fixture(t);
  const overlays = [];
  const session = appLifecycle(f, null, {
    WebRtcViewerClass: class {
      async connect() { throw new ProtocolVersionError(); }
    },
    probeDecoderSupportFn: async () => ["H264"],
    view: { setStatus() {}, setPathChip() {}, showOverlay(...args) { overlays.push(args); } },
  });
  const stopped = t.mock.method(session.reconnectScheduler, "stopAutoReconnect");
  await assert.rejects(session.connectRelaySession(
    { relayEndpoint: "https://relay.example", sessionId: "s1", token: "t1", iceServers: [] },
    { credential: "cred", deviceId: "123456789" },
  ), ProtocolVersionError);
  assert.equal(stopped.mock.callCount(), 1);
  const [message, visible, actions] = overlays.at(-1);
  assert.match(message, /Update Lumina on both devices/);
  assert.equal(visible, true);
  assert.deepEqual(actions, { showReconnect: false, showBack: true });
});

test("the real relay terminal callback retires an already closed current transport", async t => {
  const f = fixture(t);
  const mic = microphone(t, f);
  const capture = mic.audio.toggleMicrophone();
  mic.permission.resolve(mic.stream);
  await capture;
  let capturedViewer;
  let onConnectionState;
  class MockViewer {
    constructor(opts) {
      onConnectionState = opts.onConnectionState;
      this.closed = false;
      capturedViewer = this;
    }
    async connect() {}
    disconnect() { this.closed = true; }
    scheduleIceRefresh() {}
  }
  f.state.transport = "relay";
  f.state.lastHostLabel = "123456789";
  f.state.lastRelayPassword = "pw";
  const session = appLifecycle(f, mic, {
    WebRtcViewerClass: MockViewer,
    probeDecoderSupportFn: async () => ["H264"],
  });
  await session.connectRelaySession(
    { relayEndpoint: "https://relay.example", sessionId: "s1", token: "t1", iceServers: [] },
    { credential: "cred", deviceId: "123456789" },
  );
  f.state.connected = true;
  capturedViewer.closed = true;
  let retries = 0;
  session.reconnectScheduler.scheduleAutoReconnect = () => { retries += 1; };
  f.ui.fileTransfers.set("pending", {});
  onConnectionState("disconnected");
  assert.equal(f.state.connected, false);
  assert.equal(mic.stopped, 1);
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.equal(retries, 1);
  f.state.connected = true;
  f.state.webrtc = {};
  onConnectionState("disconnected");
  assert.equal(f.state.connected, true, "a stale peer cannot retire the replacement session");
  assert.equal(retries, 1);
});

test("the real gateway close callback retires pending audio permission and file reads", async t => {
  const f = fixture(t);
  f.state.webrtc.disconnect = () => {};
  const mic = microphone(t, f);
  const sockets = [];
  class MockSocket {
    constructor(url) { this.url = url; this.events = new Map(); sockets.push(this); }
    addEventListener(name, cb) { this.events.set(name, cb); }
    close() { this.closed = true; }
    emit(name, ev) { this.events.get(name)?.(ev); }
  }
  const session = appLifecycle(f, mic, {
    WebSocketClass: MockSocket,
    probeDecoderSupportFn: async () => ["H264"],
  });
  await session.connect("wss://gw.example", "gw");
  f.state.connected = true;
  mic.audio.enableAudioSupport();
  const capture = mic.audio.toggleMicrophone();
  const read = deferred();
  const upload = f.files.uploadSelectedFile(pendingFile("private.bin", () => read.promise));
  session.reconnectScheduler.scheduleAutoReconnect = () => {};
  sockets[0].emit("close");
  assert.equal(f.state.connected, false);
  mic.permission.resolve(mic.stream);
  read.resolve(Uint8Array.of(1).buffer);
  await Promise.all([capture, upload]);
  assert.equal(mic.stopped, 1);
  assert.equal(mic.contexts.length, 0);
  assert.equal(f.sent.length, 0);
});


test("uploads read bounded slices instead of loading the entire file", async t => {
  const f = fixture(t);
  const reads = [];
  const source = {
    name: "large.bin", size: FILE_CHUNK_SIZE * 2 + 3,
    arrayBuffer() { throw new Error("whole-file allocation forbidden"); },
    slice(start, end) {
      reads.push([start, end]);
      return { arrayBuffer: async () => new Uint8Array(end - start).fill(start / FILE_CHUNK_SIZE + 1).buffer };
    },
  };
  await f.files.uploadSelectedFile(source);
  assert.deepEqual(reads, [[0, FILE_CHUNK_SIZE], [FILE_CHUNK_SIZE, FILE_CHUNK_SIZE * 2], [FILE_CHUNK_SIZE * 2, source.size]]);
  assert.equal(f.sent.length, 4);
  const events = await Promise.all(f.sent.map(s => decodeControlMessage(s.frame)));
  assert.equal(events[0].total_bytes, source.size);
  assert.deepEqual(events.slice(1).map(e => [e.offset, e.data.length, e.data[0], e.eof]), [
    [0, FILE_CHUNK_SIZE, 1, false], [FILE_CHUNK_SIZE, FILE_CHUNK_SIZE, 2, false], [FILE_CHUNK_SIZE * 2, 3, 3, true],
  ]);
});

test("a read failure after upload starts cancels the receiver's partial file", async t => {
  const f = fixture(t);
  const source = { name: "removed.bin", size: FILE_CHUNK_SIZE + 1,
    arrayBuffer() { throw new Error("whole-file allocation forbidden"); },
    slice(start, end) { return { arrayBuffer: async () => {
      if (start) throw new Error("file became unreadable");
      return new ArrayBuffer(end - start);
    } }; },
  };
  await assert.doesNotReject(f.files.uploadSelectedFile(source));
  assert.equal(f.sent.length, 3, "start, first chunk, cancellation");
  const cancelled = parseControlEnvelope(f.sent[2].frame);
  assert.equal(cancelled.kind, 56);
  const start = await decodeControlMessage(f.sent[0].frame);
  assert.equal(JSON.parse(new TextDecoder().decode(cancelled.payload)).transfer_id, start.transfer_id);
  assert.equal(f.ui.fileTransfers.size, 0);
  assert.match(f.status.textContent, /Couldn’t send/);
});

test("cancelled WebRTC upload settles even when the open channel never drains", async t => {
  t.mock.timers.enable({ apis: ["setTimeout", "setInterval"] });
  const channel = new EventTarget();
  Object.assign(channel, { readyState: "open", bufferedAmount: 2 * 1024 * 1024, bufferedAmountLowThreshold: 0 });
  let active = true, settled = false, sent = false;
  const viewer = { controlChannel: channel, closed: false, sendControl() { sent = true; return true; } };
  const pending = LuminaWebRtcViewer.prototype.sendControlWithBackpressure.call(viewer, new ArrayBuffer(0), () => active);
  pending.then(() => { settled = true; });
  active = false;
  t.mock.timers.tick(20);
  await Promise.resolve();
  await Promise.resolve();
  assert.equal(settled, true);
  assert.equal(await pending, false);
  assert.equal(sent, false);
});

test("switching computers during a later file slice drops its result without changing new UI", async t => {
  const f = fixture(t);
  const waiting = deferred(), read = deferred();
  const source = { name: "large-private.bin", size: FILE_CHUNK_SIZE + 1,
    slice(start, end) { return { arrayBuffer: async () => {
      if (start) { waiting.resolve(); return read.promise; }
      return new ArrayBuffer(end - start);
    } }; },
  };
  const pending = f.files.uploadSelectedFile(source);
  await waiting.promise;
  assert.equal(f.sent.length, 2, "only original start and first chunk");
  f.files.clearFileTransfers();
  f.replace();
  f.files.updateFileStatus("Replacement session");
  read.resolve(new ArrayBuffer(1));
  await pending;
  assert.equal(f.sent.length, 2);
  assert.equal(f.status.textContent, "Replacement session");
  assert.deepEqual(f.errors, []);
});
