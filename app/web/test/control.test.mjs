import assert from "node:assert/strict";
import {
  MSG_AUDIO_FRAME,
  MSG_CLIPBOARD,
  MSG_DISPLAY_LIST,
  MSG_FILE_CHUNK,
  parseControlEnvelope,
  parseFileChunkPayload,
  decodeControlMessage,
} from "../src/control.js";
import { encodeControlMessage } from "../src/protocol.js";

const clipboardPayload = new TextEncoder().encode(JSON.stringify({ text: "hello" }));
const clipboardBuffer = encodeControlMessage(MSG_CLIPBOARD, clipboardPayload);
const clipboardEnvelope = parseControlEnvelope(clipboardBuffer);
assert.equal(clipboardEnvelope?.kind, MSG_CLIPBOARD);
const clipboardEvent = await decodeControlMessage(clipboardBuffer);
assert.deepEqual(clipboardEvent, { type: "clipboard", text: "hello" });

const displays = [
  { index: 0, width: 1920, height: 1080, name: "Built-in", primary: true },
];
const displayBuffer = encodeControlMessage(
  MSG_DISPLAY_LIST,
  new TextEncoder().encode(JSON.stringify(displays)),
);
const displayEvent = await decodeControlMessage(displayBuffer);
assert.equal(displayEvent?.type, "displays");
assert.equal(displayEvent.displays.length, 1);

const chunkInner = new Uint8Array(4 + 6 + 9 + 5);
const chunkView = new DataView(chunkInner.buffer);
chunkView.setUint32(0, 6, true);
chunkInner.set(new TextEncoder().encode("xfer_1"), 4);
chunkView.setBigUint64(10, 128n, true);
chunkInner[18] = 0;
chunkInner.set(new TextEncoder().encode("hello"), 19);
const chunkBuffer = encodeControlMessage(MSG_FILE_CHUNK, chunkInner);
const chunkEvent = await decodeControlMessage(chunkBuffer);
assert.equal(chunkEvent?.type, "file_chunk");
assert.equal(chunkEvent.transfer_id, "xfer_1");
assert.equal(chunkEvent.offset, 128);
assert.equal(chunkEvent.eof, false);
assert.equal(new TextDecoder().decode(chunkEvent.data), "hello");

const parsedChunk = parseFileChunkPayload(chunkInner);
assert.equal(parsedChunk?.transfer_id, "xfer_1");

// Opus audio decodes through WebCodecs (no third-party decoder import under
// `script-src 'self'`). Without WebCodecs the frame is dropped, not thrown.
const audioBuffer = encodeControlMessage(
  MSG_AUDIO_FRAME,
  new TextEncoder().encode(JSON.stringify({ sample_rate: 48000, channels: 2, timestamp_us: 20000, samples: [1, 2, 3] })),
);
const savedWarn = console.warn;
console.warn = () => {};
assert.equal(await decodeControlMessage(audioBuffer), null);
console.warn = savedWarn;

const configured = [];
const decodedChunks = [];
globalThis.EncodedAudioChunk = class { constructor(init) { Object.assign(this, init); } };
globalThis.AudioDecoder = class {
  constructor({ output }) { this.output = output; this.state = "unconfigured"; }
  configure(config) { configured.push(config); this.state = "configured"; }
  decode(chunk) {
    decodedChunks.push(chunk);
    const planes = [Float32Array.of(0.5, -1), Float32Array.of(0.25, 1)];
    queueMicrotask(() => this.output({
      numberOfChannels: 2,
      numberOfFrames: 2,
      copyTo(dest, { planeIndex, format }) {
        assert.equal(format, "f32-planar");
        dest.set(planes[planeIndex]);
      },
      close() {},
    }));
  }
  close() { this.state = "closed"; }
};
const audioEvent = await decodeControlMessage(audioBuffer);
assert.deepEqual(configured, [{ codec: "opus", sampleRate: 48000, numberOfChannels: 2 }]);
assert.deepEqual([...decodedChunks[0].data], [1, 2, 3]);
assert.equal(decodedChunks[0].timestamp, 20000);
assert.equal(audioEvent?.type, "audio_pcm");
assert.equal(audioEvent.timestamp_us, 20000);
assert.deepEqual([...audioEvent.pcm], [16383, 8191, -32768, 32767]);
await decodeControlMessage(audioBuffer);
assert.equal(configured.length, 1, "decoder is reused for the same format");
delete globalThis.AudioDecoder;
delete globalThis.EncodedAudioChunk;

console.log("control.test.mjs ok");