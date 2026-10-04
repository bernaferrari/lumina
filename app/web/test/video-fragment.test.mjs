import { test } from "node:test";
import assert from "node:assert/strict";
import { fragmentVideoFrame, VideoFrameReassembler, MAX_CHUNK_MESSAGE, MAX_REASSEMBLED_BYTES } from "../src/video-fragment.js";
import { MAX_SCTP_MESSAGE_SIZE, MAX_VIDEO_PAYLOAD_BYTES, parseVideoPacket } from "../src/protocol.js";

function fragments(fill = 0x5a) {
  const frame = new Uint8Array(70 * 1024).fill(fill);
  // Literal native-compatible header: total71680, index0/nonfinal or1/final.
  const first = new Uint8Array(60 * 1024);
  first.set([0x4c, 0x4d, 0x46, 0x31, 0x00, 0x18, 0x01, 0x00, 0, 0, 0]);
  first.set(frame.subarray(0, 61429), 11);
  const second = new Uint8Array(11 + frame.length - 61429);
  second.set([0x4c, 0x4d, 0x46, 0x31, 0x00, 0x18, 0x01, 0x00, 1, 0, 1]);
  second.set(frame.subarray(61429), 11);
  return { frame: frame.buffer, chunks: [first.buffer, second.buffer] };
}

test("sender and receiver match literal native fragment boundaries and bytes", () => {
  const fixture = fragments();
  const emitted = [...fragmentVideoFrame(fixture.frame)];
  assert.deepEqual(emitted, fixture.chunks);
  assert.ok(emitted.every((chunk) => chunk.byteLength <= MAX_CHUNK_MESSAGE));
  const receiver = new VideoFrameReassembler();
  assert.equal(receiver.push(fixture.chunks[0]), null);
  assert.deepEqual(receiver.push(fixture.chunks[1]), fixture.frame);
  assert.equal(receiver.buffer, null, "complete frame transfers ownership without retaining its buffer");
});

test("raw small frames pass without a copy and replace any partial frame", () => {
  const receiver = new VideoFrameReassembler();
  const fixture = fragments();
  receiver.push(fixture.chunks[0]);
  const raw = new Uint8Array([0x4c, 0x4d, 0x4e, 0x31]).buffer;
  assert.equal(receiver.push(raw), raw);
  assert.equal(receiver.buffer, null);
  assert.equal(receiver.push(fixture.chunks[1]), null);
  assert.equal([...fragmentVideoFrame(raw)][0], raw);
});

test("new chunk zero supersedes a partial; explicit teardown drops it", () => {
  const receiver = new VideoFrameReassembler();
  const first = fragments(1);
  const second = fragments(2);
  receiver.push(first.chunks[0]);
  receiver.push(second.chunks[0]);
  assert.deepEqual(receiver.push(second.chunks[1]), second.frame);
  receiver.push(first.chunks[0]);
  receiver.reset();
  assert.equal(receiver.buffer, null);
  assert.equal(receiver.push(first.chunks[1]), null);
});

test("malformed lengths, counts, flags and partials never retain or publish a frame", () => {
  const fixture = fragments();
  const corruptions = [
    (view) => view.setUint32(4, 0, true),
    (view) => view.setUint32(4, MAX_REASSEMBLED_BYTES + 1, true),
    (view) => view.setUint32(4, 1, true), // first payload exceeds declared total
    (view) => view.setUint16(8, 65535, true),
    (view) => view.setUint8(10, 2),
    (view) => view.setUint8(10, 1), // premature final
  ];
  for (const corrupt of corruptions) {
    const receiver = new VideoFrameReassembler();
    const chunk = fixture.chunks[0].slice(0);
    corrupt(new DataView(chunk));
    assert.equal(receiver.push(chunk), null);
    assert.equal(receiver.buffer, null);
  }
  for (const corrupt of [
    (view) => view.setUint32(4, 71681, true), // continuation total mismatch
    (view) => view.setUint16(8, 2, true), // skipped index
    (view) => view.setUint8(10, 0), // final flag missing
  ]) {
    const receiver = new VideoFrameReassembler();
    receiver.push(fixture.chunks[0]);
    const chunk = fixture.chunks[1].slice(0);
    corrupt(new DataView(chunk));
    assert.equal(receiver.push(chunk), null);
    assert.equal(receiver.buffer, null);
    assert.equal(receiver.push(fixture.chunks[1]), null);
  }
  for (const malformed of [
    fixture.chunks[0].slice(0, 10),
    fixture.chunks[0].slice(0, 11),
    fixture.chunks[0].slice(0, MAX_CHUNK_MESSAGE - 1),
    new Uint8Array([...new Uint8Array(fixture.chunks[0]), 0]).buffer,
    null,
  ]) {
    const receiver = new VideoFrameReassembler();
    receiver.push(fixture.chunks[0]);
    assert.equal(receiver.push(malformed), null);
    assert.equal(receiver.buffer, null);
  }
});

test("one incomplete frame and all sender/raw-receiver inputs obey native caps", () => {
  const receiver = new VideoFrameReassembler();
  const fixture = fragments();
  receiver.push(fixture.chunks[0]);
  assert.equal(receiver.buffer.byteLength, 71680);
  assert.ok(receiver.buffer.byteLength <= MAX_REASSEMBLED_BYTES);
  assert.throws(() => [...fragmentVideoFrame(new ArrayBuffer(MAX_REASSEMBLED_BYTES + 1))], RangeError);
  assert.equal(receiver.push(new ArrayBuffer(MAX_SCTP_MESSAGE_SIZE + 1)), null);
  assert.equal(receiver.buffer, null);
  const packet = new ArrayBuffer(MAX_REASSEMBLED_BYTES + 1);
  new Uint8Array(packet).set([0x4c, 0x4d, 0x4e, 0x31]);
  new DataView(packet).setUint32(21, MAX_VIDEO_PAYLOAD_BYTES + 1, true);
  assert.equal(parseVideoPacket(packet), null);
});

test("typed views honor byte offsets without copying padding into the frame", () => {
  const receiver = new VideoFrameReassembler();
  const fixture = fragments();
  let complete;
  for (const fragment of fixture.chunks) {
    const padded = new Uint8Array(fragment.byteLength + 16);
    padded.set(new Uint8Array(fragment), 8);
    complete = receiver.push(padded.subarray(8, -8));
  }
  assert.deepEqual(complete, fixture.frame);
});
