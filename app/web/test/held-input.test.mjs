import assert from "node:assert/strict";
import test from "node:test";
import { readFileSync } from "node:fs";
import vm from "node:vm";
import { createTouchInput } from "../src/touch-input.js";
import { createHeldInput } from "../src/held-input.js";
import { createSessionControl } from "../src/session-control.js";
import { parseControlEnvelope } from "../src/control.js";
import { keyEvent, mouseButton } from "../src/protocol.js";
import { hostKeyCode, shouldCaptureKey } from "../src/keyboard.js";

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
    const canvas = surface(), window = surface(), document = surface();
    const source = readFileSync(new URL("../src/app.js", import.meta.url), "utf8");
    const body = source.slice(source.indexOf("function bindInput()"), source.indexOf("\nfunction bindChrome()"));
    const context = { createTouchInput, createHeldInput, sessionControl: f.control, keyEvent, mouseButton, hostKeyCode, shouldCaptureKey,
      els: { canvas, canvasWrap: surface(), inputMode: surface(), btnDrag: surface(), btnFit: surface() }, window, document, state: f.state, sessionCollab: {},
      releaseHeldInput: null };
    vm.runInNewContext(`${body}\nbindInput();`, context);
    canvas.emit("keydown", { type: "keydown", code: "ControlLeft", preventDefault() {} });
    if (target === "hidden") { document.hidden = true; document.emit("visibilitychange"); }
    else (target === "canvas" ? canvas : window).emit("blur");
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
