import assert from "node:assert/strict";
import {
  applyGatewayE2eeEvent,
  preparePasswordE2ee,
} from "../src/gateway-e2ee.js";

function makeState() {
  return {
    sessionCryptoKey: null,
    audioCryptoKey: null,
    controlCryptoKey: null,
    e2eeReady: false,
    ecdheActive: false,
    e2eeMode: null,
    handshakeResolve: null,
  };
}

const statuses = [];
const ui = {
  getPassword: () => "test-password",
  setStatus: (text) => statuses.push(text),
};

// gateway-native-fs: browser does not need password crypto keys
{
  const state = makeState();
  await applyGatewayE2eeEvent(
    { type: "gateway_ready", e2ee: true, e2ee_mode: "gateway-native-fs", host: "127.0.0.1:4433" },
    state,
    ui,
  );
  assert.equal(state.e2eeMode, "gateway-native-fs");
  assert.equal(state.e2eeReady, true);
  assert.equal(state.sessionCryptoKey, null);
  assert.ok(statuses.some((s) => s.includes("Gateway ready")));
}

// password-browser path still prepares a key when ChaCha is available
{
  const state = makeState();
  // preparePasswordE2ee may throw if Node lacks ChaCha — tolerate either.
  try {
    await preparePasswordE2ee("secret", state);
    assert.equal(state.e2eeReady, true);
    assert.ok(state.sessionCryptoKey);
  } catch (error) {
    assert.match(String(error.message || error), /ChaCha20|experimental|not support/i);
  }
}

// Key derivation completing after retirement must not repopulate shared keys.
{
  const state = makeState();
  let current = true;
  const pending = preparePasswordE2ee("controlled-password", state, () => current);
  current = false;
  await pending;
  assert.equal(state.sessionCryptoKey, null);
  assert.equal(state.e2eeReady, false);
}

console.log("gateway-e2ee.test.mjs ok");
