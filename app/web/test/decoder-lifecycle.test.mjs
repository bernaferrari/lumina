import assert from "node:assert/strict";
import test from "node:test";
import { StreamDecoder } from "../src/decoder.js";

function deferred() { let resolve; const promise = new Promise(done => { resolve = done; }); return { promise, resolve }; }
const probes = [], instances = [];
globalThis.VideoDecoder = class {
  static isConfigSupported(config) { const result = deferred(); probes.push({ ...result, config }); return result.promise; }
  constructor(callbacks) { this.callbacks = callbacks; this.decodeQueueSize = 0; this.state = "unconfigured"; instances.push(this); }
  configure(config) { this.config = config; this.state = "configured"; }
  decode() { this.decoded = (this.decoded ?? 0) + 1; }
  close() { this.closed = true; this.state = "closed"; }
};
globalThis.EncodedVideoChunk = class { constructor(init) { Object.assign(this, init); } };
test.after(() => { delete globalThis.VideoDecoder; delete globalThis.EncodedVideoChunk; });
const packet = { width: 1280, height: 720, keyframe: true, encrypted: false, timestampUs: 100, payload: new Uint8Array([1]).buffer };

test("a codec probe completing after teardown cannot resurrect a decoder", async () => {
  const decoder = new StreamDecoder(() => assert.fail("retired frame"), "H264");
  const count = instances.length;
  const pending = decoder.decode(packet);
  decoder.close();
  probes.at(-1).resolve({ supported: true });
  assert.equal(await pending, false);
  assert.equal(instances.length, count);
  assert.equal(decoder.decoder, null);
});

test("concurrent frames reuse one configuration and stale outputs are closed", async () => {
  let shown = 0, closed = 0;
  const decoder = new StreamDecoder(() => { shown += 1; }, "H264");
  const count = probes.length;
  const first = decoder.decode(packet), second = decoder.decode({ ...packet, timestampUs: 200 });
  assert.equal(probes.length, count + 1);
  probes.at(-1).resolve({ supported: true });
  assert.equal(await first, true);
  assert.equal(await second, true);
  const retired = instances.at(-1);
  assert.equal(retired.decoded, 2);
  retired.callbacks.output({ close() { closed += 1; } });
  assert.equal(shown, 1);
  decoder.close();
  retired.callbacks.output({ close() { closed += 1; } });
  assert.equal(shown, 1);
  assert.equal(closed, 1);
});

test("changing codecs retires a pending configuration for the old codec", async () => {
  const decoder = new StreamDecoder(() => {}, "H264");
  const old = decoder.decode(packet), oldProbe = probes.at(-1);
  decoder.setCodec("VP8");
  const next = decoder.decode(packet), nextProbe = probes.at(-1);
  oldProbe.resolve({ supported: true });
  assert.equal(await old, false);
  nextProbe.resolve({ supported: true });
  assert.equal(await next, true);
  assert.equal(decoder.activeCodec, "VP8");
  decoder.close();
});

test("decoder failure retires the instance and resumes on a fresh keyframe", async () => {
  const decoder = new StreamDecoder(() => {}, "H264");
  const initial = decoder.decode(packet);
  probes.at(-1).resolve({ supported: true });
  await initial;
  const failed = instances.at(-1);
  failed.callbacks.error(new Error("decoder resource failure"));
  assert.equal(failed.closed, true);
  assert.equal(await decoder.decode({ ...packet, keyframe: false }), false);
  const recovered = decoder.decode(packet);
  probes.at(-1).resolve({ supported: true });
  assert.equal(await recovered, true);
  assert.notEqual(instances.at(-1), failed);
  decoder.close();
});
