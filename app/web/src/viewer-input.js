/**
 * Pointer, touch, wheel, focus, and keyboard input forwarding for the web viewer.
 */

import { mouseMove, mouseButton, mouseScroll, keyEvent } from "./protocol.js";
import { hostKeyCode, shouldCaptureKey } from "./keyboard.js";
import { createHeldInput } from "./held-input.js";
import { createTouchInput } from "./touch-input.js";

/**
 * Translate DOM MouseEvent.button (0=left, 1=middle, 2=right) to Lumina host button index.
 * @param {number} eventButton
 * @returns {number}
 */
export function hostMouseButton(eventButton) {
  if (eventButton === 2) return 1;
  if (eventButton === 1) return 2;
  return 0;
}

/**
 * Forward a canvas keydown/keyup event when not consumed by viewer shortcuts or watch-only mode.
 *
 * @param {KeyboardEvent} event
 * @param {{
 *   state: { watchOnly: boolean, connected: boolean },
 *   held: { pressKey: (physical: string, code: number) => void, releaseKey: (physical: string) => void },
 * }} deps
 */
export function forwardCanvasKey(event, { state, held }) {
  if (event.defaultPrevented || state.watchOnly || !state.connected) return;
  if (!shouldCaptureKey(event)) return;
  const code = hostKeyCode(event);
  if (code == null) return;
  event.preventDefault();
  if (event.type === "keydown") held.pressKey(event.code, code);
  else held.releaseKey(event.code);
}

/**
 * Create the viewer input controller owning held keys/buttons, touch gestures,
 * trackpad cursor position, and canvas focus tracking.
 *
 * @param {{
 *   els: {
 *     canvas: any,
 *     canvasWrap: any,
 *     inputMode: any,
 *     btnDrag: any,
 *     btnFit: any,
 *   },
 *   state: { watchOnly: boolean, connected: boolean },
 *   stream: any,
 *   sessionControl: { captureTransport: () => any, sendInput: (payload: string) => boolean },
 *   sessionCollab: { collabEnabled?: boolean, reportNormalizedCursor?: (x: number, y: number, active: boolean) => void, reportCollabCursor?: (x: number, y: number, active: boolean) => void, renderCollabCursors?: () => void },
 *   win?: any,
 *   doc?: any,
 * }} deps
 */
export function createViewerInput({
  els,
  state,
  stream,
  sessionControl,
  sessionCollab,
  win = window,
  doc = document,
}) {
  const held = createHeldInput({
    captureTransport: sessionControl.captureTransport,
    keyEvent,
    mouseButton,
  });

  /** @type {{ x: number, y: number } | null} */
  let remotePoint = null;
  let canvasHasFocus = false;

  /**
   * @param {number} x
   * @param {number} y
   */
  const moveRemote = (x, y) => {
    if (!Number.isFinite(x) || !Number.isFinite(y) || !Number.isFinite(stream.frameWidth)
      || !Number.isFinite(stream.frameHeight) || stream.frameWidth <= 0 || stream.frameHeight <= 0) return;
    remotePoint = {
      x: Math.max(0, Math.min(stream.frameWidth - 1, x)),
      y: Math.max(0, Math.min(stream.frameHeight - 1, y)),
    };
    sessionControl.sendInput(
      mouseMove(Math.round(remotePoint.x), Math.round(remotePoint.y), stream.frameWidth, stream.frameHeight),
    );
    if (sessionCollab.collabEnabled) {
      sessionCollab.reportNormalizedCursor?.(remotePoint.x / stream.frameWidth, remotePoint.y / stream.frameHeight, true);
    }
  };

  const touch = createTouchInput({
    viewOnly: () => state.watchOnly,
    moveTo(x, y) {
      const point = stream.mapEvent(x, y);
      if (point) moveRemote(point.x, point.y);
    },
    moveBy(dx, dy) {
      if (!Number.isFinite(stream.frameWidth) || !Number.isFinite(stream.frameHeight)
        || stream.frameWidth <= 0 || stream.frameHeight <= 0) return;
      const rect = els.canvas.getBoundingClientRect();
      const scale = Math.min(rect.width / stream.frameWidth, rect.height / stream.frameHeight) * stream.zoom;
      if (!Number.isFinite(scale) || scale <= 0) return;
      const point = remotePoint || { x: stream.frameWidth / 2, y: stream.frameHeight / 2 };
      moveRemote(point.x + dx / scale, point.y + dy / scale);
    },
    press(button) {
      held.pressButton("touch", button);
    },
    release() {
      held.releaseButton("touch");
    },
    scroll(dx, dy) {
      sessionControl.sendInput(mouseScroll(dx, dy));
    },
    zoom(x, y, factor, dx, dy) {
      stream.zoomAt(x, y, factor, dx, dy);
      sessionCollab.renderCollabCursors?.();
    },
  });

  function resetTrackpadPosition() {
    remotePoint = null;
  }

  function hideCursor() {
    if (state.connected && sessionCollab.collabEnabled) sessionCollab.reportNormalizedCursor?.(0, 0, false);
  }

  function releaseHeldInput() {
    hideCursor();
    touch.cancel();
    held.releaseAll();
  }

  function hasCanvasFocus() {
    return canvasHasFocus;
  }

  function bind() {
    els.canvas.addEventListener("blur", releaseHeldInput);
    win.addEventListener("blur", releaseHeldInput);
    doc.addEventListener("visibilitychange", () => {
      if (doc.hidden) releaseHeldInput();
    });
    els.inputMode.addEventListener("change", () => touch.setMode(els.inputMode.value));
    els.btnDrag.addEventListener("click", () => {
      const enabled = els.btnDrag.getAttribute("aria-pressed") !== "true";
      touch.setDrag(enabled);
      els.btnDrag.setAttribute("aria-pressed", String(enabled));
      els.btnDrag.textContent = enabled ? "Drag · on" : "Drag";
    });
    els.btnFit.addEventListener("click", () => {
      touch.cancel();
      stream.resetViewport();
      sessionCollab.renderCollabCursors?.();
    });
    // A key may be released over a toolbar after leaving the video surface.
    win.addEventListener("keyup", (/** @type {KeyboardEvent} */ event) => held.releaseKey(event.code));

    // Track focus inside the canvas container: while the video canvas is
    // focused, Esc is forwarded to the host (key 27) rather than disconnecting.
    els.canvasWrap.addEventListener("focusin", () => {
      canvasHasFocus = true;
    });
    els.canvasWrap.addEventListener("focusout", (/** @type {FocusEvent} */ event) => {
      // Focus may just be moving between elements inside the container.
      canvasHasFocus = event.relatedTarget != null && els.canvasWrap.contains(event.relatedTarget);
    });

    /** @param {PointerEvent} event */
    const pointer = (event) => {
      stream.resizeToDisplay();
      return stream.mapEvent(event.clientX, event.clientY);
    };

    els.canvas.addEventListener("pointerdown", (/** @type {PointerEvent} */ event) => {
      if (!state.connected) return;
      if (state.watchOnly && event.pointerType !== "touch" && (event.button !== 0 || stream.zoom <= 1)) return;
      event.preventDefault();
      els.canvas.focus();
      try { els.canvas.setPointerCapture?.(event.pointerId); } catch {}
      if (state.watchOnly || event.pointerType === "touch") {
        if (state.watchOnly || stream.mapEvent(event.clientX, event.clientY)) touch.down(event.pointerId, event.clientX, event.clientY);
        return;
      }
      const mapped = pointer(event);
      if (!mapped) return;
      const button = hostMouseButton(event.button);
      sessionControl.sendInput(mouseMove(mapped.x, mapped.y, stream.frameWidth, stream.frameHeight));
      held.pressButton(event.pointerId, button);
      if (sessionCollab.collabEnabled) sessionCollab.reportCollabCursor?.(event.clientX, event.clientY, true);
    });

    els.canvas.addEventListener("pointermove", (/** @type {PointerEvent} */ event) => {
      if (!state.connected) return;
      if (state.watchOnly || event.pointerType === "touch") {
        touch.move(event.pointerId, event.clientX, event.clientY);
        return;
      }
      const mapped = pointer(event);
      if (!mapped) return;
      sessionControl.sendInput(mouseMove(mapped.x, mapped.y, stream.frameWidth, stream.frameHeight));
      if (sessionCollab.collabEnabled) sessionCollab.reportCollabCursor?.(event.clientX, event.clientY, true);
    });

    /** @param {PointerEvent} event */
    const releasePointer = (event) => {
      if (state.watchOnly || event.pointerType === "touch") {
        if (event.type === "pointerup") touch.up(event.pointerId);
        else touch.cancelPointer(event.pointerId);
        hideCursor();
        return;
      }
      held.releaseButton(event.pointerId);
      if (sessionCollab.collabEnabled) sessionCollab.reportCollabCursor?.(event.clientX, event.clientY, false);
    };

    els.canvas.addEventListener("pointerup", releasePointer);
    els.canvas.addEventListener("pointerleave", hideCursor);
    els.canvas.addEventListener("pointercancel", releasePointer);
    els.canvas.addEventListener("lostpointercapture", releasePointer);

    els.canvas.addEventListener(
      "wheel",
      (/** @type {WheelEvent} */ event) => {
        if (state.watchOnly || !state.connected) return;
        event.preventDefault();
        sessionControl.sendInput(mouseScroll(event.deltaX, event.deltaY));
      },
      { passive: false },
    );

    els.canvas.addEventListener("contextmenu", (/** @type {Event} */ event) => event.preventDefault());

    /** @param {KeyboardEvent} event */
    const forwardKey = (event) => forwardCanvasKey(event, { state, held });
    els.canvas.addEventListener("keydown", forwardKey);
    els.canvas.addEventListener("keyup", forwardKey);
  }

  return {
    bind,
    releaseHeldInput,
    resetTrackpadPosition,
    hasCanvasFocus,
    held,
  };
}
