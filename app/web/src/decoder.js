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

export class StreamDecoder {
  constructor(onFrame, codec = null) {
    this.onFrame = onFrame;
    this.selectedCodec = codec;
    this.decoder = null;
    this.configured = false;
    this.activeCodec = null;
    this.configuredWidth = 0;
    this.configuredHeight = 0;
    this.pendingChunks = [];
    this.needsKeyframe = false;
    this.supported = typeof VideoDecoder !== "undefined";
  }

  setCodec(codec) {
    if (codec != null && !CODEC_CANDIDATES.some(candidate => candidate.label === codec)) {
      throw new Error("The computer selected an unsupported video codec. Update both devices.");
    }
    if (codec === this.selectedCodec) return;
    this.close();
    this.selectedCodec = codec;
  }

  async ensure(width, height) {
    if (!this.supported || !this.selectedCodec) return false;
    if (
      this.decoder &&
      this.configured &&
      this.configuredWidth === width &&
      this.configuredHeight === height
    ) {
      return true;
    }

    const selected = this.selectedCodec;
    this.close();
    this.selectedCodec = selected;

    for (const candidate of CODEC_CANDIDATES.filter(candidate => candidate.label === selected)) {
      const chosen = await pickSupportedCodec(candidate.codecs, width, height);
      if (!chosen) continue;

      this.decoder = new VideoDecoder({
        output: (frame) => {
          // StreamCanvas.present() owns the frame lifecycle from here — it
          // closes on replace/dispose. Closing here would destroy frames the
          // canvas is still about to draw (or is currently displaying).
          this.onFrame(frame);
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
      this.decoder.decode(chunk);
      return true;
    }

    this.pendingChunks.push(chunk);
    return true;
  }

  close() {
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
