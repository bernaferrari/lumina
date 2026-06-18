import { decodeControlMessage } from "./control.js";

const DEFAULT_ICE_SERVERS = [{ urls: "stun:stun.l.google.com:19302" }];
const SIGNAL_POLL_MS = 200;

function normalizeIceServers(iceServers) {
  if (!Array.isArray(iceServers) || iceServers.length === 0) {
    return DEFAULT_ICE_SERVERS;
  }
  return iceServers.map((entry) => {
    const urls = Array.isArray(entry.urls) ? entry.urls : [entry.urls].filter(Boolean);
    const server = { urls };
    if (entry.username) server.username = entry.username;
    if (entry.credential) server.credential = entry.credential;
    return server;
  });
}

function signalingRoot(relayEndpoint) {
  return relayEndpoint.replace(/\/$/, "");
}

async function postSignal(signalingUrl, envelope) {
  const response = await fetch(`${signalingUrl}/v1/webrtc/signal`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(envelope),
  });
  if (!response.ok) {
    throw new Error(`Signaling POST failed (${response.status})`);
  }
}

async function pollSignal(signalingUrl, sessionId, token, role) {
  const url = new URL(`${signalingUrl}/v1/webrtc/signal`);
  url.searchParams.set("sessionId", sessionId);
  url.searchParams.set("role", role);
  url.searchParams.set("token", token);
  const response = await fetch(url);
  if (response.status === 204 || response.status === 404) return null;
  if (!response.ok) return null;
  return response.json();
}

export class LuminaWebRtcViewer {
  /**
   * @param {object} options
   * @param {string} options.relayEndpoint
   * @param {string} options.sessionId
   * @param {string} options.token
   * @param {(packet: ArrayBuffer) => void} options.onVideoPacket
   * @param {(text: string) => void} [options.onClipboard]
   * @param {(event: { pcm: Int16Array, sample_rate: number, channels: number }) => void} [options.onAudioPcm]
   * @param {(displays: object[]) => void} [options.onDisplays]
   * @param {(cursor: object) => void} [options.onCollabCursor]
   * @param {(event: object) => void} [options.onFileEvent]
   * @param {(state: string) => void} [options.onConnectionState]
   */
  constructor({
    relayEndpoint,
    sessionId,
    token,
    iceServers,
    onVideoPacket,
    onClipboard,
    onAudioPcm,
    onDisplays,
    onCollabCursor,
    onFileEvent,
    onConnectionState,
  }) {
    this.signalingUrl = signalingRoot(relayEndpoint);
    this.sessionId = sessionId;
    this.token = token;
    this.iceServers = normalizeIceServers(iceServers);
    this.onVideoPacket = onVideoPacket;
    this.onClipboard = onClipboard;
    this.onAudioPcm = onAudioPcm;
    this.onDisplays = onDisplays;
    this.onCollabCursor = onCollabCursor;
    this.onFileEvent = onFileEvent;
    this.onConnectionState = onConnectionState;
    this.pc = null;
    this.videoChannel = null;
    this.controlChannel = null;
    this.pollTimer = null;
    this.closed = false;
    this.connected = false;
  }

  async connect() {
    if (!("RTCPeerConnection" in window)) {
      throw new Error("WebRTC is not supported in this browser");
    }

    this.pc = new RTCPeerConnection({
      iceServers: this.iceServers,
    });

    this.pc.onconnectionstatechange = () => {
      const state = this.pc?.connectionState ?? "closed";
      this.onConnectionState?.(state);
      if (state === "connected") this.connected = true;
    };

    this.pc.ondatachannel = (event) => {
      const channel = event.channel;
      if (channel.label === "lumina-video") {
        this.videoChannel = channel;
        channel.binaryType = "arraybuffer";
        channel.onmessage = (message) => {
          if (message.data instanceof ArrayBuffer) {
            this.onVideoPacket(message.data);
          }
        };
      }
      if (channel.label === "lumina-control") {
        this.controlChannel = channel;
        channel.binaryType = "arraybuffer";
        channel.onmessage = (message) => {
          this.handleControlMessage(message.data);
        };
      }
    };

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

    const ice = await pollSignal(this.signalingUrl, this.sessionId, this.token, "ice");
    const candidates = ice?.candidates;
    if (Array.isArray(candidates)) {
      for (const entry of candidates) {
        if (!entry?.candidate) continue;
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
    decodeControlMessage(buffer)
      .then((event) => {
        if (!event) return;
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
        console.warn("control decode", error);
      });
  }

  sendControl(buffer) {
    if (!this.controlChannel || this.controlChannel.readyState !== "open") return false;
    this.controlChannel.send(buffer);
    return true;
  }

  disconnect() {
    this.closed = true;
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