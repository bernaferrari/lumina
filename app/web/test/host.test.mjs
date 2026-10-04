import { test } from "node:test";
import assert from "node:assert";

// Mock browser APIs before importing host.js
const encoderSupportConfigurations = [];
globalThis.VideoEncoder = class {
  static isConfigSupported(config) {
    if (!config.width || !config.height) throw new TypeError("VideoEncoderConfig requires width and height");
    encoderSupportConfigurations.push(config);
    // Simulate H264 support only
    if (config.codec?.startsWith("avc1")) return Promise.resolve({ supported: true });
    return Promise.resolve({ supported: false });
  }
};

globalThis.VideoDecoder = class {};

import { verifyPacketFormat, WebHost } from "../src/host.js";

test("host video packet format matches viewer parseVideoPacket", () => {
  assert.ok(verifyPacketFormat(), "Packet round-trip through parseVideoPacket failed");
});

test("startScreenShare flow reaches acceptSession with the polled session", async () => {
  const pendingResponses = [204, { sessionId: "sess-42", sessionToken: "tok-42", iceServers: [] }];
  const json = (status, body) => ({
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
  });

  const realFetch = globalThis.fetch;
  const realSetInterval = globalThis.setInterval;
  const realSetTimeout = globalThis.setTimeout;
  const realClearInterval = globalThis.clearInterval;
  const realRTC = globalThis.RTCPeerConnection;

  class MockDataChannel {
    constructor(label) {
      this.label = label;
      this.readyState = "open";
      this.binaryType = "";
    }
    close() {
      this.readyState = "closed";
    }
    send() {}
  }

  const created = { channels: [], pcConfigs: [] };
  class MockRTCPeerConnection {
    constructor(config) {
      this.config = config;
      this.remoteDescription = null;
      created.pcConfigs.push(config);
    }
    createDataChannel(label) {
      const channel = new MockDataChannel(label);
      created.channels.push(channel);
      return channel;
    }
    close() {}
  }

  const track = {
    addEventListener() {},
    getSettings: () => ({ width: 1280, height: 720 }),
    stop() {},
  };
  const captureStream = { getVideoTracks: () => [track], getTracks: () => [track] };

  globalThis.fetch = async (url) => {
    const target = String(url);
    if (target.includes("/v1/devices/register")) {
      return json(200, { deviceId: "123456789", token: "dev-tok" });
    }
    if (target.includes("/v1/devices/pending")) {
      const next = pendingResponses.shift();
      assert.equal(new URL(target).searchParams.get("all"), "true");
      return next === 204 ? json(204, {}) : json(200, { sessions: [next] });
    }
    // Signaling polls during acceptSession.
    return json(204, {});
  };
  globalThis.RTCPeerConnection = MockRTCPeerConnection;
  // Speed the poll intervals up to 1ms (repeating) so the test does not wait
  // the real 1000/200ms per poll.
  globalThis.setInterval = (fn) => realSetInterval(fn, 1);
  globalThis.setTimeout = (fn, delay) => realSetTimeout(fn, delay === 1000 ? 1 : delay);
  globalThis.clearInterval = realClearInterval;
  navigator.mediaDevices = { getDisplayMedia: async () => captureStream };

  const host = new WebHost({
    relayBaseUrl: "https://relay.example.com",
    onStatus() {},
    onState() {},
    onViewer() {},
  });

  try {
    // Exercise registration, capture, pending selection and explicit transport
    // admission. The production app invitation journey is tested separately.
    await host.registerDevice();
    encoderSupportConfigurations.length = 0;
    await host.startCapture({ width: 1920, height: 1080, fps: 30, bitrate: 1_000_000 });
    assert.ok(encoderSupportConfigurations.length > 0);
    for (const config of encoderSupportConfigurations) {
      assert.equal(config.width, 1280, "probe uses the actual captured width");
      assert.equal(config.height, 720, "probe uses the actual captured height");
      assert.equal(config.bitrate, 1_000_000);
      assert.equal(config.framerate, 30);
    }
    const session = await host.waitForViewer();
    await host.acceptSession(session);

    assert.equal(session.sessionId, "sess-42", "waitForViewer resolves the polled session");
    assert.equal(session.sessionToken, "tok-42", "session carries the relay credential");
    assert.equal(host.currentSessionId, "sess-42", "acceptSession records the session id");
    assert.equal(host.currentSessionToken, "tok-42", "acceptSession records the session token");
    assert.deepEqual(
      created.channels.map((ch) => ch.label),
      [],
      "acceptSession waits for the viewer's offered data channels",
    );
    const video = new MockDataChannel("lumina-video");
    const control = new MockDataChannel("lumina-control");
    host.pc.ondatachannel({ channel: video });
    host.pc.ondatachannel({ channel: control });
    assert.equal(host.videoChannel, video);
    assert.equal(host.controlChannel, control);
    assert.equal(created.pcConfigs.length, 1, "one peer connection for the session");
  } finally {
    host.stop();
    globalThis.fetch = realFetch;
    globalThis.setInterval = realSetInterval;
    globalThis.setTimeout = realSetTimeout;
    globalThis.clearInterval = realClearInterval;
    globalThis.RTCPeerConnection = realRTC;
    delete navigator.mediaDevices;
  }
});
