/**
 * Lumina wire protocol — video packets and control-frame encoding.
 *
 * @module web/protocol
 */

import {
  MSG_AUDIO_FRAME,
  MSG_FILE_CHUNK,
  MSG_FILE_START,
  MSG_INPUT,
  MSG_LIST_DISPLAYS,
  MSG_SELECT_DISPLAY,
  MSG_COLLAB_CURSOR,
} from "./control.js";

const CONTROL_MAGIC = [0x4c, 0x4d, 0x4e, 0x43];
// Match native protocol.rs and webrtc.rs. File payloads leave room for the
// transfer identifier and both file/control envelopes within the SCTP cap.
export const MAX_VIDEO_PAYLOAD_BYTES = 8 * 1024 * 1024;
export const VIDEO_PACKET_HEADER_BYTES = 25;
export const MAX_SCTP_MESSAGE_SIZE = 64 * 1024;
const FILE_CHUNK_SIZE = 60 * 1024;

/** @param {ArrayBuffer | ArrayBufferView} buffer */
export function assertControlMessageSize(buffer) {
  if (!(buffer instanceof ArrayBuffer || ArrayBuffer.isView(buffer))
      || buffer.byteLength > MAX_SCTP_MESSAGE_SIZE) {
    throw new RangeError("Control message exceeds the 64 KiB WebRTC limit");
  }
}

/**
 * Parse a Lumina video packet from an `ArrayBuffer`.
 *
 * Layout (little-endian):
 *   [0..4)   magic "LMN1"
 *   [4]      flags  (bit 0 = keyframe, bit 1 = encrypted)
 *   [5..13)  timestamp_us  (u64)
 *   [13..17) width  (u32)
 *   [17..21) height (u32)
 *   [21..25) payload_len (u32)
 *   [25..]   payload
 *
 * @param {ArrayBuffer} buffer Raw packet bytes.
 * @returns {{
 *   keyframe: boolean,
 *   encrypted: boolean,
 *   timestampUs: number,
 *   width: number,
 *   height: number,
 *   payload: ArrayBuffer,
 * } | null} Parsed fields, or `null` when the buffer is too short, the magic is
 *   wrong, or the declared payload length exceeds the buffer.
 */
export function parseVideoPacket(buffer) {
  if (buffer.byteLength < VIDEO_PACKET_HEADER_BYTES) return null;
  const view = new DataView(buffer);
  const magic = String.fromCharCode(
    view.getUint8(0),
    view.getUint8(1),
    view.getUint8(2),
    view.getUint8(3),
  );
  if (magic !== "LMN1") return null;

  const flags = view.getUint8(4);
  if (flags & ~3) return null;
  const timestampUs = Number(view.getBigUint64(5, true));
  const width = view.getUint32(13, true);
  const height = view.getUint32(17, true);
  const payloadLen = view.getUint32(21, true);
  if (!Number.isSafeInteger(timestampUs) || payloadLen > MAX_VIDEO_PAYLOAD_BYTES
      || buffer.byteLength !== VIDEO_PACKET_HEADER_BYTES + payloadLen) return null;

  return {
    keyframe: (flags & 0x01) !== 0,
    encrypted: (flags & 0x02) !== 0,
    timestampUs,
    width,
    height,
    payload: buffer.slice(25, 25 + payloadLen),
  };
}

/**
 * Matches VideoPacket::authenticated_header on native peers.
 * @param {{ keyframe: boolean, encrypted: boolean, timestampUs: number, width: number, height: number, payload?: ArrayBuffer }} packet
 * @param {number} [payloadLength]
 */
export function authenticatedVideoHeader(packet, payloadLength = packet.payload?.byteLength ?? 0) {
  if (!Number.isSafeInteger(packet.timestampUs) || packet.timestampUs < 0 || payloadLength > MAX_VIDEO_PAYLOAD_BYTES) throw new Error("Invalid authenticated video header");
  const header = new Uint8Array(VIDEO_PACKET_HEADER_BYTES);
  header.set([0x4c, 0x4d, 0x4e, 0x31]);
  const view = new DataView(header.buffer);
  view.setUint8(4, (packet.keyframe ? 1 : 0) | (packet.encrypted ? 2 : 0));
  view.setBigUint64(5, BigInt(packet.timestampUs), true);
  view.setUint32(13, packet.width, true);
  view.setUint32(17, packet.height, true);
  view.setUint32(21, payloadLength, true);
  return header;
}

/**
 * Canonical WebCodecs codec strings for each negotiated video codec.
 *
 * H.264 ('avc1.*') is universally HW-decoded in browsers; H.265/HEVC ('hvc1.*' / 'hev1.*')
 * varies (Safari 17+, Chrome on some platforms). Each codec lists probe strings in priority
 * order — the decoder tests `VideoDecoder.isConfigSupported()` and takes the first accepted.
 * The map is intentionally separate from the decoder so the protocol layer owns the codec
 * identity and the decoder only owns the fallback *order*.
 *
 * @type {Record<string, string[]>}
 */
export const VIDEO_CODEC_STRINGS = {
  H265: ["hvc1.1.6.L93.B0", "hev1.1.6.L93.B0"], // HEVC main profile
  H264: ["avc1.42E01E", "avc1.640028"], // H.264 baseline (low-latency) / high
  AV1: ["av01.0.05M.08"],
  VP9: ["vp09.00.10.08"],
  VP8: ["vp8"],
};

/**
 * Encode a mouse-move event as a JSON control string.
 *
 * @param {number} x Pointer X coordinate (host space).
 * @param {number} y Pointer Y coordinate (host space).
 * @param {number} [refWidth]
 * @param {number} [refHeight]
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function mouseMove(x, y, refWidth, refHeight) {
  const reference = refWidth !== undefined && Number.isSafeInteger(refWidth) && refWidth > 0
    && refHeight !== undefined && Number.isSafeInteger(refHeight) && refHeight > 0
    ? { ref_width: refWidth, ref_height: refHeight } : {};
  return JSON.stringify({ type: "mouse_move", x, y, ...reference });
}

/**
 * Encode a mouse-button event as a JSON control string.
 *
 * @param {number} button  Button index (0 = primary/left).
 * @param {boolean} pressed `true` on press, `false` on release.
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function mouseButton(button, pressed) {
  return JSON.stringify({ type: "mouse_button", button, pressed });
}

/**
 * Encode a keyboard event as a JSON control string.
 *
 * @param {string | number} code `KeyboardEvent.code` or numeric key code.
 * @param {boolean} pressed `true` on keydown, `false` on keyup.
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function keyEvent(code, pressed) {
  return JSON.stringify({ type: "key", code, pressed });
}

/**
 * Encode a mouse-scroll event as a JSON control string.
 *
 * @param {number} dx Horizontal scroll delta.
 * @param {number} dy Vertical scroll delta.
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function mouseScroll(dx, dy) {
  return JSON.stringify({ type: "mouse_scroll", dx, dy });
}

/**
 * Encode a paste-text event as a JSON control string.
 *
 * @param {string} text Text to paste on the host clipboard.
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function pasteText(text) {
  return JSON.stringify({ type: "paste_text", text });
}

/**
 * Encode a text-input event (composition/IME) as a JSON control string.
 *
 * @param {string} text Text to inject into the host input field.
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function textInput(text) {
  return JSON.stringify({ type: "text", text });
}

/**
 * Encode an LMNC control frame: 4-byte magic `LMNC`, 1-byte `kind`, 4-byte
 * little-endian payload length, then the payload bytes.
 *
 * @param {number} kind Control message kind (one of the `MSG_*` constants).
 * @param {Uint8Array | ArrayBufferLike} [payloadBytes] Optional payload bytes.
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlMessage(kind, payloadBytes = new Uint8Array(0)) {
  const payload = payloadBytes instanceof Uint8Array ? payloadBytes : new Uint8Array(payloadBytes);
  const buffer = new ArrayBuffer(9 + payload.length);
  const view = new DataView(buffer);
  const bytes = new Uint8Array(buffer);
  bytes.set(CONTROL_MAGIC, 0);
  view.setUint8(4, kind);
  view.setUint32(5, payload.length, true);
  bytes.set(payload, 9);
  return buffer;
}

/**
 * Wrap a JSON input string into an LMNC + `MSG_INPUT` frame for the
 * `lumina-control` WebRTC data channel.
 *
 * @param {string} jsonPayload JSON-encoded input event (e.g. from {@link mouseMove}).
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlInput(jsonPayload) {
  return encodeControlMessage(MSG_INPUT, new TextEncoder().encode(jsonPayload));
}

/**
 * Request the host display list (`MSG_LIST_DISPLAYS`).
 *
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlListDisplays() {
  return encodeControlMessage(MSG_LIST_DISPLAYS, Uint8Array.of(1));
}

/**
 * Switch the streamed display (`MSG_SELECT_DISPLAY` / 7).
 *
 * @param {number} index Zero-based display index.
 * @param {number} [request_id]
 * @param {string} [display_name]
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlSelectDisplay(index, request_id, display_name) {
  const payload = new TextEncoder().encode(JSON.stringify({ index, request_id, display_name, frame_proof: true }));
  return encodeControlMessage(MSG_SELECT_DISPLAY, payload);
}

/**
 * Begin a file transfer (`MSG_FILE_START` / 2).
 *
 * @param {{ transfer_id: string, file_name: string, total_bytes: number, direction: string, remote_path?: string }} start Transfer descriptor.
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlFileStart(start) {
  const payload = new TextEncoder().encode(JSON.stringify(start));
  return encodeControlMessage(MSG_FILE_START, payload);
}

/**
 * Broadcast a collaboration cursor position (`MSG_COLLAB_CURSOR` / 8).
 *
 * @param {object} cursor Cursor descriptor (e.g. `{ x, y, id, name }`).
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlCollabCursor(cursor) {
  const payload = new TextEncoder().encode(JSON.stringify(cursor));
  return encodeControlMessage(MSG_COLLAB_CURSOR, payload);
}

/**
 * Send a bidirectional audio frame (`MSG_AUDIO_FRAME` / 10).
 *
 * @param {{ timestamp_us?: number, sample_rate?: number, channels?: number, samples: Int16Array | Uint8Array }} frame Audio frame.
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlAudioFrame(frame) {
  const samples = frame.samples instanceof Int16Array
    ? new Uint8Array(frame.samples.buffer, frame.samples.byteOffset, frame.samples.byteLength)
    : frame.samples;
  const payload = new TextEncoder().encode(
    JSON.stringify({
      timestamp_us: frame.timestamp_us ?? 0,
      sample_rate: frame.sample_rate ?? 48_000,
      channels: frame.channels ?? 1,
      samples: Array.from(samples),
    }),
  );
  return encodeControlMessage(MSG_AUDIO_FRAME, payload);
}

/**
 * Send a file chunk (`MSG_FILE_CHUNK` / 3).
 *
 * @param {string} transferId  Transfer identifier from the matching `MSG_FILE_START`.
 * @param {number} offset      Byte offset of this chunk within the file.
 * @param {Uint8Array} data    Chunk payload bytes.
 * @param {boolean} eof        `true` when this is the final chunk.
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlFileChunk(transferId, offset, data, eof) {
  const idBytes = new TextEncoder().encode(transferId);
  const buffer = new ArrayBuffer(13 + idBytes.length + data.length);
  const view = new DataView(buffer);
  const bytes = new Uint8Array(buffer);
  view.setUint32(0, idBytes.length, true);
  bytes.set(idBytes, 4);
  view.setBigUint64(4 + idBytes.length, BigInt(offset), true);
  bytes[4 + idBytes.length + 8] = eof ? 1 : 0;
  bytes.set(data, 4 + idBytes.length + 9);
  return encodeControlMessage(MSG_FILE_CHUNK, bytes);
}


export { FILE_CHUNK_SIZE };

/**
 * Cancel an authenticated file transfer (matches native MSG_FILE_CANCEL).
 * @param {string} transferId
 */
export function encodeControlFileCancel(transferId) {
  return encodeControlMessage(56, new TextEncoder().encode(JSON.stringify({ transfer_id: transferId })));
}
