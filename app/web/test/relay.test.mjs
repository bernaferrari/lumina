import assert from "node:assert/strict";
import { isRelayDeviceId } from "../src/relay.js";

assert.equal(isRelayDeviceId("123456789"), true);
assert.equal(isRelayDeviceId(" 987654321 "), true);
assert.equal(isRelayDeviceId("office-mac"), false);
assert.equal(isRelayDeviceId("12345678"), false);

console.log("relay.test.mjs ok");