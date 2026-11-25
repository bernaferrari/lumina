export const MSG_CLIPBOARD = 1;
export const MSG_FILE_START = 2;
export const MSG_FILE_CHUNK = 3;
export const MSG_FILE_ACK = 4;
export const MSG_LIST_DISPLAYS = 5;
export const MSG_DISPLAY_LIST = 6;
export const MSG_SELECT_DISPLAY = 7;
export const MSG_COLLAB_CURSOR = 8;
export const MSG_COLLAB_PARTICIPANT = 9;
export const MSG_AUDIO_FRAME = 10;
export const MSG_INPUT = 13;
export const MSG_DISPLAY_SELECTION = 61;

const CONTROL_MAGIC = "LMNC";
/**
 * Opus frames are decoded with the browser's WebCodecs `AudioDecoder`. The
 * viewer runs under `script-src 'self'`, so it never imports a decoder from a
 * third-party CDN; browsers without WebCodecs Opus support drop audio frames.
 *
 * @type {{ key: string, decoder: AudioDecoder, pending: { resolve: (planes: Float32Array[]) => void, reject: (error: unknown) => void }[] } | null}
 */
let opusDecoder = null;
const MAX_PENDING_AUDIO_FRAMES = 64;
const AUDIO_DECODE_TIMEOUT_MS = 1000;

/**
 * @param {typeof opusDecoder} state
 * @param {unknown} error
 */
function closeOpusDecoder(state, error) {
  if (!state) return;
  if (opusDecoder === state) opusDecoder = null;
  for (const waiter of state.pending.splice(0)) waiter.reject(error);
  if (state.decoder?.state !== "closed") state.decoder?.close();
}

/** Retire queued audio at session teardown; it must not survive into a new host. */
export function resetControlAudio() {
  closeOpusDecoder(opusDecoder, new Error("Audio session ended"));
}

/**
 * @param {number} sampleRate
 * @param {number} channels
 */
function getOpusDecoder(sampleRate, channels) {
  const key = `${sampleRate}:${channels}`;
  if (opusDecoder?.key === key && opusDecoder.decoder.state === "configured") return opusDecoder;
  if (typeof AudioDecoder !== "function" || typeof EncodedAudioChunk !== "function") {
    throw new Error("WebCodecs AudioDecoder is unavailable");
  }
  closeOpusDecoder(opusDecoder, new Error("Audio format changed"));
  /** @type {NonNullable<typeof opusDecoder>} */
  const state = { key, pending: [], decoder: /** @type {any} */ (null) };
  state.decoder = new AudioDecoder({
    output(data) {
      const waiter = state.pending.shift();
      try {
        const planes = [];
        for (let ch = 0; ch < data.numberOfChannels; ch += 1) {
          const plane = new Float32Array(data.numberOfFrames);
          data.copyTo(plane, { planeIndex: ch, format: "f32-planar" });
          planes.push(plane);
        }
        waiter?.resolve(planes);
      } catch (error) {
        waiter?.reject(error);
      } finally {
        data.close();
      }
    },
    error(error) {
      closeOpusDecoder(state, error);
    },
  });
  try {
    state.decoder.configure({ codec: "opus", sampleRate, numberOfChannels: channels });
  } catch (error) {
    closeOpusDecoder(state, error);
    throw error;
  }
  opusDecoder = state;
  return state;
}

/**
 * Decode one Opus packet (every Opus packet is independently decodable).
 * @param {Uint8Array} bytes
 * @param {number} sampleRate
 * @param {number} channels
 * @param {number} timestampUs
 * @returns {Promise<Float32Array[]>}
 */
function decodeOpus(bytes, sampleRate, channels, timestampUs) {
  const state = getOpusDecoder(sampleRate, channels);
  if (state.pending.length >= MAX_PENDING_AUDIO_FRAMES) {
    closeOpusDecoder(state, new Error("Audio decoder fell behind"));
    return Promise.reject(new Error("Audio decoder fell behind"));
  }
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => closeOpusDecoder(state, new Error("Audio decoder timed out")), AUDIO_DECODE_TIMEOUT_MS);
    const waiter = {
      /** @param {Float32Array[]} value */
      resolve(value) { clearTimeout(timer); resolve(value); },
      /** @param {unknown} error */
      reject(error) { clearTimeout(timer); reject(error); },
    };
    state.pending.push(waiter);
    try {
      state.decoder.decode(new EncodedAudioChunk({ type: "key", timestamp: timestampUs, data: bytes }));
    } catch (error) {
      // The rejected packet must not consume the next packet's decoded output.
      state.pending.splice(state.pending.indexOf(waiter), 1);
      waiter.reject(error);
    }
  });
}

/**
 * @param {ArrayBuffer} buffer
 * @returns {{ kind: number, payload: Uint8Array } | null}
 */
export function parseControlEnvelope(buffer) {
  if (!(buffer instanceof ArrayBuffer) || buffer.byteLength < 9) return null;
  const view = new DataView(buffer);
  const magic = String.fromCharCode(
    view.getUint8(0),
    view.getUint8(1),
    view.getUint8(2),
    view.getUint8(3),
  );
  if (magic !== CONTROL_MAGIC) return null;
  const kind = view.getUint8(4);
  const payloadLen = view.getUint32(5, true);
  if (buffer.byteLength < 9 + payloadLen) return null;
  return {
    kind,
    payload: new Uint8Array(buffer, 9, payloadLen),
  };
}

/**
 * @param {unknown} value
 * @returns {Uint8Array}
 */
function samplesToBytes(value) {
  if (value instanceof Uint8Array) return value;
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  if (Array.isArray(value)) {
    return Uint8Array.from(value, (byte) => byte & 0xff);
  }
  if (typeof value === "string") {
    const binary = atob(value);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  }
  return new Uint8Array(0);
}

/**
 * @param {Float32Array[]} channelData
 * @param {number} channels
 * @returns {Int16Array}
 */
function floatChannelsToInt16(channelData, channels) {
  const frameCount = channelData[0]?.length ?? 0;
  if (frameCount <= 0) return new Int16Array(0);
  const out = new Int16Array(frameCount * channels);
  for (let ch = 0; ch < channels; ch += 1) {
    const src = channelData[ch] ?? channelData[0];
    for (let i = 0; i < frameCount; i += 1) {
      const sample = Math.max(-1, Math.min(1, src[i]));
      out[i * channels + ch] = sample < 0 ? sample * 32768 : sample * 32767;
    }
  }
  return out;
}

/**
 * @param {Uint8Array} payload
 * @returns {{ transfer_id: string, offset: number, eof: boolean, data: Uint8Array } | null}
 */
export function parseFileChunkPayload(payload) {
  if (payload.byteLength < 13) return null;
  const view = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
  const idLen = view.getUint32(0, true);
  if (payload.byteLength < 4 + idLen + 9) return null;
  const transferId = new TextDecoder().decode(payload.slice(4, 4 + idLen));
  const offsetStart = 4 + idLen;
  const offset = Number(view.getBigUint64(offsetStart, true));
  const eof = payload[offsetStart + 8] !== 0;
  const data = payload.slice(offsetStart + 9);
  return { transfer_id: transferId, offset, eof, data };
}

/**
 * @param {Uint8Array} payload
 * @returns {Promise<{ type: string, [key: string]: unknown } | null>}
 */
async function decodeAudioPayload(payload) {
  let frame;
  try {
    frame = JSON.parse(new TextDecoder().decode(payload));
  } catch {
    return null;
  }
  const sampleRate = Number(frame.sample_rate ?? 48_000);
  const channels = Number(frame.channels ?? 2);
  const opusBytes = samplesToBytes(frame.samples);
  if (!opusBytes.length) return null;

  try {
    const timestampUs = Number(frame.timestamp_us ?? 0);
    const channelData = await decodeOpus(opusBytes, sampleRate, channels, timestampUs);
    if (!channelData[0]?.length) return null;
    const pcm = floatChannelsToInt16(channelData, channels);
    return {
      type: "audio_pcm",
      timestamp_us: timestampUs,
      sample_rate: sampleRate,
      channels,
      pcm,
    };
  } catch (error) {
    console.warn("opus decode failed", error);
    return null;
  }
}

/**
 * Decode a lumina-control LMNC frame into a typed session event.
 * @param {ArrayBuffer} buffer
 * @returns {Promise<{ type: string, [key: string]: unknown } | null>}
 */
export async function decodeControlMessage(buffer) {
  const envelope = parseControlEnvelope(buffer);
  if (!envelope) return null;

  const { kind, payload } = envelope;
  const text = () => new TextDecoder().decode(payload);

  switch (kind) {
    case MSG_CLIPBOARD: {
      try {
        const data = JSON.parse(text());
        if (!data?.text) return null;
        return { type: "clipboard", text: data.text };
      } catch {
        return null;
      }
    }
    case MSG_DISPLAY_LIST: {
      try {
        const displays = JSON.parse(text());
        if (!Array.isArray(displays)) return null;
        return { type: "displays", displays };
      } catch {
        return null;
      }
    }
    case MSG_DISPLAY_SELECTION: {
      try {
        const { index, request_id, accepted } = JSON.parse(text());
        return { type: "display_selection", index, request_id, accepted };
      } catch {
        return null;
      }
    }
    case MSG_COLLAB_CURSOR: {
      try {
        const cursor = JSON.parse(text());
        return { type: "collab_cursor", ...cursor };
      } catch {
        return null;
      }
    }
    case MSG_COLLAB_PARTICIPANT: {
      try {
        const participant = JSON.parse(text());
        return { type: "collab_participant", ...participant };
      } catch {
        return null;
      }
    }
    case MSG_FILE_START: {
      try {
        const start = JSON.parse(text());
        return { type: "file_start", ...start };
      } catch {
        return null;
      }
    }
    case MSG_FILE_CHUNK: {
      const chunk = parseFileChunkPayload(payload);
      if (!chunk) return null;
      return { type: "file_chunk", ...chunk };
    }
    case MSG_FILE_ACK: {
      try {
        const ack = JSON.parse(text());
        return { type: "file_ack", ...ack };
      } catch {
        return null;
      }
    }
    case MSG_AUDIO_FRAME:
      return decodeAudioPayload(payload);
    default:
      return null;
  }
}