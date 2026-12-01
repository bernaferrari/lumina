/**
 * Web host mode — share your screen from the browser, Google-Meet style.
 *
 * Uses getDisplayMedia() for capture, WebCodecs VideoEncoder for encoding,
 * and WebRTC data channels for transport through the relay.
 *
 * The viewer side needs zero changes: packets arrive on the same
 * "lumina-video" data channel in the same Lumina packet format.
 */

import { decodeControlMessage } from "./control.js";
import { CodecError } from "./errors.js";
import { bytesToBase64 } from "./native-handshake.js";
import {
  DEFAULT_BITRATE,
  DEFAULT_FPS,
  QUALITY_PRESETS,
  buildEncoderConfiguration,
  computeEncoderSettings,
  pickEncoderCodec,
  sendHostEncodedChunk,
  startHostEncodingLoop,
  stopHostEncodingLoop,
  verifyPacketFormat,
} from "./host-video.js";
import {
  assertValidRelayBaseUrl,
  closeHostRelayRoom,
  refreshHostPresence,
  registerHostDevice,
  startHostPresence,
  stopHostPresence,
  waitForHostViewer,
} from "./host-relay.js";
import {
  acceptHostSession,
  pollHostRemoteIce,
  pollHostRestartOffer,
  pollHostViewerOffer,
  rejectUnusableSignaling,
  signalRequest,
} from "./host-signaling.js";

export { verifyPacketFormat };

export class WebHost {
  /**
   * @param {object} [options]
   * @param {string} [options.relayBaseUrl] Relay URL (e.g. https://relay.example.com).
   * @param {(message: string, isError?: boolean) => void} [options.onStatus] Status callback `(message, isError)`.
   * @param {(state: string) => void} [options.onState] State callback — one of
   *   `'idle' | 'capturing' | 'waiting' | 'streaming' | 'stopped'`.
   * @param {(connected: boolean) => void} [options.onViewer] Viewer connected/disconnected callback.
   */
  constructor({ relayBaseUrl = "", onStatus, onState, onViewer } = {}) {
    this.relayBaseUrl = (relayBaseUrl || "").replace(/\/+$/, "");
    this.onStatus = onStatus || (() => {});
    this.onState = onState || (() => {});
    this.onViewer = onViewer || (() => {});

    /** @type {string | null} */
    this.deviceId = null;
    /** @type {string | null} */
    this.token = null;
    /** @type {MediaStream | null} */
    this.displayStream = null;
    /** @type {VideoEncoder | null} */
    this.encoder = null;
    /** @type {RTCPeerConnection | null} */
    this.pc = null;
    /** @type {RTCDataChannel | null} */
    this.videoChannel = null;
    /** @type {RTCDataChannel | null} */
    this.controlChannel = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.sessionPollTimer = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.signalPollTimer = null;
    /** @type {any} */
    this.signaling = null;
    this.frameLoopActive = false;
    /** @type {ReadableStreamDefaultReader<VideoFrame> | null} */
    this.frameReader = null;
    this.videoNeedsKeyframe = true;
    this.forceKeyframe = true;
    /** @type {string | null} */
    this.currentSessionId = null;
    /** @type {string | null} */
    this.currentSessionToken = null;
    /** @type {string | null} */
    this.currentSessionRelayBaseUrl = null;
    /** Last-seen `ts` cursor for incremental ICE polling (`&since=`). */
    this.iceCursor = 0;
    /** @type {{ name: string, codec: string } | null} */
    this.codecChoice = null;
    this.bitrate = DEFAULT_BITRATE;
    this.fps = DEFAULT_FPS;
    this.capturing = false;
    // Never supplied to registration or signaling: only the owner's invitation.
    /** @type {string | null} */
    this.endpointCredential = null;
    this.supportCode = null;
    /** @type {any} */
    this.controlRecords = null;
    /** @type {any} */
    this.videoRecords = null;
    /** @type {any} */
    this.handshakeInbox = null;
    /** @type {any} */
    this.sessionInbox = null;
    /** @type {any} */
    this.negotiatedProfile = null;
    /** @type {{ width: number, height: number } | null} */
    this.encodedSize = null;
    this.invitationDeadline = 0;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.invitationTimer = null;
    /** @type {Promise<any> | null} */
    this.viewerWaitPromise = null;
    /** @type {(() => void) | null} */
    this.cancelViewerWait = null;
    /** @type {any} */
    this.viewerWait = null;
    /** @type {any} */
    this.pendingViewerSession = null;
    /** @type {WeakMap<object, any>} */
    this.viewerSessionOwners = new WeakMap();
    /** @type {Map<string, any>} */
    this.relayCloseRequests = new Map();
    /** @type {Set<string>} */
    this.retiredSessions = new Set();
    this.registrationGeneration = 0;
    /** @type {AbortController | null} */
    this.registrationAbort = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.registrationDeadline = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.presenceTimer = null;
    /** @type {{ controller: AbortController, deadline: ReturnType<typeof setTimeout> | null } | null} */
    this.presenceRequest = null;
    this.presenceFailed = false;
    /** @type {(() => void) | null} */
    this.presenceResumeHandler = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.viewerConnectionGrace = null;
  }

  /**
   * Validate `this.relayBaseUrl` is an absolute http(s) URL before any network call.
   *
   * @returns {string}
   */
  assertValidRelayBaseUrl() {
    return assertValidRelayBaseUrl(this.relayBaseUrl);
  }

  /**
   * Register this browser as a host device on the relay.
   *
   * @param {{ ssoToken?: string | null, enrollmentToken?: string | null }} [opts]
   * @returns {Promise<{ deviceId: string, token: string }>}
   */
  registerDevice(opts = {}) {
    return registerHostDevice(this, opts);
  }

  /**
   * Capture the screen via `getDisplayMedia()` and pick an encoder codec.
   *
   * @param {{ width?: number, height?: number, fps?: number, bitrate?: number }} [opts]
   * @returns {Promise<void>}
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
      stream.getTracks().forEach((track) => track.stop());
      throw new Error("Screen sharing stopped or registration replaced");
    }
    const previous = this.displayStream;
    if (previous && previous !== stream) previous.getTracks().forEach((track) => track.stop());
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
      stream.getTracks().forEach((track) => track.stop());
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
    startHostPresence(this);
  }

  stopPresence() {
    stopHostPresence(this);
  }

  /** @param {number} generation */
  refreshPresence(generation) {
    return refreshHostPresence(this, generation);
  }

  /**
   * Wait for a viewer to connect by polling the relay for pending sessions.
   *
   * @returns {Promise<Record<string, any>>}
   */
  waitForViewer() {
    return waitForHostViewer(this);
  }

  /** @param {{ generation: number, deviceId: string | null, token: string | null, relayBaseUrl: string, credential: string | null }} owner */
  viewerOwnerIsCurrent(owner) {
    return this.capturing && owner.generation === this.registrationGeneration
      && owner.deviceId === this.deviceId && owner.token === this.token
      && owner.relayBaseUrl === this.relayBaseUrl && owner.credential === this.endpointCredential;
  }

  /**
   * Accept a viewer session and begin signaling.
   *
   * @param {Record<string, any>} session
   * @returns {Promise<void>}
   */
  acceptSession(session) {
    return acceptHostSession(this, session);
  }

  /**
   * @param {{ controller: AbortController }} signaling
   * @param {string | URL} url
   * @param {RequestInit} [options]
   */
  signalRequest(signaling, url, options) {
    return signalRequest(signaling, url, options);
  }

  /**
   * @param {string} sessionId
   * @param {RTCPeerConnection | null} [pc]
   * @param {any} [signaling]
   */
  pollViewerOffer(sessionId, pc = this.pc, signaling = this.signaling) {
    return pollHostViewerOffer(this, sessionId, pc, signaling);
  }

  /**
   * @param {string} sessionId
   * @param {string} sessionToken
   * @param {RTCPeerConnection} pc
   * @param {any} signaling
   */
  pollRestartOffer(sessionId, sessionToken, pc, signaling) {
    return pollHostRestartOffer(this, sessionId, sessionToken, pc, signaling);
  }

  /**
   * @param {any} signaling
   * @param {Response} response
   */
  rejectUnusableSignaling(signaling, response) {
    return rejectUnusableSignaling(this, signaling, response);
  }

  /**
   * @param {string} sessionId
   * @param {RTCPeerConnection | null} [pc]
   * @param {any} [signaling]
   */
  pollRemoteIce(sessionId, pc = this.pc, signaling = this.signaling) {
    return pollHostRemoteIce(this, sessionId, pc, signaling);
  }

  startEncodingLoop() {
    startHostEncodingLoop(this);
  }

  stopEncodingLoop() {
    stopHostEncodingLoop(this);
  }

  /**
   * @param {EncodedVideoChunk} chunk
   * @param {{ type?: string } | null} [metadata]
   */
  sendEncodedChunk(chunk, metadata = null) {
    sendHostEncodedChunk(this, chunk, metadata);
  }

  /**
   * Handle control input from the viewer (mouse, keyboard).
   * Browser hosts are view-only by design — control events are decoded but not injected.
   *
   * @param {ArrayBuffer} buffer
   * @returns {Promise<void>}
   */
  async handleControlInput(buffer) {
    try {
      if (!this.invitationIsCurrent()) return;
      if (!this.controlRecords) return;
      const event = await decodeControlMessage(this.controlRecords.open(buffer));
      if (!event) return;
      switch (event.type) {
        case "mouse_move":
        case "mouse_button":
        case "mouse_scroll":
        case "key":
          // Control is only possible with a native host-agent.
          break;
        default:
          break;
      }
    } catch (e) {
      console.warn("control decode", e);
    }
  }

  requestKeyframe() {
    this.forceKeyframe = true;
  }

  get effectiveBitrate() {
    return Math.min(this.bitrate, (this.negotiatedProfile?.bitrate_kbps ?? Infinity) * 1000);
  }

  /**
   * @param {MediaTrackSettings | undefined | null} settings
   * @param {{ max_width: number, max_height: number, max_fps: number, bitrate_kbps: number }} profile
   */
  encoderSettings(settings, profile) {
    return computeEncoderSettings(settings, profile, { bitrate: this.bitrate, fps: this.fps });
  }

  encoderConfiguration() {
    const settings = this.displayStream?.getVideoTracks()[0]?.getSettings();
    return buildEncoderConfiguration(settings, this.negotiatedProfile, /** @type {{ name: string, codec: string }} */ (this.codecChoice), {
      bitrate: this.bitrate,
      fps: this.fps,
    });
  }

  /** @param {number} bps */
  setBitrate(bps) {
    if (!Number.isFinite(bps) || bps <= 0) return;
    this.bitrate = bps;
    if (this.encoder?.state === "configured") {
      this.encoder.configure(this.encoderConfiguration());
    }
  }

  /** @param {"quality" | "balanced" | "data-saver"} preset */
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
    const wasStreaming = Boolean(this.negotiatedProfile);
    if (this.viewerConnectionGrace !== null) clearTimeout(this.viewerConnectionGrace);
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
      if (this.retiredSessions.size > 64) {
        const oldest = this.retiredSessions.values().next().value;
        if (oldest !== undefined) this.retiredSessions.delete(oldest);
      }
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
    if (this.signalPollTimer !== null) clearTimeout(this.signalPollTimer);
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
    if (wasStreaming) this.onViewer(false);
  }

  /** @param {{ relayBaseUrl: string, sessionId: string, sessionToken: string }} room */
  closeRelayRoom(room) {
    closeHostRelayRoom(this, room);
  }

  /** Full cleanup — stop capture, encoding, the peer connection, and all timers. */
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
    this.supportCode = null;
    this.retiredSessions.clear();
    this.onState("stopped");
    this.onStatus("Stopped");
  }

  /** @returns {string | null} */
  getDeviceId() {
    return this.deviceId;
  }

  getInvitation() {
    if (!this.capturing || !this.invitationIsCurrent() || !this.deviceId || !this.token) return null;
    return {
      deviceId: this.deviceId,
      token: this.token,
      credential: this.endpointCredential,
      code: this.supportCode,
      expiresAt: Date.now() + (this.invitationDeadline - performance.now()),
    };
  }

  /** Fresh owner authorization; relay code expiry never grants a longer lifetime. */
  createInvitation(lifetimeSeconds = 300, supportCode = "") {
    if (!this.capturing || !this.deviceId || !this.token) throw new Error("Start sharing your screen first.");
    const lifetimeMs = Math.min(300, Math.max(1, Number(lifetimeSeconds) || 300)) * 1000;
    this.retireViewerTransport();
    if (this.invitationTimer) clearTimeout(this.invitationTimer);
    this.supportCode = /^\d{6}$/.test(supportCode) ? supportCode : null;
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
    this.supportCode = null;
    this.retireViewerTransport();
    this.onState("waiting");
    this.onStatus("Sharing access expired. Invite the viewer again for a new code or link.");
  }

  resumeViewerPolling() {
    if (!this.capturing || this.pc || this.viewerWaitPromise || !this.invitationIsCurrent()) return;
    const credential = this.endpointCredential;
    this.waitForViewer().then((session) => {
      if (credential === this.endpointCredential && this.invitationIsCurrent()
          && this.capturing && !this.pc) return this.acceptSession(session);
    }).catch(() => {});
  }
}
