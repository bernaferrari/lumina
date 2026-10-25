import assert from "node:assert/strict";
import { hostKeyCode, shouldCaptureKey } from "../src/keyboard.js";

/** Build a minimal KeyboardEvent-like object. */
function evt(code, key, extra = {}) {
  return {
    code,
    key,
    type: "keydown",
    repeat: false,
    ctrlKey: false,
    metaKey: false,
    altKey: false,
    shiftKey: false,
    ...extra,
  };
}

// --- pre-existing mappings must keep working ---
assert.equal(hostKeyCode(evt("Backspace", "Backspace")), 8);
assert.equal(hostKeyCode(evt("Tab", "Tab")), 9);
assert.equal(hostKeyCode(evt("Enter", "Enter")), 13);
assert.equal(hostKeyCode(evt("KeyA", "a")), 65);
assert.equal(hostKeyCode(evt("KeyZ", "z")), 90);
assert.equal(hostKeyCode(evt("Digit0", "0")), 48);
assert.equal(hostKeyCode(evt("Digit9", "9")), 57);
assert.equal(hostKeyCode(evt("F1", "F1")), 112);
assert.equal(hostKeyCode(evt("F12", "F12")), 123);
assert.equal(hostKeyCode(evt("ArrowLeft", "ArrowLeft")), 37);

// --- punctuation now maps to standard Windows VK OEM codes (was null -> swallowed) ---
const PUNCTUATION = {
  Semicolon: 186, // VK_OEM_1
  Equal: 187, // VK_OEM_PLUS
  Comma: 188, // VK_OEM_COMMA
  Minus: 189, // VK_OEM_MINUS
  Period: 190, // VK_OEM_PERIOD
  Slash: 191, // VK_OEM_2
  BracketLeft: 219, // VK_OEM_4
  Backslash: 220, // VK_OEM_5
  BracketRight: 221, // VK_OEM_6
  Quote: 222, // VK_OEM_7
  Backquote: 192, // VK_OEM_3
};
for (const [code, expected] of Object.entries(PUNCTUATION)) {
  assert.equal(hostKeyCode(evt(code, ";")), expected, `hostKeyCode(${code})`);
}

// --- shouldCaptureKey is consistent: mapped keys are captured (no silent loss) ---
assert.equal(shouldCaptureKey(evt("Semicolon", ";")), true);
assert.equal(shouldCaptureKey(evt("Slash", "/")), true);
assert.equal(shouldCaptureKey(evt("Minus", "-")), true);
assert.equal(shouldCaptureKey(evt("KeyA", "a")), true);
assert.equal(shouldCaptureKey(evt("Digit1", "1")), true);

// --- modifier-repeat gating still holds (Shift/Ctrl/Alt auto-repeat) ---
assert.equal(shouldCaptureKey(evt("ShiftLeft", "Shift", { repeat: true })), true);
assert.equal(shouldCaptureKey(evt("ControlLeft", "Control", { repeat: true })), true);

// --- a genuinely unknown, non-printable code is NOT captured ---
assert.equal(shouldCaptureKey(evt("WakeUp", "WakeUp")), false);

console.log("keyboard.test.mjs ok");

assert.equal(hostKeyCode(evt("MetaLeft", "Meta")), 91);
assert.equal(hostKeyCode(evt("MetaRight", "Meta")), 92);
assert.equal(hostKeyCode(evt("ContextMenu", "ContextMenu")), 93);
assert.equal(shouldCaptureKey(evt("ContextMenu", "ContextMenu")), true);
