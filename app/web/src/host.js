/**
 * Web host mode — share your screen from the browser, Google-Meet style.
 *
 * Uses getDisplayMedia() for capture, WebCodecs VideoEncoder for encoding,
 * and WebRTC data channels for transport through the relay.
 *
 * The viewer side needs zero changes: packets arrive on the same
 * "lumina-video" data channel in the same LuminaFlex packet format.
 */

import { parseVideoPacket, VIDEO_CODEC_STRINGS } from "./protocol.js";
import { decodeControlMessage } from "./control.js";

const SIGNAL_POLL_MS = 200;
const SESSION_POLL_MS = 1000;
const DEFAULT_BITRATE = 4_000_000;
const DEFAULT_FPS = 30;
const QUALITY_PRESETS = {
  quality: { bitrate: 8_000_000, fps: 30 },
  balanced: { bitrate: 4_000_000, fps: 30 },
  "data-saver": { bitrate: 1_500_000, fps: 15 },
};

/**
 * Pick the best codec the browser's VideoEncoder supports.
 * Order matches the native negotiation: H265 → H264 → AV1 → VP9 → VP8.
 */
async function pickEncoderCodec() {
  if (typeof VideoEncoder === "undefined") {
    throw new Error("WebCodecs VideoEncoder is not supported in this browser");
  }
  for (const [name, codecs] of Object.entries(VIDEO_CODEC_STRINGS)) {
    for (const codec of codecs) {
      try {
        const support = await VideoEncoder.isConfigSupported({
          codec,
          bitrate: DEFAULT_BITRATE,
          framerate: DEFAULT_FPS,
        });
        if (support.supported) {
          return { name, codec };
        }
      } catch {
        // try next
      }
    }
  }
  throw new Error("No supported VideoEncoder codec found");
}

/**
 * Build a LuminaFlex video packet matching parseVideoPacket in protocol.js.
 *
 * Layout (little-endian):
 *   [0..4)   magic "LMN1"
 *   [4]      flags  (bit 0 = keyframe, bit 1 = encrypted)
 *   [5..13)  timestamp_us  (u64)
 *   [13..17) width  (u32)
 *   [17..21) height (u32)
 *   [21..25) payload_len (u32)
 *   [25..]   payload
 */
function buildVideoPacket(width, height, timestampUs, keyframe, payload) {
  const headerLen = 25;
  const packet = new Uint8Array(headerLen + payload.byteLength);
  const view = new DataView(packet.buffer);
  // magic "LMN1"
  packet[0] = 0x4c; // L
  packet[1] = 0x4d; // M
  packet[2] = 0x4e; // N
  packet[3] = 0x31; // 1
  // flags: bit 0 = keyframe
  view.setUint8(4, keyframe ? 0x01 : 0x00);
  // timestamp (u64 LE)
  view.setBigInt64(5, BigInt(timestampUs), true);
  // width, height (u32 LE)
  view.setUint32(13, width, true);
  view.setUint32(17, height, true);
  // payload length (u32 LE)
  view.setUint32(21, payload.byteLength, true);
  // payload
  packet.set(new Uint8Array(payload), headerLen);
  return packet.buffer;
}

/**
 * Verify our packet format matches what parseVideoPacket expects.
 * @returns {boolean}
 */
export function verifyPacketFormat() {
  const testPayload = new Uint8Array([1, 2, 3, 4]);
  const packet = buildVideoPacket(1920, 1080, 123456, true, testPayload);
  const parsed = parseVideoPacket(packet);
  return parsed !== null && parsed.width === 1920 && parsed.height === 1080;
}

export class WebHost {
  /**
   * @param {object} options
   * @param {string} options.relayBaseUrl  Relay URL (e.g. https://relay.example.com)
   * @param {function} options.onStatus    Status callback (message, isError)
   * @param {function} options.onState     State callback ('idle'|'capturing'|'waiting'|'streaming'|'stopped')
   * @param {function} options.onViewer    Viewer connected/disconnected callback
   */
  constructor({ relayBaseUrl, onStatus, onState, onViewer } = {}) {
    this.relayBaseUrl = (relayBaseUrl || "").replace(/\/+$/, "");
    this.onStatus = onStatus || (() => {});
    this.onState = onState || (() => {});
    this.onViewer = onViewer || (() => {});

    this.deviceId = null;
    this.token = null;
    this.displayStream = null;
    this.encoder = null;
    this.pc = null;
    this.videoChannel = null;
    this.controlChannel = null;
    this.sessionPollTimer = null;
    this.signalPollTimer = null;
    this.frameLoopActive = false;
    this.currentSessionId = null;
    this.codecChoice = null;
    this.bitrate = DEFAULT_BITRATE;
    this.fps = DEFAULT_FPS;
    this.capturing = false;
  }

  /**
   * Register this browser as a host device on the relay.
   * @returns {Promise<{deviceId: string, token: string}>}
   */
  async registerDevice() {
    const name = `Web (${navigator.platform || "browser"})`;
    const response = await fetch(`${this.relayBaseUrl}/v1/devices/register`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        name,
        platform: "web",
        capabilities: ["screen-share"],
      }),
    });
    if (!response.ok) {
      throw new Error(`Device registration failed (${response.status})`);
    }
    const data = await response.json();
    this.deviceId = data.deviceId || data.device_id;
    this.token = data.token;
    if (!this.deviceId || !this.token) {
      throw new Error("Registration returned invalid device credentials");
    }
    return { deviceId: this.deviceId, token: this.token };
  }

  /**
   * Capture the screen via getDisplayMedia().
   * @param {object} opts  { width, height, fps, bitrate }
   */
  async startCapture(opts = {}) {
    const width = opts.width || 1920;
    const height = opts.height || 1080;
    this.fps = opts.fps || DEFAULT_FPS;
    this.bitrate = opts.bitrate || DEFAULT_BITRATE;

    if (!navigator.mediaDevices?.getDisplayMedia) {
      throw new Error("Screen capture (getDisplayMedia) is not supported in this browser");
    }

    this.displayStream = await navigator.mediaDevices.getDisplayMedia({
      video: {
        width: { ideal: width },
        height: { ideal: height },
        frameRate: { ideal: this.fps },
      },
      audio: false,
    });

    // Stop if the user clicks the browser's "Stop sharing" button.
    this.displayStream.getVideoTracks()[0]?.addEventListener("ended", () => {
      this.onStatus("Screen sharing stopped by user");
      this.stop();
    });

    this.codecChoice = await pickEncoderCodec();
    this.onStatus(`Capturing ${width}x${height} @ ${this.fps}fps — codec: ${this.codecChoice.name}`);
    this.capturing = true;
    this.onState("capturing");
  }

  /**
   * Wait for a viewer to connect by polling the relay for pending sessions.
   */
  async waitForViewer() {
    if (!this.deviceId) throw new Error("Not registered");
    this.onState("waiting");
    this.onStatus(`Device ID: ${this.deviceId} — waiting for viewer…`);

    return new Promise((resolve) => {
      this.sessionPollTimer = setInterval(async () => {
        try {
          const response = await fetch(
            `${this.relayBaseUrl}/v1/devices/pending?deviceId=${this.deviceId}`,
            { headers: { Authorization: `Bearer ${this.token}` } },
          );
          if (response.status === 204 || response.status === 404) return;
          if (!response.ok) return;
          const data = await response.json();
          if (data.sessionId || data.session_id) {
            clearInterval(this.sessionPollTimer);
            this.sessionPollTimer = null;
            this.currentSessionId = data.sessionId || data.session_id;
            resolve(data);
          }
        } catch {
          // network error — keep polling
        }
      }, SESSION_POLL_MS);
    });
  }

  /**
   * Accept a viewer session: create WebRTC connection with data channels.
   * @param {object} session  Session info from the relay
   */
  async acceptSession(session) {
    const sessionId = session.sessionId || session.session_id;
    const iceServers = session.iceServers || session.ice_servers || [];
    const iceConfig = iceServers.length > 0
      ? iceServers.map((s) => ({ urls: s.urls || s }))
      : [{ urls: "stun:stun.l.google.com:19302" }];

    this.pc = new RTCPeerConnection({ iceServers: iceConfig });

    // Create data channels — the viewer will receive these via ondatachannel.
    this.videoChannel = this.pc.createDataChannel("lumina-video", {
      ordered: false,
      maxRetransmits: 0,
    });
    this.videoChannel.binaryType = "arraybuffer";

    this.controlChannel = this.pc.createDataChannel("lumina-control", {
      ordered: true,
    });
    this.controlChannel.binaryType = "arraybuffer";

    this.controlChannel.onmessage = (event) => {
      if (event.data instanceof ArrayBuffer) {
        this.handleControlInput(event.data);
      }
    };

    this.pc.onconnectionstatechange = () => {
      const st = this.pc?.connectionState ?? "closed";
      if (st === "connected") {
        this.onViewer(true);
        this.onState("streaming");
        this.onStatus("Viewer connected — streaming");
        this.startEncodingLoop();
      }
      if (st === "disconnected" || st === "failed" || st === "closed") {
        this.onViewer(false);
        this.onStatus("Viewer disconnected");
        this.stopEncodingLoop();
      }
    };

    // ICE candidate exchange via relay signaling.
    this.pc.onicecandidate = (event) => {
      if (!event.candidate) return;
      fetch(`${this.relayBaseUrl}/v1/webrtc/signal`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          sessionId,
          token: this.token,
          role: "ice",
          candidate: event.candidate.candidate,
          sdpMid: event.candidate.sdpMid,
          sdpMLineIndex: event.candidate.sdpMLineIndex,
        }),
      }).catch((e) => console.warn("ice post", e));
    };

    // The viewer creates the offer. We poll for it, then answer.
    this.signalPollTimer = setInterval(() => this.pollViewerOffer(sessionId), SIGNAL_POLL_MS);
  }

  async pollViewerOffer(sessionId) {
    if (!this.pc || this.pc.remoteDescription != null) {
      // Already have the offer — poll for ICE instead.
      await this.pollRemoteIce(sessionId);
      return;
    }
    try {
      const url = new URL(`${this.relayBaseUrl}/v1/webrtc/signal`);
      url.searchParams.set("sessionId", sessionId);
      url.searchParams.set("role", "offer");
      url.searchParams.set("token", this.token);
      const response = await fetch(url);
      if (response.status === 204 || response.status === 404) return;
      if (!response.ok) return;
      const data = await response.json();
      if (data.sdp) {
        await this.pc.setRemoteDescription({ type: "offer", sdp: data.sdp });
        const answer = await this.pc.createAnswer();
        await this.pc.setLocalDescription(answer);
        await fetch(`${this.relayBaseUrl}/v1/webrtc/signal`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            sessionId,
            token: this.token,
            role: "answer",
            sdp: answer.sdp,
          }),
        });
      }
    } catch (e) {
      console.warn("offer poll", e);
    }
  }

  async pollRemoteIce(sessionId) {
    try {
      const url = new URL(`${this.relayBaseUrl}/v1/webrtc/signal`);
      url.searchParams.set("sessionId", sessionId);
      url.searchParams.set("role", "ice");
      url.searchParams.set("token", this.token);
      const response = await fetch(url);
      if (response.status === 204 || response.status === 404) return;
      if (!response.ok) return;
      const data = await response.json();
      const candidates = data.candidates;
      if (!Array.isArray(candidates)) return;
      for (const entry of candidates) {
        if (!entry?.candidate) continue;
        try {
          await this.pc.addIceCandidate({
            candidate: entry.candidate,
            sdpMid: entry.sdpMid ?? entry.sdp_mid ?? null,
            sdpMLineIndex: entry.sdpMLineIndex ?? entry.sdp_mline_index ?? null,
          });
        } catch {
          // stale candidate
        }
      }
    } catch {
      // network error
    }
  }

  /**
   * Start the encoding loop: read frames from the capture stream,
   * encode via WebCodecs, and send packets via the data channel.
   */
  startEncodingLoop() {
    if (this.frameLoopActive) return;
    this.frameLoopActive = true;

    const track = this.displayStream?.getVideoTracks()[0];
    if (!track) {
      this.onStatus("No video track available", true);
      return;
    }

    const processor = new MediaStreamTrackProcessor(track);
    const reader = processor.readable.getReader();

    this.encoder = new VideoEncoder({
      output: (chunk, metadata) => {
        this.sendEncodedChunk(chunk, metadata);
      },
      error: (e) => {
        this.onStatus(`Encoder error: ${e.message}`, true);
        this.frameLoopActive = false;
      },
    });

    this.encoder.configure({
      codec: this.codecChoice.codec,
      width: track.settings.width || 1920,
      height: track.settings.height || 1080,
      bitrate: this.bitrate,
      framerate: this.fps,
      latencyMode: "realtime",
      keyInterval: this.fps * 2, // keyframe every 2 seconds
    });

    this.onStatus(`Encoding with ${this.codecChoice.name} at ${(this.bitrate / 1_000_000).toFixed(1)} Mbps`);

    const loop = async () => {
      try {
        while (this.frameLoopActive) {
          const { value: frame, done } = await reader.read();
          if (done) break;
          if (this.encoder.state === "configured") {
            const keyFrame = this.forceKeyframe;
            if (this.forceKeyframe) this.forceKeyframe = false;
            this.encoder.encode(frame, { keyFrame });
          }
          frame.close();
        }
      } catch (e) {
        if (this.frameLoopActive) {
          this.onStatus(`Frame read error: ${e.message}`, true);
        }
      } finally {
        this.frameLoopActive = false;
      }
    };
    loop();
  }

  stopEncodingLoop() {
    this.frameLoopActive = false;
  }

  /**
   * Send an encoded chunk as a LuminaFlex video packet via the data channel.
   */
  sendEncodedChunk(chunk, metadata) {
    if (!this.videoChannel || this.videoChannel.readyState !== "open") return;

    const data = new Uint8Array(chunk.byteLength);
    chunk.copyTo(data);

    const track = this.displayStream?.getVideoTracks()[0];
    const settings = track?.getSettings();
    const width = settings?.width || 1920;
    const height = settings?.height || 1080;
    const timestamp = chunk.timestamp;
    const keyframe = metadata?.type === "key" || chunk.type === "key";

    const packet = buildVideoPacket(width, height, timestamp, keyframe, data);

    // WebRTC SCTP supports up to 256KB per message; our packets are well under that.
    if (packet.byteLength <= 256 * 1024) {
      this.videoChannel.send(packet);
    } else {
      console.warn(`Large packet (${packet.byteLength} bytes) — skipping`);
    }
  }

  /**
   * Handle control input from the viewer (mouse, keyboard).
   */
  async handleControlInput(buffer) {
    try {
      const event = await decodeControlMessage(buffer);
      if (!event) return;
      // For a web host, control input is informational — we can't inject
      // it into the OS from a browser. But we CAN log it for the user.
      // In the future, a companion desktop app could receive these.
      switch (event.type) {
        case "mouse_move":
        case "mouse_button":
        case "mouse_scroll":
        case "key":
          // Control is only possible with a native host-agent.
          // Browser hosts are view-only by design.
          break;
        default:
          break;
      }
    } catch (e) {
      console.warn("control decode", e);
    }
  }

  /**
   * Request a keyframe on the next encode.
   */
  requestKeyframe() {
    this.forceKeyframe = true;
  }

  /**
   * Update encoder bitrate (live quality change).
   */
  setBitrate(bps) {
    this.bitrate = bps;
    if (this.encoder?.state === "configured") {
      this.encoder.configure({
        codec: this.codecChoice.codec,
        bitrate: bps,
        framerate: this.fps,
        latencyMode: "realtime",
      });
    }
  }

  /**
   * Apply a named quality preset — sets bitrate and target framerate,
   * reconfiguring the encoder live.
   * @param {"quality"|"balanced"|"data-saver"} preset
   */
  setQualityPreset(preset) {
    const config = QUALITY_PRESETS[preset];
    if (!config) {
      console.warn(`Unknown quality preset: ${preset}`);
      return;
    }
    this.fps = config.fps;
    this.setBitrate(config.bitrate);
  }

  /**
   * Full cleanup — stop everything.
   */
  stop() {
    this.frameLoopActive = false;
    if (this.sessionPollTimer) {
      clearInterval(this.sessionPollTimer);
      this.sessionPollTimer = null;
    }
    if (this.signalPollTimer) {
      clearInterval(this.signalPollTimer);
      this.signalPollTimer = null;
    }
    this.videoChannel?.close();
    this.controlChannel?.close();
    this.pc?.close();
    this.videoChannel = null;
    this.controlChannel = null;
    this.pc = null;
    this.encoder?.close();
    this.encoder = null;
    this.displayStream?.getTracks().forEach((t) => t.stop());
    this.displayStream = null;
    this.capturing = false;
    this.currentSessionId = null;
    this.onState("stopped");
    this.onStatus("Stopped");
  }

  /**
   * Get the shareable device ID for viewers to connect.
   */
  getDeviceId() {
    return this.deviceId;
  }
}
