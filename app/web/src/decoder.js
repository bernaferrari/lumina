/** Adaptive WebCodecs decoder — AV1 → VP9 → VP8 (Chrome Remote Desktop family). */

const CODEC_CANDIDATES = [
  { codec: "av01.0.05M.08", label: "AV1" },
  { codec: "vp09.00.10.08", label: "VP9" },
  { codec: "vp8", label: "VP8" },
];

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
      const config = {
        codec: candidate.codec,
        codedWidth: width,
        codedHeight: height,
        optimizeForLatency: true,
        hardwareAcceleration: "prefer-hardware",
      };
      let supported = false;
      try {
        const result = await VideoDecoder.isConfigSupported(config);
        supported = result.supported;
      } catch {
        supported = false;
      }
      if (!supported) continue;

      this.decoder = new VideoDecoder({
        output: (frame) => {
          this.onFrame(frame);
          frame.close();
        },
        error: (error) => {
          console.error(`${candidate.label} decode error`, error);
        },
      });
      this.decoder.configure(config);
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
  if (typeof VideoDecoder === "undefined") return [];
  const supported = [];
  for (const candidate of CODEC_CANDIDATES) {
    try {
      const result = await VideoDecoder.isConfigSupported({
        codec: candidate.codec,
        codedWidth: 1920,
        codedHeight: 1080,
        optimizeForLatency: true,
        hardwareAcceleration: "prefer-hardware",
      });
      if (result.supported) supported.push(candidate.label);
    } catch {
      /* unsupported */
    }
  }
  return supported;
}