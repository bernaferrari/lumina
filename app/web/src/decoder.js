export class Av1Decoder {
  constructor(onFrame) {
    this.onFrame = onFrame;
    this.decoder = null;
    this.configured = false;
    this.supported = typeof VideoDecoder !== "undefined";
  }

  ensure(width, height) {
    if (!this.supported) return false;
    if (this.decoder && this.configured) return true;

    this.decoder = new VideoDecoder({
      output: (frame) => {
        this.onFrame(frame);
        frame.close();
      },
      error: (error) => {
        console.error("AV1 decode error", error);
      },
    });

    this.decoder.configure({
      codec: "av01.0.05M.08",
      codedWidth: width,
      codedHeight: height,
      optimizeForLatency: true,
    });
    this.configured = true;
    return true;
  }

  decode(packet) {
    if (!this.supported || packet.encrypted) return false;
    if (!this.ensure(packet.width, packet.height)) return false;

    const chunk = new EncodedVideoChunk({
      type: packet.keyframe ? "key" : "delta",
      timestamp: packet.timestampUs,
      data: packet.payload,
    });
    this.decoder.decode(chunk);
    return true;
  }

  close() {
    if (this.decoder) {
      try {
        this.decoder.close();
      } catch (_) {
        /* already closed */
      }
      this.decoder = null;
      this.configured = false;
    }
  }
}