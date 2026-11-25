import assert from "node:assert/strict";
import test from "node:test";
import { createHeldInput } from "../src/held-input.js";
import { createSessionControl } from "../src/session-control.js";
import { parseControlEnvelope } from "../src/control.js";
import { keyEvent, mouseButton } from "../src/protocol.js";
import { hostKeyCode } from "../src/keyboard.js";
import { createViewerInput } from "../src/viewer-input.js";

function fixture() {
  const sent = [];
  const endpoint = name => ({ sendControl(frame) {
    sent.push({ name, ...JSON.parse(new TextDecoder().decode(parseControlEnvelope(frame).payload)) });
    return true;
  } });
  const state = { connected: true, transport: "relay", webrtc: endpoint("A"), watchOnly: false };
  const control = createSessionControl({ getState: () => state });
  const held = createHeldInput({ captureTransport: control.captureTransport, keyEvent, mouseButton });
  return { sent, state, control, held, replace() { state.webrtc = endpoint("B"); } };
}

function surface() {
  const handlers = new Map();
  return { addEventListener(name, callback) { handlers.set(name, callback); },
    emit(name, event = {}) { handlers.get(name)?.(event); } };
}

test("production canvas and window blur release held keys", () => {
  for (const target of ["canvas", "window", "hidden"]) {
    const f = fixture();
    const canvas = surface(), win = surface(), doc = surface();
    const input = createViewerInput({
      els: { canvas, canvasWrap: surface(), inputMode: surface(), btnDrag: surface(), btnFit: surface() },
      state: f.state,
      stream: {},
      sessionControl: f.control,
      sessionCollab: {},
      win,
      doc,
    });
    input.bind();
    canvas.emit("keydown", { type: "keydown", code: "ControlLeft", preventDefault() {} });
    if (target === "hidden") { doc.hidden = true; doc.emit("visibilitychange"); }
    else (target === "canvas" ? canvas : win).emit("blur");
    assert.deepEqual(f.sent.map(({ type, pressed, code }) => ({ type, pressed, code })), [
      { type: "key", pressed: true, code: 17 }, { type: "key", pressed: false, code: 17 },
    ], target);
  }
});

test("releases remain allowed after enabling watch-only and never target a new computer", () => {
  const f = fixture();
  f.held.pressKey("ShiftLeft", 16);
  f.held.pressButton(1, 0);
  f.state.watchOnly = true;
  f.held.releaseAll();
  assert.deepEqual(f.sent.map(event => event.pressed), [true, true, false, false]);
  f.state.watchOnly = false;
  f.held.pressKey("ControlLeft", 17);
  f.replace();
  f.held.releaseAll();
  assert.ok(f.sent.every(event => event.name === "A"));
});

test("releasing one physical modifier keeps its other side held", () => {
  const f = fixture();
  f.held.pressKey("ShiftLeft", 16);
  f.held.pressKey("ShiftRight", 16);
  f.held.releaseKey("ShiftLeft");
  assert.equal(f.sent.filter(event => event.pressed === false).length, 0);
  f.held.releaseKey("ShiftRight");
  assert.equal(f.sent.filter(event => event.pressed === false).length, 1);
});

test("right Command/Super sends right Meta rather than the context-menu key", () => {
  const f = fixture();
  for (const code of ["MetaRight", "Space"]) f.held.pressKey(code, hostKeyCode({ code }));
  for (const code of ["Space", "MetaRight"]) f.held.releaseKey(code);
  assert.deepEqual(f.sent.map(({ code, pressed }) => [code, pressed]), [
    [92, true], [32, true], [32, false], [92, false],
  ]);
});
