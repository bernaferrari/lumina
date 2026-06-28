/** Adaptive WebCodecs decoder — H265 → H264 → AV1 → VP9 → VP8 fallback chain.
 *  Mirrors the Rust negotiation rank (H265 > H264 > AV1 > VP9 > VP8): H.265 first where the
 *  browser exposes it, then universally-HW H.264, then the AV1/VP9/VP8 family. */

import { VIDEO_CODEC_STRINGS } from "./protocol.js";

const CODEC_CANDIDATES = [
  { label: "H265", codecs: VIDEO_CODEC_STRINGS.H265 },
  { label: "H264", codecs: VIDEO_CODEC_STRINGS.H264 },
  { label: "AV1", codecs: VIDEO_CODEC_STRINGS.AV1 },
  { label: "VP9", codecs: VIDEO_CODEC_STRINGS.VP9 },
  { label: "VP8", codecs: VIDEO_CODEC_STRINGS.VP8 },
];

// A browser's WebCodecs decode capabilities are fixed for the page lifetime, so
// memoise the probe result and reuse it instead of running up to five
// `VideoDecoder.isConfigSupported()` calls on every connect/reconnect.
let probeCache = null;

/**
 * Probes each codec string for a candidate (in priority order) and returns the first
 * configuration the browser reports as supported via `VideoDecoder.isConfigSupported()`,
 * or `null` if none is. H.265/H.264 may accept one FourCC form but not another, so we try them all.
 */
async function pickSupportedCodec(codecs, width, height) {
  for (const codec of codecs) {
    const config = {
      codec,
      codedWidth: width,
      codedHeight: height,
      optimizeForLatency: true,
      hardwareAcceleration: "prefer-hardware",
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

export class Av1Decoder {
  constructor(onFrame) {
    this.onFrame = onFrame;
    this.decoder = null;
    this.configured = false;
    this.activeCodec = null;
    this.configuredWidth = 0;
    this.configuredHeight = 0;
    this.pendingChunks = [];
    this.supported = typeof VideoDecoder !== "undefined";
  }

  async ensure(width, height) {
    if (!this.supported) return false;
    if (
      this.decoder &&
      this.configured &&
      this.configuredWidth === width &&
      this.configuredHeight === height
    ) {
      return true;
    }

    this.close();

    for (const candidate of CODEC_CANDIDATES) {
      const chosen = await pickSupportedCodec(candidate.codecs, width, height);
      if (!chosen) continue;

      this.decoder = new VideoDecoder({
        output: (frame) => {
          this.onFrame(frame);
          frame.close();
        },
        error: (error) => {
          console.error(`${candidate.label} decode error`, error);
        },
      });
      this.decoder.configure(chosen.config);
      this.activeCodec = candidate.label;
      this.configured = true;
      this.configuredWidth = width;
      this.configuredHeight = height;
      this.flushPendingChunks();
      return true;
    }

    return false;
  }

  flushPendingChunks() {
    if (!this.decoder || this.pendingChunks.length === 0) return;
    const queued = this.pendingChunks;
    this.pendingChunks = [];
    for (const chunk of queued) {
      this.decoder.decode(chunk);
    }
  }

  async decode(packet) {
    if (!this.supported || packet.encrypted) return false;
    if (!(await this.ensure(packet.width, packet.height))) return false;

    const chunk = new EncodedVideoChunk({
      type: packet.keyframe ? "key" : "delta",
      timestamp: packet.timestampUs,
      data: packet.payload,
    });

    if (this.configured) {
      this.decoder.decode(chunk);
      return true;
    }

    this.pendingChunks.push(chunk);
    return true;
  }

  close() {
    this.pendingChunks = [];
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
