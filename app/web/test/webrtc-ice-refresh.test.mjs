import assert from "node:assert/strict";
import { test } from "node:test";
import { earliestTurnExpiry, LuminaWebRtcViewer } from "../src/webrtc.js";

{
  assert.equal(earliestTurnExpiry(null), null);
  assert.equal(earliestTurnExpiry([]), null);
  assert.equal(
    earliestTurnExpiry([{ urls: ["stun:x"], username: "not-an-expiry" }]),
    null,
  );
  assert.equal(
    earliestTurnExpiry([
      { urls: ["stun:x"] },
      {
        urls: ["turn:x"],
        username: "1700003600:sess-a",
        credential: "x",
      },
      {
        urls: ["turn:y"],
        username: "1700001000:sess-b",
        credential: "y",
      },
    ]),
    1700001000,
  );
  console.log("webrtc-ice-refresh.test.mjs ok");
}

test("restart reuses the authenticated peer and applies only the matching answer", async t => {
  const remoteFingerprint = "a=fingerprint:sha-256 AA:55\r\n";
  const localFingerprint = "a=fingerprint:sha-256 66:BB\r\n";
  const offer = localFingerprint + "a=ice-ufrag:new\r\na=candidate:fixture-local\r\n";
  const states = [];
  const published = [];
  const remote = [];
  let requests = 0;
  const viewer = new LuminaWebRtcViewer({
    sessionId: "fixture-session",
    token: "fixture-token",
    relayEndpoint: "https://relay.test",
    onConnectionState: state => states.push(state),
  });
  const peer = {
    localDescription: { sdp: localFingerprint },
    connectionState: "disconnected",
    iceGatheringState: "complete",
    async createOffer(options) {
      assert.equal(options.iceRestart, true);
      return { type: "offer", sdp: offer };
    },
    async setLocalDescription(description) { this.localDescription = description; },
    async setRemoteDescription(description) {
      remote.push(description.sdp);
      this.connectionState = "connected";
    },
    getConfiguration() { return {}; },
    setConfiguration() {},
  };
  viewer.pc = peer;
  viewer.remoteFingerprint = remoteFingerprint.trim().slice("a=fingerprint:".length).toLowerCase();
  viewer.controlRecords = { owner: "original DTLS peer" };
  t.mock.method(globalThis, "fetch", async (url, request) => {
    if (String(url).endsWith("/ice")) return Response.json({ iceServers: [{ urls: ["stun:fixture.test"] }] });
    if (request.method === "POST") {
      published.push(JSON.parse(request.body));
      return Response.json({});
    }
    const generation = requests++;
    return Response.json({ generation, sdp: generation === 0 ? "obsolete" : remoteFingerprint });
  });
  await viewer.restartIce(peer, viewer.signaling.signal);
  assert.deepEqual(published.map(({ generation, sdp }) => [generation, sdp]), [[1, offer]]);
  assert.deepEqual(remote, [remoteFingerprint]);
  assert.deepEqual(states, ["connected"]);
  assert.equal(viewer.controlRecords.owner, "original DTLS peer");
});
