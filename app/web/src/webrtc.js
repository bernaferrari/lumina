import { verifyViewer } from "./support-verification.js";
import { decodeControlMessage } from "./control.js";
import { MSG_HANDSHAKE, parseControlEnvelope, performNativeClientHandshake } from "./native-handshake.js";
import { VideoFrameReassembler } from "./video-fragment.js";
import { assertControlMessageSize, parseVideoPacket } from "./protocol.js";
import { ControlRecords } from "./control-records.js";
import { acceptedVideoSession, createSessionInbox, DEFAULT_VIDEO_PROFILE, videoSessionRequest } from "./session-intent.js";

const DEFAULT_ICE_SERVERS = [{ urls: "stun:stun.l.google.com:19302" }];
const SIGNAL_POLL_MS = 200;
const LIVE_SIGNAL_POLL_MS = 15_000;
const SIGNAL_REQUEST_TIMEOUT_MS = 5_000;
const CONTROL_OPEN_TIMEOUT_MS = 15_000;
const CONTROL_BUFFER_LOW_THRESHOLD = 1_048_576; // 1 MiB SCTP backpressure threshold

/** @param {string | undefined | null} sdp */
export function sdpFingerprints(sdp) {
  return [...new Set((sdp ?? "").split(/\r?\n/)
    .filter(line => line.startsWith("a=fingerprint:"))
    .map(line => line.slice("a=fingerprint:".length).trim().toLowerCase()))].sort().join("\n");
}

/**
 * Export a self-contained SDP so no candidate can cross ICE generations.
 * @param {RTCPeerConnection} pc
 * @param {RTCLocalSessionDescriptionInit} description
 * @param {AbortSignal} owner
 */
export async function gatherRestartDescription(pc, description, owner) {
  owner.throwIfAborted();
  await pc.setLocalDescription(description);
  return waitForRestartCandidates(pc, owner);
}

/**
 * @param {RTCPeerConnection} pc
 * @param {AbortSignal} owner
 */
export async function waitForRestartCandidates(pc, owner) {
  owner.throwIfAborted();
  if (pc.iceGatheringState !== "complete") {
    const gatherDeadline = AbortSignal.timeout(5_000);
    const waiting = AbortSignal.any([owner, gatherDeadline]);
    await new Promise((resolve) => {
      const stop = () => {
        pc.removeEventListener("icegatheringstatechange", check);
        waiting.removeEventListener("abort", finish);
      };
      const check = () => {
        if (pc.iceGatheringState !== "complete") return;
        stop();
        resolve(undefined);
      };
      const finish = () => { stop(); resolve(undefined); };
      pc.addEventListener("icegatheringstatechange", check);
      waiting.addEventListener("abort", finish, { once: true });
      if (waiting.aborted) finish();
      else check();
    });
  }
  owner.throwIfAborted();
  const sdp = pc.localDescription?.sdp;
  if (!sdp || !sdp.includes("a=candidate:")) throw new Error("ICE restart found no usable candidate");
  return sdp;
}

/**
 * @param {unknown} iceServers
 * @returns {RTCIceServer[]}
 */
export function normalizeIceServers(iceServers) {
  if (!Array.isArray(iceServers) || iceServers.length === 0) {
    return DEFAULT_ICE_SERVERS;
  }
  /** @param {unknown} url @returns {url is string} */
  const validUrl = (url) => typeof url === "string" && /^(?:stun|stuns|turn|turns):[^\s]+$/i.test(url);
  return iceServers.flatMap((entry) => {
    if (typeof entry === "string") return validUrl(entry) ? [{ urls: entry }] : [];
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) return [];
    const rec = /** @type {Record<string, any>} */ (entry);
    const urls = rec.urls ?? rec.url;
    const usableUrls = (Array.isArray(urls) ? urls : [urls]).filter(validUrl);
    if (usableUrls.length === 0) return [];
    /** @type {RTCIceServer} */
    const normalized = { urls: usableUrls };
    for (const field of /** @type {const} */ (["username", "credential"])) {
      if (rec[field] === undefined) continue;
      if (typeof rec[field] !== "string") return [];
      normalized[field] = rec[field];
    }
    return [normalized];
  });
}

/** @param {string} relayEndpoint */
function signalingRoot(relayEndpoint) {
  return relayEndpoint.replace(/\/$/, "");
}

/** @param {AbortSignal} [owner] */
function relayRequestSignal(owner) {
  const deadline = AbortSignal.timeout(SIGNAL_REQUEST_TIMEOUT_MS);
  return owner ? AbortSignal.any([owner, deadline]) : deadline;
}

/**
 * @param {string} signalingUrl
 * @param {object} envelope
 * @param {AbortSignal} [owner]
 */
async function postSignal(signalingUrl, envelope, owner) {
  const response = await fetch(`${signalingUrl}/v1/webrtc/signal`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(envelope),
    signal: relayRequestSignal(owner),
    redirect: "error",
  });
  if (!response.ok) {
    throw new Error(`Signaling POST failed (${response.status})`);
  }
}

/**
 * @param {string} signalingUrl
 * @param {string} sessionId
 * @param {string} token
 * @param {string} role
 * @param {AbortSignal} [owner]
 * @param {number} [since]
 */
async function pollSignal(signalingUrl, sessionId, token, role, owner, since = 0) {
  const url = new URL(`${signalingUrl}/v1/webrtc/signal`);
  url.searchParams.set("sessionId", sessionId);
  url.searchParams.set("role", role);
  if (since > 0) url.searchParams.set("since", String(since));
  const response = await fetch(url, {
    headers: { Authorization: `Bearer ${token}` },
    signal: relayRequestSignal(owner),
    redirect: "error",
  });
  if (response.status === 204 || response.status === 404) return null;
  if (!response.ok) throw new Error(`Signaling poll failed (${response.status})`);
  return response.json();
}

/**
 * Fetch fresh ICE servers from the relay (`GET {relayBase}/v1/webrtc/ice`)
 * using the same bearer auth header as every other authenticated relay call.
 * Response shape: `{ iceServers: [...] }`.
 *
 * @param {string} relayEndpoint Relay base URL.
 * @param {string} token Relay session token.
 * @param {AbortSignal} [owner]
 * @returns {Promise<unknown[] | null>} The refreshed ICE server list, or `null`.
 */
export async function fetchIceServers(relayEndpoint, token, owner) {
  const base = signalingRoot(relayEndpoint);
  const response = await fetch(`${base}/v1/webrtc/ice`, {
    headers: { Authorization: `Bearer ${token}` },
    signal: relayRequestSignal(owner),
    redirect: "error",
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
   * @param {string} [options.supportCode] Attended browser invitation.
   * @param {string} [options.password] Device password for native FS handshake
   * @param {(packet: ArrayBuffer) => void} options.onVideoPacket
   * @param {(text: string) => void} [options.onClipboard]
   * @param {(event: { pcm: Int16Array, sample_rate: number, channels: number }) => void} [options.onAudioPcm]
   * @param {(displays: any[]) => void} [options.onDisplays]
   * @param {(event: any) => void} [options.onDisplaySelection]
   * @param {(cursor: any) => void} [options.onCollabCursor]
   * @param {(event: any) => void} [options.onFileEvent]
   * @param {(state: string) => void} [options.onConnectionState]
   * @param {(result: { mode: string, videoKey?: import("./session-key.js").SessionKeyHandle, videoCodec?: string, videoProfile?: string }) => void} [options.onE2ee]
   * @param {typeof DEFAULT_VIDEO_PROFILE} [options.videoProfile]
   * @param {string[] | null} [options.videoCodecs]
   */
  constructor({
    relayEndpoint,
    sessionId,
    token,
    iceServers,
    password,
    supportCode,
    onVideoPacket,
    onClipboard,
    onAudioPcm,
    onDisplays,
    onDisplaySelection,
    onCollabCursor,
    onFileEvent,
    onConnectionState,
    onE2ee,
    videoProfile = DEFAULT_VIDEO_PROFILE,
    videoCodecs = null,
  }) {
    this.signalingUrl = signalingRoot(relayEndpoint);
    this.sessionId = sessionId;
    this.token = token;
    this.password = password ?? "";
    this.supportCode = supportCode;
    this.iceServers = normalizeIceServers(iceServers);
    this.onVideoPacket = onVideoPacket;
    this.onClipboard = onClipboard;
    this.onAudioPcm = onAudioPcm;
    this.onDisplays = onDisplays;
    this.onDisplaySelection = onDisplaySelection;
    this.onCollabCursor = onCollabCursor;
    this.onFileEvent = onFileEvent;
    this.onConnectionState = onConnectionState;
    this.onE2ee = onE2ee;
    this.videoProfile = videoProfile;
    this.videoCodecs = videoCodecs === null ? null : [...videoCodecs];
    /** @type {ReturnType<typeof createSessionInbox> | null} */
    this.sessionInbox = null;
    this.mediaReady = false;
    /** @type {RTCPeerConnection | null} */
    this.pc = null;
    /** @type {RTCDataChannel | null} */
    this.videoChannel = null;
    /** @type {RTCDataChannel | null} */
    this.controlChannel = null;
    /** @type {number | null} */
    this.pollTimer = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this.connectionGrace = null;
    this.signaling = new AbortController();
    this.closed = false;
    this.connected = false;
    this.videoReassembler = new VideoFrameReassembler();
    /** @type {((buf: ArrayBuffer | null) => void) | null} */
    this._handshakeWaiter = null;
    /** @type {ArrayBuffer[]} */
    this._earlyControl = [];
    /** @type {((ch: RTCDataChannel | null) => void) | null} */
    this._controlOpenResolve = null;
    /** True while native handshake owns the control channel. */
    this._handshakeActive = false;
    /** @type {ControlRecords | null} */
    this.controlRecords = null;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this._iceRefreshTimer = null;
    /** Last-seen `ts` cursor for incremental ICE polling (`&since=`). */
    this._iceCursor = 0;
    this.iceGeneration = 0;
    this.remoteFingerprint = "";
    this.restartSupported = false;
    this.restartingIce = false;
  }

  async connect() {
    if (!("RTCPeerConnection" in window)) {
      throw new Error("WebRTC is not supported in this browser");
    }

    const owner = this.signaling.signal;
    owner.throwIfAborted();
    this.pc = new RTCPeerConnection({
      iceServers: this.iceServers,
    });
    const pc = this.pc;
    this.videoReassembler.reset();

    this.pc.onconnectionstatechange = () => {
      if (this.closed || this.pc !== pc) return;
      const state = pc.connectionState;
      if (this.connectionGrace !== null) clearTimeout(this.connectionGrace);
      this.connectionGrace = null;
      if (state === "disconnected" || (state === "failed" && this.restartSupported && this.mediaReady)) {
        this.connected = false;
        if (!this.restartingIce) {
          this.connectionGrace = setTimeout(() => {
            if (this.pc !== pc || !["disconnected", "failed"].includes(pc.connectionState)) return;
            if (this.restartSupported && this.mediaReady) {
              void this.restartIce(pc, owner);
            } else {
              this.disconnect();
              this.onConnectionState?.("disconnected");
            }
          }, this.restartSupported && this.mediaReady ? 1_000 : 8_000);
        }
        this.onConnectionState?.("recovering");
        return;
      }
      if (state === "failed" || state === "closed") this.disconnect();
      if (state === "connected") {
        if (this.restartingIce) return;
        this.connected = true;
      }
      this.onConnectionState?.(state);
    };

    // The offerer creates the two protocol channels before its SDP offer.
    // Reliable ordered video also preserves native fragmented-frame order.
    for (const channel of [
      this.pc.createDataChannel("lumina-video", { ordered: true }),
      this.pc.createDataChannel("lumina-control", { ordered: true }),
    ]) {
      const retireChannel = () => {
        if (this.closed || this.pc !== pc || (this.videoChannel !== channel && this.controlChannel !== channel)) return;
        this.disconnect();
        this.onConnectionState?.("disconnected");
      };
      channel.onclose = retireChannel;
      channel.onerror = retireChannel;
      if (channel.label === "lumina-video") {
        this.videoChannel = channel;
        channel.binaryType = "arraybuffer";
        channel.onmessage = (message) => {
          if (this.closed || this.pc !== pc || this.videoChannel !== channel) return;
          if (message.data instanceof ArrayBuffer) {
            const packet = this.videoReassembler.push(message.data);
            const header = packet && parseVideoPacket(packet);
            if (packet && header?.encrypted && header.payload.byteLength >= 29 && this.mediaReady) this.onVideoPacket(packet);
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
      if (!event.candidate || this.iceGeneration > 0 || owner.aborted || this.pc !== pc) return;
      postSignal(this.signalingUrl, {
        sessionId: this.sessionId,
        token: this.token,
        role: "ice",
        candidate: event.candidate.candidate,
        sdpMid: event.candidate.sdpMid,
        sdpMLineIndex: event.candidate.sdpMLineIndex,
      }, owner).catch((error) => { if (!owner.aborted) console.warn("ice post failed", error); });
    };

    try {
      const offer = await pc.createOffer();
      owner.throwIfAborted();
      await pc.setLocalDescription(offer);
      owner.throwIfAborted();
      await postSignal(this.signalingUrl, {
        sessionId: this.sessionId,
        token: this.token,
        role: "offer",
        sdp: offer.sdp,
      }, owner);
      owner.throwIfAborted();
      this.startPolling();
      await this.runNativeHandshakeIfPossible();
    } catch (error) {
      this.disconnect();
      throw error;
    }
  }

  /**
   * Wait for control channel, then attempt native X25519 FS handshake.
   * Authenticate endpoints before accepting application controls or media.
   */
  async runNativeHandshakeIfPossible() {
    const control = await this.waitForControlOpen(CONTROL_OPEN_TIMEOUT_MS);
    if (!control || this.closed) {
      this.disconnect();
      throw new Error("The computer could not establish a secure connection. Try again.");
    }

    this._handshakeActive = true;
    try {
      /** @type {import("./native-handshake.js").NativeHandshakeControl} */
      const channel = {
        send: buffer => this.sendHandshake(buffer),
        waitForBinary: timeout => this.waitForHandshakeBinary(timeout),
      };
      let credential = this.password;
      if (this.supportCode) {
        if (!this.pc) throw new Error("The verification connection closed.");
        this.onConnectionState?.("comparing");
        credential = await verifyViewer(channel, this.pc, this.supportCode, this.signaling.signal);
      }
      const handshake = await performNativeClientHandshake(channel, credential);

      if (handshake?.videoKey) {
        if (this.closed) throw new Error("Connection closed during authentication");
        this._handshakeActive = false;
        this.sessionInbox = createSessionInbox();
        this.controlRecords = new ControlRecords(handshake.controlSendRaw, handshake.controlRaw);
        const response = this.sessionInbox.wait();
        if (!this.sendControl(videoSessionRequest(this.videoProfile, this.videoCodecs))) throw new Error("The video connection ended. Try again.");
        const ack = await response;
        if (!ack || this.closed) throw new Error("Update Lumina on the other computer to use this video connection.");
        const { codec, profile } = acceptedVideoSession(ack, this.videoProfile, this.videoCodecs);
        this.sessionInbox.close();
        this.sessionInbox = null;
        this.mediaReady = true;
        this.onE2ee?.({ mode: "webrtc-native-fs", videoKey: handshake.videoKey, videoCodec: codec, videoProfile: profile });
      } else {
        this.disconnect();
        throw new Error("The computer could not be verified. Use its pairing link and try again.");
      }
    } catch (error) {
      this.disconnect();
      throw error;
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
    if (this.sessionInbox && this.controlRecords) {
      try {
        if (!this.sessionInbox.receive(this.controlRecords.open(buffer))) this.disconnect();
      } catch { this.disconnect(); }
      return;
    }
    if (this._handshakeActive && (buffer.byteLength > 4096 || parseControlEnvelope(buffer)?.kind !== MSG_HANDSHAKE)) {
      this.disconnect();
      return;
    }
    // During handshake, deliver frames to the waiter first.
    if (this._handshakeWaiter) {
      this._handshakeWaiter(buffer);
      return;
    }
    // Handshake in progress but no waiter yet (or between steps): buffer.
    if (this._handshakeActive) {
      if (this._earlyControl.length < 4) this._earlyControl.push(buffer);
      else this.disconnect();
      return;
    }
    this.handleControlMessage(buffer);
  }

  startPolling() {
    const pc = this.pc;
    const owner = this.signaling.signal;
    const poll = async () => {
      if (owner.aborted || this.pc !== pc) return;
      try {
        await this.pollOnce(pc, owner);
      } catch (error) {
        if (!owner.aborted) console.warn("Viewer signaling poll failed", error);
      }
      if (!owner.aborted && this.pc === pc) {
        this.pollTimer = window.setTimeout(poll, this.connected ? LIVE_SIGNAL_POLL_MS : SIGNAL_POLL_MS);
      }
    };
    this.pollTimer = window.setTimeout(poll, SIGNAL_POLL_MS);
  }

  async pollOnce(pc = this.pc, owner = this.signaling.signal) {
    if (owner.aborted || !pc || this.pc !== pc || this.iceGeneration > 0) return;
    if (pc.remoteDescription == null) {
      const answer = await pollSignal(this.signalingUrl, this.sessionId, this.token, "answer", owner);
      if (owner.aborted || this.pc !== pc || !answer?.sdp) return;
      if ((answer.generation ?? 0) !== 0) return;
      await pc.setRemoteDescription({ type: "answer", sdp: answer.sdp });
      this.remoteFingerprint = sdpFingerprints(answer.sdp);
      this.restartSupported = answer.restartSupported === true && Boolean(this.remoteFingerprint);
    }
    if (owner.aborted || this.pc !== pc) return;

    const ice = await pollSignal(this.signalingUrl, this.sessionId, this.token, "ice", owner, this._iceCursor);
    if (owner.aborted || this.pc !== pc || !Array.isArray(ice?.candidates)) return;
    for (const entry of ice.candidates) {
      if (owner.aborted || this.pc !== pc) return;
      if (entry?.candidate && isApplicableIceEntry(entry, "viewer")) {
        try {
          await pc.addIceCandidate({
            candidate: entry.candidate,
            sdpMid: entry.sdpMid ?? entry.sdp_mid ?? null,
            sdpMLineIndex: entry.sdpMLineIndex ?? entry.sdp_mline_index ?? null,
          });
        } catch (error) {
          if (owner.aborted || this.pc !== pc) return;
          // An individual malformed candidate should not block later viable candidates.
          console.warn("addIceCandidate", error);
        }
      }
      const ts = Number(entry?.ts);
      if (Number.isFinite(ts) && ts > this._iceCursor) this._iceCursor = ts;
    }
  }

  /**
   * @param {RTCPeerConnection} pc
   * @param {AbortSignal} sessionOwner
   */
  async restartIce(pc, sessionOwner) {
    if (this.restartingIce || this.pc !== pc || sessionOwner.aborted) return;
    this.restartingIce = true;
    const owner = AbortSignal.any([sessionOwner, AbortSignal.timeout(22_000)]);
    const generation = ++this.iceGeneration;
    try {
      // Keep the authenticated SCTP connection and its control-record counters.
      const servers = await fetchIceServers(this.signalingUrl, this.token, owner).catch(() => null);
      if (servers?.length) this.updateIceServers(servers);
      const localFingerprint = sdpFingerprints(pc.localDescription?.sdp);
      const description = await pc.createOffer({ iceRestart: true });
      const sdp = await gatherRestartDescription(pc, description, owner);
      if (!localFingerprint || sdpFingerprints(sdp) !== localFingerprint) throw new Error("ICE restart changed the viewer fingerprint");
      const envelope = { sessionId: this.sessionId, token: this.token, role: "offer", sdp, generation };
      while (!owner.aborted) {
        try {
          await postSignal(this.signalingUrl, envelope, owner);
          break;
        } catch {
          owner.throwIfAborted();
          await new Promise(resolve => setTimeout(resolve, 350));
        }
      }
      while (!owner.aborted) {
        const answer = await pollSignal(this.signalingUrl, this.sessionId, this.token, "answer", owner).catch(() => null);
        owner.throwIfAborted();
        if (answer?.generation === generation && answer.sdp) {
          if (sdpFingerprints(answer.sdp) !== this.remoteFingerprint) throw new Error("ICE restart changed the host fingerprint");
          await pc.setRemoteDescription({ type: "answer", sdp: answer.sdp });
          while (pc.connectionState !== "connected") {
            owner.throwIfAborted();
            await new Promise(resolve => setTimeout(resolve, 150));
          }
          this.connected = true;
          this.onConnectionState?.("connected");
          return;
        }
        await new Promise(resolve => setTimeout(resolve, 350));
      }
      owner.throwIfAborted();
    } catch {
      if (!sessionOwner.aborted && this.pc === pc) {
        this.disconnect();
        this.onConnectionState?.("disconnected");
      }
    } finally {
      this.restartingIce = false;
    }
  }

  /** @param {ArrayBuffer} buffer */
  handleControlMessage(buffer) {
    const pc = this.pc;
    if (this.closed || !pc || !this.controlRecords || !this.mediaReady) return Promise.resolve();
    let authenticated;
    try {
      authenticated = this.controlRecords.open(buffer);
    } catch {
      // No unverified data may reach the clipboard/audio/file/input handlers.
      return Promise.resolve();
    }
    return decodeControlMessage(authenticated)
      .then((event) => {
        if (!event || this.closed || this.pc !== pc) return;
        const ev = /** @type {any} */ (event);
        switch (ev.type) {
          case "clipboard":
            if (ev.text) this.onClipboard?.(ev.text);
            break;
          case "audio_pcm":
            if (ev.pcm) {
              this.onAudioPcm?.({
                pcm: ev.pcm,
                sample_rate: ev.sample_rate,
                channels: ev.channels,
              });
            }
            break;
          case "displays":
            if (Array.isArray(ev.displays)) this.onDisplays?.(ev.displays);
            break;
          case "display_selection":
            this.onDisplaySelection?.(ev);
            break;
          case "collab_cursor":
            this.onCollabCursor?.(ev);
            break;
          case "file_start":
          case "file_chunk":
          case "file_ack":
            this.onFileEvent?.(ev);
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

  /** @param {ArrayBuffer} buffer */
  sendControl(buffer) {
    assertControlMessageSize(buffer);
    if (!this.controlRecords || !this.controlChannel || this.controlChannel.readyState !== "open") return false;
    this.controlChannel.send(this.controlRecords.seal(buffer));
    return true;
  }

  /** @param {ArrayBuffer} buffer */
  sendHandshake(buffer) {
    if (!this._handshakeActive || this.controlRecords || parseControlEnvelope(buffer)?.kind !== MSG_HANDSHAKE) return false;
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
   * @param {() => boolean} stillActive Optional owner/cancellation check.
   * @returns {Promise<boolean>}
   */
  async sendControlWithBackpressure(buffer, stillActive = () => true) {
    assertControlMessageSize(buffer);
    const channel = this.controlChannel;
    if (!stillActive() || !channel || channel.readyState !== "open") return false;
    if (channel.bufferedAmount > CONTROL_BUFFER_LOW_THRESHOLD) {
      if (typeof channel.bufferedAmountLowThreshold === "number" && typeof channel.addEventListener === "function") {
        channel.bufferedAmountLowThreshold = CONTROL_BUFFER_LOW_THRESHOLD;
        await new Promise((resolve) => {
          const finish = () => {
            clearInterval(timer);
            channel.removeEventListener("bufferedamountlow", check);
            channel.removeEventListener("close", check);
            resolve(undefined);
          };
          const check = () => {
            if (!stillActive() || this.closed || this.controlChannel !== channel || channel.readyState !== "open"
              || channel.bufferedAmount <= CONTROL_BUFFER_LOW_THRESHOLD) finish();
          };
          // A file can be cancelled while its healthy channel remains congested.
          // No channel event is guaranteed in that case, so also check ownership.
          const timer = setInterval(check, 20);
          channel.addEventListener("bufferedamountlow", check);
          channel.addEventListener("close", check);
          check();
        });
      } else {
        // No bufferedamountlow support — poll with a small await delay.
        while (stillActive() && !this.closed && this.controlChannel === channel && channel.readyState === "open"
            && channel.bufferedAmount > CONTROL_BUFFER_LOW_THRESHOLD) {
          await new Promise((resolve) => setTimeout(resolve, 20));
        }
      }
    }
    if (!stillActive() || this.closed || this.controlChannel !== channel || channel.readyState !== "open") return false;
    return this.sendControl(buffer);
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
          if (this.closed) return;
          if (!servers) throw new Error("No renewed ICE servers");
          this.updateIceServers(servers);
          const nextExp = earliestTurnExpiry(servers);
          if (nextExp) this.scheduleIceRefresh(nextExp, refreshFn);
        })
        .catch((error) => {
          if (this.closed) return;
          console.warn("ICE credential refresh failed", error);
          const remaining = expiryEpochSec - Math.floor(Date.now() / 1000);
          if (remaining > 30) this.scheduleIceRefresh(expiryEpochSec, refreshFn);
        });
    }, delayMs);
  }

  async selectedRouteMetrics() {
    try {
      const stats = await this.pc?.getStats();
      if (!stats) return null;
      const transport = [...stats.values()].find(report => report.type === "transport" && report.selectedCandidatePairId);
      const pair = transport && stats.get(transport.selectedCandidatePairId);
      if (!pair) return null;
      const local = stats.get(pair.localCandidateId);
      const remote = stats.get(pair.remoteCandidateId);
      if (!local || !remote) return null;
      return {
        relayed: local.candidateType === "relay" || remote.candidateType === "relay",
        latencyMs: pair.currentRoundTripTime == null ? null : pair.currentRoundTripTime * 1000,
        bytesReceived: pair.bytesReceived ?? 0,
      };
    } catch {
      return null;
    }
  }

  disconnect() {
    if (this.connectionGrace !== null) clearTimeout(this.connectionGrace);
    this.connectionGrace = null;
    this.mediaReady = false;
    this.sessionInbox?.close();
    this.sessionInbox = null;
    const alreadyClosed = this.closed;
    this.closed = true;
    this.signaling.abort();
    if (!alreadyClosed && this.sessionId && this.token) {
      void fetch(`${this.signalingUrl}/v1/sessions/${encodeURIComponent(this.sessionId)}/close`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ token: this.token }),
        signal: relayRequestSignal(),
        redirect: "error",
        keepalive: true,
      }).catch(() => {});
    }
    this.videoReassembler.reset();
    this._handshakeActive = false;
    this.controlRecords?.clear();
    this.controlRecords = null;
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
      window.clearTimeout(this.pollTimer);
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
    const rec = /** @type {Record<string, any>} */ (entry);
    const user = rec.username ?? rec.userName;
    if (typeof user !== "string" || !user.includes(":")) continue;
    const exp = Number.parseInt(user.split(":")[0], 10);
    if (!Number.isFinite(exp) || exp <= 0) continue;
    if (best == null || exp < best) best = exp;
  }
  return best;
}
