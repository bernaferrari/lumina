/**
 * Global keyboard shortcuts, screenshot export, and clipboard paste for the web viewer.
 */

import { pasteText } from "./protocol.js";

/**
 * Export the currently presented remote frame as a PNG download if the
 * initiating transport still owns the session.
 *
 * @param {{
 *   canvas: HTMLCanvasElement | null,
 *   sessionControl: { captureTransport: () => { isCurrent: () => boolean } },
 *   stream: { presentedFrameUs: number | null },
 *   setStatus: (text: string, tone?: string) => void,
 *   doc?: Document,
 *   urlApi?: typeof URL,
 *   scheduleTimeout?: typeof setTimeout,
 * }} deps
 */
export function screenshotCanvas({
  canvas,
  sessionControl,
  stream,
  setStatus,
  doc = document,
  urlApi = URL,
  scheduleTimeout = setTimeout,
}) {
  const owner = sessionControl.captureTransport();
  if (!canvas || typeof canvas.toBlob !== "function" || !owner.isCurrent() || stream.presentedFrameUs == null) return;
  try {
    canvas.toBlob((blob) => {
      if (!blob || !owner.isCurrent()) return;
      const url = urlApi.createObjectURL(blob);
      const a = doc.createElement("a");
      a.href = url;
      a.download = `lumina-${new Date().toISOString().replace(/[:.]/g, "-")}.png`;
      doc.body.appendChild(a);
      a.click();
      a.remove();
      scheduleTimeout(() => urlApi.revokeObjectURL(url), 2000);
      setStatus("Screenshot saved", "ok");
    }, "image/png");
  } catch {
    setStatus("Could not capture screenshot", "error");
  }
}

/**
 * Paste local clipboard text into the initiating connection if still active and interactive.
 *
 * @param {{
 *   state: { connected: boolean, watchOnly: boolean },
 *   sessionControl: { captureTransport: () => { sendInput: (payload: string) => boolean } },
 *   setStatus: (text: string, tone?: string) => void,
 *   clipboard?: { readText: () => Promise<string> } | null,
 * }} deps
 */
export function pasteLocalClipboard({
  state,
  sessionControl,
  setStatus,
  clipboard = navigator.clipboard,
}) {
  if (!state.connected || state.watchOnly) return;
  const owner = sessionControl.captureTransport();
  clipboard
    ?.readText()
    .then((text) => {
      if (text && !state.watchOnly) owner.sendInput(pasteText(text));
    })
    .catch(() => setStatus("Clipboard blocked — allow paste permission", "error"));
}

/**
 * Handle viewer-level global keydown shortcuts while respecting open dialogs,
 * form typing targets, and focused remote-desktop key ownership.
 *
 * @param {KeyboardEvent} event
 * @param {{
 *   els: { helpDialog?: { open?: boolean } | null, btnDisconnect?: { focus: () => void } | null },
 *   anyDialogOpen: () => boolean,
 *   isTypingTarget: (target: EventTarget | null) => boolean,
 *   hasCanvasFocus: () => boolean,
 *   state: { connected: boolean, watchOnly?: boolean, connectMode?: string | null },
 *   releaseHeldInput: () => void,
 *   openHelp: () => void,
 *   closeHelp: () => void,
 *   screenshotCanvas: () => void,
 *   pasteLocalClipboard: () => void,
 *   toggleFullscreen: () => void,
 *   disconnect: () => void,
 * }} deps
 */
export function handleGlobalKeydown(event, deps) {
  // Help overlay: Esc closes it (native dialog does too; guard double-fire).
  if (deps.els.helpDialog?.open) {
    if (event.key === "Escape" && !event.defaultPrevented) {
      deps.closeHelp();
      event.preventDefault();
    }
    return;
  }
  // Let any other open dialog handle keys natively (Esc closes it, etc.).
  if (deps.anyDialogOpen()) return;
  // Don't hijack shortcuts while typing in form fields.
  if (deps.isTypingTarget(event.target)) return;

  // Release remote ownership without sending the escape chord to the host.
  if (event.ctrlKey && event.altKey && event.key === "Escape") {
    event.preventDefault();
    deps.releaseHeldInput();
    deps.els.btnDisconnect?.focus();
    return;
  }
  // The focused remote desktop owns punctuation, shortcuts and function keys.
  if (deps.hasCanvasFocus() && !deps.state.watchOnly) return;

  const mod = event.ctrlKey || event.metaKey;

  // Ctrl/Cmd+Shift+S -> screenshot.
  if (mod && event.shiftKey && (event.code === "KeyS" || event.key === "S" || event.key === "s")) {
    event.preventDefault();
    deps.screenshotCanvas();
    return;
  }
  // Ctrl/Cmd+V -> paste local clipboard to remote.
  if (mod && !event.shiftKey && !event.altKey && (event.code === "KeyV" || event.key === "v" || event.key === "V")) {
    if (deps.state.connected && !deps.state.watchOnly) {
      event.preventDefault();
      deps.pasteLocalClipboard();
    }
    return;
  }
  // F11 -> fullscreen (best effort; some browsers reserve it).
  if (event.key === "F11") {
    event.preventDefault();
    deps.toggleFullscreen();
    return;
  }
  // Esc -> disconnect — but ONLY when the video canvas is not focused; with the
  // canvas focused the key belongs to the remote desktop and the canvas key
  // handler forwards code 27 to the host.
  if (event.key === "Escape") {
    if (deps.hasCanvasFocus() || deps.state.connectMode === "wormhole") return;
    if (deps.state.connected) {
      event.preventDefault();
      deps.disconnect();
    }
    return;
  }
  // ? (Shift+/) -> help.
  if (event.key === "?" || (event.code === "Slash" && event.shiftKey)) {
    event.preventDefault();
    deps.openHelp();
  }
}

/**
 * Create a viewer shortcuts controller binding global keyboard handling.
 *
 * @param {{
 *   els: any,
 *   state: any,
 *   stream: any,
 *   sessionControl: any,
 *   view: {
 *     anyDialogOpen: () => boolean,
 *     isTypingTarget: (target: EventTarget | null) => boolean,
 *     openHelp: () => void,
 *     closeHelp: () => void,
 *     toggleFullscreen: () => void,
 *     setStatus: (text: string, tone?: string) => void,
 *   },
 *   hasCanvasFocus: () => boolean,
 *   releaseHeldInput: () => void,
 *   disconnect: () => void,
 *   win?: Window,
 * }} deps
 */
export function createViewerShortcuts({
  els,
  state,
  stream,
  sessionControl,
  view,
  hasCanvasFocus,
  releaseHeldInput,
  disconnect,
  win = window,
}) {
  const captureScreenshot = () => screenshotCanvas({
    canvas: els.canvas,
    sessionControl,
    stream,
    setStatus: view.setStatus,
  });

  const pasteClipboard = () => pasteLocalClipboard({
    state,
    sessionControl,
    setStatus: view.setStatus,
  });

  /** @param {KeyboardEvent} event */
  const onKeydown = (event) => handleGlobalKeydown(event, {
    els,
    anyDialogOpen: view.anyDialogOpen,
    isTypingTarget: view.isTypingTarget,
    hasCanvasFocus,
    state,
    releaseHeldInput,
    openHelp: view.openHelp,
    closeHelp: view.closeHelp,
    screenshotCanvas: captureScreenshot,
    pasteLocalClipboard: pasteClipboard,
    toggleFullscreen: view.toggleFullscreen,
    disconnect,
  });

  function bind() {
    win.addEventListener("keydown", onKeydown, true);
  }

  return {
    bind,
    handleGlobalKeydown: onKeydown,
    screenshotCanvas: captureScreenshot,
    pasteLocalClipboard: pasteClipboard,
  };
}
