import { test } from "node:test";
import assert from "node:assert/strict";
import { WebHost } from "../src/host.js";
import { LuminaWebRtcViewer, sdpFingerprints } from "../src/webrtc.js";

// Exercise the production host entry point and the viewer constructor. These
// boundaries prove configuration, not successful physical TURN allocation.
async function assertBothRoles(servers, expected, snakeCase = false) {
  const previousRTC = globalThis.RTCPeerConnection;
  const previousInterval = globalThis.setInterval;
  const previousClear = globalThis.clearInterval;
  const configurations = [];
  globalThis.RTCPeerConnection = class {
    constructor(config) { configurations.push(config); }
    close() {}
  };
  globalThis.setInterval = () => 1;
  globalThis.clearInterval = () => {};
  const host = new WebHost({ relayBaseUrl: "https://relay.example", onStatus() {}, onState() {}, onViewer() {} });
  try {
    await host.acceptSession({
      sessionId: "configuration-only",
      sessionToken: "fixture-session-token",
      [snakeCase ? "ice_servers" : "iceServers"]: servers,
    });
    const viewer = new LuminaWebRtcViewer({
      relayEndpoint: "https://relay.example",
      sessionId: "configuration-only",
      token: "fixture-session-token",
      iceServers: servers,
      onVideoPacket() {},
    });
    assert.deepEqual(configurations[0].iceServers, expected);
    assert.deepEqual(viewer.iceServers, expected);
  } finally {
    host.stop();
    globalThis.RTCPeerConnection = previousRTC;
    globalThis.setInterval = previousInterval;
    globalThis.clearInterval = previousClear;
  }
}

test("both roles retain TURN REST authentication for UDP and TLS URLs", async () => {
  const server = {
    urls: ["turn:relay.example:3478?transport=udp", "turns:relay.example:5349?transport=tcp"],
    username: "2000000000:fixture-session",
    credential: "fixture-turn-credential",
  };
  await assertBothRoles([server], [server]);
  await assertBothRoles([server], [server], true);
});

test("both roles discard unusable entries without dropping valid credentials", async () => {
  const server = { url: "turn:relay.example:3478", username: "fixture-user", credential: "fixture-credential" };
  await assertBothRoles([
    null, 42, {}, "", "https://not-an-ice-server.example",
    { urls: [null, 12, ""] },
    { urls: "turn:relay.example", username: {}, credential: "fixture-credential" },
    { urls: "turn:relay.example", username: "fixture-user", credential: [] },
    { urls: [null, "stun:relay.example:3478", " "] },
    server,
  ], [
    { urls: ["stun:relay.example:3478"] },
    { urls: [server.url], username: server.username, credential: server.credential },
  ]);
});

test("neither role adds external STUN to private or host-only configurations", async () => {
  const privateServer = { urls: ["stun:192.168.1.2:3478"] };
  await assertBothRoles([privateServer], [privateServer]);
  await assertBothRoles([], []);
  await assertBothRoles(undefined, []);
  await assertBothRoles([null, {}], []);
});

test("the host retries the same ICE offer after gathering finds no candidate", async t => {
  const host = new WebHost({ relayBaseUrl: "https://relay.example" });
  const sdp = "a=fingerprint:sha-256 AA:BB\r\n";
  const signal = {
    url: "https://relay.example/v1/webrtc/signal",
    controller: new AbortController(),
    generation: 0,
    offerFingerprint: sdpFingerprints(sdp),
    answer: sdp,
  };
  host.signaling = signal;
  let appliedOffer = 0;
  let appliedAnswer = 0;
  const pc = {
    iceGatheringState: "complete",
    getConfiguration() { return { iceServers: [{ urls: "stun:old.example" }] }; },
    setConfiguration(config) { this.configuration = config; },
    async setRemoteDescription() { appliedOffer++; },
    async createAnswer() { return { type: "answer", sdp }; },
    async setLocalDescription(description) { appliedAnswer++; this.localDescription = description; },
  };
  const sent = [];
  host.signalRequest = async (_current, _url, options) => {
    if (options.method !== "POST") return Response.json({ generation: 1, sdp });
    sent.push(JSON.parse(options.body));
    return new Response(null, { status: 204 });
  };
  t.mock.method(globalThis, "fetch", async () => Response.json({ iceServers: [] }));
  t.mock.method(console, "warn", () => {});
  await host.pollRestartOffer("session", "token", pc, signal);
  assert.deepEqual(pc.configuration.iceServers, []);
  assert.equal(signal.generation, 0);
  assert.equal(sent.length, 0);

  pc.localDescription = { type: "answer", sdp: sdp + "a=candidate:fixture\r\n" };
  await host.pollRestartOffer("session", "token", pc, signal);
  await host.pollRestartOffer("session", "token", pc, signal);
  assert.equal(appliedOffer, 1);
  assert.equal(appliedAnswer, 1);
  assert.equal(signal.generation, 1);
  assert.equal(sent.length, 1);
  assert.equal(sent[0].sdp, pc.localDescription.sdp);
});
