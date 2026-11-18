// Real WebCrypto handshake and production record/video implementation. The
// Rust integration gate supplies frames through bounded JSON-line IPC.
import readline from "node:readline";
import assert from "node:assert/strict";
import { performNativeClientHandshake, performNativeServerHandshake } from "../../src/native-handshake.js";
import { ControlRecords, EncryptedRecordSender } from "../../src/control-records.js";
import { encodeControlMessage, parseVideoPacket, authenticatedVideoHeader } from "../../src/protocol.js";
import { decryptVideoPayload } from "../../src/crypto.js";
import { acknowledgeVideoSession, readVideoSessionRequest, acceptedVideoSession, DEFAULT_VIDEO_PROFILE, videoSessionRequest } from "../../src/session-intent.js";

const queue = [];
let waiter;
const input = readline.createInterface({ input: process.stdin });
input.on("line", line => {
  if (line.length > 128 * 1024) throw new Error("Oversized native fixture frame");
  const bytes = new Uint8Array(JSON.parse(line)).buffer;
  if (waiter) { const resolve = waiter; waiter = null; resolve(bytes); }
  else queue.push(bytes);
});
const control = {
  send(buffer) { process.stdout.write(JSON.stringify(Array.from(new Uint8Array(buffer))) + "\n"); return true; },
  waitForBinary(timeoutMs) {
    if (queue.length) return Promise.resolve(queue.shift());
    return new Promise(resolve => {
      const timer = setTimeout(() => { waiter = null; resolve(null); }, timeoutMs);
      waiter = bytes => { clearTimeout(timer); resolve(bytes); };
    });
  },
};
const credential = "owner-only-native-browser-interop-fixture";
const role = process.argv[2];
const keys = role === "viewer" ? await performNativeClientHandshake(control, credential) : await performNativeServerHandshake(control, credential);
assert.ok(keys, "native/browser endpoint proof must verify");
const records = new ControlRecords(keys.controlSendRaw, keys.controlRaw);
const profileLimits = { ...DEFAULT_VIDEO_PROFILE, bitrate_kbps: 4000 };
if (role === "viewer") {
  control.send(records.seal(videoSessionRequest(profileLimits, ["VP8"])));
  const negotiated = acceptedVideoSession(records.open(await control.waitForBinary(3000)), profileLimits, ["VP8"]);
  assert.equal(negotiated.codec, "VP8");
  assert.deepEqual(negotiated.profile, profileLimits);
} else {
  const { profile } = readVideoSessionRequest(records.open(await control.waitForBinary(3000)), DEFAULT_VIDEO_PROFILE);
  assert.deepEqual(profile, profileLimits);
  control.send(records.seal(acknowledgeVideoSession(profile, "VP8")));
}
control.send(records.seal(encodeControlMessage(1, new TextEncoder().encode("browser-owned-control"))));
const message = records.open(await control.waitForBinary(3000));
assert.equal(new TextDecoder().decode(new Uint8Array(message, 9)), "native-owned-control");
if (role === "viewer") {
  const packet = parseVideoPacket(await control.waitForBinary(3000));
  assert.equal(packet.width, 1920);
  assert.equal(packet.height, 1080);
  await assert.rejects(decryptVideoPayload(keys.videoKey, packet.payload, { ...packet, width: 1921 }));
  assert.deepEqual(await decryptVideoPayload(keys.videoKey, packet.payload, packet), new Uint8Array([7, 8, 9]));
  await assert.rejects(decryptVideoPayload(keys.videoKey, packet.payload, packet), /replay/i);
} else {
  const pixels = new Uint8Array([7, 8, 9]);
  const metadata = { width: 1920, height: 1080, timestampUs: 47, keyframe: true, encrypted: true };
  const header = authenticatedVideoHeader(metadata, pixels.length + 28);
  const payload = new Uint8Array(new EncryptedRecordSender(keys.videoRaw).seal(pixels, header));
  const packet = new Uint8Array(header.length + payload.length);
  packet.set(header); packet.set(payload, header.length);
  control.send(packet.buffer);
}
records.clear();
input.close();
