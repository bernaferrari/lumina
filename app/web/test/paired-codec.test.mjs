import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import vm from "node:vm";
import { acknowledgeVideoSession, acceptedVideoSession, DEFAULT_VIDEO_PROFILE, incompatibleVideoCodec } from "../src/session-intent.js";
import { StreamDecoder } from "../src/decoder.js";

function browserWithAllDecoders(t) {
  const previous = globalThis.VideoDecoder;
  const configured = [];
  globalThis.VideoDecoder = class {
    static async isConfigSupported(config) { return { supported: true }; }
    configure(config) { configured.push(config.codec); }
    close() {}
  };
  t.after(() => { globalThis.VideoDecoder = previous; });
  return configured;
}

test("paired decoder selects the authenticated host codec even when other codecs are supported", async t => {
  const configured = browserWithAllDecoders(t);
  const decoder = new StreamDecoder(() => {}, "VP8");
  assert.equal(await decoder.ensure(640, 480), true);
  assert.deepEqual(configured, ["vp8"], "A supported H265 decoder cannot decode the host's VP8 bitstream");
  decoder.close();
});

test("a paired picture cannot configure a decoder before the host reports its codec", async t => {
  const configured = browserWithAllDecoders(t);
  const decoder = new StreamDecoder(() => {});
  assert.equal(await decoder.ensure(640, 480), false);
  assert.deepEqual(configured, []);
});

test("a fixed native host codec outside the viewer offer fails before media readiness", () => {
  const ack = acknowledgeVideoSession(DEFAULT_VIDEO_PROFILE, "H265");
  assert.throws(() => acceptedVideoSession(ack, DEFAULT_VIDEO_PROFILE, ["H264", "VP8"]), {
    name: "CodecError",
    message: /H265 video/,
  });
  assert.equal(acceptedVideoSession(ack, DEFAULT_VIDEO_PROFILE, ["H264", "H265"]).codec, "H265");
});

test("gateway codec mismatch closes the session before enabling controls", () => {
  const source = fs.readFileSync(new URL("../src/app.js", import.meta.url), "utf8");
  const first = source.indexOf("function handleJsonMessage(");
  const next = source.indexOf("\nasync function prepareE2ee(", first + 1);
  let closed = false;
  let status;
  const state = { connected: false };
  const handle = vm.runInNewContext(`(${source.slice(first, next).trim()})`, {
    state, incompatibleVideoCodec,
    disconnect: () => { closed = true; },
    setStatus: (text, tone) => { status = { text, tone }; },
  });
  handle({ type: "connected", video_codec: "AV1" }, () => true, ["VP8"]);
  assert.equal(closed, true);
  assert.equal(state.connected, false);
  assert.equal(status.tone, "error");
  assert.match(status.text, /AV1 video/);
});
