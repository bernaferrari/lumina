import { parseGatewayFragment } from "../src/connect.js";
import assert from "node:assert/strict";
import { connectionRequest, showFieldError, clearFieldError } from "../src/connect-form.js";
import { buildConnectUrl, rememberableHost, rememberableViewerUrl, ViewerUrlError } from "../extension/connection.js";

globalThis.location = { protocol: "https:", origin: "https://viewer.example" };
assert.equal(connectionRequest({ host: "" }).field, "host-input");
assert.equal(connectionRequest({ host: "not a computer" }).field, "host-input");
assert.equal(connectionRequest({ host: "123 456 789" }).field, "host-input");
assert.equal(connectionRequest({ host: "123-456-789", password: "secret" }).field, "host-input");
const directLink = "lumina://pair?n=Office&a=office.local%3A4433&f=" + "A".repeat(43) + "&c=" + "x".repeat(32) + "&d=viewer&p=view";
assert.match(connectionRequest({ host: "123 456 789" }).error, /complete pairing invitation/);
assert.equal(connectionRequest({ host: directLink.replace("n=Office&", "") }).field, "host-input");
const direct = connectionRequest({ host: directLink });
assert.equal(direct.handoff.url, directLink);
assert.equal(direct.handoff.native, true);
assert.ok(!direct.handoff.message.includes("x".repeat(32)));
assert.equal(connectionRequest({ host: "lumina://pair?a=office" }).field, "host-input");
const pairing = { version: 1, name: "Office", deviceId: "confirmed-device", credential: "independent-endpoint-fixture-credential", certificate: btoa(String.fromCharCode(0x30) + "x".repeat(63)), relayDeviceId: "123456789" };
const { relayDeviceId, ...directProfile } = pairing;
const legacyDirect = "lumina://host?data=" + Buffer.from(JSON.stringify({ ...directProfile, address: "office.local:4433" })).toString("base64url");
assert.equal(connectionRequest({ host: legacyDirect }).handoff.label, direct.handoff.label);
const link = "lumina://host?data=" + Buffer.from(JSON.stringify(pairing)).toString("base64url");
assert.equal(connectionRequest({ host: link }).field, "relay-password");
assert.equal(connectionRequest({ host: link, password: "routing-only" }).target.credential, pairing.credential);
assert.equal(connectionRequest({ host: link, password: "routing-only" }).target.deviceId, "123456789");
const complete = "lumina://host?data=" + Buffer.from(JSON.stringify({ ...pairing, relayRoutingPassword: "routing-only", relayUrl: "https://independent-relay.example", expiresAtEpochMs: Date.now() + 300_000 })).toString("base64url");
assert.equal(connectionRequest({ host: complete }).password, "routing-only");
assert.equal(connectionRequest({ host: complete }).target.relayUrl, "https://independent-relay.example");
const expired = "lumina://host?data=" + Buffer.from(JSON.stringify({ ...pairing, expiresAtEpochMs: 1 })).toString("base64url");
assert.equal(connectionRequest({ host: expired, password: "routing-only" }).field, "host-input");
for (const host of [expired, location.origin + "/#pairing=" + encodeURIComponent(expired)]) {
  assert.match(connectionRequest({ host }).error, /expired/);
}
for (const field of ["credential", "certificate", "relayDeviceId"]) {
  const invalid = "lumina://host?data=" + Buffer.from(JSON.stringify({ ...pairing, [field]: "invalid" })).toString("base64url");
  assert.equal(connectionRequest({ host: invalid, password: "routing-only" }).field, "host-input");
}
assert.equal(connectionRequest({ host: "office.local" }).wsUrl, "wss://office.local:8090");
assert.equal(connectionRequest({ host: "office.local", advanced: true, gateway: "https://example.com" }).field, "ws-url");
assert.equal(connectionRequest({ host: "office.local", advanced: true, gateway: "wss://user:pass@example.com" }).field, "ws-url");
assert.equal(connectionRequest({ host: "office.local", advanced: true, gateway: "wss://gateway.example:443/stream" }).wsUrl, "wss://gateway.example:443/stream");
assert.equal(connectionRequest({ host: "office.local", advanced: false, gateway: "malformed" }).wsUrl, "wss://office.local:8090");
assert.equal(connectionRequest({ host: "office.local:99999" }).field, "host-input");

// Validation must preserve unrelated help associations when an error is cleared.
const attributes = new Map([["aria-describedby", "host-help"]]);
const input = { setAttribute: (k,v) => attributes.set(k,v), getAttribute: k => attributes.get(k), removeAttribute: k => attributes.delete(k) };
const output = { id: "host-error", hidden: true, textContent: "" };
showFieldError(input, output, "Check this address");
showFieldError(input, output, "Check this address");
assert.equal(attributes.get("aria-describedby"), "host-help host-error");
assert.equal(attributes.get("aria-invalid"), "true");
assert.equal(output.hidden, false);
clearFieldError(input, output);
assert.equal(attributes.get("aria-describedby"), "host-help");
assert.equal(attributes.has("aria-invalid"), false);
assert.equal(output.hidden, true);

assert.throws(() => buildConnectUrl("", "office.local"), /viewer URL/);
assert.throws(() => buildConnectUrl("javascript:alert(1)", "office.local"), /http/);
assert.throws(() => buildConnectUrl("https://user:pass@example.com", "office.local"), /without/);
assert.throws(() => buildConnectUrl("https://example.com", " "), /computer address/);
const url = new URL(buildConnectUrl("https://viewer.example/app?region=local", "office.local"));
assert.equal(url.searchParams.get("host"), "office.local");
assert.equal(url.searchParams.get("region"), "local");
assert.equal(url.searchParams.get("connect"), "1");
console.log("connect-form.test.mjs ok");

assert.throws(() => buildConnectUrl("https://viewer.example", "123456789"), /complete pairing invitation/);
assert.throws(() => buildConnectUrl("invalid", "123456"), ViewerUrlError);
for (const id of ["123 456 789", "123-456-789"]) {
  assert.throws(() => buildConnectUrl("https://viewer.example", id), /9-digit ID/);
}
for (const code of ["12-34-56", "01 23 45"]) {
  const expected = code.replace(/[ -]/g, "");
  assert.equal(connectionRequest({ host: code }).supportCode, expected);
  assert.equal(new URL(buildConnectUrl("https://viewer.example", code)).hash, "#code=" + expected);
  assert.equal(rememberableHost(code), "");
}
assert.throws(() => buildConnectUrl("https://viewer.example", "12345"), /six digits/);
const invitationTarget = new URL(buildConnectUrl("https://viewer.example?host=old", "lumina://host?data=example"));
assert.equal(invitationTarget.searchParams.has("host"), false);
assert.equal(new URLSearchParams(invitationTarget.hash.slice(1)).get("pairing"), "lumina://host?data=example");

const sharedLink = "https://source.example/#device=123456789&code=example&key=private";
const sharedTarget = new URL(buildConnectUrl("https://viewer.example", sharedLink));
assert.equal(sharedTarget.searchParams.has("host"), false);
assert.equal(new URLSearchParams(sharedTarget.hash.slice(1)).get("key"), "private");
assert.equal(rememberableHost(sharedLink), "");
assert.equal(rememberableViewerUrl("https://viewer.example/?token=private"), "");
assert.equal(rememberableViewerUrl("https://viewer.example/#key=private"), "https://viewer.example/");


const gatewayAddress = "wss://gateway.example:8443/ws";
const gatewayLink = new URL("https://viewer.example/");
gatewayLink.hash = new URLSearchParams({ gateway: gatewayAddress, gatewayToken: "invitation+%token" });
const gatewayTarget = new URL(buildConnectUrl("https://viewer.example?host=old", gatewayLink.href));
assert.deepEqual(parseGatewayFragment(gatewayTarget.hash), { wsUrl: gatewayAddress, token: "invitation+%token" });
assert.equal(gatewayTarget.searchParams.has("gatewayToken"), false);
assert.equal(gatewayTarget.searchParams.has("host"), false);
assert.equal(rememberableHost(gatewayLink.href), "");
assert.throws(() => buildConnectUrl("https://viewer.example", gatewayLink + "&gatewayToken=duplicate"), /complete gateway invitation/);

const pasted = connectionRequest({ host: gatewayLink.href, advanced: true, gateway: "wss://old.example" });
assert.equal(pasted.wsUrl, gatewayAddress);
assert.equal(pasted.token, "invitation+%token");
assert.equal(connectionRequest({ host: gatewayLink.href.replace("viewer.example", "gateway-viewer.example") }).handoff.native, false);
assert.equal(connectionRequest({ host: gatewayLink.href.replace("https:", "http:") }).field, "host-input");
assert.equal(connectionRequest({ host: gatewayLink.href + "&gatewayToken=duplicate" }).field, "host-input");
const screenShare = "https://viewer.example/#device=123456789&code=123456&key=" + Buffer.alloc(32, 7).toString("base64");
assert.equal(connectionRequest({ host: screenShare }).share.deviceId, "123456789");
assert.equal(connectionRequest({ host: "[::1]:8091" }).wsUrl, "wss://[::1]:8091");
assert.equal(connectionRequest({ host: "[::1]" }).wsUrl, "wss://[::1]:8090");
for (const host of ["office.local:0", "office.local:80/bad", "wss://office.local/#secret"]) {
  assert.equal(connectionRequest({ host }).field, "host-input");
}

for (const host of ["012345", "012 345", "012-345", "https://viewer.example/#code=012345"]) {
  assert.deepEqual(connectionRequest({ host }), { supportCode: "012345" });
  const extensionUrl = new URL(buildConnectUrl(location.origin, host));
  assert.equal(extensionUrl.hash, "#code=012345");
  assert.equal(extensionUrl.searchParams.has("host"), false);
  assert.equal(rememberableHost(host), "");
}
assert.match(connectionRequest({ host: "12345" }).error, /six digits/);
assert.ok(connectionRequest({ host: gatewayLink.href + "&code=012345" }).error);
assert.ok(connectionRequest({ host: "https://viewer.example/#code=123456&key=invalid" }).error);
const wrappedDirect = buildConnectUrl(location.origin, directLink);
assert.deepEqual(connectionRequest({ host: wrappedDirect }), connectionRequest({ host: directLink }));
const wrappedRelay = buildConnectUrl(location.origin, link);
assert.deepEqual(connectionRequest({ host: wrappedRelay, password: "routing-only" }), connectionRequest({ host: link, password: "routing-only" }));
