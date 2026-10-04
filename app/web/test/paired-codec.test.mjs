import { test } from "node:test";
import assert from "node:assert/strict";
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
