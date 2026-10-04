import assert from "node:assert/strict";
import { isRelayDeviceId, relayBaseUrl, setRelayBaseUrl } from "../src/relay.js";

assert.equal(isRelayDeviceId("123456789"), true);
assert.equal(isRelayDeviceId(" 987654321 "), true);
assert.equal(isRelayDeviceId("office-mac"), false);
assert.equal(isRelayDeviceId("12345678"), false);

console.log("relay.test.mjs ok");
globalThis.location = { origin: "https://trusted-viewer.example" };
setRelayBaseUrl("https://independent-relay.example");
assert.equal(relayBaseUrl(), "https://independent-relay.example");
setRelayBaseUrl("");
assert.equal(relayBaseUrl(), "https://trusted-viewer.example");
for (const bad of ["http://remote-relay.example", "http://localhost.attacker.test", "https://user:pass@relay.example", "https://relay.example?credential=secret", "https://relay.example#key=secret"]) {
  assert.throws(() => setRelayBaseUrl(bad));
}
