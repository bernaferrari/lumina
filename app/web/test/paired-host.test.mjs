import { test } from "node:test";
import assert from "node:assert/strict";
import { encodeHandshakeFrame, bytesToBase64 } from "../src/native-handshake.js";
import { WebHost } from "../src/host.js";
import { LuminaWebRtcViewer } from "../src/webrtc.js";
import { parseVideoPacket, encodeControlMessage, MAX_VIDEO_PAYLOAD_BYTES } from "../src/protocol.js";
import { decryptVideoPayload } from "../src/crypto.js";
import { decryptVideoRecordJs } from "../src/chacha20-poly1305.js";
import { VideoFrameReassembler } from "../src/video-fragment.js";

test("browser host cannot publish a captured frame before endpoint authentication", () => {
  const wire = [];
  const host = new WebHost({ relayBaseUrl: "https://relay.example.test" });
  host.displayStream = { getVideoTracks: () => [{ getSettings: () => ({ width: 640, height: 480 }) }] };
  host.codecChoice = { name: "VP8", codec: "vp8" };
  host.videoChannel = { readyState: "open", send: (bytes) => wire.push(bytes) };
  host.sendEncodedChunk({ byteLength: 8, timestamp: 1, type: "key", copyTo: bytes => bytes.fill(1) }, { type: "key" });
  assert.equal(wire.length, 0, "a relay can establish WebRTC; that does not authorize access to captured pixels");
});

async function linkedEndpoints(t, viewerCredential, rotateBeforeAccept = false, lifetimeSeconds = 300, {
  viewerCodecs = null, hostSupports = codec => codec === "vp8",
} = {}) {
  const previousWindow = globalThis.window;
  const previousRtc = globalThis.RTCPeerConnection;
  const previousFetch = globalThis.fetch;
  const previousEncoder = globalThis.VideoEncoder;
  globalThis.VideoEncoder = class {
    static async isConfigSupported({ codec }) { return { supported: hostSupports(codec) }; }
  };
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
  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: "https://relay.example.test", password: viewerCredential ?? credential, videoCodecs: viewerCodecs, onVideoPacket() {},
  });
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
    globalThis.VideoEncoder = previousEncoder;
  });
  return { host, viewer, ready, packets, controls, statuses, get videoKey() { return videoKey; }, get negotiatedCodec() { return negotiatedCodec; }, get encoderStarts() { return encoderStarts; } };
}

test("browser host reports an incompatible viewer before attempting authentication", async t => {
  const endpoints = await linkedEndpoints(t);
  const { viewer, ready, statuses } = endpoints;
  viewer.controlChannel.send(encodeHandshakeFrame({
    version: 2,
    pubkey: bytesToBase64(new Uint8Array(32).fill(1)),
    random: bytesToBase64(new Uint8Array(32).fill(2)),
  }));
  assert.equal(await ready, "waiting");
  assert.match(statuses.at(-1)[0], /Update Lumina on both devices/);
  assert.equal(statuses.at(-1)[1], true);
  assert.equal(endpoints.encoderStarts, 0);
});

test("browser endpoint readiness reports the actual encoder codec", async t => {
  const endpoints = await linkedEndpoints(t, undefined, false, 300, {
    viewerCodecs: ["VP8"],
    hostSupports: codec => codec === "vp8" || codec.startsWith("avc1"),
  });
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  assert.equal(endpoints.negotiatedCodec, "VP8", "authenticated transport alone cannot choose a decoder");
});

test("the default browser negotiation lets the encoder move from Balanced to Quality", async t => {
  const { host, viewer, ready } = await linkedEndpoints(t);
  await viewer.runNativeHandshakeIfPossible();
  assert.equal(await ready, "streaming");
  assert.equal(host.encoderConfiguration().bitrate, 4_000_000);
  host.setQualityPreset("quality");
  assert.equal(host.encoderConfiguration().bitrate, 8_000_000);
});

test("an authenticated viewer receives a codec error when the browsers have no common format", async t => {
  const endpoints = await linkedEndpoints(t, undefined, false, 300, { viewerCodecs: ["H264"] });
  await assert.rejects(endpoints.viewer.runNativeHandshakeIfPossible(), { name: "CodecError", message: /compatible video codec/ });
  assert.equal(endpoints.viewer.mediaReady, false);
  assert.equal(endpoints.encoderStarts, 0);
  assert.equal(endpoints.packets.length, 0);
  assert.ok(endpoints.statuses.some(([message]) => message.includes("cannot decode")));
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
  t.mock.timers.enable({ apis: ["setTimeout", "Date"], now: Date.now() });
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
  t.mock.timers.enable({ apis: ["setTimeout", "Date"], now: Date.now() });
  const endpoints = await linkedEndpoints(t, undefined, false, 10);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  const retired = { pc: endpoints.host.pc, video: endpoints.host.videoChannel, control: endpoints.host.controlChannel };
  const capture = endpoints.host.displayStream;
  t.mock.timers.tick(10_000); await settleOwnerCallbacks();
  assertRetainedPeerClosed(retired);
  assert.equal(endpoints.host.endpointCredential, null);
  assert.equal(endpoints.host.displayStream, capture);
  assert.equal(endpoints.host.capturing, true, "owner authorization retirement does not revoke separately owned screen capture");
  const freshCredential = endpoints.host.createInvitation(10).credential;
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
  t.mock.timers.enable({ apis: ["setTimeout", "Date"], now: Date.now() });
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

// Actual host callback/record/framing code, with controlled WebCodecs output
// and a synchronous RTCDataChannel.send exception. No physical SCTP/codec claim.
function installLinkedEncoder(t, endpoints) {
  const previousEncoder = globalThis.VideoEncoder;
  const previousProcessor = globalThis.MediaStreamTrackProcessor;
  globalThis.VideoEncoder = class {
    static isConfigSupported(config) { return previousEncoder.isConfigSupported(config); }
    constructor(callbacks) { this.callbacks = callbacks; this.state = "unconfigured"; this.encodeQueueSize = 0; this.calls = []; }
    configure(config) { this.config = config; this.state = "configured"; }
    encode(frame, options) { this.calls.push({ timestamp: frame.timestamp, keyFrame: options.keyFrame }); }
    close() { this.state = "closed"; }
  };
  globalThis.MediaStreamTrackProcessor = class {
    constructor() {
      const reader = {
        read() { return new Promise(resolve => { this.pending = resolve; }); },
        supply(value) { assert.ok(this.pending); const pending = this.pending; this.pending = null; pending({ value, done: false }); },
        cancel() { this.pending?.({ done: true }); this.pending = null; return Promise.resolve(); },
        releaseLock() { this.released = true; },
      };
      this.readable = { getReader: () => reader };
    }
  };
  t.after(async () => {
    endpoints.host.stopEncodingLoop();
    await settleOwnerCallbacks();
    globalThis.VideoEncoder = previousEncoder;
    globalThis.MediaStreamTrackProcessor = previousProcessor;
  });
  return () => { WebHost.prototype.startEncodingLoop.call(endpoints.host); return endpoints.host.encoder; };
}

async function nextSourceEncode(host, timestamp) {
  const encoder = host.encoder;
  const frame = { timestamp, displayWidth: 640, displayHeight: 480, closed: false, close() { this.closed = true; } };
  host.frameReader.supply(frame);
  await settleOwnerCallbacks();
  assert.equal(frame.closed, true, "actual capture loop must release the supplied source frame");
  assert.equal(encoder.calls.at(-1)?.timestamp, timestamp, "source must reach actual encoder.encode");
  return encoder.calls.at(-1).keyFrame;
}

function encodedOutput(type, timestamp, fill, byteLength = 4) {
  return { type, timestamp, byteLength, copyTo: destination => destination.fill(fill) };
}

function refuseSecondVideoPart(channel) {
  const send = channel.send.bind(channel);
  const refusal = new DOMException("controlled second-fragment refusal", "OperationError");
  const state = { armed: true, failures: 0, refusal };
  channel.send = bytes => {
    const wire = new Uint8Array(bytes);
    const multipart = wire.length >= 11 && wire[0] === 0x4c && wire[1] === 0x4d && wire[2] === 0x46 && wire[3] === 0x31;
    if (state.armed && multipart && new DataView(bytes).getUint16(8, true) === 1) {
      state.armed = false;
      state.failures++;
      throw refusal;
    }
    send(bytes);
  };
  return state;
}

function callbackOutcome(encoder, chunk) {
  try { encoder.callbacks.output(chunk, {}); return null; } catch (error) { return error; }
}

async function authenticatedCompleteTimestamps(peer, known) {
  const receiver = new VideoFrameReassembler();
  const timestamps = [];
  for (const fragment of peer.packets) {
    const complete = receiver.push(fragment);
    if (!complete) continue;
    const packet = parseVideoPacket(complete);
    assert.equal(packet?.encrypted, true);
    const source = known[packet.timestampUs];
    assert.ok(source, "each complete packet must identify an actual supplied encoder output");
    assert.equal(packet.keyframe, source.key);
    assert.deepEqual(await decryptVideoPayload(peer.videoKey, packet.payload, packet), new Uint8Array(source.size ?? 4).fill(source.fill));
    timestamps.push(packet.timestampUs);
  }
  return timestamps;
}

async function authenticatedLinkedEncoding(t) {
  const endpoints = await linkedEndpoints(t);
  await endpoints.viewer.runNativeHandshakeIfPossible();
  assert.equal(await endpoints.ready, "streaming");
  const restart = installLinkedEncoder(t, endpoints);
  const encoder = restart();
  await nextSourceEncode(endpoints.host, 100_000);
  assert.equal(callbackOutcome(encoder, encodedOutput("key", 100_000, 17)), null);
  return { endpoints, encoder, restart };
}

test("browser partial fragment send keeps later dependent outputs behind a complete fresh keyframe", { timeout: 5_000 }, async t => {
  const { endpoints, encoder } = await authenticatedLinkedEncoding(t);
  const refused = refuseSecondVideoPart(endpoints.host.videoChannel);
  const failure = callbackOutcome(encoder, encodedOutput("delta", 200_000, 34, 130_000));
  assert.equal(refused.failures, 1);
  assert.equal(endpoints.packets.length, 2, "initial complete keyframe plus actual first multipart part reached the wire");
  assert.equal(new DataView(endpoints.packets[1]).getUint16(8, true), 0);
  assert.ok(failure === null || failure === refused.refusal, "an unrelated setup exception must not be labeled this causal failure");
  const requestedKey = await nextSourceEncode(endpoints.host, 250_000);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 300_000, 51)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("key", 400_000, 68, 130_000)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 500_000, 85)), null);
  const timestamps = await authenticatedCompleteTimestamps(endpoints, {
    100000: { fill: 17, key: true }, 300000: { fill: 51, key: false },
    400000: { fill: 68, size: 130000, key: true }, 500000: { fill: 85, key: false },
  });
  assert.ok(timestamps.includes(100_000) && timestamps.includes(400_000) && timestamps.includes(500_000), "initial/fresh keyframes and post-recovery delta really decrypt");
  t.diagnostic(JSON.stringify({ secondFragmentRefusals: refused.failures, outputExceptionEscaped: failure !== null, nextEncodeKey: requestedKey === true, completeTimestamps: timestamps }));
  assert.deepEqual(timestamps, [100_000, 400_000, 500_000], "a dependent output after the abandoned partial must not enter the wire");
  assert.equal(failure, null, "a controlled channel refusal must not escape the production encoder callback");
  assert.equal(requestedKey, true, "actual next source encode must request a fresh keyframe");
});

test("a partially sent recovery keyframe cannot reopen browser dependent output", { timeout: 5_000 }, async t => {
  const { endpoints, encoder } = await authenticatedLinkedEncoding(t);
  const refused = refuseSecondVideoPart(endpoints.host.videoChannel);
  const first = callbackOutcome(encoder, encodedOutput("delta", 200_000, 34, 130_000));
  refused.armed = true;
  const second = callbackOutcome(encoder, encodedOutput("key", 300_000, 51, 130_000));
  assert.equal(refused.failures, 2, "both actual multipart sends reached part0 before part1 refusal");
  assert.equal(endpoints.statuses.at(-1)?.[1], true, "a partial recovery keyframe cannot clear the interruption warning");
  for (const error of [first, second]) assert.ok(error === null || error === refused.refusal);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 400_000, 68)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("key", 500_000, 85, 130_000)), null);
  const timestamps = await authenticatedCompleteTimestamps(endpoints, {
    100000: { fill: 17, key: true }, 400000: { fill: 68, key: false }, 500000: { fill: 85, size: 130000, key: true },
  });
  t.diagnostic(JSON.stringify({ secondFragmentRefusals: refused.failures, completeTimestamps: timestamps }));
  assert.ok(timestamps.includes(100_000) && timestamps.includes(500_000));
  assert.deepEqual(timestamps, [100_000, 500_000], "only a fully sent recovery keyframe may reopen the sender chain");
  assert.equal(endpoints.statuses.at(-1)?.[1], false, "the actual recovered stream must clear its interruption warning");
});

test("an oversized encoded frame also gates dependents until a sent keyframe", { timeout: 5_000 }, async t => {
  const { endpoints, encoder } = await authenticatedLinkedEncoding(t);
  let copiedOversized = false;
  assert.equal(callbackOutcome(encoder, { type: "delta", timestamp: 200_000, byteLength: MAX_VIDEO_PAYLOAD_BYTES, copyTo() { copiedOversized = true; } }), null);
  assert.equal(copiedOversized, false, "oversize rejection must remain before allocation/copy");
  const requestedKey = await nextSourceEncode(endpoints.host, 250_000);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 300_000, 51)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("key", 400_000, 68)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 500_000, 85)), null);
  const timestamps = await authenticatedCompleteTimestamps(endpoints, {
    100000: { fill: 17, key: true }, 300000: { fill: 51, key: false }, 400000: { fill: 68, key: true }, 500000: { fill: 85, key: false },
  });
  t.diagnostic(JSON.stringify({ copiedOversized, nextEncodeKey: requestedKey === true, completeTimestamps: timestamps }));
  assert.deepEqual(timestamps, [100_000, 400_000, 500_000]);
  assert.equal(requestedKey, true);
});

test("retired encoder output cannot clear a replacement browser owner's broken chain", { timeout: 5_000 }, async t => {
  const { endpoints, encoder: oldEncoder, restart } = await authenticatedLinkedEncoding(t);
  const fresh = await nextAuthenticatedPeer(t, endpoints.host, endpoints.host.endpointCredential, "sender-replacement-room");
  const encoder = restart();
  await nextSourceEncode(endpoints.host, 600_000);
  assert.equal(callbackOutcome(encoder, encodedOutput("key", 600_000, 60)), null);
  const refused = refuseSecondVideoPart(fresh.video);
  const error = callbackOutcome(encoder, encodedOutput("delta", 700_000, 70, 130_000));
  assert.ok(error === null || error === refused.refusal);
  assert.equal(refused.failures, 1);
  assert.equal(callbackOutcome(oldEncoder, encodedOutput("key", 900_000, 90)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 800_000, 80)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("key", 1_000_000, 100)), null);
  assert.equal(callbackOutcome(encoder, encodedOutput("delta", 1_100_000, 110)), null);
  const timestamps = await authenticatedCompleteTimestamps(fresh, {
    600000: { fill: 60, key: true }, 800000: { fill: 80, key: false }, 900000: { fill: 90, key: true },
    1000000: { fill: 100, key: true }, 1100000: { fill: 110, key: false },
  });
  assert.ok(timestamps.includes(600_000) && timestamps.includes(1_000_000) && timestamps.includes(1_100_000));
  t.diagnostic(JSON.stringify({ oldEncoderClosed: oldEncoder.state === "closed", secondFragmentRefusals: refused.failures, completeTimestamps: timestamps }));
  assert.deepEqual(timestamps, [600_000, 1_000_000, 1_100_000], "old callbacks cannot release a new owner's dependent output");
});
