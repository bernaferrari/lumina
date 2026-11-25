/** Map browser KeyboardEvent.code → Lumina host key codes (see input_injection.rs). */

/** @type {Record<string, number>} */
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
  Insert: 45,
  CapsLock: 20,
  NumLock: 144,
  ScrollLock: 145,
  Pause: 19,
  PrintScreen: 44,
  NumpadEnter: 13,
  NumpadMultiply: 106,
  NumpadAdd: 107,
  NumpadSubtract: 109,
  NumpadDecimal: 110,
  NumpadDivide: 111,
  ControlLeft: 17,
  ControlRight: 17,
  ShiftLeft: 16,
  ShiftRight: 16,
  AltLeft: 18,
  AltRight: 18,
  MetaLeft: 91,
  MetaRight: 92,
  ContextMenu: 93,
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
  // Punctuation — Windows OEM virtual-key codes (VK_OEM_*). Without these,
  // hostKeyCode returned null while shouldCaptureKey still captured the key.
  Backquote: 192, // VK_OEM_3 (` ~)
  Minus: 189, // VK_OEM_MINUS (- _)
  Equal: 187, // VK_OEM_PLUS (= +)
  BracketLeft: 219, // VK_OEM_4 ([ {)
  Backslash: 220, // VK_OEM_5 (\ |)
  BracketRight: 221, // VK_OEM_6 (] })
  Semicolon: 186, // VK_OEM_1 (; :)
  Quote: 222, // VK_OEM_7 (' ")
  Comma: 188, // VK_OEM_COMMA (, <)
  Period: 190, // VK_OEM_PERIOD (. >)
  Slash: 191, // VK_OEM_2 (/ ?)
};

/** @param {{ code: string }} event */
export function hostKeyCode(event) {
  if (NAMED_CODES[event.code] != null) return NAMED_CODES[event.code];
  if (/^Numpad[0-9]$/.test(event.code)) return 96 + Number(event.code.slice(-1));
  if (event.code.startsWith("Key") && event.code.length === 4) {
    return event.code.charCodeAt(3);
  }
  if (event.code.startsWith("Digit") && event.code.length === 6) {
    return event.code.charCodeAt(5);
  }
  return null;
}

/**
 * Keys we forward to the remote — block browser defaults while the canvas is focused.
 * @param {{ code: string, key: string, repeat?: boolean, type?: string, ctrlKey?: boolean, metaKey?: boolean, altKey?: boolean }} event
 */
export function shouldCaptureKey(event) {
  if (event.repeat && event.type === "keydown") {
    const code = hostKeyCode(event);
    if (code != null && code >= 16 && code <= 18) return true;
  }
  if (hostKeyCode(event) != null) return true;
  if (event.key.length === 1 && !event.ctrlKey && !event.metaKey && !event.altKey) return true;
  return false;
}
