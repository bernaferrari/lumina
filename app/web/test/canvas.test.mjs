import assert from "node:assert/strict";
import { StreamCanvas } from "../src/canvas.js";
import { StreamDecoder } from "../src/decoder.js";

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

// A pending output is never attached to input before it is drawn.
{
  const sc = new StreamCanvas(makeCanvas());
  const first = Object.assign(makeFrame(), { timestamp: 100 });
  const second = Object.assign(makeFrame(), { timestamp: 200 });
  sc.present(first);
  assert.equal(sc.presentedFrameUs, null);
  sc.drawPendingFrame();
  sc.present(second);
  assert.equal(sc.presentedFrameUs, 100);
  sc.drawPendingFrame();
  assert.equal(sc.presentedFrameUs, 200);
  sc.dispose();
  assert.equal(sc.presentedFrameUs, null);
}


// --- a throwing close on the replaced bitmap cannot lose the new frame ---
{
  const sc = new StreamCanvas(makeCanvas());
  const first = makeFrame();
  first.close = () => { throw new Error("already closed"); };
  const second = makeFrame();
  sc.present(first);
  sc.drawPendingFrame();
  sc.present(second);
  sc.drawPendingFrame();
  assert.equal(sc.bitmap, second, "new bitmap replaces one whose close() throws");
  assert.equal(sc.frameWidth, second.displayWidth);
  sc.dispose();
}

// Session recovery is satisfied only by a successfully drawn frame.
{
  const canvas = makeCanvas();
  const rect = canvas.getBoundingClientRect();
  canvas.getBoundingClientRect = () => rect;
  const sc = new StreamCanvas(canvas);
  const drawn = [];
  sc.onPresented = first => drawn.push(first);
  rect.width = 0;
  sc.present(makeFrame());
  sc.drawPendingFrame();
  assert.deepEqual(drawn, []);
  rect.width = 200;
  sc.resizeToDisplay();
  sc.redraw();
  assert.deepEqual(drawn, [true], "a resized canvas presents the retained frame exactly once");
  sc.present(makeFrame());
  sc.drawPendingFrame();
  sc.dispose();
  sc.present(makeFrame());
  sc.drawPendingFrame();
  assert.deepEqual(drawn, [true, false, true]);
  sc.dispose();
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

// --- decoder output -> present(): the frame must reach the canvas NOT closed
// (StreamCanvas owns close-on-replace/dispose; the decoder must not close it) ---
{
  // Minimal WebCodecs mock: decode() emits a fresh frame on the output callback
  // one microtask later, mirroring the real decoder's async output.
  class MockVideoDecoder {
    constructor(init) {
      this.init = init;
      this.decodeQueueSize = 0;
      this.state = "unconfigured";
    }
    static async isConfigSupported() {
      return { supported: true };
    }
    configure() { this.state = "configured"; }
    decode(chunk) {
      queueMicrotask(() => this.init.output(chunk.frame));
    }
    close() { this.state = "closed"; }
  }
  globalThis.VideoDecoder = MockVideoDecoder;
  globalThis.EncodedVideoChunk = class {
    constructor(init) {
      this.type = init.type;
      this.frame = makeFrame();
    }
  };

  const sc = new StreamCanvas(makeCanvas());
  let presented = null;
  const dec = new StreamDecoder((frame) => {
    presented = frame;
    sc.present(frame);
  }, "H264");
  assert.equal(await dec.ensure(640, 480), true);
  assert.equal(
    await dec.decode({ keyframe: true, timestampUs: 1, width: 640, height: 480, payload: new Uint8Array(4) }),
    true,
  );
  await new Promise((resolve) => setTimeout(resolve, 0)); // let the mock decoder emit output
  assert.ok(presented, "decoder output reached present()");
  assert.equal(presented.closed, false, "frame must NOT be closed by the decoder output callback");
  sc.drawPendingFrame();
  assert.equal(presented.closed, false, "frame stays open while displayed — canvas owns the lifecycle");
  sc.dispose();
  assert.equal(presented.closed, true, "dispose closes the displayed frame");

  delete globalThis.VideoDecoder;
  delete globalThis.EncodedVideoChunk;
}

console.log("canvas.test.mjs ok");
