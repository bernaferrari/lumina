import assert from "node:assert/strict";
import { generateShareUrl, parseShareCode, isSupportCode } from "../src/wormhole.js";

// Code lives in the URL fragment (never sent to a server), appended as #code=.
assert.equal(
  generateShareUrl("https://relay.example.com", "123456"),
  "https://relay.example.com/#code=123456",
);

// Trailing slashes on the relay origin are normalised away.
assert.equal(
  generateShareUrl("https://relay.example.com/", "987654"),
  "https://relay.example.com/#code=987654",
);

// Whitespace around the code is tolerated.
assert.equal(
  generateShareUrl("https://r.example/", "  246810  "),
  "https://r.example/#code=246810",
);

// Invalid codes / missing origin throw rather than producing a broken link.
assert.throws(() => generateShareUrl("https://relay.example.com", "12345"), /invalid support code/);
assert.throws(() => generateShareUrl("https://relay.example.com", "abcdef"), /invalid support code/);
assert.throws(() => generateShareUrl("", "123456"), /relayUrl is required/);

// Round-trip: generate → parse recovers the same code.
assert.equal(parseShareCode(generateShareUrl("https://relay.example.com", "135790")), "135790");

// parseShareCode accepts the wormhole formats seen across browsers.
assert.equal(parseShareCode("#code=123456"), "123456");
assert.equal(parseShareCode("#/code=123456"), "123456");
assert.equal(parseShareCode("code=123456"), "123456");
assert.equal(parseShareCode("  #code=123456 "), "123456");

// Absent or malformed codes resolve to null (not a throw) so the host viewer
// can fall through to its normal connect screen.
assert.equal(parseShareCode(""), null);
assert.equal(parseShareCode("#"), null);
assert.equal(parseShareCode("#share"), null);
assert.equal(parseShareCode("#code="), null);
assert.equal(parseShareCode("#code=12345"), null); // too short
assert.equal(parseShareCode("#code=abcdef"), null); // non-numeric
assert.equal(parseShareCode(null), null);
assert.equal(parseShareCode(undefined), null);

// isSupportCode mirrors the relay's 6-digit shape.
assert.equal(isSupportCode("123456"), true);
assert.equal(isSupportCode(" 654321 "), true);
assert.equal(isSupportCode("12345"), false);
assert.equal(isSupportCode("1234567"), false);
assert.equal(isSupportCode("ABCDEF"), false);

console.log("wormhole.test.mjs ok");
