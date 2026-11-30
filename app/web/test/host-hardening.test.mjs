import assert from "node:assert/strict";
import test from "node:test";
import { WebHost } from "../src/host.js";

function captureFixture(t) {
  const saved = { encoder: globalThis.VideoEncoder, media: navigator.mediaDevices };
  const streams = [];
  globalThis.VideoEncoder = class {
    static async isConfigSupported(config) {
      return { supported: config.codec.startsWith("avc1") };
    }
  };
  navigator.mediaDevices = {
    async getDisplayMedia() {
      const track = {
        stopped: false,
        addEventListener() {},
        getSettings: () => ({ width: 1280, height: 720 }),
        stop() { this.stopped = true; },
      };
      const stream = { getVideoTracks: () => [track], getTracks: () => [track], track };
      streams.push(stream);
      return stream;
    },
  };
  t.after(() => {
    globalThis.VideoEncoder = saved.encoder;
    if (saved.media === undefined) delete navigator.mediaDevices;
    else navigator.mediaDevices = saved.media;
  });
  return streams;
}

test("starting capture again stops the previous display stream tracks", async (t) => {
  const streams = captureFixture(t);
  const host = new WebHost({ relayBaseUrl: "https://relay.example" });
  t.after(() => host.stop());

  await host.startCapture();
  await host.startCapture();

  assert.equal(streams.length, 2);
  assert.equal(streams[0].track.stopped, true);
  assert.equal(streams[1].track.stopped, false);
  assert.equal(host.displayStream, streams[1]);
});

test("setBitrate ignores zero negative and non-finite values", () => {
  const host = new WebHost({ relayBaseUrl: "https://relay.example" });
  const original = host.bitrate;
  for (const value of [0, -1, NaN, Infinity, -Infinity]) {
    host.setBitrate(value);
    assert.equal(host.bitrate, original);
  }
  host.setBitrate(2_500_000);
  assert.equal(host.bitrate, 2_500_000);
});
