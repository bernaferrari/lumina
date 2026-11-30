/**
 * Video packet framing, WebCodecs codec negotiation, and encoding loop for WebHost.
 */

import { parseVideoPacket, VIDEO_CODEC_STRINGS, MAX_VIDEO_PAYLOAD_BYTES, authenticatedVideoHeader } from "./protocol.js";
import { fragmentVideoFrame } from "./video-fragment.js";
import { CodecError } from "./errors.js";

export const DEFAULT_BITRATE = 4_000_000;
export const DEFAULT_FPS = 30;

/** @type {Record<"quality" | "balanced" | "data-saver", { bitrate: number, fps: number }>} */
export const QUALITY_PRESETS = {
  quality: { bitrate: 8_000_000, fps: 30 },
  balanced: { bitrate: 4_000_000, fps: 30 },
  "data-saver": { bitrate: 1_500_000, fps: 15 },
};

/**
 * Codec-specific bitstream format options so keyframes carry in-band parameter sets.
 * @param {string} name
 * @returns {Partial<VideoEncoderConfig>}
 */
export function bitstreamOptions(name) {
  // Lumina carries no out-of-band decoder description; key chunks need parameter sets.
  if (name === "H264") return { avc: { format: "annexb" } };
  if (name === "H265") return /** @type {Partial<VideoEncoderConfig>} */ ({ hevc: { format: "annexb" } });
  return {};
}

/**
 * Pick the best codec the browser's VideoEncoder supports.
 * Order matches the native negotiation: H265 -> H264 -> AV1 -> VP9 -> VP8.
 *
 * @param {{ width: number, height: number, bitrate?: number, framerate?: number, latencyMode?: LatencyMode }} config
 * @param {string[] | null} [allowed]
 * @returns {Promise<{ name: string, codec: string } | null>}
 */
export async function pickEncoderCodec(config, allowed = null) {
  if (typeof VideoEncoder === "undefined") {
    throw new CodecError("WebCodecs VideoEncoder is not supported in this browser");
  }
  for (const [name, codecs] of Object.entries(VIDEO_CODEC_STRINGS)) {
    if (allowed && !allowed.includes(name)) continue;
    for (const codec of codecs) {
      try {
        const support = await VideoEncoder.isConfigSupported({
          ...config,
          codec,
          ...bitstreamOptions(name),
        });
        if (support.supported) {
          return { name, codec };
        }
      } catch {
        // try next
      }
    }
  }
  return null;
}

/**
 * Build a Lumina video packet matching parseVideoPacket in protocol.js.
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
 * @param {number} width
 * @param {number} height
 * @param {number} timestampUs
 * @param {boolean} keyframe
 * @param {Uint8Array | ArrayBuffer} payload
 * @param {boolean} [encrypted=false]
 * @returns {ArrayBuffer}
 */
export function buildVideoPacket(width, height, timestampUs, keyframe, payload, encrypted = false) {
  const headerLen = 25;
  const payloadBytes = payload instanceof Uint8Array ? payload : new Uint8Array(payload);
  const packet = new Uint8Array(headerLen + payloadBytes.byteLength);
  const view = new DataView(packet.buffer);
  // magic "LMN1"
  packet[0] = 0x4c; // L
  packet[1] = 0x4d; // M
  packet[2] = 0x4e; // N
  packet[3] = 0x31; // 1
  // flags: bit 0 = keyframe, bit 1 = encrypted
  view.setUint8(4, (keyframe ? 0x01 : 0x00) | (encrypted ? 0x02 : 0));
  // timestamp (u64 LE): tolerate floating-point performance/VideoFrame timestamps.
  const normalizedTimestamp = typeof timestampUs === "bigint"
    ? (timestampUs < 0n ? 0n : timestampUs)
    : BigInt(Math.max(0, Math.trunc(Number.isFinite(timestampUs) ? timestampUs : 0)));
  view.setBigUint64(5, normalizedTimestamp, true);
  // width, height (u32 LE)
  view.setUint32(13, width, true);
  view.setUint32(17, height, true);
  // payload length (u32 LE)
  view.setUint32(21, payloadBytes.byteLength, true);
  // payload
  packet.set(payloadBytes, headerLen);
  return packet.buffer;
}

/**
 * Verify the {@link buildVideoPacket} format round-trips through
 * {@link parseVideoPacket}. Intended as a self-test of the wire format.
 *
 * @returns {boolean} `true` when a synthetic packet parses back with the expected dimensions.
 */
export function verifyPacketFormat() {
  const testPayload = new Uint8Array([1, 2, 3, 4]);
  const packet = buildVideoPacket(1920, 1080, 123456, true, testPayload);
  const parsed = parseVideoPacket(packet);
  return parsed !== null && parsed.width === 1920 && parsed.height === 1080;
}

/**
 * Compute target encoder dimensions, bitrate, and framerate bounded by the negotiated profile.
 *
 * @param {MediaTrackSettings | undefined | null} settings
 * @param {{ max_width: number, max_height: number, max_fps: number, bitrate_kbps: number }} profile
 * @param {{ bitrate: number, fps: number }} targets
 * @returns {{ width: number, height: number, bitrate: number, framerate: number, latencyMode: LatencyMode }}
 */
export function computeEncoderSettings(settings, profile, { bitrate, fps }) {
  const sourceWidth = settings?.width || 1920;
  const sourceHeight = settings?.height || 1080;
  const scale = Math.min(1, profile.max_width / sourceWidth, profile.max_height / sourceHeight);
  return {
    width: Math.max(2, Math.floor(sourceWidth * scale / 2) * 2),
    height: Math.max(2, Math.floor(sourceHeight * scale / 2) * 2),
    bitrate: Math.min(bitrate, profile.bitrate_kbps * 1000),
    framerate: Math.min(fps, profile.max_fps),
    latencyMode: "realtime",
  };
}

/**
 * Build a complete WebCodecs `VideoEncoderConfig` from track settings, profile, and chosen codec.
 *
 * @param {MediaTrackSettings | undefined | null} settings
 * @param {{ max_width: number, max_height: number, max_fps: number, bitrate_kbps: number }} profile
 * @param {{ name: string, codec: string }} codecChoice
 * @param {{ bitrate: number, fps: number }} targets
 * @returns {VideoEncoderConfig}
 */
export function buildEncoderConfiguration(settings, profile, codecChoice, targets) {
  return {
    ...computeEncoderSettings(settings, profile, targets),
    codec: codecChoice.codec,
    ...bitstreamOptions(codecChoice.name),
  };
}

/**
 * Start the encoding loop: read frames from the capture stream, encode via
 * WebCodecs, and send packets via the data channel. No-op if already running.
 *
 * @param {any} host
 * @returns {void}
 */
export function startHostEncodingLoop(host) {
  if (host.frameLoopActive || !host.negotiatedProfile || !host.codecChoice) return;
  host.frameLoopActive = true;
  const pc = host.pc;

  const track = host.displayStream?.getVideoTracks()[0];
  if (!track) {
    host.frameLoopActive = false;
    host.onStatus("No video track available", true);
    return;
  }

  host.videoNeedsKeyframe = true;
  host.forceKeyframe = true;
  const processor = new MediaStreamTrackProcessor({ track });
  const reader = processor.readable.getReader();
  host.frameReader = reader;

  const encoder = new VideoEncoder({
    output: (chunk, metadata) => {
      if (host.pc !== pc || host.encoder !== encoder || !host.frameLoopActive) return;
      host.sendEncodedChunk(chunk, metadata ?? null);
    },
    error: (e) => {
      if (host.pc !== pc || host.encoder !== encoder) return;
      host.onStatus(`Encoder error: ${e.message}`, true);
      host.frameLoopActive = false;
    },
  });
  host.encoder = encoder;

  const config = host.encoderConfiguration();
  host.encodedSize = { width: config.width, height: config.height };
  encoder.configure(config);
  /** @type {OffscreenCanvas | null} */
  let scaleCanvas = null;
  let lastEncodedTimestamp = -Infinity;

  host.onStatus(`Encoding with ${host.codecChoice.name} at ${(host.effectiveBitrate / 1_000_000).toFixed(1)} Mbps`);

  const loop = async () => {
    try {
      while (host.frameLoopActive && host.pc === pc && host.encoder === encoder) {
        const { value: frame, done } = await reader.read();
        if (done) break;
        if (!host.frameLoopActive || host.pc !== pc || host.encoder !== encoder) {
          frame.close();
          break;
        }
        try {
          if (encoder.state === "configured" && encoder.encodeQueueSize <= 1
              && frame.timestamp - lastEncodedTimestamp >= 1_000_000 / Math.min(host.fps, host.negotiatedProfile.max_fps)) {
            const keyFrame = host.forceKeyframe;
            if (host.forceKeyframe) host.forceKeyframe = false;
            let encodedFrame = frame;
            try {
              if (frame.displayWidth !== config.width || frame.displayHeight !== config.height) {
                scaleCanvas ??= new OffscreenCanvas(config.width, config.height);
                const ctx = scaleCanvas.getContext("2d");
                ctx?.drawImage(frame, 0, 0, config.width, config.height);
                encodedFrame = new VideoFrame(scaleCanvas, { timestamp: frame.timestamp });
              }
              encoder.encode(encodedFrame, { keyFrame });
              lastEncodedTimestamp = frame.timestamp;
            } finally {
              if (encodedFrame !== frame) encodedFrame.close();
            }
          }
        } finally {
          frame.close();
        }
      }
    } catch (e) {
      if (host.frameLoopActive && host.pc === pc && host.encoder === encoder) {
        const msg = e instanceof Error ? e.message : String(e);
        host.onStatus(`Frame read error: ${msg}`, true);
      }
    } finally {
      reader.releaseLock();
      if (host.frameReader === reader) host.frameReader = null;
      if (host.encoder === encoder) {
        host.frameLoopActive = false;
        host.encoder = null;
        if (encoder.state !== "closed") encoder.close();
      }
    }
  };
  loop();
}

/**
 * Signal the encoding loop to stop after the current frame. No-op if idle.
 *
 * @param {any} host
 * @returns {void}
 */
export function stopHostEncodingLoop(host) {
  host.frameLoopActive = false;
  host.videoNeedsKeyframe = true;
  host.forceKeyframe = true;
  const reader = host.frameReader;
  host.frameReader = null;
  reader?.cancel().catch(() => {});
  const encoder = host.encoder;
  host.encoder = null;
  if (encoder && encoder.state !== "closed") encoder.close();
}

/**
 * Send an encoded `VideoEncoder` chunk as a Lumina video packet via the
 * video data channel. Drops the packet when the channel is closed or the
 * payload exceeds the native video limit. Larger valid packets use LMF1
 * fragments to stay within the WebRTC message budget.
 *
 * @param {any} host
 * @param {EncodedVideoChunk} chunk
 * @param {{ type?: string } | null | undefined} metadata
 * @returns {void}
 */
export function sendHostEncodedChunk(host, chunk, metadata) {
  if (!host.invitationIsCurrent()) return;
  const pc = host.pc;
  const encoder = host.encoder;
  const channel = host.videoChannel;
  const videoRecords = host.videoRecords;
  const controlRecords = host.controlRecords;
  if (!videoRecords || !controlRecords) return;
  const current = () => host.pc === pc && host.encoder === encoder && host.videoChannel === channel
    && host.videoRecords === videoRecords && host.controlRecords === controlRecords;
  const recover = () => {
    if (!current()) return;
    host.videoNeedsKeyframe = true;
    host.requestKeyframe();
  };
  if (channel?.readyState !== "open") { recover(); return; }
  try {
    if (chunk.byteLength > MAX_VIDEO_PAYLOAD_BYTES - 28) {
      recover();
      host.onStatus("This video frame is too large to send", true);
      return;
    }
    const keyframe = metadata?.type === "key" || chunk.type === "key";
    // Permit a large frame on an empty channel so recovery keyframes can
    // progress. Keep normal backlog to a small fraction of a large frame.
    const queuedBytes = channel.bufferedAmount ?? 0;
    const lowWatermark = 64 * 1024;
    if (host.videoNeedsKeyframe && !keyframe) {
      if (queuedBytes <= lowWatermark) host.requestKeyframe();
      return;
    }
    const queueBudget = 256 * 1024;
    if (queuedBytes > 0 && (
      queuedBytes + chunk.byteLength + 128 > queueBudget ||
      (host.videoNeedsKeyframe && queuedBytes > lowWatermark)
    )) {
      host.videoNeedsKeyframe = true;
      return;
    }
    const data = new Uint8Array(chunk.byteLength);
    chunk.copyTo(data);

    const track = host.displayStream?.getVideoTracks()[0];
    const settings = host.encodedSize ?? track?.getSettings();
    const width = settings?.width || 1920;
    const height = settings?.height || 1080;
    const timestamp = chunk.timestamp;
    const header = authenticatedVideoHeader({ width, height, timestampUs: timestamp, keyframe, encrypted: true }, data.byteLength + 28);
    const payload = videoRecords.seal(data, header);
    const packet = buildVideoPacket(width, height, timestamp, keyframe, payload, true);

    for (const fragment of fragmentVideoFrame(packet)) {
      if (!current() || channel.readyState !== "open") { recover(); return; }
      channel.send(fragment);
    }
    // Earlier successful fragments are not proof that a keyframe was sent completely.
    if (current() && keyframe) {
      const recovered = host.videoNeedsKeyframe;
      host.videoNeedsKeyframe = false;
      if (recovered) host.onStatus("Streaming", false);
    }
  } catch {
    recover();
    if (current()) host.onStatus("Video interrupted — requesting a fresh frame", true);
  }
}
