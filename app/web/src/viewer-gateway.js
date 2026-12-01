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
  framesPresented,
}) {
  /**
   * Establish a direct gateway WebSocket session.
   *
   * @param {string} wsUrl
   * @param {string} [hostLabel]
   * @param {boolean} [reconnecting]
   */
  async function connect(wsUrl, hostLabel, reconnecting = false) {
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

    view.showSession(reconnecting);
    if (!reconnecting) view.setGatewayPending(true);
    if (els.canvas) setupDragDropFn(els.canvas, sessionFiles);
    view.showOverlay("Connecting…", true);
    view.setStatus(`Connecting to ${hostLabel || wsUrl}…`, "connecting");
    view.setPathChip("Direct");

    let socket;
    try {
      socket = new WebSocketClass(wsUrl);
    } catch {
      view.setGatewayPending(false);
      state.socket = null;
      state.connected = false;
      teardownTransports();
      view.setStatus("Couldn’t open the gateway connection. Check the gateway address and browser security settings.", "error");
      if (reconnecting) view.showOverlay("Couldn’t open the gateway connection. Check the gateway address.", true, { showReconnect: true });
      return;
    }
    socket.binaryType = "arraybuffer";
    state.socket = socket;
    let timedOut = false;
    let acknowledged = false;
    const initialFrames = framesPresented();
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
          const message = JSON.parse(event.data);
          if (message.type === "connected" && !acknowledged) view.showSession(true);
          handleJsonMessage(message, current, gatewayCodecs);
          if (current() && state.connected && !acknowledged) {
            acknowledged = true;
            health.start();
            clearConnectTimer();
            connectTimer = setTimeout(() => {
              if (!current() || framesPresented() !== initialFrames) return;
              view.showOverlay("No video appeared. Check screen sharing on the computer, then reconnect.", true, { showReconnect: true });
            }, 15_000);
          }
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
      if (!acknowledged && !reconnecting) {
        teardownTransports();
        runtime.suppressAutoReconnect = true;
        view.showSession(false);
        const message = authRejected ? "Gateway authentication failed. Open a fresh launch link from the gateway."
          : timedOut ? "The gateway timed out. Check the address and that sharing is on, then try again."
          : "Couldn’t reach this computer. Check the address and that sharing is on, then try again.";
        view.setStatus(message, "error");
      } else if (authRejected) {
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
