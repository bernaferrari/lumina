/**
 * LuminaFlex wire protocol — video packets and control-frame encoding.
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
const FILE_CHUNK_SIZE = 64 * 1024;

/**
 * Parse a LuminaFlex video packet from an `ArrayBuffer`.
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
  if (buffer.byteLength < 25) return null;
  const view = new DataView(buffer);
  const magic = String.fromCharCode(
    view.getUint8(0),
    view.getUint8(1),
    view.getUint8(2),
    view.getUint8(3),
  );
  if (magic !== "LMN1") return null;

  const flags = view.getUint8(4);
  const timestampUs = Number(view.getBigUint64(5, true));
  const width = view.getUint32(13, true);
  const height = view.getUint32(17, true);
  const payloadLen = view.getUint32(21, true);
  if (buffer.byteLength < 25 + payloadLen) return null;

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
 * @returns {string} JSON string for `encodeControlInput`.
 */
export function mouseMove(x, y) {
  return JSON.stringify({ type: "mouse_move", x, y });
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
 * @param {string} code   `KeyboardEvent.code` (e.g. "KeyA", "Enter").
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
  return encodeControlMessage(MSG_LIST_DISPLAYS);
}

/**
 * Switch the streamed display (`MSG_SELECT_DISPLAY` / 7).
 *
 * @param {number} index Zero-based display index.
 * @returns {ArrayBuffer} The framed control message.
 */
export function encodeControlSelectDisplay(index) {
  const payload = new TextEncoder().encode(JSON.stringify({ index }));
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

// --- ECDHE handshake messages (browser ↔ host key agreement) ---------------
//
// The browser viewer announces an ephemeral P-256 public key as a JSON text
// message on the control channel; the host replies with its own. These mirror
// the ClientHello/ServerHello exchange in rust/lumina-crypto::handshake but
// travel as JSON over the gateway WebSocket rather than length-prefixed binary
// frames, so a browser that cannot run the QUIC handshake still gets a
// forward-secret session. See crypto.js::performEcdheHandshake.
export const MSG_CLIENT_HELLO = 20;
export const MSG_SERVER_HELLO = 21;

/**
 * Encode a ClientHello (the viewer's ephemeral ECDHE public key) as a JSON
 * control-channel text message.
 *
 * @param {string} publicKeyB64 Base64 of the P-256 SPKI public key.
 * @returns {string} JSON text ready to send over the WebSocket.
 */
export function encodeClientHello(publicKeyB64) {
  return JSON.stringify({ type: "client_hello", publicKey: publicKeyB64 });
}

/**
 * Encode a ServerHello (the host's ephemeral ECDHE public key).
 *
 * @param {string} publicKeyB64 Base64 of the P-256 SPKI public key.
 * @returns {string} JSON text ready to send over the WebSocket.
 */
export function encodeServerHello(publicKeyB64) {
  return JSON.stringify({ type: "server_hello", publicKey: publicKeyB64 });
}

/**
 * Decode a ClientHello text message produced by {@link encodeClientHello}.
 *
 * @param {string} text
 * @returns {{ type: "client_hello", publicKey: string } | null}
 */
export function decodeClientHello(text) {
  return decodeHandshakeMessage(text, "client_hello");
}

/**
 * Decode a ServerHello text message produced by {@link encodeServerHello}.
 *
 * @param {string} text
 * @returns {{ type: "server_hello", publicKey: string } | null}
 */
export function decodeServerHello(text) {
  return decodeHandshakeMessage(text, "server_hello");
}

/**
 * Parse and validate a handshake JSON message of the expected type.
 * @param {string} text
 * @param {"client_hello" | "server_hello"} expectedType
 * @returns {{ type: string, publicKey: string } | null}
 */
function decodeHandshakeMessage(text, expectedType) {
  try {
    const msg = JSON.parse(text);
    if (
      msg &&
      typeof msg === "object" &&
      msg.type === expectedType &&
      typeof msg.publicKey === "string" &&
      msg.publicKey.length > 0
    ) {
      return { type: msg.type, publicKey: msg.publicKey };
    }
  } catch {
    // not valid JSON — not a handshake message
  }
  return null;
}

export { FILE_CHUNK_SIZE };
