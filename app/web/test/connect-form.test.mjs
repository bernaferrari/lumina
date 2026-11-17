import { parseGatewayFragment } from "../src/connect.js";
import assert from "node:assert/strict";
import { connectionRequest, showFieldError, clearFieldError } from "../src/connect-form.js";
import { buildConnectUrl, rememberableHost, rememberableViewerUrl } from "../extension/connection.js";

globalThis.location = { protocol: "https:" };
assert.equal(connectionRequest({ host: "" }).field, "host-input");
assert.equal(connectionRequest({ host: "not a computer" }).field, "host-input");
assert.equal(connectionRequest({ host: "123 456 789" }).field, "host-input");
assert.equal(connectionRequest({ host: "123-456-789", password: "secret" }).field, "host-input");
const pairing = { version: 1, name: "Office", deviceId: "confirmed-device", credential: "independent-endpoint-fixture-credential", certificate: btoa(String.fromCharCode(0x30) + "x".repeat(63)), relayDeviceId: "123456789" };
const link = "lumina://host?data=" + Buffer.from(JSON.stringify(pairing)).toString("base64url");
assert.equal(connectionRequest({ host: link }).field, "relay-password");
assert.equal(connectionRequest({ host: link, password: "routing-only" }).target.credential, pairing.credential);
assert.equal(connectionRequest({ host: link, password: "routing-only" }).target.deviceId, "123456789");
const complete = "lumina://host?data=" + Buffer.from(JSON.stringify({ ...pairing, relayRoutingPassword: "routing-only", relayUrl: "https://independent-relay.example", expiresAtEpochMs: Date.now() + 300_000 })).toString("base64url");
assert.equal(connectionRequest({ host: complete }).password, "routing-only");
assert.equal(connectionRequest({ host: complete }).target.relayUrl, "https://independent-relay.example");
const expired = "lumina://host?data=" + Buffer.from(JSON.stringify({ ...pairing, expiresAtEpochMs: 1 })).toString("base64url");
assert.equal(connectionRequest({ host: expired, password: "routing-only" }).field, "host-input");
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
