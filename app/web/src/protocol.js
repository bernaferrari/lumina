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
 */
export const VIDEO_CODEC_STRINGS = {
  H265: ["hvc1.1.6.L93.B0", "hev1.1.6.L93.B0"], // HEVC main profile
  H264: ["avc1.42E01E", "avc1.640028"], // H.264 baseline (low-latency) / high
  AV1: ["av01.0.05M.08"],
  VP9: ["vp09.00.10.08"],
  VP8: ["vp8"],
};

export function mouseMove(x, y) {
  return JSON.stringify({ type: "mouse_move", x, y });
}

export function mouseButton(button, pressed) {
  return JSON.stringify({ type: "mouse_button", button, pressed });
}

export function keyEvent(code, pressed) {
  return JSON.stringify({ type: "key", code, pressed });
}

export function mouseScroll(dx, dy) {
  return JSON.stringify({ type: "mouse_scroll", dx, dy });
}

export function pasteText(text) {
  return JSON.stringify({ type: "paste_text", text });
}

export function textInput(text) {
  return JSON.stringify({ type: "text", text });
}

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

/** Encode an LMNC control frame. */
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

/** Wrap JSON input for lumina-control WebRTC data channel (LMNC + MSG_INPUT). */
export function encodeControlInput(jsonPayload) {
  return encodeControlMessage(MSG_INPUT, new TextEncoder().encode(jsonPayload));
}

/** Request the host display list (MSG_LIST_DISPLAYS). */
export function encodeControlListDisplays() {
  return encodeControlMessage(MSG_LIST_DISPLAYS);
}

/** Switch the streamed display (MSG_SELECT_DISPLAY / 7). */
export function encodeControlSelectDisplay(index) {
  const payload = new TextEncoder().encode(JSON.stringify({ index }));
  return encodeControlMessage(MSG_SELECT_DISPLAY, payload);
}

/**
 * Begin a file transfer (MSG_FILE_START / 2).
 * @param {{ transfer_id: string, file_name: string, total_bytes: number, direction: string, remote_path?: string }} start
 */
export function encodeControlFileStart(start) {
  const payload = new TextEncoder().encode(JSON.stringify(start));
  return encodeControlMessage(MSG_FILE_START, payload);
}

/** Broadcast a collaboration cursor position (MSG_COLLAB_CURSOR / 8). */
export function encodeControlCollabCursor(cursor) {
  const payload = new TextEncoder().encode(JSON.stringify(cursor));
  return encodeControlMessage(MSG_COLLAB_CURSOR, payload);
}

/**
 * Send a bidirectional audio frame (MSG_AUDIO_FRAME / 10).
 * @param {{ timestamp_us?: number, sample_rate?: number, channels?: number, samples: Int16Array | Uint8Array }} frame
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
 * Send a file chunk (MSG_FILE_CHUNK / 3).
 * @param {string} transferId
 * @param {number} offset
 * @param {Uint8Array} data
 * @param {boolean} eof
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