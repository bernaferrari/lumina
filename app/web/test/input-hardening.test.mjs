import assert from "node:assert/strict";
import test from "node:test";
import { createViewerInput } from "../src/viewer-input.js";

function surface() {
  const handlers = new Map();
  return {
    addEventListener(name, callback) {
      if (!handlers.has(name)) handlers.set(name, []);
      handlers.get(name).push(callback);
    },
    emit(name, event = {}) {
      for (const callback of handlers.get(name) || []) callback(event);
    },
  };
}

function inputFixture({ frameWidth = 100, frameHeight = 100, rectWidth = 100, rectHeight = 100 } = {}) {
  const sent = [];
  const cursors = [];
  const state = { watchOnly: false, connected: true };
  const canvas = surface();
  canvas.getBoundingClientRect = () => ({ left: 0, top: 0, width: rectWidth, height: rectHeight });
  canvas.focus = () => {};
  const inputMode = surface();
  inputMode.value = "direct";
  const stream = {
    frameWidth,
    frameHeight,
    zoom: 1,
    resizeToDisplay() {},
    mapEvent: (x, y) => ({ x, y }),
    zoomAt() {},
    resetViewport() {},
  };
  const sendInput = (payload) => {
    sent.push(JSON.parse(payload));
    return true;
  };
  const input = createViewerInput({
    els: { canvas, canvasWrap: surface(), inputMode, btnDrag: surface(), btnFit: surface() },
    state,
    stream,
    sessionControl: {
      captureTransport: () => ({ isCurrent: () => true, sendInput }),
      sendInput,
    },
    sessionCollab: { collabEnabled: true, reportNormalizedCursor: (...args) => cursors.push(args) },
    win: surface(),
    doc: surface(),
  });
  input.bind();
  return { canvas, inputMode, sent, state, cursors };
}

function trackpadDrag(canvas, inputMode) {
  inputMode.value = "trackpad";
  inputMode.emit("change");
  canvas.emit("pointerdown", {
    pointerId: 1,
    pointerType: "touch",
    clientX: 10,
    clientY: 10,
    preventDefault() {},
  });
  canvas.emit("pointermove", { pointerId: 1, pointerType: "touch", clientX: 30, clientY: 30 });
}

test("trackpad movement with a zero canvas rectangle never sends NaN coordinates", () => {
  const fixture = inputFixture({ rectWidth: 0, rectHeight: 0 });
  trackpadDrag(fixture.canvas, fixture.inputMode);
  assert.deepEqual(fixture.sent, []);
});

test("trackpad movement with a zero frame size never sends NaN coordinates", () => {
  for (const dimensions of [{ frameWidth: 0, frameHeight: 100 }, { frameWidth: 100, frameHeight: 0 }]) {
    const fixture = inputFixture(dimensions);
    trackpadDrag(fixture.canvas, fixture.inputMode);
    assert.deepEqual(fixture.sent, []);
  }
});

test("a throwing setPointerCapture does not abort pointerdown input", () => {
  const fixture = inputFixture();
  fixture.canvas.setPointerCapture = () => { throw new Error("synthetic pointer"); };
  fixture.canvas.emit("pointerdown", {
    pointerId: 7,
    pointerType: "mouse",
    button: 0,
    clientX: 25,
    clientY: 30,
    preventDefault() {},
  });
  assert.deepEqual(fixture.sent.map((event) => event.type), ["mouse_move", "mouse_button"]);
  assert.equal(fixture.sent[1].pressed, true);
});

test("wheel input is ignored while disconnected", () => {
  const fixture = inputFixture();
  fixture.state.connected = false;
  fixture.canvas.emit("wheel", { deltaX: 4, deltaY: 8, preventDefault() {} });
  assert.deepEqual(fixture.sent, []);
});

test("trackpad shares the remote cursor position and hides it when touch ends or leaves", () => {
  const { canvas, inputMode, cursors } = inputFixture();
  trackpadDrag(canvas, inputMode);
  assert.deepEqual(cursors.at(-1), [0.7, 0.7, true]);
  canvas.emit("pointerup", { pointerId: 1, pointerType: "touch" });
  assert.deepEqual(cursors.at(-1), [0, 0, false]);
  cursors.length = 0;
  canvas.emit("pointerleave");
  assert.deepEqual(cursors, [[0, 0, false]]);
});
