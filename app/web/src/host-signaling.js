/**
 * WebRTC session acceptance, SDP/ICE signaling, ICE restart, and pre-auth
 * handshake inbox for WebHost.
 */

import { readSupportMessage, verifyHost } from "./support-verification.js";
import { MAX_VIDEO_PAYLOAD_BYTES } from "./protocol.js";
import { CodecError, ProtocolVersionError } from "./errors.js";
import {
  waitForRestartCandidates,
  isApplicableIceEntry,
  normalizeIceServers,
  sdpFingerprints,
  fetchIceServers,
} from "./webrtc.js";
import { ControlRecords, EncryptedRecordSender } from "./control-records.js";
import { parseControlEnvelope, MSG_HANDSHAKE, performNativeServerHandshake } from "./native-handshake.js";
import {
  acknowledgeVideoSession,
  createSessionInbox,
  incompatibleVideoCodec,
  readVideoSessionRequest,
  rejectIncompatibleVideoSession,
} from "./session-intent.js";
import { DEFAULT_FPS, QUALITY_PRESETS, pickEncoderCodec } from "./host-video.js";
import { OWNER_REQUEST_TIMEOUT_MS } from "./host-relay.js";

export const SIGNAL_POLL_MS = 200;

/**
 * Bound untrusted pre-auth traffic and settle every waiter on retirement.
 *
 * @param {(buffer: ArrayBuffer) => boolean} send
 */
export function createHandshakeInbox(send) {
  /** @type {ArrayBuffer[]} */
  const queue = [];
  /** @type {Array<{ finish: (value: ArrayBuffer | null) => void }>} */
  const waiters = [];
  let closed = false;
  return {
    send,
    /** @param {ArrayBuffer} buffer */
    receive(buffer) {
      if (closed || buffer.byteLength > 4096 || parseControlEnvelope(buffer)?.kind !== MSG_HANDSHAKE) return false;
      const waiter = waiters.shift();
      if (waiter) waiter.finish(buffer);
      else if (queue.length < 4) queue.push(buffer);
      else return false;
      return true;
    },
    /**
     * @param {number} timeoutMs
     * @returns {Promise<ArrayBuffer | null>}
     */
    waitForBinary(timeoutMs) {
      if (queue.length) return Promise.resolve(queue.shift() ?? null);
      if (closed) return Promise.resolve(null);
      return new Promise((resolve) => {
        const waiter = {
          /** @param {ArrayBuffer | null} value */
          finish: (value) => {
            clearTimeout(timer);
            const index = waiters.indexOf(waiter);
            if (index >= 0) waiters.splice(index, 1);
            resolve(value);
          },
        };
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

/**
 * @param {{ controller: AbortController }} signaling
 * @param {string | URL} url
 * @param {RequestInit} [options]
 */
export function signalRequest(signaling, url, options) {
  return fetch(url, {
    ...options,
    signal: AbortSignal.any([signaling.controller.signal, AbortSignal.timeout(OWNER_REQUEST_TIMEOUT_MS)]),
    redirect: "error",
  });
}

/**
 * Reject 401/403 signaling responses by retiring the viewer transport and resuming polling.
 *
 * @param {any} host
 * @param {any} signaling
 * @param {Response} response
 * @returns {boolean}
 */
export function rejectUnusableSignaling(host, signaling, response) {
  if (host.signaling !== signaling) return true;
  if (response.status !== 401 && response.status !== 403) return false;
  host.retireViewerTransport();
  host.onStatus("This viewer connection expired. Waiting for another viewer.", true);
  host.resumeViewerPolling();
  return true;
}

/**
 * Accept a viewer session: build an `RTCPeerConnection`, bind incoming data
 * channels, run the native server handshake and codec negotiation, and start
 * polling the relay for the viewer's SDP offer and ICE candidates.
 *
 * @param {any} host
 * @param {Record<string, any>} session
 * @returns {Promise<void>}
 */
export async function acceptHostSession(host, session) {
  const sessionId = session.sessionId || session.session_id;
  const sessionToken = session.sessionToken || session.session_token;
  if (!sessionId || !sessionToken) throw new Error("Relay did not provide a session credential");
  const owner = host.viewerSessionOwners.get(session);
  if (host.retiredSessions.has(sessionId) || (owner && !host.viewerOwnerIsCurrent(owner))) {
    throw new Error("Viewer invitation is no longer current");
  }
  // Detach the claimed room before retiring the previous transport; it is not
  // the previous transport's cleanup authority.
  const pending = host.pendingViewerSession?.descriptor === session ? host.pendingViewerSession : null;
  if (pending) host.pendingViewerSession = null;
  host.retireViewerTransport();
  host.currentSessionId = sessionId;
  host.currentSessionToken = sessionToken;
  host.currentSessionRelayBaseUrl = pending?.relayBaseUrl
    || (host.deviceId && host.token ? host.relayBaseUrl : null);
  // A fresh session starts a fresh ICE cursor.
  host.iceCursor = 0;
  host.pc = new RTCPeerConnection({
    iceServers: normalizeIceServers(session.iceServers ?? session.ice_servers),
  });

  const pc = host.pc;
  const inbox = createHandshakeInbox((buffer) => {
    if (host.pc !== pc || host.controlChannel?.readyState !== "open") return false;
    host.controlChannel.send(buffer);
    return true;
  });
  host.handshakeInbox = inbox;
  let authenticating = false;
  const startWhenReady = () => {
    if (host.pc !== pc || authenticating || pc.connectionState !== "connected"
        || host.videoChannel?.readyState !== "open"
        || host.controlChannel?.readyState !== "open") return;
    authenticating = true;
    if (!host.invitationIsCurrent()) {
      host.retireViewerTransport();
      host.onStatus("Create an invitation link to let a viewer watch your screen.", true);
      return;
    }
    const credential = host.endpointCredential;
    host.onStatus("Verifying invitation…");
    let comparingNumbers = false;
    async function authenticate() {
      const first = await inbox.waitForBinary(3000);
      if (!first || host.pc !== pc) return null;
      const request = readSupportMessage(first);
      if (!request) return performNativeServerHandshake(inbox, credential, first);
      if (request.step !== "request" || !host.supportCode || request.code !== host.supportCode) return null;
      const code = host.supportCode;
      host.supportCode = null; // Each issued code permits one comparison.
      comparingNumbers = true;
      host.onStatus("Waiting for the viewer to confirm the number…");
      const secret = await verifyHost(inbox, pc, code, request.value, signaling.controller.signal);
      comparingNumbers = false;
      if (host.pc !== pc || credential !== host.endpointCredential || !host.invitationIsCurrent()) return null;
      return performNativeServerHandshake(inbox, secret);
    }
    authenticate().then(async (keys) => {
      if (host.pc !== pc) return;
      if (!keys || credential !== host.endpointCredential || !host.invitationIsCurrent()) {
        host.retireViewerTransport();
        host.onState("waiting");
        host.resumeViewerPolling();
        host.onStatus("Couldn’t verify the viewer. Share a new support code or invitation link.", true);
        return;
      }
      host.supportCode = null; // A verified full link also redeemed the one-time routing code.
      host.controlRecords = new ControlRecords(keys.controlSendRaw, keys.controlRaw);
      host.videoRecords = new EncryptedRecordSender(keys.videoRaw, MAX_VIDEO_PAYLOAD_BYTES - 28);
      host.sessionInbox = createSessionInbox();
      inbox.close();
      host.handshakeInbox = null;
      const request = await host.sessionInbox.wait();
      if (host.pc !== pc || credential !== host.endpointCredential || !host.invitationIsCurrent()) return;
      if (!request) throw new Error("Update Lumina on the viewing device to use this video connection.");
      const screen = host.displayStream;
      const settings = screen?.getVideoTracks()[0]?.getSettings();
      const { profile, codecs } = readVideoSessionRequest(request, {
        max_width: settings?.width || 1920,
        max_height: settings?.height || 1080,
        max_fps: Math.max(host.fps, DEFAULT_FPS),
        bitrate_kbps: Math.floor(Math.max(host.bitrate, QUALITY_PRESETS.quality.bitrate) / 1000),
        color_space: "SRGB",
      });
      const codec = await pickEncoderCodec(host.encoderSettings(settings, profile), codecs);
      if (host.pc !== pc || host.displayStream !== screen || credential !== host.endpointCredential || !host.invitationIsCurrent()) return;
      if (!codec) {
        host.controlChannel.send(host.controlRecords.seal(rejectIncompatibleVideoSession()));
        host.onStatus("This viewer cannot decode the formats available in your browser.", true);
        await host.sessionInbox.wait(); // Let the viewer receive the authenticated rejection.
        throw incompatibleVideoCodec();
      }
      host.codecChoice = codec;
      host.negotiatedProfile = profile;
      host.controlChannel.send(host.controlRecords.seal(acknowledgeVideoSession(profile, codec.name)));
      host.sessionInbox.close();
      host.sessionInbox = null;
      host.onViewer(true);
      host.onState("streaming");
      host.onStatus("Viewer verified — streaming");
      host.startEncodingLoop();
    }).catch((error) => {
      if (host.pc !== pc) return;
      host.retireViewerTransport();
      host.onState("waiting");
      host.resumeViewerPolling();
      host.onStatus(error instanceof ProtocolVersionError ? error.message
        : error instanceof CodecError
        ? "This viewer cannot decode the formats available in your browser."
        : comparingNumbers ? "Screen sharing wasn’t approved. Invite the viewer again for a new code."
        : "Update Lumina on the viewing device, then share a fresh invitation to try again.", true);
    });
  };

  // The viewer's offer creates the two channels. Bind those endpoints so
  // native and browser hosts share the same channel ownership contract.
  pc.ondatachannel = (/** @type {RTCDataChannelEvent} */ { channel }) => {
    if (host.pc !== pc) {
      channel.close();
      return;
    }
    if (channel.label === "lumina-video" && !host.videoChannel) {
      host.videoChannel = channel;
    } else if (channel.label === "lumina-control" && !host.controlChannel) {
      host.controlChannel = channel;
      channel.onmessage = (/** @type {MessageEvent} */ event) => {
        if (host.pc !== pc || host.controlChannel !== channel) return;
        if (event.data instanceof ArrayBuffer) {
          if (host.controlRecords && host.sessionInbox) {
            try {
              if (!host.sessionInbox.receive(host.controlRecords.open(event.data))) host.retireViewerTransport();
            } catch {
              host.retireViewerTransport();
            }
          } else if (host.controlRecords) host.handleControlInput(event.data);
          else if (!inbox.receive(event.data)) {
            host.retireViewerTransport();
            host.onStatus("Viewer could not be verified. Share your invitation link to try again.", true);
            host.resumeViewerPolling();
          }
        }
      };
    } else {
      channel.close();
      return;
    }
    channel.binaryType = "arraybuffer";
    channel.onopen = startWhenReady;
    channel.onclose = () => {
      if (host.pc !== pc) return;
      host.retireViewerTransport();
      host.resumeViewerPolling();
      host.onStatus("Viewer disconnected. Create a new invitation to share again.");
    };
    startWhenReady();
  };

  pc.onconnectionstatechange = () => {
    if (host.pc !== pc) return;
    const st = pc.connectionState;
    clearTimeout(host.viewerConnectionGrace);
    host.viewerConnectionGrace = null;
    const retire = () => {
      host.onStatus("Viewer disconnected");
      host.retireViewerTransport();
      host.resumeViewerPolling();
    };
    if (st === "connected") {
      startWhenReady();
    } else if (st === "disconnected" || (st === "failed" && host.signaling?.offerFingerprint)) {
      host.viewerConnectionGrace = setTimeout(() => {
        if (host.pc === pc && ["disconnected", "failed"].includes(pc.connectionState)) retire();
      }, host.signaling?.offerFingerprint ? 27_000 : 8_000);
    } else if (st === "failed" || st === "closed") {
      retire();
    }
  };

  /** @type {{ controller: AbortController, answerPublished: boolean, generation: number, url: string, offerFingerprint?: string | null, answer?: string, restart?: any }} */
  const signaling = {
    controller: new AbortController(),
    answerPublished: false,
    generation: 0,
    url: `${host.currentSessionRelayBaseUrl || host.relayBaseUrl}/v1/webrtc/signal`,
  };
  host.signaling = signaling;
  // ICE candidate exchange via relay signaling.
  pc.onicecandidate = (/** @type {RTCPeerConnectionIceEvent} */ event) => {
    if (host.pc !== pc) return;
    if (!event.candidate || signaling.generation > 0) return;
    host.signalRequest(signaling, signaling.url, {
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
    }).catch((/** @type {unknown} */ error) => {
      if (!signaling.controller.signal.aborted) console.warn("ICE candidate publication failed:", error);
    });
  };

  const poll = async () => {
    if (host.signaling !== signaling || host.pc !== pc) return;
    await host.pollViewerOffer(sessionId, pc, signaling);
    if (host.signaling === signaling && host.pc === pc) {
      host.signalPollTimer = setTimeout(poll, pc.connectionState === "connected" ? 4_000 : SIGNAL_POLL_MS);
    }
  };
  host.signalPollTimer = setTimeout(poll, SIGNAL_POLL_MS);
}

/**
 * Poll the relay for the viewer's initial SDP offer, publish the answer, and
 * afterwards poll for ICE restart offers and remote ICE candidates.
 *
 * @param {any} host
 * @param {string} sessionId
 * @param {RTCPeerConnection | null} [pc]
 * @param {any} [signaling]
 */
export async function pollHostViewerOffer(host, sessionId, pc = host.pc, signaling = host.signaling) {
  if (!pc || host.pc !== pc || !signaling || host.signaling !== signaling) return;
  const sessionToken = host.currentSessionToken;
  if (signaling.answerPublished) {
    if (signaling.offerFingerprint) await host.pollRestartOffer(sessionId, sessionToken, pc, signaling);
    if (signaling.generation === 0) await host.pollRemoteIce(sessionId, pc, signaling);
    return;
  }
  try {
    if (!pc.remoteDescription) {
      const url = new URL(signaling.url);
      url.searchParams.set("sessionId", sessionId);
      url.searchParams.set("role", "offer");
      const response = await host.signalRequest(signaling, url, {
        headers: { Authorization: `Bearer ${sessionToken}` },
      });
      if (host.rejectUnusableSignaling(signaling, response)) return;
      if (response.status === 204 || response.status === 404) return;
      if (!response.ok) throw new Error(`Offer lookup returned ${response.status}`);
      const data = await response.json();
      if (host.signaling !== signaling || !data.sdp) return;
      if ((data.generation ?? 0) !== 0) return;
      await pc.setRemoteDescription({ type: "offer", sdp: data.sdp });
      signaling.offerFingerprint = sdpFingerprints(data.sdp);
    }
    if (host.signaling !== signaling) return;
    // Retain the first SDP. The relay accepts identical publication retries.
    if (!signaling.answer) {
      const answer = await pc.createAnswer();
      if (host.signaling !== signaling) return;
      await pc.setLocalDescription(answer);
      if (host.signaling !== signaling) return;
      signaling.answer = answer.sdp;
    }
    const response = await host.signalRequest(signaling, signaling.url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        sessionId,
        token: sessionToken,
        role: "answer",
        sdp: signaling.answer,
        restartSupported: Boolean(signaling.offerFingerprint),
      }),
    });
    if (host.signaling !== signaling) return;
    if (host.rejectUnusableSignaling(signaling, response)) return;
    if (!response.ok) throw new Error(`Answer publication returned ${response.status}`);
    signaling.answerPublished = true;
  } catch (error) {
    if (host.signaling === signaling) console.warn("Viewer signaling failed:", error);
  }
}

/**
 * Poll for an ICE restart offer matching the authenticated DTLS fingerprint.
 *
 * @param {any} host
 * @param {string} sessionId
 * @param {string} sessionToken
 * @param {RTCPeerConnection} pc
 * @param {any} signaling
 */
export async function pollHostRestartOffer(host, sessionId, sessionToken, pc, signaling) {
  try {
    const url = new URL(signaling.url);
    url.searchParams.set("sessionId", sessionId);
    url.searchParams.set("role", "offer");
    const response = await host.signalRequest(signaling, url, { headers: { Authorization: `Bearer ${sessionToken}` } });
    if (host.rejectUnusableSignaling(signaling, response) || !response.ok) return;
    const { generation, sdp } = await response.json();
    if (host.signaling !== signaling || !sdp) return;
    if (generation === signaling.generation + 1 && signaling.restart?.generation !== generation) {
      if (sdpFingerprints(sdp) !== signaling.offerFingerprint) {
        host.retireViewerTransport();
        host.resumeViewerPolling();
        return;
      }
      signaling.restart = { generation, sdp, remoteApplied: false, localApplied: false, answer: null, published: false };
    }
    const restart = signaling.restart;
    if (!restart || restart.generation !== generation || restart.published) return;
    const owner = AbortSignal.any([signaling.controller.signal, AbortSignal.timeout(12_000)]);
    if (!restart.remoteApplied) {
      const servers = await fetchIceServers(host.currentSessionRelayBaseUrl || host.relayBaseUrl, sessionToken, owner).catch(() => null);
      if (host.signaling !== signaling) return;
      owner.throwIfAborted();
      if (servers) pc.setConfiguration({ ...pc.getConfiguration(), iceServers: normalizeIceServers(servers) });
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
    if (host.signaling !== signaling) return;
    const published = await host.signalRequest(signaling, signaling.url, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        sessionId,
        token: sessionToken,
        role: "answer",
        sdp: restart.answer,
        generation,
      }),
    });
    if (host.rejectUnusableSignaling(signaling, published)) return;
    if (published.ok) restart.published = true;
  } catch (error) {
    if (host.signaling === signaling) console.warn("ICE restart signaling failed", error);
  }
}

/**
 * Poll the relay once for remote ICE candidates and add each to the peer
 * connection. Stale candidates and transient network errors are swallowed.
 *
 * @param {any} host
 * @param {string} sessionId
 * @param {RTCPeerConnection | null} [pc]
 * @param {any} [signaling]
 */
export async function pollHostRemoteIce(host, sessionId, pc = host.pc, signaling = host.signaling) {
  if (!pc || host.pc !== pc || !signaling || host.signaling !== signaling) return;
  let url;
  try {
    url = new URL(signaling.url);
    url.searchParams.set("sessionId", sessionId);
    url.searchParams.set("role", "ice");
    if (host.iceCursor > 0) url.searchParams.set("since", String(host.iceCursor));
    const response = await host.signalRequest(signaling, url, {
      headers: { Authorization: `Bearer ${host.currentSessionToken}` },
    });
    if (host.rejectUnusableSignaling(signaling, response)) return;
    if (response.status === 204 || response.status === 404) return;
    if (!response.ok) {
      console.warn(`ice poll: ${url} returned ${response.status}`);
      return;
    }
    const data = await response.json();
    if (host.pc !== pc) return;
    const candidates = data.candidates;
    if (!Array.isArray(candidates)) return;
    for (const entry of candidates) {
      if (host.pc !== pc) return;
      if (!entry?.candidate) continue;
      // Track the newest server timestamp so later polls only fetch new rows.
      const ts = Number(entry.ts);
      if (Number.isFinite(ts) && ts > host.iceCursor) host.iceCursor = ts;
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
    if (host.signaling === signaling) console.warn("ICE poll failed:", e);
  }
}
