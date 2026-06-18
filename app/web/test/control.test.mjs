import assert from "node:assert/strict";
import {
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

console.log("control.test.mjs ok");