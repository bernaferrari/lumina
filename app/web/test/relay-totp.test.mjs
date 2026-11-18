import test from "node:test";
import assert from "node:assert/strict";
import { connectToRelayDevice, RelayTotpChallenge, requestRelaySessionWithTotp } from "../src/relay.js";

test("password connect asks again after an expired code and sends the current code to the same relay", async t => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (url, options) => {
    requests.push({ url, payload: JSON.parse(options.body) });
    const replies = [
      { code: "totp_required" },
      { code: "totp_invalid" },
      { sessionId: "session-1" },
    ];
    return Response.json(replies[requests.length - 1], { status: requests.length === 3 ? 200 : 401 });
  });
  const instructions = [];
  const result = await requestRelaySessionWithTotp(
    totpCode => connectToRelayDevice("123456789", "test-password", "https://relay.example", { totpCode }),
    async instruction => {
      instructions.push(instruction);
      return instructions.length === 1 ? "012345" : "543210";
    },
    () => true,
  );
  assert.equal(result.sessionId, "session-1");
  assert.match(instructions[1], /invalid or has expired/);
  assert.deepEqual(requests.map(request => request.payload.totpCode), [undefined, "012345", "543210"]);
  assert.deepEqual([...new Set(requests.map(request => request.url))], ["https://relay.example/v1/devices/connect"]);
});

test("replacing a connection while its code prompt is open prevents another request", async () => {
  let owns = true;
  let calls = 0;
  const result = await requestRelaySessionWithTotp(
    async () => { calls++; throw new RelayTotpChallenge("totp_required"); },
    async () => { owns = false; return "012345"; },
    () => owns,
  );
  assert.equal(result, null);
  assert.equal(calls, 1);
});
