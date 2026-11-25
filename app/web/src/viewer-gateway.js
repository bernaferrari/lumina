/**
 * Direct gateway WebSocket transport connector: codec probing, tab-scoped
 * gateway token auth, JSON & binary video packet dispatch, and socket close/error lifecycle.
 */

import { parseVideoPacket } from "./protocol.js";
import { gatewayTokenFor } from "./connect.js";
import { GATEWAY_TOKEN_KEY, GATEWAY_TOKEN_URL_KEY, readSessionCredential } from "./credentials.js";
import { setupDragDrop } from "./session-files.js";
import { UNSUPPORTED_DECODER_MESSAGE } from "./viewer-video.js";

/**
 * Create the direct gateway WebSocket connector.
 *
 * @param {import("./viewer-types.js").ViewerGatewayDeps} deps
 */
export function createGatewayConnector({
  els,
  state,
  runtime,
  view,
  video,
  sessionAudio,
  sessionFiles,
  health,
  reconnectScheduler,
  teardownTransports,
  resetSessionUi,
  handleJsonMessage,
  scheduleAutoReconnect,
  WebSocketClass = /** @type {typeof WebSocket} */ (globalThis.WebSocket),
  setupDragDropFn = setupDragDrop,
  readSessionCredentialFn = readSessionCredential,
  storage = typeof localStorage !== "undefined" ? localStorage : null,
}) {
  /**
   * Establish a direct gateway WebSocket session.
   *
   * @param {string} wsUrl
   * @param {string} [hostLabel]
   */
  async function connect(wsUrl, hostLabel) {
    if (!wsUrl) {
      view.setStatus("Enter a computer name or IP", "error");
      return;
    }

    const attempt = ++runtime.connectionAttempt;
    runtime.suppressAutoReconnect = false;
    runtime.userInitiatedDisconnect = false;
    // Only retire the countdown timers; a reconnect cycle in flight keeps its
    // attempt budget (see beginRelayConnect).
    reconnectScheduler.clearTimers();
    teardownTransports();
    resetSessionUi();

    const gatewayCodecs = await video.probeCodecs();
    if (attempt !== runtime.connectionAttempt) return;
    if (gatewayCodecs.length === 0) {
      view.setStatus(UNSUPPORTED_DECODER_MESSAGE, "error");
      return;
    }

    state.transport = "gateway";
    state.connectMode = null;
    state.lastWsUrl = wsUrl;
    state.lastHostLabel = hostLabel || wsUrl;
    state.lastRelayPassword = null;
    state.sessionCryptoKey = null;
    state.audioCryptoKey = null;
    state.controlCryptoKey = null;
    state.e2eeReady = false;
    state.ecdheActive = false;
    state.handshakeResolve = null;

    view.showSession(true);
    health.start();
    if (els.canvas) setupDragDropFn(els.canvas, sessionFiles);
    view.showOverlay("Connecting…", true);
    view.setStatus(`Connecting to ${hostLabel || wsUrl}…`);
    view.setPathChip("Direct");

    const socket = new WebSocketClass(wsUrl);
    socket.binaryType = "arraybuffer";
    state.socket = socket;
    socket.addEventListener("open", () => {
      if (socket !== state.socket || attempt !== runtime.connectionAttempt) return;
      storage?.setItem("lumina.wsUrl", wsUrl);
      if (els.wsUrl) els.wsUrl.value = wsUrl;
      // Tab-scoped (sessionStorage) and only for the gateway that issued it.
      const gatewayToken = gatewayTokenFor(
        wsUrl,
        readSessionCredentialFn(GATEWAY_TOKEN_KEY),
        readSessionCredentialFn(GATEWAY_TOKEN_URL_KEY),
      );
      if (gatewayToken) {
        socket.send(JSON.stringify({ type: "authenticate", token: gatewayToken }));
      }
      // Password E2EE (or gateway-native-fs) is established from gateway_ready /
      // connected events — no experimental P-256 hello on the wire.
    });

    socket.addEventListener("message", async (event) => {
      if (socket !== state.socket || attempt !== runtime.connectionAttempt) return;
      const current = () => socket === state.socket && attempt === runtime.connectionAttempt;
      if (typeof event.data === "string") {
        try {
          handleJsonMessage(JSON.parse(event.data), current, gatewayCodecs);
        } catch (error) {
          console.warn("bad json", error);
        }
        return;
      }

      if (!(event.data instanceof ArrayBuffer)) return;
      const packet = parseVideoPacket(event.data);
      if (!packet) return;
      video.ingestVideoPacket(packet, current);
    });

    socket.addEventListener("close", () => {
      // Stale socket from a superseded connect — the current session owns the UI.
      if (socket !== state.socket || attempt !== runtime.connectionAttempt) return;
      // Intentional disconnect: fully ignore the close event (no error status,
      // no overlay) — the user already went back to the connect screen.
      if (runtime.userInitiatedDisconnect) return;
      state.connected = false;
      sessionAudio?.resetAudioState();
      sessionFiles.clearFileTransfers();
      video.closeDecoder();
      if (runtime.suppressAutoReconnect) {
        view.setStatus("Disconnected", "error");
        view.showOverlay("Disconnected — tap Reconnect or go back", true, { showReconnect: true });
      } else {
        scheduleAutoReconnect("Connection lost");
      }
    });

    socket.addEventListener("error", () => {
      if (socket !== state.socket || attempt !== runtime.connectionAttempt) return;
      view.setStatus("Connection failed — is Lumina running on that computer?", "error");
      // The close handler (which always follows) drives the overlay/reconnect.
    });
  }

  return { connect };
}
