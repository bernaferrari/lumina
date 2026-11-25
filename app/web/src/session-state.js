/**
 * Default session UI / transport state for the web viewer (extracted from app.js).
 */

export function createDefaultSessionUi() {
  return {
    /** @type {any[]} */
    displays: [],
    /** @type {Map<string, any>} */
    collabCursors: new Map(),
    /** @type {Map<string, any>} */
    fileTransfers: new Map(),
    /** @type {Map<string, any>} */
    incomingFiles: new Map(),
  };
}

export function createDefaultTransportState() {
  return {
    /** @type {WebSocket | null} */
    socket: null,
    /** @type {import("./webrtc.js").LuminaWebRtcViewer | null} */
    webrtc: null,
    /** @type {string} */
    transport: "gateway",
    /** How the relay session was obtained: "relay" (device+password) or "wormhole" (one-time code). @type {string | null} */
    connectMode: null,
    watchOnly: false,
    connected: false,
    /** @type {string | null} */
    lastWsUrl: null,
    /** @type {string | null} */
    lastHostLabel: null,
    /** @type {string | null} */
    lastRelayPassword: null,
    /** Endpoint-owned pairing credential; never included in relay requests. @type {import("./viewer-types.js").EndpointPairing | null} */
    lastEndpointPairing: null,
    /** @type {import("./session-key.js").SessionKeyHandle | CryptoKey | null} */
    sessionCryptoKey: null,
    /** @type {import("./session-key.js").SessionKeyHandle | CryptoKey | null} */
    audioCryptoKey: null,
    /** @type {import("./session-key.js").SessionKeyHandle | CryptoKey | null} */
    controlCryptoKey: null,
    e2eeReady: false,
    ecdheActive: false,
    /** @type {string | null} */
    e2eeMode: null,
    /** @type {((value: string) => void) | null} */
    handshakeResolve: null,
  };
}

export function makeParticipantId() {
  return `web-${Math.random().toString(36).slice(2, 10)}`;
}
