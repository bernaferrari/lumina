import { decodeControlMessage } from "./control.js";
import { performNativeClientHandshake } from "./native-handshake.js";
import { VideoFrameReassembler } from "./video-fragment.js";
import { assertControlMessageSize } from "./protocol.js";

const DEFAULT_ICE_SERVERS = [{ urls: "stun:stun.l.google.com:19302" }];
const SIGNAL_POLL_MS = 200;
const CONTROL_OPEN_TIMEOUT_MS = 15_000;
const CONTROL_BUFFER_LOW_THRESHOLD = 1_048_576; // 1 MiB SCTP backpressure threshold

function normalizeIceServers(iceServers) {
  if (!Array.isArray(iceServers) || iceServers.length === 0) {
    return DEFAULT_ICE_SERVERS;
  }
  return iceServers
    .map((entry) => {
      if (typeof entry === "string") return { urls: entry };
      const urls = entry.urls ?? entry.url;
      const normalized = {
        urls: Array.isArray(urls) ? urls : [urls].filter(Boolean),
      };
      if (entry.username) normalized.username = entry.username;
      if (entry.credential) normalized.credential = entry.credential;
      return normalized;
    })
    .filter((entry) => entry.urls && entry.urls.length > 0);
}

function signalingRoot(relayEndpoint) {
  return relayEndpoint.replace(/\/$/, "");
}

async function postSignal(signalingUrl, envelope) {
  const response = await fetch(`${signalingUrl}/v1/webrtc/signal`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(envelope),
  });
  if (!response.ok) {
    throw new Error(`Signaling POST failed (${response.status})`);
  }
}

async function pollSignal(signalingUrl, sessionId, token, role, since = 0) {
  const url = new URL(`${signalingUrl}/v1/webrtc/signal`);
  url.searchParams.set("sessionId", sessionId);
  url.searchParams.set("role", role);
  if (since > 0) url.searchParams.set("since", String(since));
  const response = await fetch(url, {
    headers: { Authorization: `Bearer ${token}` },
  });
  if (response.status === 204 || response.status === 404) return null;
  if (!response.ok) return null;
  return response.json();
}

/**
 * Fetch fresh ICE servers from the relay (`GET {relayBase}/v1/webrtc/ice`)
 * using the same bearer auth header as every other authenticated relay call.
 * Response shape: `{ iceServers: [...] }`.
 *
 * @param {string} relayEndpoint Relay base URL.
 * @param {string} token Relay session token.
 * @returns {Promise<unknown[] | null>} The refreshed ICE server list, or `null`.
 */
export async function fetchIceServers(relayEndpoint, token) {
  const base = signalingRoot(relayEndpoint);
  const response = await fetch(`${base}/v1/webrtc/ice`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  if (!response.ok) {
    throw new Error(`ICE server refresh failed (${response.status})`);
  }
  const data = await response.json();
  return Array.isArray(data.iceServers) ? data.iceServers : null;
}

/**
 * Map a signaling role string to a peer side: `"viewer"` (offerer) or
 * `"host"` (answerer). Returns `null` for unknown/absent roles.
 *
 * @param {unknown} role
 * @returns {"viewer" | "host" | null}
 */
export function iceRoleSide(role) {
  const value = String(role ?? "").toLowerCase();
  if (["host", "answerer", "answer", "device"].includes(value)) return "host";
  if (["viewer", "offerer", "offer", "client"].includes(value)) return "viewer";
  return null;
}

/**
 * Should a polled ICE entry be applied locally? Entries that name a side must
 * be the OPPOSITE of ours (the relay room echoes our own candidates back);
 * legacy entries without a role are always applied.
 *
 * @param {{ role?: unknown }} entry Polled signaling entry.
 * @param {"viewer" | "host"} localSide Our side of the session.
 * @returns {boolean}
 */
export function isApplicableIceEntry(entry, localSide) {
  const side = iceRoleSide(entry?.role);
  return side == null || side !== localSide;
}

export class LuminaWebRtcViewer {
  /**
   * @param {object} options
   * @param {string} options.relayEndpoint
   * @param {string} options.sessionId
   * @param {string} options.token
   * @param {unknown[]} [options.iceServers]
   * @param {string} [options.password] Device password for native FS handshake
   * @param {(packet: ArrayBuffer) => void} options.onVideoPacket
   * @param {(text: string) => void} [options.onClipboard]
   * @param {(event: { pcm: Int16Array, sample_rate: number, channels: number }) => void} [options.onAudioPcm]
   * @param {(displays: object[]) => void} [options.onDisplays]
   * @param {(cursor: object) => void} [options.onCollabCursor]
   * @param {(event: object) => void} [options.onFileEvent]
   * @param {(state: string) => void} [options.onConnectionState]
   * @param {(result: { mode: string, videoKey?: CryptoKey }) => void} [options.onE2ee]
   */
  constructor({
    relayEndpoint,
    sessionId,
    token,
    iceServers,
    password,
    onVideoPacket,
    onClipboard,
    onAudioPcm,
    onDisplays,
    onCollabCursor,
    onFileEvent,
    onConnectionState,
    onE2ee,
  }) {
    this.signalingUrl = signalingRoot(relayEndpoint);
    this.sessionId = sessionId;
    this.token = token;
    this.password = password ?? "";
    this.iceServers = normalizeIceServers(iceServers);
    this.onVideoPacket = onVideoPacket;
    this.onClipboard = onClipboard;
    this.onAudioPcm = onAudioPcm;
    this.onDisplays = onDisplays;
    this.onCollabCursor = onCollabCursor;
    this.onFileEvent = onFileEvent;
    this.onConnectionState = onConnectionState;
    this.onE2ee = onE2ee;
    this.pc = null;
    this.videoChannel = null;
    this.controlChannel = null;
    this.pollTimer = null;
    this.closed = false;
    this.connected = false;
    this.videoReassembler = new VideoFrameReassembler();
    /** @type {((buf: ArrayBuffer) => void) | null} */
    this._handshakeWaiter = null;
    /** @type {ArrayBuffer[]} */
    this._earlyControl = [];
    /** @type {((ch: RTCDataChannel) => void) | null} */
    this._controlOpenResolve = null;
    /** True while native handshake owns the control channel. */
    this._handshakeActive = false;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this._iceRefreshTimer = null;
    /** Last-seen `ts` cursor for incremental ICE polling (`&since=`). */
    this._iceCursor = 0;
  }

  async connect() {
    if (!("RTCPeerConnection" in window)) {
      throw new Error("WebRTC is not supported in this browser");
    }

    this.pc = new RTCPeerConnection({
      iceServers: this.iceServers,
    });
    const pc = this.pc;
    this.videoReassembler.reset();

    this.pc.onconnectionstatechange = () => {
      const state = this.pc?.connectionState ?? "closed";
      this.onConnectionState?.(state);
      if (state === "connected") this.connected = true;
      if (state === "failed" || state === "disconnected") {
        this.connected = false;
      }
    };

    // The offerer creates the two protocol channels before its SDP offer.
    // Reliable ordered video also preserves native fragmented-frame order.
    for (const channel of [
      this.pc.createDataChannel("lumina-video", { ordered: true }),
      this.pc.createDataChannel("lumina-control", { ordered: true }),
    ]) {
      if (channel.label === "lumina-video") {
        this.videoChannel = channel;
        channel.binaryType = "arraybuffer";
        channel.onmessage = (message) => {
          if (this.closed || this.pc !== pc || this.videoChannel !== channel) return;
          if (message.data instanceof ArrayBuffer) {
            const packet = this.videoReassembler.push(message.data);
            if (packet) this.onVideoPacket(packet);
          }
        };
      }
      if (channel.label === "lumina-control") {
        this.controlChannel = channel;
        channel.binaryType = "arraybuffer";
        channel.onmessage = (message) => {
          if (this.closed || this.pc !== pc || this.controlChannel !== channel) return;
          this.handleControlBinary(message.data);
        };
        const notifyOpen = () => {
          this._controlOpenResolve?.(channel);
          this._controlOpenResolve = null;
        };
        if (channel.readyState === "open") {
          notifyOpen();
        } else {
          channel.onopen = notifyOpen;
        }
      }
    }

    this.pc.onicecandidate = (event) => {
      if (!event.candidate) return;
      postSignal(this.signalingUrl, {
        sessionId: this.sessionId,
        token: this.token,
        role: "ice",
        candidate: event.candidate.candidate,
        sdpMid: event.candidate.sdpMid,
        sdpMLineIndex: event.candidate.sdpMLineIndex,
      }).catch((error) => console.warn("ice post failed", error));
    };

    const offer = await this.pc.createOffer();
    await this.pc.setLocalDescription(offer);
    await postSignal(this.signalingUrl, {
      sessionId: this.sessionId,
      token: this.token,
      role: "offer",
      sdp: offer.sdp,
    });

    this.startPolling();
    await this.runNativeHandshakeIfPossible();
  }

  /**
   * Wait for control channel, then attempt native X25519 FS handshake.
   * Falls back to password mode via onE2ee when handshake is unavailable.
   */
  async runNativeHandshakeIfPossible() {
    const control = await this.waitForControlOpen(CONTROL_OPEN_TIMEOUT_MS);
    if (!control || this.closed) {
      this.onE2ee?.({ mode: "password-browser" });
      return;
    }

    this._handshakeActive = true;
    try {
      const handshake = await performNativeClientHandshake(
        {
          send: (buffer) => this.sendControl(buffer),
          waitForBinary: (timeoutMs) => this.waitForHandshakeBinary(timeoutMs),
        },
        this.password,
      );

      if (handshake?.videoKey) {
        this.onE2ee?.({ mode: "webrtc-native-fs", videoKey: handshake.videoKey });
      } else {
        this.onE2ee?.({ mode: "password-browser" });
      }
    } finally {
      this._handshakeActive = false;
    }

    // Drain any non-handshake control frames buffered during the handshake.
    while (this._earlyControl.length > 0) {
      const buf = this._earlyControl.shift();
      if (buf) this.handleControlMessage(buf);
    }
  }

  /**
   * @param {number} timeoutMs
   * @returns {Promise<RTCDataChannel | null>}
   */
  waitForControlOpen(timeoutMs) {
    if (this.controlChannel?.readyState === "open") {
      return Promise.resolve(this.controlChannel);
    }
    return new Promise((resolve) => {
      const timer = window.setTimeout(() => {
        this._controlOpenResolve = null;
        resolve(null);
      }, timeoutMs);
      this._controlOpenResolve = (ch) => {
        window.clearTimeout(timer);
        resolve(ch);
      };
    });
  }

  /**
   * @param {number} timeoutMs
   * @returns {Promise<ArrayBuffer | null>}
   */
  waitForHandshakeBinary(timeoutMs) {
    if (this._earlyControl.length > 0) {
      return Promise.resolve(this._earlyControl.shift() ?? null);
    }
    return new Promise((resolve) => {
      const timer = window.setTimeout(() => {
        if (this._handshakeWaiter) {
          this._handshakeWaiter = null;
          resolve(null);
        }
      }, timeoutMs);
      this._handshakeWaiter = (buf) => {
        window.clearTimeout(timer);
        this._handshakeWaiter = null;
        resolve(buf);
      };
    });
  }

  /**
   * @param {ArrayBuffer} buffer
   */
  handleControlBinary(buffer) {
    if (!(buffer instanceof ArrayBuffer)) return;
    // During handshake, deliver frames to the waiter first.
    if (this._handshakeWaiter) {
      this._handshakeWaiter(buffer);
      return;
    }
    // Handshake in progress but no waiter yet (or between steps): buffer.
    if (this._handshakeActive) {
      this._earlyControl.push(buffer);
      return;
    }
    this.handleControlMessage(buffer);
  }

  startPolling() {
    this.pollTimer = window.setInterval(() => this.pollOnce(), SIGNAL_POLL_MS);
  }

  async pollOnce() {
    if (this.closed || !this.pc) return;

    if (this.pc.remoteDescription == null) {
      const answer = await pollSignal(this.signalingUrl, this.sessionId, this.token, "answer");
      const sdp = answer?.sdp;
      if (sdp) {
        await this.pc.setRemoteDescription({ type: "answer", sdp });
      }
    }

    const ice = await pollSignal(this.signalingUrl, this.sessionId, this.token, "ice", this._iceCursor);
    const candidates = ice?.candidates;
    if (Array.isArray(candidates)) {
      for (const entry of candidates) {
        if (!entry?.candidate) continue;
        // Track the newest server timestamp so later polls only fetch new rows.
        const ts = Number(entry.ts);
        if (Number.isFinite(ts) && ts > this._iceCursor) this._iceCursor = ts;
        // Only apply the peer's candidates — the room echoes ours back.
        if (!isApplicableIceEntry(entry, "viewer")) continue;
        try {
          await this.pc.addIceCandidate({
            candidate: entry.candidate,
            sdpMid: entry.sdpMid ?? entry.sdp_mid ?? null,
            sdpMLineIndex: entry.sdpMLineIndex ?? entry.sdp_mline_index ?? null,
          });
        } catch (error) {
          console.warn("addIceCandidate", error);
        }
      }
    }
  }

  handleControlMessage(buffer) {
    const pc = this.pc;
    if (this.closed || !pc) return;
    return decodeControlMessage(buffer)
      .then((event) => {
        if (!event || this.closed || this.pc !== pc) return;
        switch (event.type) {
          case "clipboard":
            if (event.text) this.onClipboard?.(event.text);
            break;
          case "audio_pcm":
            if (event.pcm) {
              this.onAudioPcm?.({
                pcm: event.pcm,
                sample_rate: event.sample_rate,
                channels: event.channels,
              });
            }
            break;
          case "displays":
            if (Array.isArray(event.displays)) this.onDisplays?.(event.displays);
            break;
          case "collab_cursor":
            this.onCollabCursor?.(event);
            break;
          case "file_start":
          case "file_chunk":
          case "file_ack":
            this.onFileEvent?.(event);
            break;
          default:
            break;
        }
      })
      .catch((error) => {
        if (this.closed || this.pc !== pc) return;
        console.warn("control decode", error);
      });
  }

  sendControl(buffer) {
    assertControlMessageSize(buffer);
    if (!this.controlChannel || this.controlChannel.readyState !== "open") return false;
    this.controlChannel.send(buffer);
    return true;
  }

  /**
   * Send a control frame, waiting first for SCTP backpressure to drain so
   * bulk transfers (file chunks) cannot balloon `bufferedAmount` without bound.
   * Resolves early (with `false`) when the channel closed mid-transfer.
   *
   * @param {ArrayBuffer} buffer
   * @returns {Promise<boolean>}
   */
  async sendControlWithBackpressure(buffer) {
    assertControlMessageSize(buffer);
    const channel = this.controlChannel;
    if (!channel || channel.readyState !== "open") return false;
    if (channel.bufferedAmount > CONTROL_BUFFER_LOW_THRESHOLD) {
      if (typeof channel.bufferedAmountLowThreshold === "number" && typeof channel.addEventListener === "function") {
        channel.bufferedAmountLowThreshold = CONTROL_BUFFER_LOW_THRESHOLD;
        await new Promise((resolve) => {
          const finish = () => {
            channel.removeEventListener("bufferedamountlow", onLow);
            channel.removeEventListener("close", onStateChange);
            resolve();
          };
          const onLow = () => finish();
          const onStateChange = () => {
            if (channel.readyState !== "open") finish();
          };
          channel.addEventListener("bufferedamountlow", onLow);
          channel.addEventListener("close", onStateChange);
        });
      } else {
        // No bufferedamountlow support — poll with a small await delay.
        while (!this.closed && this.controlChannel === channel && channel.readyState === "open"
            && channel.bufferedAmount > CONTROL_BUFFER_LOW_THRESHOLD) {
          await new Promise((resolve) => setTimeout(resolve, 20));
        }
      }
    }
    if (this.closed || this.controlChannel !== channel || channel.readyState !== "open") return false;
    channel.send(buffer);
    return true;
  }

  /**
   * Replace ICE servers on the live peer connection (TURN REST credential refresh).
   * Does not restart ICE by itself — new allocations use the updated credentials.
   * @param {unknown[]} iceServers
   * @returns {boolean}
   */
  updateIceServers(iceServers) {
    const next = normalizeIceServers(iceServers);
    this.iceServers = next;
    if (!this.pc || typeof this.pc.setConfiguration !== "function") return false;
    try {
      const current = typeof this.pc.getConfiguration === "function"
        ? this.pc.getConfiguration()
        : {};
      this.pc.setConfiguration({
        ...current,
        iceServers: next,
      });
      return true;
    } catch (error) {
      console.warn("updateIceServers failed", error);
      return false;
    }
  }

  /**
   * Schedule a one-shot ICE credential refresh before TURN REST expiry.
   * @param {number | null | undefined} expiryEpochSec
   * @param {() => Promise<unknown[] | null | undefined>} refreshFn
   */
  scheduleIceRefresh(expiryEpochSec, refreshFn) {
    if (this._iceRefreshTimer != null) {
      clearTimeout(this._iceRefreshTimer);
      this._iceRefreshTimer = null;
    }
    if (!expiryEpochSec || typeof refreshFn !== "function") return;
    const now = Math.floor(Date.now() / 1000);
    // Refresh 5 minutes before expiry, but at least 30s from now.
    const refreshAt = expiryEpochSec - 300;
    const delayMs = Math.max(30_000, (refreshAt - now) * 1000);
    // Cap at 24h so a bad expiry cannot pin a huge timer.
    if (delayMs > 86_400_000) return;
    this._iceRefreshTimer = setTimeout(() => {
      this._iceRefreshTimer = null;
      Promise.resolve()
        .then(() => refreshFn())
        .then((servers) => {
          if (!servers || this.closed) return;
          this.updateIceServers(servers);
          const nextExp = earliestTurnExpiry(servers);
          if (nextExp) this.scheduleIceRefresh(nextExp, refreshFn);
        })
        .catch((error) => console.warn("ICE credential refresh failed", error));
    }, delayMs);
  }

  disconnect() {
    this.closed = true;
    this.videoReassembler.reset();
    this._handshakeActive = false;
    // Resolve (not merely drop) any pending handshake/control-open waiters —
    // otherwise connect() awaits a promise that can never settle after the
    // waiter fields were nulled, hanging the caller forever.
    const handshakeWaiter = this._handshakeWaiter;
    this._handshakeWaiter = null;
    handshakeWaiter?.(null);
    const controlOpenResolve = this._controlOpenResolve;
    this._controlOpenResolve = null;
    controlOpenResolve?.(null);
    if (this._iceRefreshTimer != null) {
      clearTimeout(this._iceRefreshTimer);
      this._iceRefreshTimer = null;
    }
    if (this.pollTimer != null) {
      window.clearInterval(this.pollTimer);
      this.pollTimer = null;
    }
    this.videoChannel?.close();
    this.controlChannel?.close();
    this.pc?.close();
    this.pc = null;
    this.connected = false;
  }
}

/**
 * Parse earliest TURN REST expiry from iceServers usernames (`{expiry}:{id}`).
 * @param {unknown[]} iceServers
 * @returns {number | null}
 */
export function earliestTurnExpiry(iceServers) {
  if (!Array.isArray(iceServers)) return null;
  let best = null;
  for (const entry of iceServers) {
    if (!entry || typeof entry !== "object") continue;
    const user = entry.username ?? entry.userName;
    if (typeof user !== "string" || !user.includes(":")) continue;
    const exp = Number.parseInt(user.split(":")[0], 10);
    if (!Number.isFinite(exp) || exp <= 0) continue;
    if (best == null || exp < best) best = exp;
  }
  return best;
}
