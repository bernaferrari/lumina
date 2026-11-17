import assert from "node:assert/strict";
import { MSG_SELECT_DISPLAY } from "../src/control.js";
import { encodeControlInput, encodeControlSelectDisplay } from "../src/protocol.js";

const buffer = encodeControlInput(JSON.stringify({ type: "mouse_move", x: 10, y: 20 }));
const view = new DataView(buffer);
const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
assert.equal(magic, "LMNC");
assert.equal(view.getUint8(4), 13);
const len = view.getUint32(5, true);
const json = new TextDecoder().decode(buffer.slice(9, 9 + len));
assert.deepEqual(JSON.parse(json), { type: "mouse_move", x: 10, y: 20 });

const displayBuffer = encodeControlSelectDisplay(2);
const displayView = new DataView(displayBuffer);
assert.equal(displayView.getUint8(4), MSG_SELECT_DISPLAY);
const displayLen = displayView.getUint32(5, true);
const displayJson = JSON.parse(new TextDecoder().decode(displayBuffer.slice(9, 9 + displayLen)));
assert.deepEqual(displayJson, { index: 2, frame_proof: true });

console.log("protocol.test.mjs ok");