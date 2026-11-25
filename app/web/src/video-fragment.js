// Native-compatible WebRTC video framing (video_fragment.rs): LMF1 + total
// u32 LE + chunk index u16 LE + final flag + payload, at most 60 KiB per message.
import { MAX_SCTP_MESSAGE_SIZE, MAX_VIDEO_PAYLOAD_BYTES, VIDEO_PACKET_HEADER_BYTES } from "./protocol.js";

export const MAX_CHUNK_MESSAGE = 60 * 1024;
export const MAX_REASSEMBLED_BYTES = MAX_VIDEO_PAYLOAD_BYTES + VIDEO_PACKET_HEADER_BYTES;
const HEADER_BYTES = 11;
const CHUNK_PAYLOAD_BYTES = MAX_CHUNK_MESSAGE - HEADER_BYTES;
const MAGIC = [0x4c, 0x4d, 0x46, 0x31];

/** @param {unknown} buffer */
function bytesOf(buffer) {
  if (buffer instanceof ArrayBuffer) return new Uint8Array(buffer);
  if (ArrayBuffer.isView(buffer)) return new Uint8Array(buffer.buffer, buffer.byteOffset, buffer.byteLength);
  return null;
}

/**
 * Split a video frame to the same message boundaries as native send_video.
 * @param {ArrayBuffer | ArrayBufferView} buffer
 * @returns {Generator<ArrayBuffer | ArrayBufferView, void, unknown>}
 */
export function* fragmentVideoFrame(buffer) {
  const bytes = bytesOf(buffer);
  if (!bytes || bytes.length > MAX_REASSEMBLED_BYTES) throw new RangeError("Video frame exceeds the supported size");
  if (bytes.length <= MAX_CHUNK_MESSAGE) {
    yield buffer;
    return;
  }
  for (let offset = 0, index = 0; offset < bytes.length; offset += CHUNK_PAYLOAD_BYTES, index++) {
    const payload = bytes.subarray(offset, offset + CHUNK_PAYLOAD_BYTES);
    const message = new Uint8Array(HEADER_BYTES + payload.length);
    message.set(MAGIC);
    const header = new DataView(message.buffer);
    header.setUint32(4, bytes.length, true);
    header.setUint16(8, index, true);
    header.setUint8(10, offset + payload.length === bytes.length ? 1 : 0);
    message.set(payload, HEADER_BYTES);
    yield message.buffer;
  }
}

/** One bounded in-flight frame; malformed or superseded partials are dropped. */
export class VideoFrameReassembler {
  constructor() { this.reset(); }

  reset() {
    this.buffer = null;
    this.expectedLength = 0;
    this.nextIndex = 0;
    this.offset = 0;
  }

  /**
   * @param {ArrayBuffer | ArrayBufferView} message
   * @returns {ArrayBuffer | null}
   */
  push(message) {
    const bytes = bytesOf(message);
    if (!bytes) { this.reset(); return null; }
    const fragmented = bytes.length >= 4 && MAGIC.every((byte, index) => bytes[index] === byte);
    if (!fragmented) {
      this.reset();
      if (bytes.length > MAX_SCTP_MESSAGE_SIZE) return null;
      return message instanceof ArrayBuffer ? message : bytes.slice().buffer;
    }
    if (bytes.length < HEADER_BYTES || bytes.length > MAX_CHUNK_MESSAGE) {
      this.reset(); return null;
    }
    const header = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    const total = header.getUint32(4, true);
    const index = header.getUint16(8, true);
    const flags = header.getUint8(10);
    const payload = bytes.subarray(HEADER_BYTES);
    const count = Math.ceil(total / CHUNK_PAYLOAD_BYTES);
    // Valid native fragments have full non-final chunks. Deriving the offset
    // bounds indexes/counts before allocation and prevents partial growth.
    const offset = index * CHUNK_PAYLOAD_BYTES;
    const expectedPayload = Math.min(CHUNK_PAYLOAD_BYTES, total - offset);
    const final = flags === 1;
    if (total === 0 || total > MAX_REASSEMBLED_BYTES || index >= count
        || flags > 1 || payload.length !== expectedPayload || final !== (index === count - 1)) {
      this.reset(); return null;
    }
    if (index === 0) {
      this.reset();
      this.expectedLength = total;
      this.buffer = new Uint8Array(total);
    }
    if (!this.buffer || total !== this.expectedLength || index !== this.nextIndex
        || offset !== this.offset || this.offset + payload.length > total) {
      this.reset(); return null;
    }
    this.buffer.set(payload, this.offset);
    this.offset += payload.length;
    this.nextIndex++;
    if (!final) return null;
    const complete = this.buffer.buffer;
    this.reset();
    return complete;
  }
}
