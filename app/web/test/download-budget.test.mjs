import test from "node:test";
import assert from "node:assert/strict";
import { createSessionFiles, DOWNLOAD_LIMITS } from "../src/session-files.js";
import { createDefaultSessionUi } from "../src/session-state.js";

function fixture(t) {
  const previous = globalThis.window;
  globalThis.window = { setTimeout() {} };
  t.after(() => { if (previous === undefined) delete globalThis.window; else globalThis.window = previous; });
  const ui = createDefaultSessionUi(), status = {}, cancelButton = {}, sent = [], writes = [];
  let generation = 0, closed = 0, aborted = 0;
  const writer = { async write(data) { writes.push([...data]); }, async close() { closed++; }, async abort() { aborted++; } };
  const files = createSessionFiles({ getEls: () => ({ fileStatus: status, btnCancelDownloads: cancelButton }), getSessionUi: () => ui,
    captureTransport() { const own = generation; const current = () => own === generation; return { ownsEndpoint: current, isCurrent: current, send: message => { if (current()) sent.push(message); } }; }, setStatus() {},
  });
  return { ui, files, status, cancelButton, writer, writes, sent, get closed() { return closed; }, get aborted() { return aborted; },
    replace() { generation++; },
    start(id, size) { files.handleFileStart({ transfer_id: id, direction: "DOWNLOAD", total_bytes: size, file_name: "test.bin" }); },
    pick: async () => ({ createWritable: async () => writer }),
  };
}

test("oversized buffered download is cancelled before allocating file data", t => {
  const f = fixture(t); f.start("big", DOWNLOAD_LIMITS.fileBytes + 1);
  assert.equal(f.ui.incomingFiles.size, 0); assert.equal(f.sent.length, 1);
  assert.match(f.status.textContent, /memory limit/);
});

test("advertised reservations enforce aggregate and concurrent download limits", t => {
  const f = fixture(t);
  f.start("one", DOWNLOAD_LIMITS.fileBytes); f.start("two", DOWNLOAD_LIMITS.fileBytes); f.start("three", 1);
  assert.equal(f.ui.incomingFiles.size, 2);
  f.files.cancelDownloads(); assert.equal(f.ui.incomingFiles.size, 0);
  for (let i = 0; i < 5; i++) f.start(String(i), 1);
  assert.equal(f.ui.incomingFiles.size, 4);
  assert.equal(f.cancelButton.hidden, false);
});

test("chosen destination streams in order without retaining file chunks and closes only on complete EOF", async t => {
  const f = fixture(t);
  assert.equal(await f.files.prepareDownloadDestination(f.pick), true);
  f.start("stream", 3);
  const incoming = f.ui.incomingFiles.get("stream");
  f.files.handleFileChunk({ transfer_id: "stream", offset: 0, data: Uint8Array.of(1, 2) });
  f.files.handleFileChunk({ transfer_id: "stream", offset: 2, data: Uint8Array.of(3), eof: true });
  await incoming.writeQueue;
  assert.deepEqual(f.writes, [[1, 2], [3]]);
  assert.equal(incoming.chunks.size, 0); assert.equal(f.closed, 1);
  assert.equal(f.ui.incomingFiles.size, 0); assert.match(f.status.textContent, /chosen destination/);
});

test("large streaming destination bypasses memory-size restriction; cancellation aborts its file", async t => {
  const f = fixture(t);
  await f.files.prepareDownloadDestination(f.pick); f.start("large", DOWNLOAD_LIMITS.fileBytes + 1);
  assert.equal(f.ui.incomingFiles.size, 1);
  f.files.cancelDownloads(); await Promise.resolve();
  assert.equal(f.aborted, 1); assert.equal(f.closed, 0); assert.equal(f.ui.incomingFiles.size, 0);
});

test("session replacement cannot consume a prepared destination or commit stale queued writes", async t => {
  const f = fixture(t);
  await f.files.prepareDownloadDestination(f.pick); f.start("stream", 1);
  const incoming = f.ui.incomingFiles.get("stream");
  f.files.handleFileChunk({ transfer_id: "stream", offset: 0, data: Uint8Array.of(1), eof: true });
  f.replace(); f.files.clearFileTransfers(); await incoming.writeQueue;
  assert.deepEqual(f.writes, []); assert.equal(f.closed, 0); assert.equal(f.aborted, 1);
});

test("disk writer failures cancel the transfer and retain visible actionable feedback", async t => {
  const f = fixture(t); f.writer.write = async () => { throw new Error("disk full"); };
  await f.files.prepareDownloadDestination(f.pick); f.start("stream", 1);
  const incoming = f.ui.incomingFiles.get("stream");
  f.files.handleFileChunk({ transfer_id: "stream", offset: 0, data: Uint8Array.of(1), eof: true });
  await incoming.writeQueue;
  assert.equal(f.ui.incomingFiles.size, 0); assert.equal(f.closed, 0);
  assert.match(f.status.textContent, /disk space/); assert.equal(f.sent.length, 1);
});
