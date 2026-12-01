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
  storage,
  connectTimeoutMs = 15_000,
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

    let socket;
    try {
      socket = new WebSocketClass(wsUrl);
    } catch {
      state.socket = null;
      state.connected = false;
      teardownTransports();
      view.setStatus("Couldn’t open the gateway connection. Check the gateway address and browser security settings.", "error");
      view.showOverlay("Couldn’t open the gateway connection. Check the gateway address.", true);
      return;
    }
    socket.binaryType = "arraybuffer";
    state.socket = socket;
    let timedOut = false;
    /** @type {ReturnType<typeof setTimeout> | null} */
    let connectTimer = typeof setTimeout === "function" && connectTimeoutMs > 0
      ? setTimeout(() => {
        connectTimer = null;
        if (socket !== state.socket || attempt !== runtime.connectionAttempt || state.connected) return;
        timedOut = true;
        try {
          socket.close();
        } catch {
          // Already closed.
        }
      }, connectTimeoutMs)
      : null;
    const clearConnectTimer = () => {
      if (connectTimer !== null && typeof clearTimeout === "function") {
        clearTimeout(connectTimer);
      }
      connectTimer = null;
    };
    const current = () => socket === state.socket && attempt === runtime.connectionAttempt && !timedOut;
    socket.addEventListener("open", () => {
      if (!current()) return;
      try {
        if (!/[?#@]/.test(wsUrl)) (storage === undefined ? globalThis.localStorage : storage)?.setItem("lumina.wsUrl", wsUrl);
      } catch {
        // URL history is nonessential; denied storage must not block authentication.
      }
      if (els.wsUrl) els.wsUrl.placeholder = wsUrl;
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
      if (!current()) return;
      if (typeof event.data === "string") {
        try {
          handleJsonMessage(JSON.parse(event.data), current, gatewayCodecs);
          if (current() && state.connected) clearConnectTimer();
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

    socket.addEventListener("close", (event) => {
      clearConnectTimer();
      // Stale socket from a superseded connect — the current session owns the UI.
      if (socket !== state.socket || attempt !== runtime.connectionAttempt) return;
      // Intentional disconnect: fully ignore the close event (no error status,
      // no overlay) — the user already went back to the connect screen.
      if (runtime.userInitiatedDisconnect) return;
      state.connected = false;
      sessionAudio?.resetAudioState();
      sessionFiles.clearFileTransfers();
      video.closeDecoder();
      const authRejected = event?.code === 1008 || event?.reason === "gateway authentication failed";
      if (authRejected) {
        runtime.suppressAutoReconnect = true;
        view.setStatus("Gateway authentication failed — open a fresh launch link from the gateway.", "error");
        view.showOverlay("Gateway authentication failed — open a fresh launch link.", true, { showReconnect: false });
      } else if (timedOut) {
        view.setStatus("Connection timed out waiting for the gateway.", "error");
        view.showOverlay("Connection timed out — tap Reconnect or go back", true, { showReconnect: true });
      } else if (runtime.suppressAutoReconnect) {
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
