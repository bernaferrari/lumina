/** WebCodecs decoder for the authenticated host encoder codec. */

import { VIDEO_CODEC_STRINGS } from "./protocol.js";

const CODEC_CANDIDATES = [
  { label: "H265", codecs: VIDEO_CODEC_STRINGS.H265 },
  { label: "H264", codecs: VIDEO_CODEC_STRINGS.H264 },
  { label: "AV1", codecs: VIDEO_CODEC_STRINGS.AV1 },
  { label: "VP9", codecs: VIDEO_CODEC_STRINGS.VP9 },
  { label: "VP8", codecs: VIDEO_CODEC_STRINGS.VP8 },
];

// When the decoder falls further behind than this many queued packets, drop
// non-keyframes until the next keyframe arrives so latency stays bounded.
const DECODE_QUEUE_LIMIT = 4;

// A browser's WebCodecs decode capabilities are fixed for the page lifetime, so
// memoise the probe result and reuse it instead of running up to five
// `VideoDecoder.isConfigSupported()` calls on every connect/reconnect.
/** @type {string[] | null} */
let probeCache = null;

/**
 * Probes each codec string for a candidate (in priority order) and returns the first
 * configuration the browser reports as supported via `VideoDecoder.isConfigSupported()`,
 * or `null` if none is. H.265/H.264 may accept one FourCC form but not another, so we try them all.
 *
 * @param {string[]} codecs
 * @param {number} width
 * @param {number} height
 * @returns {Promise<{ config: VideoDecoderConfig } | null>}
 */
async function pickSupportedCodec(codecs, width, height) {
  for (const codec of codecs) {
    /** @type {VideoDecoderConfig} */
    const config = {
      codec,
      codedWidth: width,
      codedHeight: height,
      optimizeForLatency: true,
      // Let WebCodecs use its software decoder on devices without this codec in hardware.
      hardwareAcceleration: "no-preference",
    };
    try {
      const result = await VideoDecoder.isConfigSupported(config);
      if (result.supported) return { config };
    } catch {
      /* unsupported — try the next string */
    }
  }
  return null;
}

export class StreamDecoder {
  /**
   * @param {(frame: VideoFrame) => void} onFrame
   * @param {string | null} [codec]
   */
  constructor(onFrame, codec = null) {
    this.onFrame = onFrame;
    this.generation = 0;
    /** @type {{ codec: string, width: number, height: number, promise: Promise<boolean> | null } | null} */
    this.configuring = null;
    /** @type {string | null} */
    this.selectedCodec = codec;
    /** @type {VideoDecoder | null} */
    this.decoder = null;
    this.configured = false;
    /** @type {string | null} */
    this.activeCodec = null;
    this.configuredWidth = 0;
    this.configuredHeight = 0;
    /** @type {EncodedVideoChunk[]} */
    this.pendingChunks = [];
    this.needsKeyframe = false;
    this.supported = typeof VideoDecoder !== "undefined";
  }

  /** @param {string | null} codec */
  setCodec(codec) {
    if (codec != null && !CODEC_CANDIDATES.some(candidate => candidate.label === codec)) {
      throw new Error("The computer selected an unsupported video codec. Update both devices.");
    }
    if (codec === this.selectedCodec) return;
    this.close();
    this.selectedCodec = codec;
  }

  /**
   * @param {number} width
   * @param {number} height
   * @returns {Promise<boolean>}
   */
  async ensure(width, height) {
    if (!this.supported || !this.selectedCodec) return false;
    if (
      this.decoder &&
      this.configured && this.decoder.state !== "closed" &&
      this.configuredWidth === width &&
      this.configuredHeight === height
    ) {
      return true;
    }

    const selected = this.selectedCodec;
    if (this.configuring?.codec === selected && this.configuring.width === width && this.configuring.height === height && this.configuring.promise) {
      return this.configuring.promise;
    }
    this.close();
    this.selectedCodec = selected;
    const generation = this.generation;
    /** @type {{ codec: string, width: number, height: number, promise: Promise<boolean> | null }} */
    const setup = { codec: selected, width, height, promise: null };
    this.configuring = setup;
    setup.promise = (async () => {
      try {
        for (const candidate of CODEC_CANDIDATES.filter(candidate => candidate.label === selected)) {
          const chosen = await pickSupportedCodec(candidate.codecs, width, height);
          if (generation !== this.generation || this.configuring !== setup) return false;
          if (!chosen) continue;
          const decoder = new VideoDecoder({
            output: (frame) => {
              if (generation !== this.generation || this.decoder !== decoder) { frame.close(); return; }
              // StreamCanvas owns accepted frames until replacement or disposal.
              this.onFrame(frame);
            },
            error: (error) => {
              if (generation === this.generation) {
                console.error(`${candidate.label} decode error`, error);
                this.close();
                this.selectedCodec = selected;
                this.needsKeyframe = true;
              }
            },
          });
          try { decoder.configure(chosen.config); }
          catch { decoder.close(); return false; }
          this.decoder = decoder;
          this.activeCodec = candidate.label;
          this.configured = true;
          this.configuredWidth = width;
          this.configuredHeight = height;
          this.needsKeyframe = true;
          this.flushPendingChunks();
          return true;
        }
        return false;
      } finally {
        if (this.configuring === setup) this.configuring = null;
      }
    })();
    return setup.promise;
  }

  flushPendingChunks() {
    if (!this.decoder || this.pendingChunks.length === 0) return;
    const queued = this.pendingChunks;
    this.pendingChunks = [];
    const selected = this.selectedCodec;
    for (const chunk of queued) {
      if (this.decoder.state !== "configured") {
        this.close();
        this.selectedCodec = selected;
        this.needsKeyframe = true;
        return false;
      }
      try {
        this.decoder.decode(chunk);
      } catch {
        this.close();
        this.selectedCodec = selected;
        this.needsKeyframe = true;
        return false;
      }
    }
    return true;
  }

  /**
   * @param {{ encrypted: boolean, keyframe: boolean, width: number, height: number, timestampUs: number, payload: ArrayBuffer }} packet
   */
  async decode(packet) {
    if (!this.supported || packet.encrypted) return false;
    if (this.needsKeyframe && !packet.keyframe) return false;
    const configured = this.ensure(packet.width, packet.height);
    const generation = this.generation;
    if (!(await configured) || generation !== this.generation || !this.decoder) return false;

    // Decode-queue gating: once the queue is backed up, skip non-keyframes and
    // resume only on the next keyframe (mid-GOP deltas would decode to
    // corruption anyway after the skipped frames). Keyframes always decode and
    // clear the flag.
    if (!packet.keyframe) {
      if (this.needsKeyframe) return false;
      if ((this.decoder?.decodeQueueSize ?? 0) > DECODE_QUEUE_LIMIT) {
        this.needsKeyframe = true;
        return false;
      }
    } else {
      this.needsKeyframe = false;
    }

    const chunk = new EncodedVideoChunk({
      type: packet.keyframe ? "key" : "delta",
      timestamp: packet.timestampUs,
      data: packet.payload,
    });

    if (this.configured) {
      const selected = this.selectedCodec;
      if (this.decoder.state !== "configured") {
        this.close();
        this.selectedCodec = selected;
        this.needsKeyframe = true;
        return false;
      }
      try {
        this.decoder.decode(chunk);
      } catch {
        this.close();
        this.selectedCodec = selected;
        this.needsKeyframe = true;
        return false;
      }
      return true;
    }

    this.pendingChunks.push(chunk);
    return true;
  }

  close() {
    this.generation += 1;
    this.configuring = null;
    this.selectedCodec = null;
    this.pendingChunks = [];
    this.needsKeyframe = false;
    if (this.decoder) {
      try {
        this.decoder.close();
      } catch (_) {
        /* already closed */
      }
      this.decoder = null;
      this.configured = false;
      this.activeCodec = null;
      this.configuredWidth = 0;
      this.configuredHeight = 0;
    }
  }
}

export async function probeDecoderSupport() {
  if (probeCache) return probeCache;
  if (typeof VideoDecoder === "undefined") {
    probeCache = [];
    return probeCache;
  }
  const supported = [];
  for (const candidate of CODEC_CANDIDATES) {
    const chosen = await pickSupportedCodec(candidate.codecs, 1920, 1080);
    if (chosen) supported.push(candidate.label);
  }
  probeCache = supported;
  return supported;
}

/**
 * Drop the memoised probe result. Capabilities are fixed for a page lifetime,
 * so production callers never need this — it exists so tests that model
 * different browsers by swapping the global `VideoDecoder` get a fresh probe.
 */
export function resetDecoderProbeCache() {
  probeCache = null;
}
