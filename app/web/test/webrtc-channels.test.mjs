import { test } from "node:test";
import assert from "node:assert/strict";
import { LuminaWebRtcViewer } from "../src/webrtc.js";
import { WebHost } from "../src/host.js";
import { encodeControlMessage, encodeControlFileChunk, FILE_CHUNK_SIZE, authenticatedVideoHeader, parseVideoPacket } from "../src/protocol.js";
import { MSG_CLIPBOARD } from "../src/control.js";
import { ControlRecords, EncryptedRecordSender } from "../src/control-records.js";

function authenticatedFixture(viewer) {
  const send = new Uint8Array(32).fill(0x41);
  const receive = new Uint8Array(32).fill(0x73);
  viewer.controlRecords = new ControlRecords(send, receive);
  viewer.mediaReady = true;
  return new ControlRecords(receive, send);
}

class Channel {
  constructor(label, options) {
    this.label = label;
    this.options = options;
    this.readyState = "connecting";
    this.sent = [];
  }
  close() { this.readyState = "closed"; }
  send(message) { this.sent.push(message); }
}

class Peer {
  constructor() {
    this.created = [];
    this.connectionState = "new";
    this.remoteDescription = null;
  }
  createDataChannel(label, options) {
    const channel = new Channel(label, options);
    this.created.push(channel);
    return channel;
  }
  async createOffer() {
    assert.deepEqual(this.created.map((channel) => channel.label), [
      "lumina-video", "lumina-control",
    ], "the offer must contain exactly the two protocol channels");
    return { type: "offer", sdp: "fixture-sctp-offer" };
  }
  async setLocalDescription(description) { this.localDescription = description; }
  async setRemoteDescription(description) { this.remoteDescription = description; }
  async createAnswer() { return { type: "answer", sdp: "fixture-answer" }; }
  close() { this.connectionState = "closed"; }
}

test("remote channel closure retires authenticated browser admission immediately", async () => {
  const fixture = browserFixture();
  const states = [];
  const viewer = new LuminaWebRtcViewer({ relayEndpoint: "https://relay.example.com", onVideoPacket() {}, onConnectionState: (state) => states.push(state) });
  viewer.startPolling = () => {};
  viewer.runNativeHandshakeIfPossible = async () => { authenticatedFixture(viewer); viewer.connected = true; };
  try {
    await viewer.connect();
    const control = viewer.controlChannel;
    control.readyState = "closed";
    control.onclose?.();
    assert.equal(viewer.connected, false, "remote closure must retire connected state without waiting for ICE");
    assert.equal(viewer.mediaReady, false);
    assert.equal(viewer.controlRecords, null);
    assert.deepEqual(states, ["disconnected"]);
  } finally { viewer.disconnect(); fixture.restore(); }
});

function browserFixture() {
  const saved = new Map(["window", "RTCPeerConnection", "fetch", "setInterval", "clearInterval",
    "VideoEncoder", "MediaStreamTrackProcessor"]
    .map((name) => [name, globalThis[name]]));
  globalThis.window = { RTCPeerConnection: Peer, clearInterval() {} };
  globalThis.RTCPeerConnection = Peer;
  const posts = [];
  globalThis.fetch = async (_url, options) => {
    posts.push(JSON.parse(options.body));
    return { ok: true, status: 200 };
  };
  globalThis.setInterval = () => 1;
  globalThis.clearInterval = () => {};
  return {
    posts,
    restore() {
      for (const [name, value] of saved) {
        if (value === undefined) delete globalThis[name];
        else globalThis[name] = value;
      }
    },
  };
}

function videoPacket(payloadLength) {
  const packet = new Uint8Array(25 + payloadLength);
  packet.set([0x4c, 0x4d, 0x4e, 0x31, 3]);
  const view = new DataView(packet.buffer);
  view.setBigUint64(5, 123n, true);
  view.setUint32(13, 1920, true);
  view.setUint32(17, 1080, true);
  view.setUint32(21, payloadLength, true);
  packet.fill(0x5a, 25);
  return packet.buffer;
}

// Independent wire fixture matching native video_fragment.rs: LMF1, total
// u32 LE, index u16 LE, final bit, with a60KiB total-message budget.
function nativeVideoFragments(packet) {
  const bytes = new Uint8Array(packet);
  const payloadSize = 60 * 1024 - 11;
  const fragments = [];
  for (let offset = 0, index = 0; offset < bytes.length; offset += payloadSize, index++) {
    const payload = bytes.subarray(offset, offset + payloadSize);
    const fragment = new Uint8Array(11 + payload.length);
    fragment.set([0x4c, 0x4d, 0x46, 0x31]);
    const view = new DataView(fragment.buffer);
    view.setUint32(4, bytes.length, true);
    view.setUint16(8, index, true);
    view.setUint8(10, offset + payload.length === bytes.length ? 1 : 0);
    fragment.set(payload, 11);
    fragments.push(fragment.buffer);
  }
  return fragments;
}

test("viewer assembles native70KiB video and resets a retired partial frame", async () => {
  const fixture = browserFixture();
  const packets = [];
  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: "https://relay.example.com", sessionId: "session", token: "test",
    onVideoPacket: (packet) => packets.push(packet),
  });
  viewer.startPolling = () => {};
  viewer.runNativeHandshakeIfPossible = async () => { authenticatedFixture(viewer); };
  try {
    await viewer.connect();
    const packet = videoPacket(70 * 1024);
    const fragments = nativeVideoFragments(packet);
    viewer.videoChannel.onmessage({ data: fragments[0] });
    assert.equal(packets.length, 0, "a partial frame must not reach the decoder");
    viewer.videoChannel.onmessage({ data: fragments[1] });
    assert.deepEqual(packets, [packet]);
    const oldVideo = viewer.videoChannel;
    oldVideo.onmessage({ data: fragments[0] });
    viewer.disconnect();
    oldVideo.onmessage({ data: fragments[1] });
    assert.equal(packets.length, 1, "retired partial video must not publish");
  } finally {
    viewer.disconnect();
    fixture.restore();
  }
});

test("host emits native-compatible chunks instead of an oversized SCTP video message", async () => {
  const fixture = browserFixture();
  const host = new WebHost({ relayBaseUrl: "https://relay.example.com" });
  const track = { getSettings: () => ({ width: 1920, height: 1080 }), stop() {} };
  host.displayStream = { getVideoTracks: () => [track], getTracks: () => [track] };
  host.videoChannel = new Channel("lumina-video");
  host.videoChannel.readyState = "open";
  authenticatedFixture(host);
  const videoKey = new Uint8Array(32).fill(0x52);
  host.videoRecords = new EncryptedRecordSender(videoKey, 8 * 1024 * 1024 - 28);
  host.endpointCredential = "fixture-owner-invitation";
  host.invitationDeadline = performance.now() + 30_000;
  try {
    host.sendEncodedChunk({
      byteLength: 70 * 1024, timestamp: 123, type: "key",
      copyTo: (bytes) => bytes.fill(0x5a),
    }, { type: "key" });
    const expectedPacket = new Uint8Array(videoPacket(70 * 1024 + 28));
    expectedPacket.set(new Uint8Array(new EncryptedRecordSender(videoKey, 8 * 1024 * 1024 - 28).seal(new Uint8Array(70 * 1024).fill(0x5a), authenticatedVideoHeader(parseVideoPacket(expectedPacket.buffer)))), 25);
    const expected = nativeVideoFragments(expectedPacket.buffer);
    assert.equal(host.videoChannel.sent.length, expected.length);
    host.videoChannel.sent.forEach((message, index) => {
      assert.ok(message.byteLength <= 64 * 1024);
      assert.deepEqual(new Uint8Array(message), new Uint8Array(expected[index]));
    });

    const backlog = host.videoChannel.sent.length;
    host.videoChannel.bufferedAmount = 256 * 1024;
    host.sendEncodedChunk({
      byteLength: 256, timestamp: 124, type: "delta",
      copyTo: () => assert.fail("congested video reached the encryption path"),
    });
    assert.equal(host.videoChannel.sent.length, backlog);
    host.videoChannel.bufferedAmount = 0;
    host.sendEncodedChunk({
      byteLength: 256, timestamp: 125, type: "delta",
      copyTo: () => assert.fail("a delta frame followed a skipped reference frame"),
    });
    assert.equal(host.videoChannel.sent.length, backlog);
    host.sendEncodedChunk({ byteLength: 256, timestamp: 126, type: "key", copyTo: bytes => bytes.fill(1) });
    assert.equal(host.videoChannel.sent.length, backlog + 1);
  } finally {
    host.stop();
    fixture.restore();
  }
});

test("control rejects oversized records while full browser file chunks fit", async () => {
  const viewer = new LuminaWebRtcViewer({ onVideoPacket() {}, relayEndpoint: "https://relay.example.com" });
  const channel = viewer.controlChannel = new Channel("lumina-control");
  const remote = authenticatedFixture(viewer);
  channel.readyState = "open";
  assert.throws(() => viewer.sendControl(new ArrayBuffer(64 * 1024 + 1)), RangeError);
  await assert.rejects(viewer.sendControlWithBackpressure(new ArrayBuffer(64 * 1024 + 1)), RangeError);
  assert.equal(channel.sent.length, 0, "rejected records must not be sent");
  const chunk = encodeControlFileChunk("xfer_123", 0, new Uint8Array(FILE_CHUNK_SIZE), false);
  assert.ok(chunk.byteLength <= 64 * 1024, "encoded file overhead must fit the SCTP budget");
  assert.equal(await viewer.sendControlWithBackpressure(chunk), true);
  assert.equal(channel.sent.length, 1);
  assert.deepEqual(new Uint8Array(remote.open(channel.sent[0])), new Uint8Array(chunk));
  assert.equal(channel.sent[0].byteLength, chunk.byteLength + 28);
});

test("a retired viewer cannot publish a decoded asynchronous control event", async () => {
  const updates = [];
  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: "https://relay.example.com", onVideoPacket() {},
    onClipboard: (text) => updates.push(text),
  });
  viewer.pc = new Peer();
  const oldRemote = authenticatedFixture(viewer);
  viewer.handleControlMessage(oldRemote.seal(encodeControlMessage(MSG_CLIPBOARD, new TextEncoder().encode(JSON.stringify({ text: "stale" })))));
  viewer.disconnect();
  await new Promise(setImmediate);
  assert.deepEqual(updates, [], "real async control decoding must revalidate its retired owner");
  const current = new LuminaWebRtcViewer({
    relayEndpoint: "https://relay.example.com", onVideoPacket() {},
    onClipboard: (text) => updates.push(text),
  });
  current.pc = new Peer();
  const currentRemote = authenticatedFixture(current);
  current.handleControlMessage(currentRemote.seal(encodeControlMessage(MSG_CLIPBOARD, new TextEncoder().encode(JSON.stringify({ text: "current" })))));
  await new Promise(setImmediate);
  assert.deepEqual(updates, ["current"]);
  current.disconnect();
});

test("viewer creates and binds both data channels before its SDP offer", async () => {
  const fixture = browserFixture();
  const videos = [];
  const controls = [];
  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: "https://relay.example.com",
    sessionId: "session", token: "test-token", iceServers: [],
    onVideoPacket: (packet) => videos.push(packet),
  });
  // This gate checks real connect setup and channel handlers; cryptographic
  // handshake and network interoperability have separate integration gates.
  viewer.startPolling = () => {};
  viewer.runNativeHandshakeIfPossible = async () => { authenticatedFixture(viewer); };
  viewer.handleControlBinary = (packet) => controls.push(packet);
  try {
    await viewer.connect();
    assert.equal(fixture.posts[0].role, "offer");
    assert.equal(viewer.videoChannel, viewer.pc.created[0]);
    assert.equal(viewer.controlChannel, viewer.pc.created[1]);
    assert.equal(viewer.videoChannel.options.ordered, true);
    assert.equal(viewer.controlChannel.options.ordered, true);
    const video = videoPacket(32);
    const control = new ArrayBuffer(8);
    viewer.videoChannel.onmessage({ data: video });
    viewer.controlChannel.onmessage({ data: control });
    assert.deepEqual(videos, [video]);
    assert.deepEqual(controls, [control]);
    let opened = null;
    viewer._controlOpenResolve = (channel) => { opened = channel; };
    viewer.controlChannel.onopen();
    assert.equal(opened, viewer.controlChannel);
  } finally {
    viewer.disconnect();
    fixture.restore();
  }
});

test("retiring a viewer cancels its frame reader and rejects old encoder callbacks", async () => {
  const fixture = browserFixture();
  const readers = [];
  globalThis.MediaStreamTrackProcessor = class {
    constructor(init) {
      assert.equal(init?.track, track, "the processor requires its track in an init dictionary");
      const reader = {
        cancelled: false,
        read: () => new Promise((resolve) => { reader.resolve = resolve; }),
        cancel() {
          this.cancelled = true;
          this.resolve?.({ done: true });
          return Promise.resolve();
        },
        releaseLock() { this.released = true; },
      };
      readers.push(reader);
      this.readable = { getReader: () => reader };
    }
  };
  globalThis.VideoEncoder = class {
    constructor(callbacks) { this.callbacks = callbacks; this.state = "unconfigured"; }
    configure() { this.state = "configured"; }
    close() { this.state = "closed"; }
  };
  const host = new WebHost({ relayBaseUrl: "https://relay.example.com" });
  const track = { getSettings: () => ({ width: 1280, height: 720 }), stop() {} };
  host.displayStream = { getVideoTracks: () => [track], getTracks: () => [track] };
  host.codecChoice = { name: "H264", codec: "avc1.42E01E" };
  const chunks = [];
  host.sendEncodedChunk = (chunk) => chunks.push(chunk);
  try {
    await host.acceptSession({ sessionId: "old", sessionToken: "old-token" });
    host.codecChoice = { name: "H264", codec: "avc1.42E01E" };
    host.negotiatedProfile = { max_width: 1280, max_height: 720, max_fps: 30, bitrate_kbps: 4000, color_space: "SRGB" };
    host.startEncodingLoop();
    const retiredEncoder = host.encoder;
    await host.acceptSession({ sessionId: "current", sessionToken: "current-token" });
    host.codecChoice = { name: "H264", codec: "avc1.42E01E" };
    host.negotiatedProfile = { max_width: 1280, max_height: 720, max_fps: 30, bitrate_kbps: 4000, color_space: "SRGB" };
    host.startEncodingLoop();
    assert.equal(readers[0].cancelled, true);
    assert.equal(retiredEncoder.state, "closed");
    retiredEncoder.callbacks.output("stale-frame", {});
    host.encoder.callbacks.output("current-frame", {});
    assert.deepEqual(chunks, ["current-frame"]);
    await new Promise(setImmediate);
    assert.equal(readers[0].released, true);
    assert.equal(host.frameLoopActive, true, "old loop completion must not stop the new loop");
    const restartedEncoder = host.encoder;
    host.stopEncodingLoop();
    host.startEncodingLoop();
    restartedEncoder.callbacks.output("same-peer-stale-frame", {});
    host.encoder.callbacks.output("same-peer-current-frame", {});
    await new Promise(setImmediate);
    assert.equal(host.frameLoopActive, true, "old reader completion on the same peer must not stop a restart");
    assert.deepEqual(chunks, ["current-frame", "same-peer-current-frame"]);
  } finally {
    host.stop();
    await new Promise(setImmediate);
    fixture.restore();
  }
});

test("changing browser host quality keeps a complete WebCodecs configuration", async () => {
  const fixture = browserFixture();
  const host = new WebHost({ relayBaseUrl: "https://relay.example.com" });
  const track = { getSettings: () => ({ width: 1280, height: 720 }), stop() {} };
  const configurations = [];
  let completeRead;
  globalThis.MediaStreamTrackProcessor = class {
    constructor(init) {
      assert.equal(init.track, track);
      this.readable = { getReader: () => ({
        read: () => new Promise((resolve) => { completeRead = resolve; }),
        cancel: async () => { completeRead?.({ done: true }); },
        releaseLock() {},
      }) };
    }
  };
  globalThis.VideoEncoder = class {
    constructor(callbacks) { this.callbacks = callbacks; this.state = "unconfigured"; }
    configure(config) {
      // VideoEncoderConfig requires both dimensions on every configure call;
      // a previous configuration does not supply omitted dictionary fields.
      if (!config.width || !config.height) throw new TypeError("VideoEncoderConfig requires width and height");
      configurations.push(config);
      this.state = "configured";
    }
    close() { this.state = "closed"; }
  };
  host.pc = new Peer();
  host.displayStream = { getVideoTracks: () => [track], getTracks: () => [track] };
  host.codecChoice = { name: "H264", codec: "avc1.42E01E" };
  host.negotiatedProfile = { max_width: 1280, max_height: 720, max_fps: 30, bitrate_kbps: 4000, color_space: "SRGB" };
  const chunks = [];
  host.sendEncodedChunk = (chunk) => chunks.push(chunk);
  try {
    host.startEncodingLoop();
    const encoder = host.encoder;
    host.setBitrate(3_000_000);
    host.setQualityPreset("data-saver");
    assert.equal(configurations.length, 3);
    for (const config of configurations) {
      assert.equal(config.codec, host.codecChoice.codec);
      assert.equal(config.width, 1280);
      assert.equal(config.height, 720);
      assert.equal(config.latencyMode, "realtime");
    }
    assert.equal(configurations[1].bitrate, 3_000_000);
    assert.equal(configurations[2].bitrate, host.bitrate);
    assert.equal(configurations[2].framerate, host.fps);
    assert.equal(host.encoder, encoder);
    assert.equal(host.frameLoopActive, true);
    encoder.callbacks.output("frame-after-quality-change", {});
    assert.deepEqual(chunks, ["frame-after-quality-change"]);
  } finally {
    host.stop();
    await new Promise(setImmediate);
    fixture.restore();
  }
});

test("accepting another viewer retires old endpoints and preserves screen capture", async () => {
  const fixture = browserFixture();
  const controls = [];
  const host = new WebHost({ relayBaseUrl: "https://relay.example.com" });
  host.handleControlInput = (packet) => controls.push(packet);
  const capture = { getTracks: () => [] };
  host.displayStream = capture;
  host.capturing = true;
  try {
    await host.acceptSession({ sessionId: "old", sessionToken: "old-token" });
    const retired = host.pc;
    const oldVideo = new Channel("lumina-video");
    const oldControl = new Channel("lumina-control");
    retired.ondatachannel({ channel: oldVideo });
    retired.ondatachannel({ channel: oldControl });
    await host.acceptSession({ sessionId: "current", sessionToken: "current-token" });
    assert.equal(oldVideo.readyState, "closed");
    assert.equal(oldControl.readyState, "closed");
    assert.equal(retired.connectionState, "closed");
    assert.equal(host.displayStream, capture);
    assert.equal(host.capturing, true);
    const video = new Channel("lumina-video");
    const control = new Channel("lumina-control");
    host.pc.ondatachannel({ channel: video });
    host.pc.ondatachannel({ channel: control });
    assert.equal(host.videoChannel, video);
    assert.equal(host.controlChannel, control);
    authenticatedFixture(host);
    oldControl.onmessage({ data: new ArrayBuffer(1) });
    assert.deepEqual(controls, [], "retired control callbacks must not publish into the new session");
    const current = new ArrayBuffer(2);
    control.onmessage({ data: current });
    assert.deepEqual(controls, [current]);
    const stale = new Channel("lumina-video");
    retired.ondatachannel({ channel: stale });
    assert.equal(stale.readyState, "closed");
    assert.equal(host.videoChannel, video);
  } finally {
    host.stop();
    fixture.restore();
  }
});

test("a retired offer poll cannot apply its response to a replacement peer", async () => {
  const fixture = browserFixture();
  const host = new WebHost({ relayBaseUrl: "https://relay.example.com" });
  let releaseResponse;
  globalThis.fetch = () => new Promise((resolve) => { releaseResponse = resolve; });
  try {
    await host.acceptSession({ sessionId: "old", sessionToken: "old-token" });
    const oldPoll = host.pollViewerOffer("old");
    await host.acceptSession({ sessionId: "current", sessionToken: "current-token" });
    const replacement = host.pc;
    releaseResponse({
      status: 200, ok: true,
      json: async () => ({ sdp: "retired-offer" }),
    });
    // A stale poll must stop before creating/posting a replacement answer.
    // Return immediately for any erroneous follow-up POST so the RED is an
    // ownership assertion, rather than an arbitrarily pending fetch.
    globalThis.fetch = async () => ({ status: 200, ok: true });
    await oldPoll;
    assert.equal(replacement.remoteDescription, null);
    assert.equal(replacement.localDescription, undefined);
  } finally {
    host.stop();
    fixture.restore();
  }
});

test("answerer binds incoming video and control without duplicate creation", async () => {
  const fixture = browserFixture();
  const controls = [];
  const host = new WebHost({ relayBaseUrl: "https://relay.example.com" });
  host.endpointCredential = "fixture-owner-invitation";
  host.invitationDeadline = performance.now() + 30_000;
  host.handleControlInput = (packet) => controls.push(packet);
  let encodingStarts = 0;
  host.startEncodingLoop = () => { encodingStarts++; };
  try {
    await host.acceptSession({ sessionId: "session", sessionToken: "test-token" });
    assert.deepEqual(host.pc.created, [], "the answerer must reuse offerer-created channels");
    const video = new Channel("lumina-video");
    const control = new Channel("lumina-control");
    host.pc.ondatachannel({ channel: video });
    host.pc.ondatachannel({ channel: control });
    assert.equal(host.videoChannel, video);
    assert.equal(host.controlChannel, control);
    assert.equal(video.binaryType, "arraybuffer");
    assert.equal(control.binaryType, "arraybuffer");
    host.pc.connectionState = "connected";
    host.pc.onconnectionstatechange();
    assert.equal(encodingStarts, 0, "ICE alone cannot start encoding");
    video.readyState = "open";
    video.onopen();
    assert.equal(encodingStarts, 0, "both protocol channels must be open");
    control.readyState = "open";
    control.onopen();
    assert.equal(encodingStarts, 0, "channels alone cannot authenticate the viewer");
    host.pc.onconnectionstatechange();
    assert.equal(encodingStarts, 0, "repeated connected events cannot bypass authentication");
    const duplicate = new Channel("lumina-control");
    host.pc.ondatachannel({ channel: duplicate });
    assert.equal(duplicate.readyState, "closed");
    assert.equal(host.controlChannel, control);
    const unknown = new Channel("other-channel");
    host.pc.ondatachannel({ channel: unknown });
    assert.equal(unknown.readyState, "closed");
    const retiredPeer = host.pc;
    host.stop();
    const stale = new Channel("lumina-control");
    retiredPeer.ondatachannel({ channel: stale });
    assert.equal(stale.readyState, "closed");
    assert.equal(host.controlChannel, null);
  } finally {
    host.stop();
    fixture.restore();
  }
});

test("disconnect aborts an outstanding viewer offer and closes its room once", async () => {
  const fixture = browserFixture();
  const viewer = new LuminaWebRtcViewer({ relayEndpoint: "https://relay.example.com", sessionId: "fixture", token: "room-token" });
  let beginOffer;
  const offerStarted = new Promise(resolve => { beginOffer = resolve; });
  let closes = 0;
  globalThis.fetch = (url, options) => {
    if (url.endsWith("/close")) {
      closes++;
      return Promise.resolve({ ok: true, status: 200 });
    }
    beginOffer(options.signal);
    return new Promise((_, reject) => {
      options.signal.addEventListener("abort", () => reject(options.signal.reason), { once: true });
    });
  };
  try {
    const connecting = viewer.connect();
    const outcome = assert.rejects(connecting);
    const signal = await offerStarted;
    viewer.disconnect();
    viewer.disconnect();
    await outcome;
    assert.equal(signal.aborted, true);
    assert.equal(closes, 1);
    assert.equal(viewer.pc, null);
  } finally {
    viewer.disconnect();
    fixture.restore();
  }
});
