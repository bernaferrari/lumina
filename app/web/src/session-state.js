/**
 * Default session UI / transport state for the web viewer (extracted from app.js).
 */

export function createDefaultSessionUi() {
  return {
    displays: [],
    collabCursors: new Map(),
    fileTransfers: new Map(),
    incomingFiles: new Map(),
  };
}

export function createDefaultTransportState() {
  return {
    socket: null,
    webrtc: null,
    transport: "gateway",
    /** How the relay session was obtained: "relay" (device+password) or "wormhole" (one-time code). */
    connectMode: null,
    watchOnly: false,
    connected: false,
    lastWsUrl: null,
    lastHostLabel: null,
    lastRelayPassword: null,
    /** Endpoint-owned pairing credential; never included in relay requests. */
    lastEndpointPairing: null,
    sessionCryptoKey: null,
    audioCryptoKey: null,
    controlCryptoKey: null,
    e2eeReady: false,
    ecdheActive: false,
    e2eeMode: null,
    handshakeResolve: null,
  };
}

export function makeParticipantId() {
  return `web-${Math.random().toString(36).slice(2, 10)}`;
}
