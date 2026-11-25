import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { rttTone, signalLevel, createHealthMonitor } from "../src/viewer-health.js";
import { isTypingTarget } from "../src/viewer-dom.js";
import { hostMouseButton } from "../src/viewer-input.js";
import { computeEncoderSettings, buildEncoderConfiguration, bitstreamOptions } from "../src/host-video.js";
import { assertValidRelayBaseUrl } from "../src/host-relay.js";
import { createHandshakeInbox } from "../src/host-signaling.js";
import { LatestVideoSlot } from "../src/latest-slot.js";
import { createViewerVideo } from "../src/viewer-video.js";
import { createViewerEvents } from "../src/viewer-events.js";

test("viewer-health maps RTT thresholds to tones and signal bars and renders dashboard", () => {
  assert.equal(rttTone(null), "");
  assert.equal(rttTone(25), "good");
  assert.equal(rttTone(75), "warn");
  assert.equal(rttTone(180), "bad");

  assert.equal(signalLevel(undefined), 0);
  assert.equal(signalLevel(20), 4);
  assert.equal(signalLevel(80), 3);
  assert.equal(signalLevel(120), 2);
  assert.equal(signalLevel(200), 1);
  assert.equal(signalLevel(300), 0);

  const els = {
    hdRtt: { textContent: "", dataset: {} },
    hdFps: { textContent: "" },
    hdBitrate: { textContent: "" },
    signalBars: { dataset: {} },
    rttSparkline: null,
    healthPanel: { hidden: true },
  };
  const monitor = createHealthMonitor({
    els,
    stream: { framesPresented: 0 },
    getWebRtc: () => null,
    setPathChip() {},
  });
  monitor.updateMetrics({ fps: 59.6, bitrateMbps: 4.24, latencyMs: 38.2 });
  monitor.renderHealthDashboard();
  assert.equal(els.hdRtt.textContent, "38");
  assert.equal(els.hdRtt.dataset.tone, "good");
  assert.equal(els.hdFps.textContent, "60");
  assert.equal(els.hdBitrate.textContent, "4.2");
  assert.equal(els.signalBars.dataset.level, "4");
  monitor.stop();
  assert.deepEqual(monitor.latestMetrics, { fps: null, bitrateMbps: null, latencyMs: null });
});

test("viewer-dom isTypingTarget and viewer-input hostMouseButton classify inputs accurately", () => {
  assert.equal(isTypingTarget(null), false);
  assert.equal(isTypingTarget({ tagName: "INPUT" }), true);
  assert.equal(isTypingTarget({ tagName: "TEXTAREA" }), true);
  assert.equal(isTypingTarget({ tagName: "SELECT" }), true);
  assert.equal(isTypingTarget({ tagName: "DIV", isContentEditable: true }), true);
  assert.equal(isTypingTarget({ tagName: "CANVAS", isContentEditable: false }), false);

  assert.equal(hostMouseButton(0), 0);
  assert.equal(hostMouseButton(2), 1);
  assert.equal(hostMouseButton(1), 2);
});

test("host-video computes even scaled encoder configuration with codec bitstream options", () => {
  const settings = computeEncoderSettings(
    { width: 2561, height: 1441 },
    { max_width: 1920, max_height: 1080, max_fps: 30, bitrate_kbps: 5000 },
    { bitrate: 8_000_000, fps: 60 },
  );
  assert.equal(settings.width % 2, 0);
  assert.equal(settings.height % 2, 0);
  assert.ok(settings.width <= 1920 && settings.height <= 1080);
  assert.equal(settings.bitrate, 5_000_000);
  assert.equal(settings.framerate, 30);
  assert.equal(settings.latencyMode, "realtime");

  const config = buildEncoderConfiguration(
    { width: 1280, height: 720 },
    { max_width: 1920, max_height: 1080, max_fps: 30, bitrate_kbps: 4000 },
    { name: "H264", codec: "avc1.42E01E" },
    { bitrate: 3_000_000, fps: 30 },
  );
  assert.equal(config.codec, "avc1.42E01E");
  assert.deepEqual(config.avc, { format: "annexb" });
  assert.deepEqual(bitstreamOptions("VP8"), {});
});

test("host-relay validates http(s) relay base URLs and host-signaling inbox settles waiters on close", async () => {
  assert.equal(assertValidRelayBaseUrl("https://relay.example.com"), "https://relay.example.com");
  assert.throws(() => assertValidRelayBaseUrl(""), /required/);
  assert.throws(() => assertValidRelayBaseUrl("ftp://relay.example.com"), /http or https/);

  const inbox = createHandshakeInbox(() => true);
  const waiting = inbox.waitForBinary(5_000);
  inbox.close();
  assert.equal(await waiting, null);
});

test("viewer-video tracks stats, drops cleartext under WebRTC E2EE, validates codecs, and resets cleanly", async () => {
  const overlays = [];
  const statuses = [];
  const decoded = [];
  let cursorRenders = 0;
  let closed = 0;
  const runtime = { connectionAttempt: 1, cursorFrameSize: "" };
  const state = { webrtc: null, e2eeReady: false, sessionCryptoKey: null };
  const video = createViewerVideo({
    state,
    view: {
      setStatus: (text, tone) => statuses.push({ text, tone }),
      showOverlay: (message, visible) => overlays.push({ message, visible }),
    },
    decoder: {
      async decode(packet) { decoded.push(packet); return true; },
      setCodec(codec) { if (codec === "BROKEN") throw new Error("unsupported"); },
      close() { closed += 1; },
    },
    latestVideoSlot: new LatestVideoSlot(),
    sessionCollab: { renderCollabCursors() { cursorRenders += 1; } },
    runtime,
    probeDecoderSupportFn: async () => ["H264"],
  });

  // Encrypted frame without session key surfaces waiting overlay.
  const waiting = await video.decodePacket({
    keyframe: true, encrypted: true, timestampUs: 1, width: 640, height: 480, payload: new ArrayBuffer(4),
  });
  assert.equal(waiting, null);
  assert.match(overlays.at(-1).message, /waiting for session keys/i);

  // Unencrypted frame is dropped when WebRTC E2EE is already ready.
  state.webrtc = {};
  state.e2eeReady = true;
  const dropped = await video.decodePacket({
    keyframe: true, encrypted: false, timestampUs: 2, width: 640, height: 480, payload: new ArrayBuffer(4),
  });
  assert.equal(dropped, null);
  assert.equal(video.stats.droppedUnencrypted, 1);

  // Cleartext gateway ingest decodes, clears overlay, and notifies collab cursor layout once per resolution.
  state.webrtc = null;
  state.e2eeReady = false;
  await video.ingestVideoPacket({
    keyframe: true, encrypted: false, timestampUs: 3, width: 1280, height: 720, payload: new ArrayBuffer(8),
  });
  await new Promise((resolve) => setTimeout(resolve, 0));
  assert.equal(video.stats.framesIngested, 1);
  assert.equal(video.stats.framesDecoded, 1);
  assert.equal(decoded.length, 1);
  assert.equal(runtime.cursorFrameSize, "1280x720");
  assert.equal(cursorRenders, 1);
  assert.equal(overlays.at(-1).visible, false);

  // Codec selection checks offered codecs and decoder errors.
  assert.deepEqual(video.selectGatewayCodec("H264", ["H264"]), { ok: true });
  assert.equal(video.selectGatewayCodec("AV1", ["H264"]).ok, false);
  assert.equal(video.selectGatewayCodec("BROKEN", ["BROKEN"]).ok, false);

  video.reset();
  assert.equal(closed, 1);
  assert.equal(runtime.cursorFrameSize, "");
  assert.equal(video.stats.framesIngested, 0);
  assert.equal(video.stats.framesDecoded, 0);
});

test("viewer-events routes metrics, numeric-keyed displays, and validated display_selection events", () => {
  const metrics = [];
  const displaysApplied = [];
  const selections = [];
  const events = createViewerEvents({
    els: {},
    state: {
      socket: null, webrtc: null, transport: "gateway", connectMode: null, watchOnly: false,
      connected: false, lastWsUrl: null, lastHostLabel: null, lastRelayPassword: null,
      lastEndpointPairing: null, sessionCryptoKey: null, audioCryptoKey: null,
      controlCryptoKey: null, e2eeReady: false, ecdheActive: false, e2eeMode: null, handshakeResolve: null,
    },
    view: { setStatus() {}, showOverlay() {} },
    video: { selectGatewayCodec: () => ({ ok: true }) },
    remoteAudio: { playPcmInt16() {}, playPcmBase64() {} },
    remoteClipboard: { receive() {} },
    sessionAudio: null,
    sessionCollab: { applyCollabCursorEvent() {}, applyCollabParticipantEvent() {} },
    sessionFiles: { handleFileStart() {}, handleFileChunk() {}, handleFileAck() {} },
    sessionDisplays: {
      applyDisplaysEvent: (list) => displaysApplied.push(list),
      applyDisplaySelection: (ev) => selections.push(ev),
    },
    health: { updateMetrics: (sample) => metrics.push(sample) },
    rememberHostFn() {},
    stopAutoReconnect() {},
    disconnect() {},
  });

  events.handleJsonMessage({ type: "metrics", fps: 60, bitrate_mbps: 5.5, latency_ms: 14 });
  assert.deepEqual(metrics, [{ fps: 60, bitrateMbps: 5.5, latencyMs: 14 }]);

  events.handleJsonMessage({ type: "displays", 1: { index: 1 }, 0: { index: 0 } });
  assert.deepEqual(displaysApplied, [[{ index: 0 }, { index: 1 }]]);

  // Invalid display_selection payload is ignored; valid payload is forwarded.
  events.handleSessionEvent({ type: "display_selection", request_id: "bad", index: 0, accepted: true });
  events.handleSessionEvent({ type: "display_selection", request_id: 2, index: 1, accepted: true });
  assert.deepEqual(selections, [{ request_id: 2, index: 1, accepted: true }]);
});

test("service worker PUBLIC_STATIC caches every split viewer session module", async () => {
  const sw = await readFile(new URL("../sw.js", import.meta.url), "utf8");
  for (const mod of [
    "/src/viewer-session.js",
    "/src/viewer-transport.js",
    "/src/viewer-gateway.js",
    "/src/viewer-video.js",
    "/src/viewer-events.js",
  ]) {
    assert.ok(sw.includes(`'${mod}'`), `expected ${mod} in sw.js PUBLIC_STATIC`);
  }
});
