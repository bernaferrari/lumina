import { test } from "node:test";
import assert from "node:assert/strict";
import { WebHost } from "../src/host.js";
import { LuminaWebRtcViewer } from "../src/webrtc.js";
import { parseVideoPacket, encodeControlMessage } from "../src/protocol.js";
import { decryptVideoPayload } from "../src/crypto.js";
import { decryptVideoRecordJs } from "../src/chacha20-poly1305.js";

test("browser host cannot publish a captured frame before endpoint authentication", () => {
  const wire = [];
  const host = new WebHost({ relayBaseUrl: "https://relay.example.test" });
  host.displayStream = { getVideoTracks: () => [{ getSettings: () => ({ width: 640, height: 480 }) }] };
  host.codecChoice = { name: "VP8", codec: "vp8" };
  host.videoChannel = { readyState: "open", send: (bytes) => wire.push(bytes) };
  host.sendEncodedChunk({ byteLength: 8, timestamp: 1, type: "key", copyTo: bytes => bytes.fill(1) }, { type: "key" });
  assert.equal(wire.length, 0, "a relay can establish WebRTC; that does not authorize access to captured pixels");
});

async function linkedEndpoints(t, viewerCredential, rotateBeforeAccept = false, lifetimeSeconds = 300) {
  const previousWindow = globalThis.window;
  const previousRtc = globalThis.RTCPeerConnection;
  const previousFetch = globalThis.fetch;
  // This fixture models linked data channels, not a production relay route.
  globalThis.fetch = async () => ({ ok: true, status: 200, json: async () => ({ sessions: [] }) });
  globalThis.window = { setTimeout, clearTimeout, clearInterval };
  globalThis.RTCPeerConnection = class {
    connectionState = "connected";
    close() { this.connectionState = "closed"; }
  };
  const statuses = [];
  let finish;
  let accepted = false;
  const ready = new Promise(resolve => { finish = resolve; });
  const host = new WebHost({ relayBaseUrl: "https://relay.example.test", onState: state => {
    if (state === "streaming" || (state === "waiting" && accepted)) finish(state);
  }, onStatus: (...status) => statuses.push(status) });
  host.deviceId = "123456789";
  host.token = "relay-routing-registration";
  host.capturing = true;
  const credential = host.createInvitation(lifetimeSeconds).credential;
  if (rotateBeforeAccept) host.createInvitation();
  host.displayStream = { getVideoTracks: () => [{ getSettings: () => ({ width: 640, height: 480 }) }] };
  host.codecChoice = { name: "VP8", codec: "vp8" };
  let encoderStarts = 0;
  host.startEncodingLoop = () => { encoderStarts++; };
  const viewer = new LuminaWebRtcViewer({ relayEndpoint: "https://relay.example.test", password: viewerCredential ?? credential, onVideoPacket() {} });
  viewer.pc = { close() {} };
  let videoKey;
  let negotiatedCodec;
  viewer.onE2ee = result => { videoKey = result.videoKey; negotiatedCodec = result.videoCodec; };
  const packets = [];
  const controls = [];
  await host.acceptSession({ sessionId: "routing-session", sessionToken: "relay-knows-this-token", e2eeSecret: "relay-minted-untrusted-secret" });
  accepted = true;
  const video = { label: "lumina-video", readyState: "open", send: bytes => packets.push(bytes), close() { this.readyState = "closed"; } };
  const control = { label: "lumina-control", readyState: "open", send: bytes => viewer.handleControlBinary(bytes), close() {
    if (this.readyState !== "closed") { this.readyState = "closed"; viewer.disconnect(); }
  } };
  viewer.controlChannel = { readyState: "open", bufferedAmount: 0, send: bytes => {
    controls.push(bytes);
    control.onmessage({ data: bytes });
  }, close() { this.readyState = "closed"; } };
  host.pc.ondatachannel({ channel: video });
  host.pc.ondatachannel({ channel: control });
  t.after(() => {
    host.displayStream = null;
    host.stop(); viewer.disconnect();
    globalThis.window = previousWindow;
    globalThis.RTCPeerConnection = previousRtc;
    globalThis.fetch = previousFetch;
  });
  return { host, viewer, ready, packets, controls, statuses, get videoKey() { return videoKey; }, get negotiatedCodec() { return negotiatedCodec; }, get encoderStarts() { return encoderStarts; } };
}

test("browser endpoint readiness reports the actual encoder codec", async t => {
  const endpoints = await linkedEndpoints(t);
  endpoints.host.codecChoice = { name: "VP8", codec: "vp8" };
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  assert.equal(endpoints.negotiatedCodec, "VP8", "authenticated transport alone cannot choose a decoder");
});

test("an authenticated browser host without encoder readiness cannot start streaming", async t => {
  const endpoints = await linkedEndpoints(t);
  endpoints.host.codecChoice = null;
  await assert.rejects(endpoints.viewer.runNativeHandshakeIfPossible(), /Update Lumina/);
  assert.equal(await endpoints.ready, "waiting");
  assert.equal(endpoints.encoderStarts, 0);
  assert.equal(endpoints.packets.length, 0);
});

test("browser encoder uses the accepted profile and self-contained H264 chunks", t => {
  const previousEncoder = globalThis.VideoEncoder;
  const previousProcessor = globalThis.MediaStreamTrackProcessor;
  const configured = [];
  globalThis.VideoEncoder = class {
    state = "configured";
    configure(config) { configured.push(config); }
    close() { this.state = "closed"; }
  };
  globalThis.MediaStreamTrackProcessor = class {
    readable = { getReader: () => ({ read: async () => ({ done: true }), releaseLock() {}, cancel: async () => {} }) };
  };
  const host = new WebHost({ relayBaseUrl: "https://relay.example.test" });
  host.codecChoice = { name: "H264", codec: "avc1.42E01E" };
  host.pc = {};
  host.displayStream = { getVideoTracks: () => [{ getSettings: () => ({ width: 1920, height: 1080 }) }] };
  host.negotiatedProfile = { max_width: 640, max_height: 480, max_fps: 15, bitrate_kbps: 1500, color_space: "SRGB" };
  t.after(() => { host.stopEncodingLoop(); globalThis.VideoEncoder = previousEncoder; globalThis.MediaStreamTrackProcessor = previousProcessor; });
  host.startEncodingLoop();
  assert.ok(configured[0].width <= 640 && configured[0].height <= 480, "the accepted picture limits must constrain the actual encoder");
  assert.equal(configured[0].framerate, 15);
  assert.equal(configured[0].bitrate, 1500000);
  assert.deepEqual(configured[0].avc, { format: "annexb" }, "native/WebCodecs decoders need in-band keyframe parameter sets");
});

test("actual browser host and viewer prove owner invitation before encrypted media and controls", async t => {
  const endpoints = await linkedEndpoints(t);
  assert.equal(endpoints.encoderStarts, 0);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  assert.equal(endpoints.encoderStarts, 1);
  const pixels = new Uint8Array([1, 2, 3, 4]);
  endpoints.host.sendEncodedChunk({ byteLength: pixels.length, timestamp: 1, type: "key", copyTo: bytes => bytes.set(pixels) }, { type: "key" });
  const packet = parseVideoPacket(endpoints.packets[0]);
  assert.equal(packet.encrypted, true);
  assert.notDeepEqual(new Uint8Array(packet.payload), pixels);
  await assert.rejects(decryptVideoPayload(endpoints.videoKey, packet.payload, { ...packet, timestampUs: packet.timestampUs + 1 }),
    /auth|decrypt|operation/i, "the timestamp is authenticated metadata, not relay-controlled timing");
  assert.deepEqual(await decryptVideoPayload(endpoints.videoKey, packet.payload, packet), pixels);
  const command = encodeControlMessage(1, pixels);
  endpoints.viewer.sendControl(command);
  assert.notDeepEqual(new Uint8Array(endpoints.controls.at(-1)), new Uint8Array(command));
  assert.deepEqual(decryptVideoRecordJs(endpoints.host.controlRecords.receiveKey, new Uint8Array(endpoints.controls.at(-1))), new Uint8Array(command));
});

test("relay-provided session secrets cannot authorize a browser host", async t => {
  const endpoints = await linkedEndpoints(t, "relay-minted-untrusted-secret");
  await assert.rejects(endpoints.viewer.runNativeHandshakeIfPossible(), /verified/);
  assert.equal(await endpoints.ready, "waiting");
  assert.equal(endpoints.encoderStarts, 0);
  assert.equal(endpoints.packets.length, 0);
  assert.equal(endpoints.host.controlRecords, null);
  assert.ok(endpoints.statuses.some(([message]) => message.includes("invitation link")));
});

test("the owner expires a browser invitation even when a relay keeps its session alive", async t => {
  const endpoints = await linkedEndpoints(t);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  endpoints.host.invitationDeadline = -1;
  endpoints.host.sendEncodedChunk({ byteLength: 4, timestamp: 2, type: "key", copyTo: bytes => bytes.fill(1) }, { type: "key" });
  assert.equal(endpoints.packets.length, 0, "relay routing cannot outlive owner-side screen authorization");
  assert.equal(endpoints.host.controlRecords, null);
});

test("authenticated browser video rejects replay without consuming a forged record", async t => {
  const endpoints = await linkedEndpoints(t);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  endpoints.host.sendEncodedChunk({ byteLength: 4, timestamp: 1, type: "key", copyTo: bytes => bytes.fill(5) }, { type: "key" });
  const packet = parseVideoPacket(endpoints.packets[0]);
  for (const forged of [
    { ...packet, width: packet.width + 1 }, { ...packet, height: packet.height + 1 },
    { ...packet, keyframe: !packet.keyframe }, { ...packet, timestampUs: packet.timestampUs + 1 },
  ]) await assert.rejects(decryptVideoPayload(endpoints.videoKey, packet.payload, forged));
  assert.deepEqual(await decryptVideoPayload(endpoints.videoKey, packet.payload, packet), new Uint8Array([5, 5, 5, 5]));
  await assert.rejects(decryptVideoPayload(endpoints.videoKey, packet.payload, packet), /replay/i);
  endpoints.host.sendEncodedChunk({ byteLength: 4, timestamp: 2, type: "key", copyTo: bytes => bytes.fill(6) }, { type: "key" });
  const next = parseVideoPacket(endpoints.packets[1]);
  const outcomes = await Promise.allSettled([
    decryptVideoPayload(endpoints.videoKey, next.payload, next), decryptVideoPayload(endpoints.videoKey, next.payload, next),
  ]);
  assert.equal(outcomes.filter(result => result.status === "fulfilled").length, 1, "concurrent decrypts must not admit a sequence twice");
});

test("a new owner invitation rejects the previous private link at the real handshake", async t => {
  const endpoints = await linkedEndpoints(t, undefined, true);
  await assert.rejects(endpoints.viewer.runNativeHandshakeIfPossible(), /verified/);
  assert.equal(await endpoints.ready, "waiting");
  assert.equal(endpoints.encoderStarts, 0);
  assert.equal(endpoints.host.controlRecords, null);
});

test("owner invitation expiry revokes without incoming traffic", t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const host = new WebHost({ relayBaseUrl: "https://relay.example.test" });
  host.capturing = true;
  host.deviceId = "123456789";
  host.token = "routing-registration";
  host.resumeViewerPolling = () => {};
  const previous = host.createInvitation(1).credential;
  t.mock.timers.tick(1000);
  assert.equal(host.endpointCredential, null);
  const fresh = host.createInvitation(1).credential;
  assert.notEqual(fresh, previous);
  t.mock.timers.tick(1000);
  assert.equal(host.endpointCredential, null);
});

// Causal connected-owner lifecycle gates. RTCPeerConnection/data channels are
// controlled fixture boundaries; production WebHost, viewer handshake/record
// crypto and session intent execute unchanged. This is not physical WebRTC.
async function nextAuthenticatedPeer(t, host, credential, room) {
  const viewer = new LuminaWebRtcViewer({ relayEndpoint: "https://relay.example.test", password: credential, onVideoPacket() {} });
  viewer.pc = { close() {} };
  let videoKey;
  viewer.onE2ee = value => { videoKey = value.videoKey; };
  const packets = [];
  await host.acceptSession({ sessionId: room, sessionToken: `${room}-controlled-routing` });
  const pc = host.pc;
  const video = { label: "lumina-video", readyState: "open", send: bytes => packets.push(bytes), close() { this.readyState = "closed"; } };
  const control = { label: "lumina-control", readyState: "open", send: bytes => viewer.handleControlBinary(bytes), close() {
    if (this.readyState !== "closed") { this.readyState = "closed"; viewer.disconnect(); }
  } };
  viewer.controlChannel = { readyState: "open", bufferedAmount: 0, send: bytes => control.onmessage({ data: bytes }), close() { this.readyState = "closed"; } };
  pc.ondatachannel({ channel: video }); pc.ondatachannel({ channel: control });
  t.after(() => viewer.disconnect());
  await viewer.runNativeHandshakeIfPossible();
  assert.ok(videoKey, "fresh owner credential must complete the actual mutual proof");
  return { viewer, pc, video, control, packets, videoKey };
}

async function freshEncryptedPicture(host, peer, value) {
  host.sendEncodedChunk({ byteLength: 4, timestamp: value, type: "key", copyTo: bytes => bytes.fill(value) }, { type: "key" });
  assert.equal(peer.packets.length, 1, "fresh generation must retain usable authenticated media");
  const packet = parseVideoPacket(peer.packets[0]);
  assert.equal(packet.encrypted, true);
  assert.deepEqual(await decryptVideoPayload(peer.videoKey, packet.payload, packet), new Uint8Array(4).fill(value));
}

async function settleOwnerCallbacks() {
  for (let index = 0; index < 8; index++) await new Promise(setImmediate);
}

function assertRetainedPeerClosed(peer) {
  assert.equal(peer.pc.connectionState, "closed", "ended owner must close its retained peer connection");
  assert.equal(peer.video.readyState, "closed", "ended owner must close its retained video channel");
  assert.equal(peer.control.readyState, "closed", "ended owner must close its retained control channel");
}

test("idle invitation timer closes an authenticated retained peer and permits a fresh generation", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const endpoints = await linkedEndpoints(t, undefined, false, 1);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  const retired = { pc: endpoints.host.pc, video: endpoints.host.videoChannel, control: endpoints.host.controlChannel };
  const capture = endpoints.host.displayStream;
  t.mock.timers.tick(1000); await settleOwnerCallbacks();
  assertRetainedPeerClosed(retired);
  assert.equal(endpoints.host.endpointCredential, null);
  assert.equal(endpoints.host.displayStream, capture);
  assert.equal(endpoints.host.capturing, true, "owner authorization retirement does not revoke separately owned screen capture");
  const freshCredential = endpoints.host.createInvitation(1).credential;
  const fresh = await nextAuthenticatedPeer(t, endpoints.host, freshCredential, "timer-fresh");
  await freshEncryptedPicture(endpoints.host, fresh, 7);
});

test("invitation rotation closes an authenticated retained peer and rejects its old key before fresh media", async t => {
  const endpoints = await linkedEndpoints(t);
  const oldCredential = endpoints.host.endpointCredential;
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  const retired = { pc: endpoints.host.pc, video: endpoints.host.videoChannel, control: endpoints.host.controlChannel };
  const capture = endpoints.host.displayStream;
  const freshCredential = endpoints.host.createInvitation(30).credential;
  await settleOwnerCallbacks();
  assertRetainedPeerClosed(retired);
  assert.ok(freshCredential !== oldCredential, "rotation must create independent fresh authority");
  assert.equal(endpoints.host.displayStream, capture);
  await assert.rejects(nextAuthenticatedPeer(t, endpoints.host, oldCredential, "rotated-denied"), /verified/);
  assert.ok(endpoints.host.endpointCredential === freshCredential, "denying the old key cannot retire current owner authority");
  const fresh = await nextAuthenticatedPeer(t, endpoints.host, freshCredential, "rotation-fresh");
  await freshEncryptedPicture(endpoints.host, fresh, 8);
});

test("a retired generation timer cannot close the authenticated replacement peer", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const endpoints = await linkedEndpoints(t, undefined, false, 1);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  t.mock.timers.tick(500);
  const freshCredential = endpoints.host.createInvitation(1).credential;
  const fresh = await nextAuthenticatedPeer(t, endpoints.host, freshCredential, "late-old-timer");
  t.mock.timers.tick(500); await settleOwnerCallbacks();
  assert.equal(fresh.pc.connectionState, "connected", "the retired invitation deadline cannot close a fresh owner");
  assert.equal(fresh.video.readyState, "open");
  assert.equal(fresh.control.readyState, "open");
  await freshEncryptedPicture(endpoints.host, fresh, 9);
  t.mock.timers.tick(500); await settleOwnerCallbacks();
  assertRetainedPeerClosed(fresh);
  assert.equal(endpoints.host.endpointCredential, null);
});
