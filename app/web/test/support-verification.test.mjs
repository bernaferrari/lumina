import assert from "node:assert/strict";
import test from "node:test";
import { createHandshakeInbox } from "../src/host-signaling.js";
import { readSupportMessage, verifyHost, verifyViewer } from "../src/support-verification.js";

const code = "012345";
const cert = octet => ({ sdp: "a=fingerprint:sha-256 " + Array(32).fill(octet).join(":") });
const viewerPc = { localDescription: cert("1a"), remoteDescription: cert("2b") };
const hostPc = { localDescription: viewerPc.remoteDescription, remoteDescription: viewerPc.localDescription };

function exchange({ client = viewerPc, host = hostPc, hostApproves = true, viewerApproves = true, beforeHostApproval, alterRequest } = {}) {
  const owner = new AbortController(), numbers = [];
  const viewerChannel = createHandshakeInbox(frame => hostChannel.receive(frame));
  const hostChannel = createHandshakeInbox(frame => viewerChannel.receive(frame));
  function close() {
    owner.abort();
    viewerChannel.close();
    hostChannel.close();
  }
  const viewer = verifyViewer(viewerChannel, client, code, owner.signal, async (digits, sharing) => {
    assert.equal(sharing, false);
    numbers.push(digits);
    return viewerApproves;
  }).catch(error => { close(); throw error; });
  const server = (async () => {
    const message = readSupportMessage(await hostChannel.waitForBinary(1000));
    assert.equal(message.code, code);
    return verifyHost(hostChannel, host, code, alterRequest ? alterRequest(message.value) : message.value,
      owner.signal, async (digits, sharing) => {
        assert.equal(sharing, true);
        numbers.push(digits);
        beforeHostApproval?.(close);
        return hostApproves;
      });
  })().catch(error => { close(); throw error; });
  return { viewer, server, numbers, close };
}

test("both endpoints confirm the same number and obtain a fresh independent session credential", async () => {
  const credentials = [];
  for (let i = 0; i < 2; i++) {
    const pair = exchange();
    const [viewer, server] = await Promise.all([pair.viewer, pair.server]);
    assert.equal(viewer, server);
    assert.equal(Buffer.from(viewer, "base64").length, 32);
    assert.match(pair.numbers[0], /^\d{6}$/);
    assert.deepEqual(pair.numbers, [pair.numbers[0], pair.numbers[0]]);
    credentials.push(viewer);
    pair.close();
  }
  assert.notEqual(...credentials);
});

test("denial by either person and retirement during approval withhold the session credential", async () => {
  for (const options of [{ hostApproves: false }, { viewerApproves: false }, { beforeHostApproval: close => close() }]) {
    const pair = exchange(options);
    assert.deepEqual((await Promise.allSettled([pair.viewer, pair.server])).map(result => result.status), ["rejected", "rejected"]);
  }
});

test("a changed DTLS identity or commitment fails before the owner can approve", async () => {
  for (const options of [{ host: { ...hostPc, remoteDescription: cert("3c") } }, { alterRequest: () => Buffer.alloc(32, 1).toString("base64") }]) {
    const pair = exchange(options);
    const results = await Promise.allSettled([pair.viewer, pair.server]);
    assert.equal(results[1].status, "rejected");
    assert.equal(results[0].status, "rejected");
    assert.ok(pair.numbers.length < 2);
  }
});

test("multiple certificate digest algorithms verify regardless of SDP ordering", async () => {
  const extra = "a=fingerprint:sha-384 " + Array(48).fill("3c").join(":");
  const original = viewerPc.localDescription.sdp;
  const pair = exchange({
    client: { ...viewerPc, localDescription: { sdp: original + "\r\n" + extra } },
    host: { ...hostPc, remoteDescription: { sdp: extra + "\r\n" + original } },
  });
  const [viewer, server] = await Promise.all([pair.viewer, pair.server]);
  assert.equal(viewer, server);
  pair.close();
});
