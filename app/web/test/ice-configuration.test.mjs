import { test } from "node:test";
import assert from "node:assert/strict";
import { WebHost } from "../src/host.js";
import { LuminaWebRtcViewer } from "../src/webrtc.js";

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

test("both roles use the same default only when no servers were provided", async () => {
  const expected = [{ urls: "stun:stun.l.google.com:19302" }];
  await assertBothRoles([], expected);
  await assertBothRoles(undefined, expected);
  await assertBothRoles([null, {}], []);
});
