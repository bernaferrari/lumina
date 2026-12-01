import test from "node:test";
import assert from "node:assert/strict";
import { createHostPanel } from "../src/host-panel.js";
import { createTextDraft } from "../src/text-draft.js";
import { createRemoteClipboard } from "../src/remote-clipboard.js";
import { createTouchInput } from "../src/touch-input.js";
import { hostKeyCode } from "../src/keyboard.js";
import { mouseMove } from "../src/protocol.js";
import { StreamCanvas } from "../src/canvas.js";
import { handleGlobalKeydown } from "../src/viewer-shortcuts.js";

test("focused desktop owns question marks, save-as, paste and F11; explicit escape releases ownership", () => {
  const actions = [];
  const deps = {
    els: { helpDialog: {}, btnDisconnect: { focus: () => actions.push("focus") } },
    anyDialogOpen: () => false, isTypingTarget: () => false, hasCanvasFocus: () => true,
    state: { connected: true }, releaseHeldInput: () => actions.push("release"),
    openHelp: () => actions.push("help"), closeHelp: () => actions.push("closeHelp"),
    screenshotCanvas: () => actions.push("screenshot"),
    pasteLocalClipboard: () => actions.push("paste"), toggleFullscreen: () => actions.push("fullscreen"),
    disconnect: () => actions.push("disconnect"),
  };
  for (const event of [{ key: "?", code: "Slash", shiftKey: true }, { key: "S", code: "KeyS", ctrlKey: true, shiftKey: true },
    { key: "v", code: "KeyV", ctrlKey: true }, { key: "F11", code: "F11" }]) {
    handleGlobalKeydown({ ...event, preventDefault: () => actions.push("prevent") }, deps);
  }
  assert.deepEqual(actions, []);
  handleGlobalKeydown({ key: "Escape", ctrlKey: true, altKey: true, preventDefault: () => actions.push("prevent") }, deps);
  assert.deepEqual(actions, ["prevent", "release", "focus"]);
});

test("Escape preserves a one-time screen share from the header and canvas", () => {
  for (const focused of [true, false]) {
    handleGlobalKeydown({ key: "Escape", preventDefault: assert.fail }, {
      els: {}, state: { connected: true, watchOnly: true, connectMode: "wormhole" },
      anyDialogOpen: () => false, isTypingTarget: () => false, hasCanvasFocus: () => focused,
      disconnect: () => assert.fail("leaving a one-time session requires an explicit action"),
    });
  }
});

test("failed send preserves draft ownership; reopening cannot send it to a replacement computer", () => {
  let generation = 1, accepted = false;
  const sent = [];
  const draft = createTextDraft({ captureTransport() {
    const own = generation;
    return { isCurrent: () => generation === own, sendInput: text => { if (accepted) sent.push([own, text]); return accepted; } };
  }, canSend: () => true, encode: text => text });
  draft.open("");
  assert.equal(draft.send("draft").sent, false);
  generation++;
  draft.open("draft");
  accepted = true;
  assert.equal(draft.send("draft").sent, false);
  assert.deepEqual(sent, []);
  draft.open("");
  assert.equal(draft.send("new draft").sent, true);
  assert.deepEqual(sent, [[2, "new draft"]]);
});

test("clipboard denied automatic write retains content for explicit copy; stale completion cannot restore cleared content", async () => {
  let allowed = false, resolve;
  const changes = [], writes = [];
  const clipboard = createRemoteClipboard({ write: async value => {
    if (!allowed) throw new Error("permission");
    writes.push(value); if (resolve === null) await new Promise(done => { resolve = done; });
  }, changed: (value, message) => changes.push([value, message]) });
  const value = { text: "received text" };
  assert.equal(await clipboard.receive(value), false);
  assert.equal(changes.at(-1)[0], value);
  assert.match(changes.at(-1)[1], /Copy to this device/);
  allowed = true;
  assert.equal(await clipboard.copy(), true);
  assert.deepEqual(writes, [value]);
  resolve = null;
  const pending = clipboard.copy();
  clipboard.clear(); resolve(); await pending;
  assert.deepEqual(changes.at(-1), [null, ""]);
});

function touchFixture({ viewOnly = () => false } = {}) {
  let clock = 0, timer;
  const events = [];
  const touch = createTouchInput({ now: () => clock, viewOnly,
    schedule: fn => { timer = fn; return 1; }, unschedule: () => { timer = null; },
    moveTo: (...args) => events.push(["to", ...args]), moveBy: (...args) => events.push(["by", ...args]),
    press: button => events.push(["press", button]), release: () => events.push(["release"]),
    scroll: (...args) => events.push(["scroll", ...args]), zoom: (...args) => events.push(["zoom", ...args]),
  });
  return { touch, events, hold() { clock += 500; timer?.(); } };
}

test("direct touch waits for intent: tap clicks, drag holds then releases, long press right-clicks", () => {
  const f = touchFixture();
  f.touch.down(1, 10, 20); assert.deepEqual(f.events, []);
  f.touch.up(1); assert.deepEqual(f.events, [["to", 10, 20], ["press", 0], ["release"]]);
  f.events.length = 0;
  f.touch.down(1, 10, 20); f.touch.move(1, 30, 20); f.touch.up(1);
  assert.deepEqual(f.events, [["to", 10, 20], ["press", 0], ["to", 30, 20], ["release"]]);
  f.events.length = 0;
  f.touch.down(1, 10, 20); f.hold(); f.touch.up(1);
  assert.deepEqual(f.events, [["to", 10, 20], ["press", 1], ["release"]]);
});

test("trackpad movement sends no button until explicitly dragging; cancel releases a held drag", () => {
  const f = touchFixture(); f.touch.setMode("trackpad");
  f.touch.down(1, 10, 20); f.touch.move(1, 30, 20); f.touch.up(1);
  assert.deepEqual(f.events, [["by", 20, 0]]);
  f.events.length = 0; f.touch.setDrag(true);
  f.touch.down(1, 10, 20); f.touch.move(1, 30, 20); f.touch.cancel(); f.touch.up(1);
  assert.deepEqual(f.events, [["press", 0], ["by", 20, 0], ["release"]]);
});

test("two-finger scrolling and pinch do not click or drag the host", () => {
  const f = touchFixture();
  f.touch.down(1, 10, 10); f.touch.down(2, 30, 10);
  f.touch.move(1, 10, 24); f.touch.move(2, 30, 24); f.touch.up(1); f.touch.up(2);
  assert.ok(f.events.some(e => e[0] === "scroll"));
  assert.ok(f.events.every(e => e[0] !== "press"));
  f.events.length = 0;
  f.touch.down(1, 10, 10); f.touch.down(2, 30, 10);
  f.touch.move(2, 60, 10); f.touch.up(1); f.touch.up(2);
  assert.ok(f.events.some(e => e[0] === "zoom"));
  assert.ok(f.events.every(e => e[0] !== "press"));
});

test("parallel horizontal finger movement scrolls instead of pinching", () => {
  const f = touchFixture();
  f.touch.down(1, 10, 10);
  f.touch.down(2, 60, 10);
  f.touch.move(1, 20, 10);
  f.touch.move(2, 70, 10);
  f.touch.up(1);
  f.touch.up(2);
  assert.deepEqual(f.events, [["scroll", -10, 0]]);
});

test("watching allows local pan and pinch without sending mouse input", () => {
  const f = touchFixture({ viewOnly: () => true });
  f.touch.setDrag(true);
  f.touch.down(1, 10, 10); f.hold(); f.touch.move(1, 20, 15);
  f.touch.down(2, 40, 15); f.touch.move(2, 60, 15);
  f.touch.up(2); f.touch.up(1);
  assert.deepEqual(f.events, [["zoom", 20, 15, 1, 10, 5], ["zoom", 40, 15, 2, 10, 0]]);
});

test("a finger left on a shared screen can pan immediately after a pinch", () => {
  const { touch, events } = touchFixture({ viewOnly: () => true });
  touch.down(1, 40, 50); touch.down(2, 80, 50);
  touch.move(2, 120, 50); touch.up(2);
  touch.cancelPointer(2);
  touch.move(1, 52, 45);
  assert.deepEqual(events.at(-1), ["zoom", 52, 45, 1, 12, -5]);
  touch.cancelPointer(1);
  const count = events.length;
  touch.move(1, 60, 40);
  assert.equal(events.length, count);
  assert.ok(events.every(([action]) => action === "zoom"));
});

test("numpad digits, operators, Enter and Insert all have host codes", () => {
  for (let digit = 0; digit <= 9; digit++) assert.equal(hostKeyCode({ code: `Numpad${digit}` }), 96 + digit);
  for (const [code, expected] of Object.entries({ NumpadEnter: 13, NumpadAdd: 107, NumpadSubtract: 109, NumpadMultiply: 106, NumpadDivide: 111, NumpadDecimal: 110, Insert: 45 })) {
    assert.equal(hostKeyCode({ code }), expected);
  }
});

test("zoomed viewport drawing and input use the same transform and Fit restores mapping", () => {
  const canvas = { width: 200, height: 200, getContext: () => ({}), getBoundingClientRect: () => ({ left: 0, top: 0, width: 200, height: 200 }) };
  const stream = new StreamCanvas(canvas); stream.frameWidth = stream.frameHeight = 100;
  stream.zoomAt(150, 100, 2);
  assert.deepEqual(stream.mapEvent(150, 100), { x: 75, y: 50 });
  assert.deepEqual(stream.mapEvent(50, 100), { x: 50, y: 50 });
  stream.resetViewport();
  assert.deepEqual(stream.mapEvent(50, 100), { x: 25, y: 50 });
});

test("a pinch before the first video frame cannot corrupt the next viewport", () => {
  const rect = { left: 0, top: 0, width: 200, height: 200 };
  const stream = new StreamCanvas({ getContext: () => ({}), getBoundingClientRect: () => rect });
  stream.zoomAt(100, 100, 2);
  assert.deepEqual([stream.zoom, stream.panX, stream.panY], [1, 0, 0]);
  stream.frameWidth = stream.frameHeight = 200;
  assert.deepEqual(stream.mapEvent(100, 100), { x: 100, y: 100 });
});

test("the same remote pixel stays between moving fingertips during a pinch", () => {
  const rect = { left: 12, top: 24, width: 200, height: 200 };
  const canvas = { getContext: () => ({}), getBoundingClientRect: () => rect };
  const stream = new StreamCanvas(canvas);
  stream.frameWidth = stream.frameHeight = 200;
  const original = stream.mapEvent(102, 134);
  stream.zoomAt(122, 144, 2, 20, 10);
  assert.deepEqual(stream.mapEvent(122, 144), original);
});

test("failed screen-share startup returns an actionable error on the visible connection form", async () => {
  const statuses = [];
  const previousMedia = navigator.mediaDevices;
  navigator.mediaDevices = { getDisplayMedia() {} };
  const els = { hostCard: { hidden: false }, connectCard: { hidden: true }, btnScreenShare: {} };
  const panel = createHostPanel({
    els,
    createHost: () => ({ async registerDevice() { throw new Error("Relay unavailable"); }, stop() {} }),
    relayBaseUrl: () => "https://example.invalid",
    setStatus: (text, tone) => statuses.push([text, tone]),
  });
  try {
    await panel.startScreenShare();
  } finally {
    navigator.mediaDevices = previousMedia;
  }
  assert.equal(els.connectCard.hidden, false);
  assert.match(statuses.at(-1)[0], /Relay unavailable/);
  assert.equal(statuses.at(-1)[1], "error");
});

test("pointer coordinates carry decoded frame dimensions for host display mapping", () => {
  assert.deepEqual(JSON.parse(mouseMove(300, 200, 1280, 720)), {
    type: "mouse_move", x: 300, y: 200, ref_width: 1280, ref_height: 720,
  });
});
