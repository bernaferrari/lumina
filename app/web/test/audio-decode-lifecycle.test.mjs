import assert from "node:assert/strict";
import test from "node:test";
import { decodeControlMessage, MSG_AUDIO_FRAME, resetControlAudio } from "../src/control.js";
import { encodeControlMessage } from "../src/protocol.js";

const decoders = [];
let failNext = false;
globalThis.EncodedAudioChunk = class { constructor(init) { Object.assign(this, init); } };
globalThis.AudioDecoder = class {
  constructor(callbacks) { this.callbacks = callbacks; this.state = "unconfigured"; decoders.push(this); }
  configure() { this.state = "configured"; }
  decode() { if (failNext) { failNext = false; throw new Error("bad packet"); } }
  close() { this.state = "closed"; }
  output(value) {
    this.callbacks.output({ numberOfChannels: 1, numberOfFrames: 1,
      copyTo(plane) { plane[0] = value; }, close() {} });
  }
};
const packet = (sampleRate = 48_000, timestamp = 20_000) => encodeControlMessage(MSG_AUDIO_FRAME,
  new TextEncoder().encode(JSON.stringify({ sample_rate: sampleRate, channels: 1, timestamp_us: timestamp, samples: [1] })));
const warn = console.warn;
console.warn = () => {};
test.after(() => { resetControlAudio(); console.warn = warn; delete globalThis.AudioDecoder; delete globalThis.EncodedAudioChunk; });
test.afterEach(() => resetControlAudio());

test("a synchronous decode failure cannot steal the following packet's output", async () => {
  failNext = true;
  assert.equal(await decodeControlMessage(packet()), null);
  const next = decodeControlMessage(packet());
  decoders.at(-1).output(0.5);
  assert.deepEqual([...(await next).pcm], [16383]);
});

test("changing audio format settles frames queued on the retired decoder", async () => {
  const old = decodeControlMessage(packet());
  const prior = decoders.at(-1);
  const next = decodeControlMessage(packet(24_000));
  assert.equal(prior.state, "closed");
  assert.equal(await old, null);
  decoders.at(-1).output(0.25);
  assert.deepEqual([...(await next).pcm], [8191]);
});

test("session teardown cancels pending decoding before a new session starts", async () => {
  const old = decodeControlMessage(packet());
  resetControlAudio();
  assert.equal(await old, null);
  const next = decodeControlMessage(packet());
  decoders.at(-1).output(-1);
  assert.deepEqual([...(await next).pcm], [-32768]);
});

test("a decoder that produces no output is retired after a bounded wait", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const pending = decodeControlMessage(packet());
  const decoder = decoders.at(-1);
  t.mock.timers.tick(1000);
  assert.equal(await pending, null);
  assert.equal(decoder.state, "closed");
});
