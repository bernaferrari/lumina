import { test } from "node:test";
import assert from "node:assert/strict";
import { createSessionFiles } from "../src/session-files.js";
import { createDefaultSessionUi } from "../src/session-state.js";

function fixture(t, total = 3) {
  const ui = createDefaultSessionUi();
  const status = {};
  const saved = [];
  t.mock.method(URL, "createObjectURL", blob => { saved.push(blob); return "blob:test"; });
  t.mock.method(URL, "revokeObjectURL", () => {});
  for (const [name, value] of Object.entries({
    document: { createElement: () => ({ click() {} }) },
    window: { setTimeout() {} },
  })) {
    const old = Object.getOwnPropertyDescriptor(globalThis, name);
    Object.defineProperty(globalThis, name, { configurable: true, value });
    t.after(() => old ? Object.defineProperty(globalThis, name, old) : delete globalThis[name]);
  }
  const files = createSessionFiles({ getEls: () => ({ fileStatus: status }), getSessionUi: () => ui });
  files.handleFileStart({ transfer_id: "one", direction: "DOWNLOAD", file_name: "sample.bin", total_bytes: total });
  return { files, ui, status, saved,
    chunk: data => files.handleFileChunk({ transfer_id: "one", ...data }) };
}

test("gateway empty file is saved on its empty base64 EOF", t => {
  const f = fixture(t, 0);
  f.chunk({ offset: 0, data_b64: "", eof: true });
  assert.equal(f.saved.length, 1);
  assert.equal(f.saved[0].size, 0);
  assert.equal(f.ui.incomingFiles.size, 0);
});

test("a separate empty EOF completes all received bytes", async t => {
  const f = fixture(t);
  f.chunk({ offset: 0, data_b64: "AQID", eof: false });
  f.chunk({ offset: 3, data_b64: "", eof: true });
  assert.equal(f.saved.length, 1);
  assert.deepEqual([...new Uint8Array(await f.saved[0].arrayBuffer())], [1, 2, 3]);
});

for (const [name, chunks] of [
  ["missing prefix", [{ offset: 2, data: Uint8Array.of(3), eof: true }]],
  ["truncated EOF", [{ offset: 0, data: Uint8Array.of(1), eof: true }]],
  ["overlap", [{ offset: 0, data: Uint8Array.of(1, 2) }, { offset: 1, data: Uint8Array.of(2, 3), eof: true }]],
  ["oversized chunk", [{ offset: 0, data: Uint8Array.of(1, 2, 3, 4), eof: true }]],
  ["invalid base64", [{ offset: 0, data_b64: "!", eof: true }]],
]) {
  test(`rejects ${name} without saving a corrupt download or throwing`, t => {
    const f = fixture(t);
    for (const chunk of chunks) assert.doesNotThrow(() => f.chunk(chunk));
    assert.equal(f.saved.length, 0);
    assert.equal(f.ui.incomingFiles.size, 0);
    assert.match(f.status.textContent, /Couldn’t receive/);
  });
}

test("valid binary chunks preserve bytes and complete normally", async t => {
  const f = fixture(t);
  f.chunk({ offset: 0, data: Uint8Array.of(1, 2), eof: false });
  f.chunk({ offset: 2, data: Uint8Array.of(3), eof: true });
  assert.equal(f.saved.length, 1);
  assert.deepEqual([...new Uint8Array(await f.saved[0].arrayBuffer())], [1, 2, 3]);
});

for (const total of [-1, 1.5, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
  test(`invalid advertised size ${total} is rejected before buffering`, t => {
    const f = fixture(t, total);
    assert.equal(f.ui.incomingFiles.size, 0);
    assert.match(f.status.textContent, /Couldn’t receive/);
  });
}


for (const state of ["failed", "cancelled"]) {
  test(`sender ${state} retires buffered incoming data`, t => {
    const f = fixture(t);
    f.chunk({ offset: 0, data: Uint8Array.of(1), eof: false });
    f.files.handleFileAck({ transfer_id: "one", state, bytes_received: 0, total_bytes: 0 });
    assert.equal(f.ui.incomingFiles.size, 0);
    assert.equal(f.saved.length, 0);
    assert.match(f.status.textContent, /Cancelled|Couldn’t receive/);
  });
}
