import assert from "node:assert/strict";
import { StreamCanvas } from "../src/canvas.js";

// --- minimal browser mocks (no DOM in Node) ---
globalThis.window = { devicePixelRatio: 1 };
globalThis.requestAnimationFrame = () => 1;
globalThis.cancelAnimationFrame = () => {};

const closedOrder = [];
function makeFrame(w = 100, h = 100) {
  const f = {
    displayWidth: w,
    displayHeight: h,
    closed: false,
    close() {
      this.closed = true;
      closedOrder.push(this);
    },
  };
  return f;
}

function makeCanvas() {
  return {
    width: 0,
    height: 0,
    getBoundingClientRect() {
      return { left: 0, top: 0, width: 200, height: 200 };
    },
    getContext() {
      // redraw() assigns fillStyle/imageSmoothing* and calls fillRect/drawImage;
      // plain no-ops suffice — property writes just land on the object.
      return { fillRect() {}, drawImage() {} };
    },
    // Provide rVFC so present() takes that branch. Critically, we do NOT invoke
    // the callback, so drawPendingFrame only runs when we call it explicitly.
    requestVideoFrameCallback() {
      return 7;
    },
    cancelVideoFrameCallback() {},
  };
}

// --- present() must close the previously-pending VideoFrame (the leak fix) ---
{
  const sc = new StreamCanvas(makeCanvas());
  const f1 = makeFrame();
  const f2 = makeFrame();
  sc.present(f1);
  sc.present(f2); // overwrites pending f1 before the rAF/rVFC callback fires
  assert.equal(f1.closed, true, "previous pendingFrame must be closed when replaced");
  assert.equal(f2.closed, false, "new pendingFrame must not be closed yet");
  sc.dispose();
  assert.equal(f2.closed, true, "dispose closes the still-held pendingFrame");
}

// --- dispose() closes the currently-displayed bitmap and resets state ---
{
  const sc = new StreamCanvas(makeCanvas());
  const f = makeFrame();
  sc.present(f);
  sc.drawPendingFrame(); // promote pending -> displayed bitmap
  assert.equal(f.closed, false, "displayed bitmap stays alive while shown");
  sc.dispose();
  assert.equal(f.closed, true, "dispose closes the displayed bitmap");
  assert.equal(sc.bitmap, null, "bitmap reference cleared");
  assert.equal(sc.pendingFrame, null, "pendingFrame reference cleared");
  assert.equal(sc.rafId, 0, "rafId reset");
}

// --- dispose() is idempotent and safe on a fresh instance ---
{
  const sc = new StreamCanvas(makeCanvas());
  sc.dispose();
  sc.dispose();
}

console.log("canvas.test.mjs ok");
