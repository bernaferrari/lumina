import assert from "node:assert/strict";
import { encodeControlInput } from "../src/protocol.js";

const buffer = encodeControlInput(JSON.stringify({ type: "mouse_move", x: 10, y: 20 }));
const view = new DataView(buffer);
const magic = String.fromCharCode(view.getUint8(0), view.getUint8(1), view.getUint8(2), view.getUint8(3));
assert.equal(magic, "LMNC");
assert.equal(view.getUint8(4), 13);
const len = view.getUint32(5, true);
const json = new TextDecoder().decode(buffer.slice(9, 9 + len));
assert.deepEqual(JSON.parse(json), { type: "mouse_move", x: 10, y: 20 });

console.log("protocol.test.mjs ok");