/** Map browser KeyboardEvent.code → Lumina host key codes (see input_injection.rs). */

const NAMED_CODES = {
  Backspace: 8,
  Tab: 9,
  Enter: 13,
  Escape: 27,
  Space: 32,
  ArrowLeft: 37,
  ArrowUp: 38,
  ArrowRight: 39,
  ArrowDown: 40,
  Delete: 46,
  ControlLeft: 17,
  ControlRight: 17,
  ShiftLeft: 16,
  ShiftRight: 16,
  AltLeft: 18,
  AltRight: 18,
  MetaLeft: 91,
  MetaRight: 93,
  Home: 36,
  End: 35,
  PageUp: 33,
  PageDown: 34,
  F1: 112,
  F2: 113,
  F3: 114,
  F4: 115,
  F5: 116,
  F6: 117,
  F7: 118,
  F8: 119,
  F9: 120,
  F10: 121,
  F11: 122,
  F12: 123,
};

export function hostKeyCode(event) {
  if (NAMED_CODES[event.code] != null) return NAMED_CODES[event.code];
  if (event.code.startsWith("Key") && event.code.length === 4) {
    return event.code.charCodeAt(3);
  }
  if (event.code.startsWith("Digit") && event.code.length === 6) {
    return event.code.charCodeAt(5);
  }
  return null;
}

/** Keys we forward to the remote — block browser defaults while the canvas is focused. */
export function shouldCaptureKey(event) {
  if (event.repeat && event.type === "keydown") {
    const code = hostKeyCode(event);
    if (code != null && code >= 16 && code <= 18) return true;
  }
  if (hostKeyCode(event) != null) return true;
  if (event.key.length === 1 && !event.ctrlKey && !event.metaKey && !event.altKey) return true;
  return false;
}