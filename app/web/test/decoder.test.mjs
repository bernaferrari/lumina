import assert from "node:assert/strict";
import { StreamDecoder, probeDecoderSupport, resetDecoderProbeCache } from "../src/decoder.js";
import { VIDEO_CODEC_STRINGS } from "../src/protocol.js";

// --- minimal WebCodecs mock (Node has no VideoDecoder) ---
// `SUPPORTED` holds the codec strings the "browser" reports as supported; tests
// reassign it to model different platforms. `isConfigSupported` reads it live.
var SUPPORTED = new Set();

class MockVideoDecoder {
  constructor(init) {
    this.init = init;
    this.configured = null;
    this.closed = false;
    this.state = "unconfigured";
    this.throwOnDecode = false;
  }
  configure(config) {
    this.configured = config;
    this.state = "configured";
  }
  decode() {
    if (this.throwOnDecode) throw new DOMException("synchronous decode failure");
  }
  close() {
    this.closed = true;
    this.state = "closed";
  }
}
MockVideoDecoder.isConfigSupported = async (config) => ({
  supported: SUPPORTED.has(config.codec),
});
globalThis.VideoDecoder = MockVideoDecoder;

// EncodedVideoChunk mock for decode() calls (type/data recorded per chunk).
globalThis.EncodedVideoChunk = class {
  constructor(init) {
    this.type = init.type;
    this.timestamp = init.timestamp;
    this.data = init.data;
  }
};

function reset(dec) {
  if (dec) dec.close();
  SUPPORTED = new Set();
  resetDecoderProbeCache();
}

// Each scenario below swaps the global `VideoDecoder`'s reported support to
// model a different browser — a "restart the page" operation — so the memoised
// probe must be cleared between them. reset() (and explicit resets before each
// probe scenario) handle that; real browsers never need to clear it.

// --- the codec string mapping must carry H264 + H265, in priority order ---
assert.deepEqual(Object.keys(VIDEO_CODEC_STRINGS), ["H265", "H264", "AV1", "VP9", "VP8"]);
assert.ok(VIDEO_CODEC_STRINGS.H264.includes("avc1.42E01E"), "H264 baseline string");
assert.ok(VIDEO_CODEC_STRINGS.H264.includes("avc1.640028"), "H264 high string");
assert.ok(VIDEO_CODEC_STRINGS.H265.includes("hvc1.1.6.L93.B0"), "H265 main-profile string");
console.log("decoder.test.mjs ok (codec string mapping)");

// --- host reports H264, with VP9/VP8 also available ---
{
  SUPPORTED = new Set(["avc1.42E01E", "vp09.00.10.08", "vp8"]);
  const dec = new StreamDecoder(() => {}, "H264");
  assert.equal(await dec.ensure(1920, 1080), true);
  assert.equal(dec.activeCodec, "H264");
  assert.equal(dec.configured, true);
  reset(dec);
  console.log("decoder.test.mjs ok (explicit H264 stream codec)");
}

// --- host reports H265; only its supported FourCC variant may be used ---
{
  SUPPORTED = new Set(["hvc1.1.6.L93.B0", "avc1.42E01E"]);
  const dec = new StreamDecoder(() => {}, "H265");
  assert.equal(await dec.ensure(1920, 1080), true);
  assert.equal(dec.activeCodec, "H265");
  reset(dec);
  console.log("decoder.test.mjs ok (explicit H265 stream codec)");
}

// --- H265 uses its alternate FourCC when only hev1 is exposed ---
{
  SUPPORTED = new Set(["hev1.1.6.L93.B0", "avc1.42E01E"]);
  const dec = new StreamDecoder(() => {}, "H265");
  assert.equal(await dec.ensure(1280, 720), true);
  assert.equal(dec.activeCodec, "H265");
  reset(dec);
  console.log("decoder.test.mjs ok (H265 hev1 alternate string probed)");
}

// --- probeDecoderSupport returns only supported codecs, in priority order ---
{
  SUPPORTED = new Set(["avc1.640028", "vp09.00.10.08", "vp8"]); // H264, VP9, VP8; no H265/AV1
  const labels = await probeDecoderSupport();
  assert.deepEqual(labels, ["H264", "VP9", "VP8"]);
  console.log("decoder.test.mjs ok (probeDecoderSupport priority order)");
}

// Some browsers expose VP8 through their software decoder only.
{
  const originalProbe = MockVideoDecoder.isConfigSupported;
  MockVideoDecoder.isConfigSupported = async config => ({
    supported: config.codec === "vp8" && config.hardwareAcceleration !== "prefer-hardware",
  });
  resetDecoderProbeCache();
  try {
    assert.deepEqual(await probeDecoderSupport(), ["VP8"]);
    const dec = new StreamDecoder(() => {}, "VP8");
    assert.ok(await dec.ensure(320, 240));
    dec.close();
  } finally {
    MockVideoDecoder.isConfigSupported = originalProbe;
    reset();
  }
}

// --- nothing supported: ensure() fails and probe returns [] ---
{
  SUPPORTED = new Set();
  resetDecoderProbeCache();
  const dec = new StreamDecoder(() => {}, "H264");
  assert.equal(await dec.ensure(640, 480), false);
  assert.equal(dec.configured, false);
  assert.equal(await probeDecoderSupport().then((l) => l.length), 0);
  reset(dec);
  console.log("decoder.test.mjs ok (no supported codec)");
}

// --- the probe is memoised: a second call reuses the cache instead of
// re-running isConfigSupported, so a capability change after the first probe
// is ignored (capabilities are fixed for a page lifetime in real browsers) ---
{
  resetDecoderProbeCache();
  SUPPORTED = new Set(["avc1.42E01E"]);
  const first = await probeDecoderSupport();
  assert.deepEqual(first, ["H264"]);
  // Swapping capabilities AFTER the first probe must not change the result —
  // proving the cache served the second call without re-probing.
  SUPPORTED = new Set(["vp8", "av01.0.05M.08"]);
  const cached = await probeDecoderSupport();
  assert.deepEqual(cached, ["H264"]);
  reset();
  console.log("decoder.test.mjs ok (probe result is memoised across calls)");
}

// --- WEB-12: decode-queue gating — non-keyframes are dropped once the queue
// is backed up; the next keyframe always decodes and clears the flag ---
{
  SUPPORTED = new Set(["avc1.42E01E"]);
  resetDecoderProbeCache();
  const dec = new StreamDecoder(() => {}, "H264");
  assert.equal(await dec.ensure(640, 480), true);

  const packet = (keyframe) => ({
    keyframe,
    timestampUs: 1,
    width: 640,
    height: 480,
    payload: new Uint8Array(4),
  });

  // A freshly configured decoder must not receive a mid-GOP delta frame.
  dec.decoder.decodeQueueSize = 0;
  assert.equal(await dec.decode(packet(false)), false, "initial delta waits for a keyframe");
  assert.equal(await dec.decode(packet(true)), true, "initial keyframe decodes");

  // Healthy queue: delta frames decode normally after that keyframe.
  assert.equal(await dec.decode(packet(false)), true, "delta decodes when queue is shallow");
  assert.equal(dec.needsKeyframe, false);

  // Backed-up queue: delta is skipped and the decoder marks needsKeyframe.
  dec.decoder.decodeQueueSize = 5;
  assert.equal(await dec.decode(packet(false)), false, "delta skipped when queue > 4");
  assert.equal(dec.needsKeyframe, true, "needsKeyframe marked after the skip");

  // Even with the queue drained, deltas stay skipped until a keyframe.
  dec.decoder.decodeQueueSize = 0;
  assert.equal(await dec.decode(packet(false)), false, "delta still skipped while waiting for keyframe");

  // A keyframe always decodes (even with a deep queue) and clears the flag.
  dec.decoder.decodeQueueSize = 9;
  assert.equal(await dec.decode(packet(true)), true, "keyframe always decodes");
  assert.equal(dec.needsKeyframe, false, "keyframe clears needsKeyframe");

  // ...and deltas flow again once the queue recovered.
  dec.decoder.decodeQueueSize = 0;
  assert.equal(await dec.decode(packet(false)), true);

  // close() resets the flag for the next stream.
  dec.needsKeyframe = true;
  dec.close();
  assert.equal(dec.needsKeyframe, false, "close resets needsKeyframe");
  console.log("decoder.test.mjs ok (decode-queue gating)");
}

// --- synchronous WebCodecs decode exceptions retire the decoder and require a keyframe ---
{
  SUPPORTED = new Set(["avc1.42E01E"]);
  resetDecoderProbeCache();
  const dec = new StreamDecoder(() => {}, "H264");
  assert.equal(await dec.ensure(640, 480), true);
  const packet = {
    keyframe: true,
    timestampUs: 1,
    width: 640,
    height: 480,
    payload: new Uint8Array(4),
  };
  dec.decoder.throwOnDecode = true;
  assert.equal(await dec.decode(packet), false);
  assert.equal(dec.needsKeyframe, true);
  assert.equal(dec.decoder, null);
  reset(dec);
  console.log("decoder.test.mjs ok (synchronous decode exception recovery)");
}
