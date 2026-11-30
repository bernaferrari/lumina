// Integration test for the web viewer packet pipeline.
//
// Exercises the real viewer-facing functions end to end: a Lumina video
// packet is built, parsed by the production `parseVideoPacket`, fed through the
// production `StreamDecoder` (under a mocked WebCodecs `VideoDecoder`), and the
// codec fallback chain is verified. `buildVideoPacket` lives in host.js and is
// not exported, so:
//   * test 1 calls the real exported `verifyPacketFormat()` to prove the REAL
//     builder round-trips through the REAL parser (the format anchor);
//   * the remaining tests use a local `buildPacket` helper that mirrors the
//     documented LMN1 layout to drive `parseVideoPacket` and the decoder with
//     controlled inputs (corruption, field coverage, encrypted frames).

import { test } from "node:test";
import assert from "node:assert/strict";

// --- WebCodecs mocks (Node ships neither VideoDecoder nor EncodedVideoChunk) ---
// `SUPPORTED` holds the codec strings the mocked "browser" reports as
// decodable; tests reassign it to model different platforms and
// `isConfigSupported` reads it live.
let SUPPORTED = new Set();

class MockVideoDecoder {
  constructor(init) {
    this.init = init;
    this.configured = null;
    this.decoded = [];
    this.closed = false;
    this.state = "unconfigured";
  }
  configure(config) {
    this.configured = config;
    this.state = "configured";
  }
  decode(chunk) {
    this.decoded.push(chunk);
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

// host.js probes VideoEncoder support at runtime, so stub it for import safety.
globalThis.VideoEncoder = class {
  static isConfigSupported(config) {
    return Promise.resolve({ supported: config?.codec?.startsWith("avc1") ?? false });
  }
};

// StreamDecoder.decode constructs EncodedVideoChunk instances; capture them so we
// can assert the decode path forwarded the right chunk metadata.
class MockEncodedVideoChunk {
  constructor(init) {
    this.type = init.type;
    this.timestamp = init.timestamp;
    this.data = init.data;
  }
}
globalThis.EncodedVideoChunk = MockEncodedVideoChunk;

import { parseVideoPacket, VIDEO_CODEC_STRINGS } from "../src/protocol.js";
import { StreamDecoder, probeDecoderSupport, resetDecoderProbeCache } from "../src/decoder.js";
import { verifyPacketFormat } from "../src/host.js";

// Drop the memoised probe so each fallback scenario re-probes against the
// freshly swapped SUPPORTED set, then clear SUPPORTED.
function resetBrowserEnv(dec) {
  if (dec) dec.close();
  SUPPORTED = new Set();
  resetDecoderProbeCache();
}

/// Build an LMN1 packet from options, mirroring host.js `buildVideoPacket`:
///   [0..4) magic "LMN1" | [4] flags | [5..13) ts u64 LE | [13..17) width |
///   [17..21) height | [21..25) payload_len | [25..] payload
/// flags bit0 = keyframe, bit1 = encrypted.
function buildPacket({
  width = 320,
  height = 180,
  timestampUs = 0,
  keyframe = true,
  encrypted = false,
  payload = new Uint8Array(0),
} = {}) {
  const body = payload instanceof Uint8Array ? payload : new Uint8Array(payload);
  const headerLen = 25;
  const packet = new Uint8Array(headerLen + body.byteLength);
  const view = new DataView(packet.buffer);
  packet[0] = 0x4c; // L
  packet[1] = 0x4d; // M
  packet[2] = 0x4e; // N
  packet[3] = 0x31; // 1
  let flags = keyframe ? 0x01 : 0x00;
  if (encrypted) flags |= 0x02;
  view.setUint8(4, flags);
  view.setBigInt64(5, BigInt(timestampUs), true);
  view.setUint32(13, width, true);
  view.setUint32(17, height, true);
  view.setUint32(21, body.byteLength, true);
  packet.set(body, headerLen);
  return packet.buffer;
}

test("real host buildVideoPacket round-trips through viewer parseVideoPacket", () => {
  // verifyPacketFormat builds with the production host.js buildVideoPacket and
  // parses with the production parseVideoPacket — the format anchor that proves
  // buildPacket below matches the real wire layout.
  assert.ok(
    verifyPacketFormat(),
    "the real host buildVideoPacket must produce a parseVideoPacket-valid packet",
  );
});

test("a valid LMN1 packet parses correctly with all fields", () => {
  const payload = new Uint8Array([0xde, 0xad, 0xbe, 0xef, 0x01, 0x02, 0x03]);
  const ts = 1_700_000_000_123; // large u64 that fits in Number safely
  const buf = buildPacket({
    width: 1920,
    height: 1080,
    timestampUs: ts,
    keyframe: true,
    encrypted: true,
    payload,
  });

  const pkt = parseVideoPacket(buf);
  assert.ok(pkt, "packet must parse");
  assert.equal(pkt.keyframe, true, "keyframe flag");
  assert.equal(pkt.encrypted, true, "encrypted flag");
  assert.equal(pkt.timestampUs, ts, "timestamp");
  assert.equal(pkt.width, 1920, "width");
  assert.equal(pkt.height, 1080, "height");
  assert.deepEqual(
    new Uint8Array(pkt.payload),
    payload,
    "payload bytes must survive the trip",
  );

  // Flag variants: delta frame (keyframe false) and plaintext (encrypted false).
  const delta = parseVideoPacket(
    buildPacket({ keyframe: false, encrypted: false, payload: new Uint8Array([9]) }),
  );
  assert.equal(delta.keyframe, false);
  assert.equal(delta.encrypted, false);

  // Boundary: a header-only packet (payload_len 0) parses with an empty payload.
  const empty = parseVideoPacket(buildPacket({ payload: new Uint8Array(0) }));
  assert.ok(empty, "zero-payload packet must parse");
  assert.equal(empty.payload.byteLength, 0);
});

test("corrupted packets are rejected gracefully (null, never throw)", () => {
  // Truncated under the 25-byte header.
  assert.equal(parseVideoPacket(new ArrayBuffer(10)), null, "sub-header buffer");

  // Completely empty buffer.
  assert.equal(parseVideoPacket(new ArrayBuffer(0)), null, "empty buffer");

  // Valid header length but wrong magic.
  const badMagic = buildPacket({ payload: new Uint8Array([1, 2]) });
  const view = new DataView(badMagic);
  view.setUint8(0, 0x58); // 'X' instead of 'L'
  assert.equal(parseVideoPacket(badMagic), null, "wrong magic must be rejected");

  // payload_len claims more bytes than the buffer holds.
  const shortBody = buildPacket({ payload: new Uint8Array([1, 2, 3]) });
  const overflow = new DataView(shortBody);
  overflow.setUint32(21, 9999, true); // lie about the payload length
  assert.equal(parseVideoPacket(shortBody), null, "overlong payload_len must be rejected");

  // A header that fits but is followed by FEWER than payload_len bytes (truncated
  // mid-payload) is still rejected, not partially parsed.
  const full = buildPacket({ payload: new Uint8Array([4, 5, 6, 7, 8]) });
  const truncated = full.slice(0, 27); // header (25) + only 2 of 5 payload bytes
  assert.equal(parseVideoPacket(truncated), null, "truncated payload must be rejected");
});

test("full pipeline: buildVideoPacket -> parseVideoPacket -> decode attempt", async () => {
  // Model a browser that HW-decodes H.264 (the universal baseline).
  SUPPORTED = new Set(["avc1.42E01E"]);

  const payload = new Uint8Array([0x00, 0x00, 0x00, 0x01, 0x65]); // AV1/AVC-ish keyframe stub
  const ts = 42_000;
  const buf = buildPacket({ width: 1280, height: 720, timestampUs: ts, keyframe: true, payload });

  // buildVideoPacket -> parseVideoPacket
  const pkt = parseVideoPacket(buf);
  assert.ok(pkt, "pipeline starts with a parseable packet");

  // parseVideoPacket -> decode attempt
  const dec = new StreamDecoder(() => {}, "H264");
  try {
    const ok = await dec.decode(pkt);
    assert.equal(ok, true, "decode must accept a valid plaintext keyframe");
    assert.equal(dec.configured, true, "decoder must be configured");
    assert.equal(dec.activeCodec, "H264", "H264 must be the negotiated codec");
    assert.equal(dec.decoder.decoded.length, 1, "exactly one chunk must be decoded");
    const chunk = dec.decoder.decoded[0];
    assert.equal(chunk.type, "key", "chunk type must mirror the keyframe flag");
    assert.equal(chunk.timestamp, ts, "chunk timestamp must mirror packet timestamp");
    assert.equal(chunk.data.byteLength, payload.byteLength, "chunk data length");
  } finally {
    dec.close();
  }

  // An encrypted packet is refused by the decode path (it must be decrypted
  // before decode; the viewer never hands ciphertext to the codec).
  const encPkt = parseVideoPacket(buildPacket({ encrypted: true, payload }));
  const dec2 = new StreamDecoder(() => {}, "H264");
  try {
    const ok = await dec2.decode(encPkt);
    assert.equal(ok, false, "encrypted packets must not be decoded");
  } finally {
    dec2.close();
  }
});

test("reported host codec configures exactly its supported decoder", async () => {
  // Priority order is H265 > H264 > AV1 > VP9 > VP8 (mirrors Rust negotiation).

  // Only the lowest tier is available: VP8 is chosen, nothing higher.
  {
    SUPPORTED = new Set(["vp8"]);
    const dec = new StreamDecoder(() => {}, "VP8");
    assert.equal(await dec.ensure(640, 480), true);
    assert.equal(dec.activeCodec, "VP8");
    assert.deepEqual(await probeDecoderSupport(), ["VP8"]);
    resetBrowserEnv(dec);
  }

  // The host reports H264 while VP9 and VP8 are also available.
  {
    SUPPORTED = new Set(["avc1.42E01E", "vp09.00.10.08", "vp8"]);
    const dec = new StreamDecoder(() => {}, "H264");
    assert.equal(await dec.ensure(1920, 1080), true);
    assert.equal(dec.activeCodec, "H264");
    assert.deepEqual(await probeDecoderSupport(), ["H264", "VP9", "VP8"]);
    resetBrowserEnv(dec);
  }

  // The host reports HEVC and the browser supports it.
  {
    SUPPORTED = new Set(["hvc1.1.6.L93.B0", "avc1.42E01E"]);
    const dec = new StreamDecoder(() => {}, "H265");
    assert.equal(await dec.ensure(1920, 1080), true);
    assert.equal(dec.activeCodec, "H265");
    assert.deepEqual(await probeDecoderSupport(), ["H265", "H264"]);
    resetBrowserEnv(dec);
  }

  // H265 also configures via the alternate `hev1.*` FourCC form.
  {
    SUPPORTED = new Set(["hev1.1.6.L93.B0", "avc1.640028"]);
    const dec = new StreamDecoder(() => {}, "H265");
    assert.equal(await dec.ensure(1280, 720), true);
    assert.equal(dec.activeCodec, "H265");
    resetBrowserEnv(dec);
  }

  // Nothing supported: ensure() fails and the probe is empty.
  {
    SUPPORTED = new Set();
    const dec = new StreamDecoder(() => {}, "AV1");
    assert.equal(await dec.ensure(320, 240), false);
    assert.equal(dec.configured, false);
    assert.deepEqual(await probeDecoderSupport(), []);
    resetBrowserEnv(dec);
  }
});

test("the codec candidate order itself is fixed", () => {
  // The fallback *order* is a protocol-level contract (it must match the Rust
  // negotiation rank), so pin it independently of any browser support set.
  assert.deepEqual(
    Object.keys(VIDEO_CODEC_STRINGS),
    ["H265", "H264", "AV1", "VP9", "VP8"],
  );
  assert.ok(VIDEO_CODEC_STRINGS.H265.includes("hvc1.1.6.L93.B0"));
  assert.ok(VIDEO_CODEC_STRINGS.H264.includes("avc1.42E01E"));
});
