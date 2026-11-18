/**
 * Web host mode — share your screen from the browser, Google-Meet style.
 *
 * Uses getDisplayMedia() for capture, WebCodecs VideoEncoder for encoding,
 * and WebRTC data channels for transport through the relay.
 *
 * The viewer side needs zero changes: packets arrive on the same
 * "lumina-video" data channel in the same Lumina packet format.
 */

import { parseVideoPacket, VIDEO_CODEC_STRINGS, MAX_VIDEO_PAYLOAD_BYTES, authenticatedVideoHeader } from "./protocol.js";
import { fragmentVideoFrame } from "./video-fragment.js";
import { decodeControlMessage } from "./control.js";
import { ConnectionError, AuthenticationError, CodecError } from "./errors.js";
import { waitForRestartCandidates, isApplicableIceEntry, normalizeIceServers, sdpFingerprints, fetchIceServers } from "./webrtc.js";
import { ControlRecords, EncryptedRecordSender } from "./control-records.js";
import { bytesToBase64, parseControlEnvelope, MSG_HANDSHAKE, performNativeServerHandshake } from "./native-handshake.js";
import {
  acknowledgeVideoSession, createSessionInbox, incompatibleVideoCodec, readVideoSessionRequest, rejectIncompatibleVideoSession,
} from "./session-intent.js";

const SIGNAL_POLL_MS = 200;
const SESSION_POLL_MS = 1000;
const PRESENCE_REFRESH_MS = 30_000;
const OWNER_REQUEST_TIMEOUT_MS = 10_000;
const DEFAULT_BITRATE = 4_000_000;
const DEFAULT_FPS = 30;
const QUALITY_PRESETS = {
  quality: { bitrate: 8_000_000, fps: 30 },
  balanced: { bitrate: 4_000_000, fps: 30 },
  "data-saver": { bitrate: 1_500_000, fps: 15 },
};

function bitstreamOptions(name) {
  // Lumina carries no out-of-band decoder description; key chunks need parameter sets.
  if (name === "H264") return { avc: { format: "annexb" } };
  if (name === "H265") return { hevc: { format: "annexb" } };
  return {};
}

/**
 * Pick the best codec the browser's VideoEncoder supports.
 * Order matches the native negotiation: H265 → H264 → AV1 → VP9 → VP8.
 */
async function pickEncoderCodec(config, allowed = null) {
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
 */
function buildVideoPacket(width, height, timestampUs, keyframe, payload, encrypted = false) {
  const headerLen = 25;
  const packet = new Uint8Array(headerLen + payload.byteLength);
  const view = new DataView(packet.buffer);
  // magic "LMN1"
  packet[0] = 0x4c; // L
  packet[1] = 0x4d; // M
  packet[2] = 0x4e; // N
  packet[3] = 0x31; // 1
  // flags: bit 0 = keyframe
  view.setUint8(4, (keyframe ? 0x01 : 0x00) | (encrypted ? 0x02 : 0));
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
    this.signaling = null;
    this.frameLoopActive = false;
    this.frameReader = null;
    this.videoNeedsKeyframe = true;
    this.forceKeyframe = true;
    this.currentSessionId = null;
    this.currentSessionToken = null;
    this.currentSessionRelayBaseUrl = null;
    /** Last-seen `ts` cursor for incremental ICE polling (`&since=`). */
    this.iceCursor = 0;
    this.codecChoice = null;
    this.bitrate = DEFAULT_BITRATE;
    this.fps = DEFAULT_FPS;
    this.capturing = false;
    // Never supplied to registration or signaling: only the owner's invitation.
    this.endpointCredential = null;
    this.controlRecords = null;
    this.videoRecords = null;
    this.handshakeInbox = null;
    this.sessionInbox = null;
    this.negotiatedProfile = null;
    this.encodedSize = null;
    this.invitationDeadline = 0;
    this.invitationTimer = null;
    this.viewerWaitPromise = null;
    this.cancelViewerWait = null;
    this.viewerWait = null;
    this.pendingViewerSession = null;
    this.viewerSessionOwners = new WeakMap();
    this.relayCloseRequests = new Map();
    this.retiredSessions = new Set();
    this.registrationGeneration = 0;
    this.registrationAbort = null;
    this.registrationDeadline = null;
    this.presenceTimer = null;
    this.presenceRequest = null;
    this.presenceFailed = false;
    this.presenceResumeHandler = null;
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
  async registerDevice({ ssoToken = null, enrollmentToken = null } = {}) {
    const base = this.assertValidRelayBaseUrl();
    if (enrollmentToken || ssoToken) {
      const relay = new URL(base);
      const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(relay.hostname);
      if (relay.username || relay.password || (relay.protocol !== "https:" && !loopback)) {
        throw new AuthenticationError("Use an HTTPS relay to enroll this browser.");
      }
    }
    const generation = ++this.registrationGeneration;
    if (this.registrationDeadline) clearTimeout(this.registrationDeadline);
    this.registrationAbort?.abort();
    this.stopPresence();
    if (this.capturing) this.revokeInvitation();
    this.cancelViewerWait?.();
    if (this.sessionPollTimer) clearInterval(this.sessionPollTimer);
    this.sessionPollTimer = null;
    this.deviceId = null;
    this.token = null;
    const controller = new AbortController();
    this.registrationAbort = controller;
    const deadline = setTimeout(() => controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
    this.registrationDeadline = deadline;
    const url = `${base}/v1/devices/register`;
    const name = `Web (${navigator.platform || "browser"})`;
    try {
      let response;
      try {
        response = await fetch(url, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            ...(enrollmentToken ? { Authorization: `Bearer ${enrollmentToken}` } : {}),
          },
          signal: controller.signal,
          redirect: "error",
          body: JSON.stringify({
            ...(ssoToken && !enrollmentToken ? { oidcToken: ssoToken } : {}),
            name,
            platform: "web",
            capabilities: ["screen-share"],
          }),
        });
      } catch (e) {
        if (generation !== this.registrationGeneration) throw new Error("Screen sharing stopped or registration replaced");
        throw new ConnectionError(`Device registration failed: cannot reach ${url}`, { url, cause: e });
      }
      if (generation !== this.registrationGeneration) throw new Error("Screen sharing stopped or registration replaced");
      if (response.status === 401 || response.status === 403) {
        const refusal = await response.json().catch(() => ({}));
        const error = new AuthenticationError(refusal.code === "enrollment_required"
          ? "Sign in with SSO or enter an enrollment token supplied by the relay administrator."
          : (refusal.error || `Registration denied (${response.status})`), { status: response.status });
        error.code = refusal.code;
        throw error;
      }
      if (!response.ok) {
        throw new ConnectionError(`Device registration failed (${response.status})`, { url, status: response.status });
      }
      const data = await response.json();
      if (generation !== this.registrationGeneration) throw new Error("Screen sharing stopped or registration replaced");
      const deviceId = data.deviceId || data.device_id;
      const token = data.token;
      if (!deviceId || !token) throw new ConnectionError("Registration returned invalid device credentials", { url });
      this.deviceId = deviceId;
      this.token = token;
      if (this.capturing) this.startPresence();
      return { deviceId, token };
    } finally {
      clearTimeout(deadline);
      if (this.registrationAbort === controller) {
        this.registrationAbort = null;
        this.registrationDeadline = null;
      }
    }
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
    const generation = this.registrationGeneration;
    const width = opts.width || 1920;
    const height = opts.height || 1080;
    this.fps = opts.fps || DEFAULT_FPS;
    this.bitrate = opts.bitrate || DEFAULT_BITRATE;

    if (!navigator.mediaDevices?.getDisplayMedia) {
      throw new Error("Screen capture (getDisplayMedia) is not supported in this browser");
    }

    const stream = await navigator.mediaDevices.getDisplayMedia({
      video: {
        width: { ideal: width },
        height: { ideal: height },
        frameRate: { ideal: this.fps },
      },
      audio: false,
    });
    if (generation !== this.registrationGeneration) {
      stream.getTracks().forEach(track => track.stop());
      throw new Error("Screen sharing stopped or registration replaced");
    }
    this.displayStream = stream;

    // Stop if the user clicks the browser's "Stop sharing" button.
    stream.getVideoTracks()[0]?.addEventListener("ended", () => {
      if (this.displayStream !== stream) return;
      this.onStatus("Screen sharing stopped by user");
      this.stop();
    });

    const settings = this.displayStream.getVideoTracks()[0]?.getSettings();
    const capturedWidth = settings?.width || width;
    const capturedHeight = settings?.height || height;
    try {
      const codecChoice = await pickEncoderCodec({
        width: capturedWidth,
        height: capturedHeight,
        bitrate: this.bitrate,
        framerate: this.fps,
      });
      if (!codecChoice) throw new CodecError("No supported VideoEncoder codec found");
      if (generation !== this.registrationGeneration || this.displayStream !== stream) {
        throw new Error("Screen sharing stopped or registration replaced");
      }
    } catch (error) {
      stream.getTracks().forEach(track => track.stop());
      if (this.displayStream === stream) this.displayStream = null;
      throw error;
    }
    this.onStatus(`Capturing ${capturedWidth}x${capturedHeight} @ ${this.fps}fps`);
    this.capturing = true;
    this.onState("capturing");
    this.startPresence();
  }

  /** Presence belongs to capture and its registration, never to a viewer grant. */
  startPresence() {
    this.stopPresence();
    if (!this.capturing || !this.deviceId || !this.token) return;
    const generation = this.registrationGeneration;
    this.presenceResumeHandler = () => {
      if (!globalThis.document?.hidden) this.refreshPresence(generation);
    };
    globalThis.document?.addEventListener?.("visibilitychange", this.presenceResumeHandler);
    globalThis.window?.addEventListener?.("pageshow", this.presenceResumeHandler);
    this.refreshPresence(generation);
  }

  stopPresence() {
    if (this.presenceTimer) clearTimeout(this.presenceTimer);
    this.presenceTimer = null;
    this.presenceRequest?.controller.abort();
    if (this.presenceRequest?.deadline) clearTimeout(this.presenceRequest.deadline);
    this.presenceRequest = null;
    this.presenceFailed = false;
    if (this.presenceResumeHandler) {
      globalThis.document?.removeEventListener?.("visibilitychange", this.presenceResumeHandler);
      globalThis.window?.removeEventListener?.("pageshow", this.presenceResumeHandler);
    }
    this.presenceResumeHandler = null;
  }

  async refreshPresence(generation) {
    if (generation !== this.registrationGeneration || !this.capturing || !this.deviceId || !this.token || this.presenceRequest) return;
    if (this.presenceTimer) clearTimeout(this.presenceTimer);
    this.presenceTimer = null;
    const deviceId = this.deviceId;
    const token = this.token;
    const current = () => generation === this.registrationGeneration && this.capturing && this.deviceId === deviceId && this.token === token;
    const request = { controller: new AbortController(), deadline: null };
    this.presenceRequest = request;
    const owned = () => current() && this.presenceRequest === request;
    const deadline = setTimeout(() => request.controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
    request.deadline = deadline;
    try {
      const response = await fetch(`${this.relayBaseUrl}/v1/devices/heartbeat`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ deviceId, token }),
        signal: request.controller.signal,
      });
      if (!owned()) return;
      if (response.status === 401 || response.status === 403) {
        this.stop();
        this.onStatus("Screen sharing registration expired. Start sharing again to reconnect.", true);
        return;
      }
      if (!response.ok) throw new Error("Relay unavailable");
      if (this.presenceFailed) this.onStatus("Screen sharing relay connection restored");
      this.presenceFailed = false;
    } catch {
      if (!owned()) return;
      if (!this.presenceFailed) this.onStatus("Screen sharing relay unavailable. Reconnecting…", true);
      this.presenceFailed = true;
    } finally {
      clearTimeout(deadline);
      const retry = owned();
      if (this.presenceRequest === request) this.presenceRequest = null;
      if (retry) this.presenceTimer = setTimeout(() => this.refreshPresence(generation), PRESENCE_REFRESH_MS);
    }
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
    if (!this.deviceId || !this.token) throw new Error("Not registered");
    if (this.viewerWaitPromise) return this.viewerWaitPromise;
    this.onState("waiting");
    this.onStatus(`Device ID: ${this.deviceId} — waiting for viewer…`);
    const owner = {
      generation: this.registrationGeneration,
      deviceId: this.deviceId,
      token: this.token,
      relayBaseUrl: this.relayBaseUrl,
      credential: this.endpointCredential,
    };
    const wait = { owner, timer: null, request: null, settled: false };
    const current = () => this.viewerWait === wait && this.viewerOwnerIsCurrent(owner);
    let resolveWait;
    let rejectWait;
    const promise = new Promise((resolve, reject) => { resolveWait = resolve; rejectWait = reject; });
    const finish = (value, error) => {
      if (wait.settled) return;
      wait.settled = true;
      clearTimeout(wait.timer);
      if (wait.request) {
        clearTimeout(wait.request.deadline);
        wait.request.controller.abort();
      }
      if (this.viewerWait === wait) {
        this.viewerWait = null;
        this.viewerWaitPromise = null;
        this.cancelViewerWait = null;
        this.sessionPollTimer = null;
      }
      if (error) rejectWait(error);
      else resolveWait(value);
    };
    const schedule = () => {
      if (!current() || wait.settled) return;
      wait.timer = setTimeout(poll, SESSION_POLL_MS);
      this.sessionPollTimer = wait.timer;
    };
    const poll = async () => {
      if (!current() || wait.settled) return;
      wait.timer = null;
      this.sessionPollTimer = null;
      const request = { controller: new AbortController(), deadline: null };
      wait.request = request;
      request.deadline = setTimeout(() => request.controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
      try {
        const response = await fetch(
          `${owner.relayBaseUrl}/v1/devices/pending?deviceId=${encodeURIComponent(owner.deviceId)}&all=true`,
          { headers: { Authorization: `Bearer ${owner.token}` }, signal: request.controller.signal },
        );
        if (!current()) return;
        if (response.status === 401 || response.status === 403) {
          this.stop();
          this.onStatus("Screen sharing registration expired. Start sharing again to reconnect.", true);
          return;
        }
        if (!response.ok) return;
        const data = await response.json();
        if (!current() || !Array.isArray(data.sessions)) return;
        const session = data.sessions.find(candidate => {
          const id = candidate?.sessionId || candidate?.session_id;
          const token = candidate?.sessionToken || candidate?.session_token;
          return typeof id === "string" && id.length > 0 && id.length <= 256
            && typeof token === "string" && token.length > 0 && token.length <= 4096
            && !this.retiredSessions.has(id);
        });
        if (!session) return;
        this.pendingViewerSession = {
          sessionId: session.sessionId || session.session_id,
          sessionToken: session.sessionToken || session.session_token,
          relayBaseUrl: owner.relayBaseUrl,
          descriptor: session,
          owner,
        };
        this.viewerSessionOwners.set(session, owner);
        finish(session);
      } catch {
        // A bounded, single in-flight poll retries transient relay failures.
      } finally {
        clearTimeout(request.deadline);
        if (wait.request === request) wait.request = null;
        schedule();
      }
    };
    this.viewerWait = wait;
    this.viewerWaitPromise = promise;
    this.cancelViewerWait = () => finish(null, new Error("Screen sharing stopped or invitation replaced"));
    schedule();
    return promise;
  }

  viewerOwnerIsCurrent(owner) {
    return this.capturing && owner.generation === this.registrationGeneration
      && owner.deviceId === this.deviceId && owner.token === this.token
      && owner.relayBaseUrl === this.relayBaseUrl && owner.credential === this.endpointCredential;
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
    if (!sessionId || !sessionToken) throw new Error("Relay did not provide a session credential");
    const owner = this.viewerSessionOwners.get(session);
    if (this.retiredSessions.has(sessionId) || (owner && !this.viewerOwnerIsCurrent(owner))) {
      throw new Error("Viewer invitation is no longer current");
    }
    // Detach the claimed room before retiring the previous transport; it is not
    // the previous transport's cleanup authority.
    const pending = this.pendingViewerSession?.descriptor === session ? this.pendingViewerSession : null;
    if (pending) this.pendingViewerSession = null;
    this.retireViewerTransport();
    this.currentSessionId = sessionId;
    this.currentSessionToken = sessionToken;
    this.currentSessionRelayBaseUrl = pending?.relayBaseUrl
      || (this.deviceId && this.token ? this.relayBaseUrl : null);
    // A fresh session starts a fresh ICE cursor.
    this.iceCursor = 0;
    this.pc = new RTCPeerConnection({
      iceServers: normalizeIceServers(session.iceServers ?? session.ice_servers),
    });

    const pc = this.pc;
    const inbox = createHandshakeInbox((buffer) => {
      if (this.pc !== pc || this.controlChannel?.readyState !== "open") return false;
      this.controlChannel.send(buffer);
      return true;
    });
    this.handshakeInbox = inbox;
    let authenticating = false;
    const startWhenReady = () => {
      if (this.pc !== pc || authenticating || pc.connectionState !== "connected"
          || this.videoChannel?.readyState !== "open"
          || this.controlChannel?.readyState !== "open") return;
      authenticating = true;
      if (!this.invitationIsCurrent()) {
        this.retireViewerTransport();
        this.onStatus("Create an invitation link to let a viewer watch your screen.", true);
        return;
      }
      const credential = this.endpointCredential;
      this.onStatus("Verifying invitation…");
      performNativeServerHandshake(inbox, credential).then(async (keys) => {
        if (this.pc !== pc) return;
        if (!keys || credential !== this.endpointCredential || !this.invitationIsCurrent()) {
          this.retireViewerTransport();
          this.onStatus("This viewer needs your invitation link. Share a fresh invitation to try again.", true);
          this.onState("waiting");
          this.resumeViewerPolling();
          return;
        }
        this.controlRecords = new ControlRecords(keys.controlSendRaw, keys.controlRaw);
        this.videoRecords = new EncryptedRecordSender(keys.videoRaw, MAX_VIDEO_PAYLOAD_BYTES - 28);
        this.sessionInbox = createSessionInbox();
        inbox.close();
        this.handshakeInbox = null;
        const request = await this.sessionInbox.wait();
        if (this.pc !== pc || credential !== this.endpointCredential || !this.invitationIsCurrent()) return;
        if (!request) throw new Error("Update Lumina on the viewing device to use this video connection.");
        const screen = this.displayStream;
        const settings = screen?.getVideoTracks()[0]?.getSettings();
        const { profile, codecs } = readVideoSessionRequest(request, {
          max_width: settings?.width || 1920, max_height: settings?.height || 1080,
          max_fps: Math.max(this.fps, DEFAULT_FPS),
          bitrate_kbps: Math.floor(Math.max(this.bitrate, QUALITY_PRESETS.quality.bitrate) / 1000),
          color_space: "SRGB",
        });
        const codec = await pickEncoderCodec(this.encoderSettings(settings, profile), codecs);
        if (this.pc !== pc || this.displayStream !== screen || credential !== this.endpointCredential || !this.invitationIsCurrent()) return;
        if (!codec) {
          this.controlChannel.send(this.controlRecords.seal(rejectIncompatibleVideoSession()));
          this.onStatus("This viewer cannot decode the formats available in your browser.", true);
          await this.sessionInbox.wait(); // Let the viewer receive the authenticated rejection.
          throw incompatibleVideoCodec();
        }
        this.codecChoice = codec;
        this.negotiatedProfile = profile;
        this.controlChannel.send(this.controlRecords.seal(acknowledgeVideoSession(profile, codec.name)));
        this.sessionInbox.close();
        this.sessionInbox = null;
        this.onViewer(true);
        this.onState("streaming");
        this.onStatus("Viewer verified — streaming");
        this.startEncodingLoop();
      }).catch(error => {
        if (this.pc !== pc) return;
        this.retireViewerTransport();
        this.onStatus(error instanceof CodecError
          ? "This viewer cannot decode the formats available in your browser."
          : "Update Lumina on the viewing device, then share a fresh invitation to try again.", true);
        this.onState("waiting");
        this.resumeViewerPolling();
      });
    };

    // The viewer's offer creates the two channels. Bind those endpoints so
    // native and browser hosts share the same channel ownership contract.
    pc.ondatachannel = ({ channel }) => {
      if (this.pc !== pc) {
        channel.close();
        return;
      }
      if (channel.label === "lumina-video" && !this.videoChannel) {
        this.videoChannel = channel;
      } else if (channel.label === "lumina-control" && !this.controlChannel) {
        this.controlChannel = channel;
        channel.onmessage = (event) => {
          if (this.pc !== pc || this.controlChannel !== channel) return;
          if (event.data instanceof ArrayBuffer) {
            if (this.controlRecords && this.sessionInbox) {
              try {
                if (!this.sessionInbox.receive(this.controlRecords.open(event.data))) this.retireViewerTransport();
              } catch { this.retireViewerTransport(); }
            } else if (this.controlRecords) this.handleControlInput(event.data);
            else if (!inbox.receive(event.data)) {
              this.retireViewerTransport();
              this.onStatus("Viewer could not be verified. Share your invitation link to try again.", true);
              this.resumeViewerPolling();
            }
          }
        };
      } else {
        channel.close();
        return;
      }
      channel.binaryType = "arraybuffer";
      channel.onopen = startWhenReady;
      startWhenReady();
    };

    pc.onconnectionstatechange = () => {
      if (this.pc !== pc) return;
      const st = pc.connectionState;
      clearTimeout(this.viewerConnectionGrace);
      this.viewerConnectionGrace = null;
      const retire = () => {
        this.onViewer(false);
        this.onStatus("Viewer disconnected");
        this.retireViewerTransport();
        this.resumeViewerPolling();
      };
      if (st === "connected") {
        startWhenReady();
      } else if (st === "disconnected" || (st === "failed" && this.signaling?.offerFingerprint)) {
        this.viewerConnectionGrace = setTimeout(() => {
          if (this.pc === pc && ["disconnected", "failed"].includes(pc.connectionState)) retire();
        }, this.signaling?.offerFingerprint ? 27_000 : 8_000);
      } else if (st === "failed" || st === "closed") {
        retire();
      }
    };

    const signaling = {
      controller: new AbortController(),
      answerPublished: false,
      generation: 0,
      url: `${this.currentSessionRelayBaseUrl || this.relayBaseUrl}/v1/webrtc/signal`,
    };
    this.signaling = signaling;
    // ICE candidate exchange via relay signaling.
    pc.onicecandidate = (event) => {
      if (this.pc !== pc) return;
      if (!event.candidate || signaling.generation > 0) return;
      this.signalRequest(signaling, signaling.url, {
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
      }).catch(error => {
        if (!signaling.controller.signal.aborted) console.warn("ICE candidate publication failed:", error);
      });
    };

    const poll = async () => {
      if (this.signaling !== signaling || this.pc !== pc) return;
      await this.pollViewerOffer(sessionId, pc, signaling);
      if (this.signaling === signaling && this.pc === pc) {
        this.signalPollTimer = setTimeout(poll, pc.connectionState === "connected" ? 4_000 : SIGNAL_POLL_MS);
      }
    };
    this.signalPollTimer = setTimeout(poll, SIGNAL_POLL_MS);
  }

  signalRequest(signaling, url, options) {
    return fetch(url, {
      ...options,
      signal: AbortSignal.any([signaling.controller.signal, AbortSignal.timeout(OWNER_REQUEST_TIMEOUT_MS)]),
      redirect: "error",
    });
  }

  async pollViewerOffer(sessionId, pc = this.pc, signaling = this.signaling) {
    if (!pc || this.pc !== pc || !signaling || this.signaling !== signaling) return;
    const sessionToken = this.currentSessionToken;
    if (signaling.answerPublished) {
      if (signaling.offerFingerprint) await this.pollRestartOffer(sessionId, sessionToken, pc, signaling);
      if (signaling.generation === 0) await this.pollRemoteIce(sessionId, pc, signaling);
      return;
    }
    try {
      if (!pc.remoteDescription) {
        const url = new URL(signaling.url);
        url.searchParams.set("sessionId", sessionId);
        url.searchParams.set("role", "offer");
        const response = await this.signalRequest(signaling, url, {
          headers: { Authorization: `Bearer ${sessionToken}` },
        });
        if (this.rejectUnusableSignaling(signaling, response)) return;
        if (response.status === 204 || response.status === 404) return;
        if (!response.ok) throw new Error(`Offer lookup returned ${response.status}`);
        const data = await response.json();
        if (this.signaling !== signaling || !data.sdp) return;
        if ((data.generation ?? 0) !== 0) return;
        await pc.setRemoteDescription({ type: "offer", sdp: data.sdp });
        signaling.offerFingerprint = sdpFingerprints(data.sdp);
      }
      if (this.signaling !== signaling) return;
      // Retain the first SDP. The relay accepts identical publication retries.
      if (!signaling.answer) {
        const answer = await pc.createAnswer();
        if (this.signaling !== signaling) return;
        await pc.setLocalDescription(answer);
        if (this.signaling !== signaling) return;
        signaling.answer = answer.sdp;
      }
      const response = await this.signalRequest(signaling, signaling.url, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          sessionId, token: sessionToken, role: "answer", sdp: signaling.answer,
          restartSupported: Boolean(signaling.offerFingerprint),
        }),
      });
      if (this.signaling !== signaling) return;
      if (this.rejectUnusableSignaling(signaling, response)) return;
      if (!response.ok) throw new Error(`Answer publication returned ${response.status}`);
      signaling.answerPublished = true;
    } catch (error) {
      if (this.signaling === signaling) console.warn("Viewer signaling failed:", error);
    }
  }

  async pollRestartOffer(sessionId, sessionToken, pc, signaling) {
    try {
      const url = new URL(signaling.url);
      url.searchParams.set("sessionId", sessionId);
      url.searchParams.set("role", "offer");
      const response = await this.signalRequest(signaling, url, { headers: { Authorization: `Bearer ${sessionToken}` } });
      if (this.rejectUnusableSignaling(signaling, response) || !response.ok) return;
      const { generation, sdp } = await response.json();
      if (this.signaling !== signaling || !sdp) return;
      if (generation === signaling.generation + 1 && signaling.restart?.generation !== generation) {
        if (sdpFingerprints(sdp) !== signaling.offerFingerprint) {
          this.retireViewerTransport();
          this.resumeViewerPolling();
          return;
        }
        signaling.restart = { generation, sdp, remoteApplied: false, localApplied: false, answer: null, published: false };
      }
      const restart = signaling.restart;
      if (!restart || restart.generation !== generation || restart.published) return;
      const owner = AbortSignal.any([signaling.controller.signal, AbortSignal.timeout(12_000)]);
      if (!restart.remoteApplied) {
        const servers = await fetchIceServers(this.currentSessionRelayBaseUrl || this.relayBaseUrl, sessionToken, owner).catch(() => null);
        if (this.signaling !== signaling) return;
        owner.throwIfAborted();
        if (servers?.length) pc.setConfiguration({ ...pc.getConfiguration(), iceServers: normalizeIceServers(servers) });
        await pc.setRemoteDescription({ type: "offer", sdp: restart.sdp });
        restart.remoteApplied = true;
      }
      if (!restart.localApplied) {
        const description = await pc.createAnswer();
        owner.throwIfAborted();
        await pc.setLocalDescription(description);
        restart.localApplied = true;
      }
      if (!restart.answer) {
        const answer = await waitForRestartCandidates(pc, owner);
        if (sdpFingerprints(answer) !== sdpFingerprints(signaling.answer)) throw new Error("ICE restart changed the host fingerprint");
        restart.answer = answer;
        // The relay can accept and advance even if the answer response is lost.
        signaling.generation = generation;
      }
      if (this.signaling !== signaling) return;
      const published = await this.signalRequest(signaling, signaling.url, {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ sessionId, token: sessionToken, role: "answer",
          sdp: restart.answer, generation }),
      });
      if (this.rejectUnusableSignaling(signaling, published)) return;
      if (published.ok) restart.published = true;
    } catch (error) {
      if (this.signaling === signaling) console.warn("ICE restart signaling failed", error);
    }
  }

  rejectUnusableSignaling(signaling, response) {
    if (this.signaling !== signaling) return true;
    if (response.status !== 401 && response.status !== 403) return false;
    this.retireViewerTransport();
    this.onStatus("This viewer connection expired. Waiting for another viewer.", true);
    this.resumeViewerPolling();
    return true;
  }

  /**
   * Poll the relay once for remote ICE candidates and add each to the peer
   * connection. Stale candidates and transient network errors are swallowed.
   *
   * @param {string} sessionId Active relay session ID.
   * @returns {Promise<void>}
   */
  async pollRemoteIce(sessionId, pc = this.pc, signaling = this.signaling) {
    if (!pc || this.pc !== pc || !signaling || this.signaling !== signaling) return;
    let url;
    try {
      url = new URL(signaling.url);
      url.searchParams.set("sessionId", sessionId);
      url.searchParams.set("role", "ice");
      if (this.iceCursor > 0) url.searchParams.set("since", String(this.iceCursor));
      const response = await this.signalRequest(signaling, url, {
        headers: { Authorization: `Bearer ${this.currentSessionToken}` },
      });
      if (this.rejectUnusableSignaling(signaling, response)) return;
      if (response.status === 204 || response.status === 404) return;
      if (!response.ok) {
        console.warn(`ice poll: ${url} returned ${response.status}`);
        return;
      }
      const data = await response.json();
      if (this.pc !== pc) return;
      const candidates = data.candidates;
      if (!Array.isArray(candidates)) return;
      for (const entry of candidates) {
        if (this.pc !== pc) return;
        if (!entry?.candidate) continue;
        // Track the newest server timestamp so later polls only fetch new rows.
        const ts = Number(entry.ts);
        if (Number.isFinite(ts) && ts > this.iceCursor) this.iceCursor = ts;
        // Only apply the viewer's candidates — the room echoes ours back.
        if (!isApplicableIceEntry(entry, "host")) continue;
        try {
          await pc.addIceCandidate({
            candidate: entry.candidate,
            sdpMid: entry.sdpMid ?? entry.sdp_mid ?? null,
            sdpMLineIndex: entry.sdpMLineIndex ?? entry.sdp_mline_index ?? null,
          });
        } catch {
          // stale candidate — ignore, the next poll may carry a fresh one
        }
      }
    } catch (e) {
      if (this.signaling === signaling) console.warn("ICE poll failed:", e);
    }
  }

  /**
   * Start the encoding loop: read frames from the capture stream, encode via
   * WebCodecs, and send packets via the data channel. No-op if already running.
   *
   * @returns {void}
   */
  startEncodingLoop() {
    if (this.frameLoopActive || !this.negotiatedProfile || !this.codecChoice) return;
    this.frameLoopActive = true;
    const pc = this.pc;

    const track = this.displayStream?.getVideoTracks()[0];
    if (!track) {
      this.frameLoopActive = false;
      this.onStatus("No video track available", true);
      return;
    }

    this.videoNeedsKeyframe = true;
    this.forceKeyframe = true;
    const processor = new MediaStreamTrackProcessor({ track });
    const reader = processor.readable.getReader();
    this.frameReader = reader;

    const encoder = new VideoEncoder({
      output: (chunk, metadata) => {
        if (this.pc !== pc || this.encoder !== encoder || !this.frameLoopActive) return;
        this.sendEncodedChunk(chunk, metadata);
      },
      error: (e) => {
        if (this.pc !== pc || this.encoder !== encoder) return;
        this.onStatus(`Encoder error: ${e.message}`, true);
        this.frameLoopActive = false;
      },
    });
    this.encoder = encoder;

    const config = this.encoderConfiguration();
    this.encodedSize = { width: config.width, height: config.height };
    encoder.configure(config);
    let scaleCanvas = null;
    let lastEncodedTimestamp = -Infinity;

    this.onStatus(`Encoding with ${this.codecChoice.name} at ${(this.effectiveBitrate / 1_000_000).toFixed(1)} Mbps`);

    const loop = async () => {
      try {
        while (this.frameLoopActive && this.pc === pc && this.encoder === encoder) {
          const { value: frame, done } = await reader.read();
          if (done) break;
          if (!this.frameLoopActive || this.pc !== pc || this.encoder !== encoder) {
            frame.close();
            break;
          }
          try {
            if (encoder.state === "configured" && encoder.encodeQueueSize <= 1
                && frame.timestamp - lastEncodedTimestamp >= 1_000_000 / Math.min(this.fps, this.negotiatedProfile.max_fps)) {
              const keyFrame = this.forceKeyframe;
              if (this.forceKeyframe) this.forceKeyframe = false;
              let encodedFrame = frame;
              try {
                if (frame.displayWidth !== config.width || frame.displayHeight !== config.height) {
                  scaleCanvas ??= new OffscreenCanvas(config.width, config.height);
                  scaleCanvas.getContext("2d").drawImage(frame, 0, 0, config.width, config.height);
                  encodedFrame = new VideoFrame(scaleCanvas, { timestamp: frame.timestamp });
                }
                encoder.encode(encodedFrame, { keyFrame });
                lastEncodedTimestamp = frame.timestamp;
              } finally { if (encodedFrame !== frame) encodedFrame.close(); }
            }
          } finally { frame.close(); }
        }
      } catch (e) {
        if (this.frameLoopActive && this.pc === pc && this.encoder === encoder) {
          this.onStatus(`Frame read error: ${e.message}`, true);
        }
      } finally {
        reader.releaseLock();
        if (this.frameReader === reader) this.frameReader = null;
        if (this.encoder === encoder) {
          this.frameLoopActive = false;
          this.encoder = null;
          if (encoder.state !== "closed") encoder.close();
        }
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
    this.videoNeedsKeyframe = true;
    this.forceKeyframe = true;
    const reader = this.frameReader;
    this.frameReader = null;
    reader?.cancel().catch(() => {});
    const encoder = this.encoder;
    this.encoder = null;
    if (encoder && encoder.state !== "closed") encoder.close();
  }

  /**
   * Send an encoded `VideoEncoder` chunk as a Lumina video packet via the
   * video data channel. Drops the packet when the channel is closed or the
   * payload exceeds the native video limit. Larger valid packets use LMF1
   * fragments to stay within the WebRTC message budget.
   *
   * @param {EncodedVideoChunk} chunk Encoded output chunk.
   * @param {{ type?: string } | null} metadata Chunk metadata (used to detect keyframes).
   * @returns {void}
   */
  sendEncodedChunk(chunk, metadata) {
    if (!this.invitationIsCurrent()) return;
    const pc = this.pc;
    const encoder = this.encoder;
    const channel = this.videoChannel;
    const videoRecords = this.videoRecords;
    const controlRecords = this.controlRecords;
    if (!videoRecords || !controlRecords) return;
    const current = () => this.pc === pc && this.encoder === encoder && this.videoChannel === channel
      && this.videoRecords === videoRecords && this.controlRecords === controlRecords;
    const recover = () => {
      if (!current()) return;
      this.videoNeedsKeyframe = true;
      this.requestKeyframe();
    };
    if (channel?.readyState !== "open") { recover(); return; }
    try {
      if (chunk.byteLength > MAX_VIDEO_PAYLOAD_BYTES - 28) {
        recover();
        this.onStatus("This video frame is too large to send", true);
        return;
      }
      const keyframe = metadata?.type === "key" || chunk.type === "key";
      // Permit a large frame on an empty channel so recovery keyframes can
      // progress. Keep normal backlog to a small fraction of a large frame.
      const queuedBytes = channel.bufferedAmount ?? 0;
      const lowWatermark = 64 * 1024;
      if (this.videoNeedsKeyframe && !keyframe) {
        if (queuedBytes <= lowWatermark) this.requestKeyframe();
        return;
      }
      const queueBudget = 256 * 1024;
      if (queuedBytes > 0 && (
        queuedBytes + chunk.byteLength + 128 > queueBudget ||
        (this.videoNeedsKeyframe && queuedBytes > lowWatermark)
      )) {
        this.videoNeedsKeyframe = true;
        return;
      }
      const data = new Uint8Array(chunk.byteLength);
      chunk.copyTo(data);

      const track = this.displayStream?.getVideoTracks()[0];
      const settings = this.encodedSize ?? track?.getSettings();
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
        const recovered = this.videoNeedsKeyframe;
        this.videoNeedsKeyframe = false;
        if (recovered) this.onStatus("Streaming", false);
      }
    } catch {
      recover();
      if (current()) this.onStatus("Video interrupted — requesting a fresh frame", true);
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
      if (!this.invitationIsCurrent()) return;
      if (!this.controlRecords) return;
      const event = await decodeControlMessage(this.controlRecords.open(buffer));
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

  get effectiveBitrate() {
    return Math.min(this.bitrate, (this.negotiatedProfile?.bitrate_kbps ?? Infinity) * 1000);
  }

  encoderSettings(settings, profile) {
    const sourceWidth = settings?.width || 1920;
    const sourceHeight = settings?.height || 1080;
    const scale = Math.min(1, profile.max_width / sourceWidth, profile.max_height / sourceHeight);
    return {
      width: Math.max(2, Math.floor(sourceWidth * scale / 2) * 2),
      height: Math.max(2, Math.floor(sourceHeight * scale / 2) * 2),
      bitrate: Math.min(this.bitrate, profile.bitrate_kbps * 1000),
      framerate: Math.min(this.fps, profile.max_fps),
      latencyMode: "realtime",
    };
  }

  encoderConfiguration() {
    const settings = this.displayStream?.getVideoTracks()[0]?.getSettings();
    return {
      ...this.encoderSettings(settings, this.negotiatedProfile),
      codec: this.codecChoice.codec,
      ...bitstreamOptions(this.codecChoice.name),
    };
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
      this.encoder.configure(this.encoderConfiguration());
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

  /** Retire one viewer's resources while retaining the captured screen. */
  retireViewerTransport() {
    clearTimeout(this.viewerConnectionGrace);
    this.viewerConnectionGrace = null;
    this.cancelViewerWait?.();
    const pending = this.pendingViewerSession;
    this.pendingViewerSession = null;
    const active = this.currentSessionId && this.currentSessionToken && this.currentSessionRelayBaseUrl ? {
      sessionId: this.currentSessionId,
      sessionToken: this.currentSessionToken,
      relayBaseUrl: this.currentSessionRelayBaseUrl,
    } : null;
    for (const id of [pending?.sessionId, this.currentSessionId]) {
      if (!id) continue;
      this.retiredSessions.add(id);
      if (this.retiredSessions.size > 64) this.retiredSessions.delete(this.retiredSessions.values().next().value);
    }
    for (const room of [pending, active]) {
      if (room) this.closeRelayRoom(room);
    }
    this.sessionInbox?.close();
    this.sessionInbox = null;
    this.negotiatedProfile = null;
    this.codecChoice = null;
    this.encodedSize = null;
    this.signaling?.controller.abort();
    this.signaling = null;
    clearTimeout(this.signalPollTimer);
    this.signalPollTimer = null;
    // Invalidate callbacks before closing resources, which can emit events.
    const pc = this.pc;
    this.pc = null;
    this.handshakeInbox?.close();
    this.handshakeInbox = null;
    this.controlRecords?.clear();
    this.videoRecords?.clear();
    this.controlRecords = null;
    this.videoRecords = null;
    this.stopEncodingLoop();
    this.videoChannel?.close();
    this.controlChannel?.close();
    pc?.close();
    this.videoChannel = null;
    this.controlChannel = null;
    this.currentSessionId = null;
    this.currentSessionToken = null;
    this.currentSessionRelayBaseUrl = null;
  }

  /** Release only a room whose exact credential was captured by this owner. */
  closeRelayRoom(room) {
    const key = `${room.relayBaseUrl}\n${room.sessionId}`;
    if (this.relayCloseRequests.has(key)) return;
    // Bound cleanup ownership even under repeated failed viewer handshakes.
    if (this.relayCloseRequests.size >= 64) {
      const [oldKey, oldRequest] = this.relayCloseRequests.entries().next().value;
      clearTimeout(oldRequest.deadline);
      this.relayCloseRequests.delete(oldKey);
      oldRequest.controller.abort();
      console.warn("Retired viewer cleanup capacity reached");
    }
    const request = { controller: new AbortController(), deadline: null };
    this.relayCloseRequests.set(key, request);
    request.deadline = setTimeout(() => request.controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
    fetch(`${room.relayBaseUrl}/v1/sessions/${encodeURIComponent(room.sessionId)}/close`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ token: room.sessionToken }),
      signal: request.controller.signal,
      redirect: "error",
      keepalive: true,
    }).then(response => {
      if (!response.ok) console.warn("Retired viewer cleanup was rejected", response.status);
    }).catch(() => {
      console.warn("Retired viewer cleanup could not reach the relay");
    }).finally(() => {
      clearTimeout(request.deadline);
      if (this.relayCloseRequests.get(key) === request) this.relayCloseRequests.delete(key);
    });
  }

  /**
   * Full cleanup — stop capture, encoding, the peer connection, and all timers.
   *
   * @returns {void}
   */
  stop() {
    this.registrationGeneration++;
    if (this.registrationDeadline) clearTimeout(this.registrationDeadline);
    this.registrationDeadline = null;
    this.registrationAbort?.abort();
    this.registrationAbort = null;
    this.stopPresence();
    if (this.invitationTimer) clearTimeout(this.invitationTimer);
    this.invitationTimer = null;
    this.invitationDeadline = 0;
    this.cancelViewerWait?.();
    this.retireViewerTransport();
    if (this.sessionPollTimer) {
      clearInterval(this.sessionPollTimer);
      this.sessionPollTimer = null;
    }
    this.displayStream?.getTracks().forEach((t) => t.stop());
    this.displayStream = null;
    this.capturing = false;
    this.deviceId = null;
    this.token = null;
    this.endpointCredential = null;
    this.retiredSessions.clear();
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

  getInvitation() {
    if (!this.capturing || !this.invitationIsCurrent() || !this.deviceId || !this.token) return null;
    return { deviceId: this.deviceId, token: this.token, credential: this.endpointCredential };
  }

  /** Fresh owner authorization; relay code expiry never grants a longer lifetime. */
  createInvitation(lifetimeSeconds = 300) {
    if (!this.capturing || !this.deviceId || !this.token) throw new Error("Start sharing your screen first.");
    const lifetimeMs = Math.min(300, Math.max(1, Number(lifetimeSeconds) || 300)) * 1000;
    this.retireViewerTransport();
    if (this.invitationTimer) clearTimeout(this.invitationTimer);
    this.endpointCredential = bytesToBase64(crypto.getRandomValues(new Uint8Array(32)));
    this.invitationDeadline = performance.now() + lifetimeMs;
    const credential = this.endpointCredential;
    this.invitationTimer = setTimeout(() => {
      if (credential === this.endpointCredential) this.revokeInvitation();
    }, lifetimeMs);
    this.resumeViewerPolling();
    return this.getInvitation();
  }

  invitationIsCurrent() {
    if (!this.endpointCredential) return false;
    if (performance.now() < this.invitationDeadline) return true;
    this.revokeInvitation();
    return false;
  }

  revokeInvitation() {
    if (this.invitationTimer) clearTimeout(this.invitationTimer);
    this.invitationTimer = null;
    this.invitationDeadline = 0;
    this.endpointCredential = null;
    this.retireViewerTransport();
    this.onViewer(false);
    this.onState("waiting");
    this.onStatus("Invitation expired. Create a new invitation link to keep sharing.");
  }

  resumeViewerPolling() {
    if (!this.capturing || this.pc || this.viewerWaitPromise || !this.invitationIsCurrent()) return;
    const credential = this.endpointCredential;
    this.waitForViewer().then(session => {
      if (credential === this.endpointCredential && this.invitationIsCurrent()
          && this.capturing && !this.pc) return this.acceptSession(session);
    }).catch(() => {});
  }
}

/** Bound untrusted pre-auth traffic and settle every waiter on retirement. */
function createHandshakeInbox(send) {
  const queue = [];
  const waiters = [];
  let closed = false;
  return {
    send,
    receive(buffer) {
      if (closed || buffer.byteLength > 4096 || parseControlEnvelope(buffer)?.kind !== MSG_HANDSHAKE) return false;
      const waiter = waiters.shift();
      if (waiter) waiter.finish(buffer);
      else if (queue.length < 4) queue.push(buffer);
      else return false;
      return true;
    },
    waitForBinary(timeoutMs) {
      if (queue.length) return Promise.resolve(queue.shift());
      if (closed) return Promise.resolve(null);
      return new Promise((resolve) => {
        const waiter = { finish: (value) => {
          clearTimeout(timer);
          const index = waiters.indexOf(waiter);
          if (index >= 0) waiters.splice(index, 1);
          resolve(value);
        } };
        const timer = setTimeout(() => waiter.finish(null), timeoutMs);
        waiters.push(waiter);
      });
    },
    close() {
      closed = true;
      queue.length = 0;
      for (const waiter of waiters.splice(0)) waiter.finish(null);
    },
  };
}
