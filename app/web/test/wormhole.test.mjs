import assert from "node:assert/strict";
import { generateShareUrl, parseShareCode, isSupportCode, generateEndpointShareUrl, parseEndpointShare } from "../src/wormhole.js";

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

const endpointSecret = Buffer.alloc(32, 0x77).toString("base64");
const invitationUrl = new URL(generateEndpointShareUrl("https://viewer.example/app?old=1", "123456", "123456789", endpointSecret));
assert.equal(invitationUrl.origin, "https://viewer.example");
assert.equal(invitationUrl.pathname, "/app");
assert.equal(invitationUrl.search, "", "endpoint secret must not enter HTTP query parameters");
assert.deepEqual(parseEndpointShare(invitationUrl.hash), { code: "123456", deviceId: "123456789", credential: endpointSecret });
assert.equal(parseEndpointShare("#code=123456"), null, "relay-provided support code cannot authenticate an endpoint");
assert.equal(parseEndpointShare(invitationUrl.hash + "&key=duplicate"), null);
assert.equal(parseShareCode(invitationUrl.hash + "&gatewayToken=other"), null);
assert.equal(parseShareCode("#code012345"), null);
assert.equal(parseEndpointShare(invitationUrl.hash.replace("device=123456789", "device=1")), null);
assert.throws(() => generateEndpointShareUrl("http://viewer.example", "123456", "123456789", endpointSecret), /secure/);
assert.throws(() => generateEndpointShareUrl("https://viewer.example", "123456", "123456789", "relay-minted"), /Invalid/);

const separateOrigin = new URL(generateEndpointShareUrl("https://trusted-viewer.example/app", "123456", "123456789", endpointSecret, "https://routing-relay.example"));
assert.equal(separateOrigin.origin, "https://trusted-viewer.example");
assert.equal(parseEndpointShare(separateOrigin.hash).relayUrl, "https://routing-relay.example");
assert.equal(separateOrigin.search, "");
