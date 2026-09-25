/**
 * Web host mode — share your screen from the browser, Google-Meet style.
 *
 * Uses getDisplayMedia() for capture, WebCodecs VideoEncoder for encoding,
 * and WebRTC data channels for transport through the relay.
 *
 * The viewer side needs zero changes: packets arrive on the same
 * "lumina-video" data channel in the same Lumina packet format.
 */

import { parseVideoPacket, VIDEO_CODEC_STRINGS } from "./protocol.js";
import { decodeControlMessage } from "./control.js";
import { ConnectionError, AuthenticationError, CodecError } from "./errors.js";
import { isApplicableIceEntry } from "./webrtc.js";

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
    throw new CodecError("WebCodecs VideoEncoder is not supported in this browser");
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
  throw new CodecError("No supported VideoEncoder codec found");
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

export class WebHost {
  /**
   * @param {object} options
   * @param {string} options.relayBaseUrl Relay URL (e.g. https://relay.example.com).
   * @param {function(string, boolean)} [options.onStatus] Status callback `(message, isError)`.
   * @param {function(string)} [options.onState] State callback — one of
   *   `'idle' | 'capturing' | 'waiting' | 'streaming' | 'stopped'`.
   * @param {function(boolean)} [options.onViewer] Viewer connected/disconnected callback.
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
    this.currentSessionToken = null;
    /** Last-seen `ts` cursor for incremental ICE polling (`&since=`). */
    this.iceCursor = 0;
    this.codecChoice = null;
    this.bitrate = DEFAULT_BITRATE;
    this.fps = DEFAULT_FPS;
    this.capturing = false;
  }

  /**
   * Validate `this.relayBaseUrl` is an absolute http(s) URL before any network call.
   *
   * @returns {string} The validated base URL.
   * @throws {ConnectionError} If the base URL is empty or not an http(s) URL.
   */
  assertValidRelayBaseUrl() {
    const base = this.relayBaseUrl;
    if (!base) {
      throw new ConnectionError("relayBaseUrl is required");
    }
    let parsed;
    try {
      parsed = new URL(base);
    } catch (e) {
      throw new ConnectionError(
        `Invalid relayBaseUrl "${base}": must be a valid http(s) URL`,
        { url: base, cause: e },
      );
    }
    if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
      throw new ConnectionError(
        `Invalid relayBaseUrl "${base}": must use http or https (got "${parsed.protocol}")`,
        { url: base },
      );
    }
    return base;
  }

  /**
   * Register this browser as a host device on the relay.
   *
   * Validates the relay base URL first, then POSTs to `/v1/devices/register`.
   *
   * @returns {Promise<{deviceId: string, token: string}>} The registered device ID and token.
   * @throws {ConnectionError} If the base URL is invalid, the request fails, or the response is non-OK.
   * @throws {AuthenticationError} If the relay rejects the registration (HTTP 401/403).
   */
  async registerDevice() {
    const base = this.assertValidRelayBaseUrl();
    const url = `${base}/v1/devices/register`;
    const name = `Web (${navigator.platform || "browser"})`;
    let response;
    try {
      response = await fetch(url, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          name,
          platform: "web",
          capabilities: ["screen-share"],
        }),
      });
    } catch (e) {
      throw new ConnectionError(`Device registration failed: cannot reach ${url}`, { url, cause: e });
    }
    if (response.status === 401 || response.status === 403) {
      throw new AuthenticationError(`Registration denied (${response.status})`, { status: response.status });
    }
    if (!response.ok) {
      throw new ConnectionError(`Device registration failed (${response.status})`, { url, status: response.status });
    }
    const data = await response.json();
    this.deviceId = data.deviceId || data.device_id;
    this.token = data.token;
    if (!this.deviceId || !this.token) {
      throw new ConnectionError("Registration returned invalid device credentials", { url });
    }
    return { deviceId: this.deviceId, token: this.token };
  }

  /**
   * Capture the screen via `getDisplayMedia()` and pick an encoder codec.
   *
   * @param {object} [opts]
   * @param {number} [opts.width=1920]   Ideal capture width.
   * @param {number} [opts.height=1080]  Ideal capture height.
   * @param {number} [opts.fps]          Target framerate (defaults to {@link DEFAULT_FPS}).
   * @param {number} [opts.bitrate]      Target bitrate in bits/sec (defaults to {@link DEFAULT_BITRATE}).
   * @returns {Promise<void>}
   * @throws {Error} If `getDisplayMedia` is unavailable.
   * @throws {CodecError} If no usable encoder codec is found.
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
   *
   * Resolves once a session appears. Network errors during polling are logged
   * and retried (the relay may briefly be unreachable); call {@link stop} to cancel.
   *
   * @returns {Promise<object>} Resolves with the session descriptor from the relay.
   * @throws {Error} If called before {@link registerDevice} (no `deviceId`).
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
   * Accept a viewer session: build an `RTCPeerConnection` with the
   * `lumina-video`/`lumina-control` data channels, wire ICE exchange, and begin
   * polling the relay for the viewer's SDP offer.
   *
   * @param {object} session Session descriptor from the relay (`sessionId`,
   *   `iceServers`/`ice_servers`).
   * @returns {Promise<void>}
   */
  async acceptSession(session) {
    const sessionId = session.sessionId || session.session_id;
    const sessionToken = session.sessionToken || session.session_token;
    if (!sessionToken) throw new Error("Relay did not provide a session credential");
    this.currentSessionToken = sessionToken;
    // A fresh session starts a fresh ICE cursor.
    this.iceCursor = 0;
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
          token: sessionToken,
          role: "ice",
          candidate: event.candidate.candidate,
          sdpMid: event.candidate.sdpMid,
          sdpMLineIndex: event.candidate.sdpMLineIndex,
        }),
      }).catch((e) => console.warn(`ICE candidate post to ${this.relayBaseUrl}/v1/webrtc/signal failed:`, e));
    };

    // The viewer creates the offer. We poll for it, then answer.
    this.signalPollTimer = setInterval(() => this.pollViewerOffer(sessionId), SIGNAL_POLL_MS);
  }

  /**
   * Poll the relay once for the viewer's SDP offer. Once received, sets it as
   * the remote description, creates and stores the local answer, and posts it
   * back. Falls through to {@link pollRemoteIce} when an offer is already set.
   *
   * Failures are logged and swallowed — the next poll retries.
   *
   * @param {string} sessionId Active relay session ID.
   * @returns {Promise<void>}
   */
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
      const response = await fetch(url, {
        headers: { Authorization: `Bearer ${this.currentSessionToken}` },
      });
      if (response.status === 204 || response.status === 404) return;
      if (!response.ok) {
        console.warn(`offer poll: ${url} returned ${response.status}`);
        return;
      }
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
            token: this.currentSessionToken,
            role: "answer",
            sdp: answer.sdp,
          }),
        });
      }
    } catch (e) {
      console.warn(`offer poll failed for ${this.relayBaseUrl}/v1/webrtc/signal:`, e);
    }
  }

  /**
   * Poll the relay once for remote ICE candidates and add each to the peer
   * connection. Stale candidates and transient network errors are swallowed.
   *
   * @param {string} sessionId Active relay session ID.
   * @returns {Promise<void>}
   */
  async pollRemoteIce(sessionId) {
    let url;
    try {
      url = new URL(`${this.relayBaseUrl}/v1/webrtc/signal`);
      url.searchParams.set("sessionId", sessionId);
      url.searchParams.set("role", "ice");
      if (this.iceCursor > 0) url.searchParams.set("since", String(this.iceCursor));
      const response = await fetch(url, {
        headers: { Authorization: `Bearer ${this.currentSessionToken}` },
      });
      if (response.status === 204 || response.status === 404) return;
      if (!response.ok) {
        console.warn(`ice poll: ${url} returned ${response.status}`);
        return;
      }
      const data = await response.json();
      const candidates = data.candidates;
      if (!Array.isArray(candidates)) return;
      for (const entry of candidates) {
        if (!entry?.candidate) continue;
        // Track the newest server timestamp so later polls only fetch new rows.
        const ts = Number(entry.ts);
        if (Number.isFinite(ts) && ts > this.iceCursor) this.iceCursor = ts;
        // Only apply the viewer's candidates — the room echoes ours back.
        if (!isApplicableIceEntry(entry, "host")) continue;
        try {
          await this.pc.addIceCandidate({
            candidate: entry.candidate,
            sdpMid: entry.sdpMid ?? entry.sdp_mid ?? null,
            sdpMLineIndex: entry.sdpMLineIndex ?? entry.sdp_mline_index ?? null,
          });
        } catch {
          // stale candidate — ignore, the next poll may carry a fresh one
        }
      }
    } catch (e) {
      console.warn(`ice poll failed for ${url || this.relayBaseUrl}:`, e);
    }
  }

  /**
   * Start the encoding loop: read frames from the capture stream, encode via
   * WebCodecs, and send packets via the data channel. No-op if already running.
   *
   * @returns {void}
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

  /**
   * Signal the encoding loop to stop after the current frame. No-op if idle.
   *
   * @returns {void}
   */
  stopEncodingLoop() {
    this.frameLoopActive = false;
  }

  /**
   * Send an encoded `VideoEncoder` chunk as a Lumina video packet via the
   * video data channel. Drops the packet when the channel is closed or the
   * packet exceeds the 256 KB SCTP message limit.
   *
   * @param {EncodedVideoChunk} chunk Encoded output chunk.
   * @param {{ type?: string } | null} metadata Chunk metadata (used to detect keyframes).
   * @returns {void}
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
   *
   * Browser hosts are view-only by design — control events are decoded but not
   * injected into the OS. Decode failures are logged and swallowed.
   *
   * @param {ArrayBuffer} buffer Raw control frame bytes from `lumina-control`.
   * @returns {Promise<void>}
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
   * Request a keyframe on the next encode (cleared once emitted).
   *
   * @returns {void}
   */
  requestKeyframe() {
    this.forceKeyframe = true;
  }

  /**
   * Update the encoder bitrate (live quality change). Reconfigures a
   * configured encoder; otherwise only stores the new target for next capture.
   *
   * @param {number} bps Target bitrate in bits/sec.
   * @returns {void}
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
   * Full cleanup — stop capture, encoding, the peer connection, and all timers.
   *
   * @returns {void}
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
    this.currentSessionToken = null;
    this.onState("stopped");
    this.onStatus("Stopped");
  }

  /**
   * Get the shareable device ID for viewers to connect (or `null` before registration).
   *
   * @returns {string | null}
   */
  getDeviceId() {
    return this.deviceId;
  }
}
