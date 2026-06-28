import { test } from "node:test";
import assert from "node:assert";

// Mock browser APIs before importing host.js
globalThis.VideoEncoder = class {
  static isConfigSupported(config) {
    // Simulate H264 support only
    if (config.codec?.startsWith("avc1")) return Promise.resolve({ supported: true });
    return Promise.resolve({ supported: false });
  }
};

globalThis.VideoDecoder = class {};

import { verifyPacketFormat } from "../src/host.js";

test("host video packet format matches viewer parseVideoPacket", () => {
  assert.ok(verifyPacketFormat(), "Packet round-trip through parseVideoPacket failed");
});
