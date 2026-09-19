import assert from "node:assert/strict";
import { connectionRequest, showFieldError, clearFieldError } from "../src/connect-form.js";
import { buildConnectUrl } from "../extension/connection.js";

globalThis.location = { protocol: "https:" };
assert.equal(connectionRequest({ host: "" }).field, "host-input");
assert.equal(connectionRequest({ host: "not a computer" }).field, "host-input");
assert.equal(connectionRequest({ host: "123 456 789" }).field, "relay-password");
assert.deepEqual(connectionRequest({ host: "123-456-789", password: "secret" }).target,
  { mode: "relay", deviceId: "123456789", label: "123456789" });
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
const url = new URL(buildConnectUrl("https://viewer.example/app?region=local", "123456789"));
assert.equal(url.searchParams.get("host"), "123456789");
assert.equal(url.searchParams.get("region"), "local");
assert.equal(url.searchParams.get("connect"), "1");
console.log("connect-form.test.mjs ok");
