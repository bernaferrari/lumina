/**
 * Viewer transport establishment: relay WebRTC signaling, TOTP-challenged
 * relay sessions, TURN credential refresh, wormhole support codes, and
 * unified gateway WebSocket facade.
 */

import { ProtocolVersionError } from "./errors.js";
import { incompatibleVideoCodec } from "./session-intent.js";
import { showFieldError } from "./connect-form.js";
import { parseVideoPacket, encodeControlListDisplays } from "./protocol.js";
import { isRelayDeviceId, rememberRelayDevice } from "./connect.js";
import { readSessionCredential } from "./credentials.js";
import { connectToRelayDevice, relayBaseUrl, requestRelaySessionWithTotp, setRelayBaseUrl } from "./relay.js";
import { getRelayToken } from "./sso.js";
import {
  LuminaWebRtcViewer,
  earliestTurnExpiry as earliestTurnExpiryFromSession,
  fetchIceServers,
} from "./webrtc.js";
import { setupDragDrop } from "./session-files.js";
import { connectSupportCode } from "./wormhole.js";
import { createGatewayConnector } from "./viewer-gateway.js";

/**
 * Create the viewer transport connector handling relay WebRTC negotiation,
 * TURN refresh, one-time wormhole codes, and direct gateway WebSockets.
 *
 * @param {import("./viewer-types.js").ViewerTransportDeps} deps
 */
export function createViewerTransport({
  els,
  state,
  runtime,
  view,
  decoder,
  video,
  sessionAudio,
  sessionFiles,
  sendControlFrame,
  relayTotpPrompt,
  health,
  reconnectScheduler,
  getInput,
  refreshSso,
  byId,
  teardownTransports,
  resetSessionUi,
  setBrowserShareMode,
  handleSessionEvent,
  handleJsonMessage,
  stopAutoReconnect,
  scheduleAutoReconnect,
  disconnect,
  WebSocketClass = /** @type {typeof WebSocket} */ (globalThis.WebSocket),
  WebRtcViewerClass = LuminaWebRtcViewer,
  setupDragDropFn = setupDragDrop,
  rememberRelayDeviceFn = rememberRelayDevice,
  readSessionCredentialFn = readSessionCredential,
  storage,
  framesPresented,
  connectTimeoutMs,
}) {
  const gateway = createGatewayConnector({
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
    WebSocketClass,
    setupDragDropFn,
    readSessionCredentialFn,
    storage,
    framesPresented,
    connectTimeoutMs,
  });

  /**
   * @template T
   * @param {(signal: AbortSignal) => Promise<T>} request
   * @returns {Promise<T>}
   */
  async function fetchRelaySession(request) {
    const controller = new AbortController();
    runtime.relayConnectAbort?.abort();
    runtime.relayConnectAbort = controller;
    const deadline = setTimeout(() => controller.abort(new Error("The relay did not respond. Try again.")), 10_000);
    try {
      return await request(controller.signal);
    } catch (error) {
      if (controller.signal.aborted) throw controller.signal.reason;
      throw error;
    } finally {
      clearTimeout(deadline);
      if (runtime.relayConnectAbort === controller) runtime.relayConnectAbort = null;
    }
  }

  /**
   * Common relay-session preamble: tear down any prior transport, reset UI/state,
   * and flip into the session view with a connecting overlay.
   *
   * @param {{ hostLabel: string, pathChip: string, overlay: string, mode?: string }} opts
   */
  function beginRelayConnect({ hostLabel, pathChip, overlay, mode = "relay" }) {
    runtime.suppressAutoReconnect = false;
    runtime.userInitiatedDisconnect = false;
    // Only retire the countdown timers — a reconnect cycle in flight keeps its
    // attempt budget; resetting active/attempt here is what caused the storm of
    // overlapping chains when each failing socket re-armed its own schedule.
    reconnectScheduler.clearTimers();
    teardownTransports();
    resetSessionUi();
    state.transport = "relay";
    state.connectMode = mode;
    state.lastHostLabel = hostLabel;
    state.sessionCryptoKey = null;
    state.e2eeReady = false;

    view.showSession(true);
    if (mode === "wormhole") setBrowserShareMode(true);
    health.start();
    if (els.canvas) setupDragDropFn(els.canvas, sessionFiles);
    view.showOverlay(overlay, true);
    view.setStatus(`Connecting to ${hostLabel}…`);
    view.setPathChip(pathChip);
  }

  /**
   * @param {import("./viewer-types.js").RelaySessionDescriptor} session
   * @param {import("./viewer-types.js").EndpointPairing | null} [pairing]
   * @param {number} [attempt]
   * @param {string} [supportCode]
   */
  async function connectRelaySession(session, pairing = state.lastEndpointPairing, attempt = runtime.connectionAttempt, supportCode) {
    if (attempt !== runtime.connectionAttempt) return;
    if (!pairing?.credential && !supportCode) throw new Error("Use this computer's pairing link to connect securely.");
    const browserScreen = Boolean(supportCode || (pairing?.code && !pairing.certificate));

    const videoCodecs = await video.probeCodecs();
    if (attempt !== runtime.connectionAttempt) return;
    if (videoCodecs.length === 0) throw incompatibleVideoCodec();

    const viewer = new WebRtcViewerClass({
      videoCodecs,
      relayEndpoint: session.relayEndpoint,
      sessionId: session.sessionId,
      token: session.token,
      iceServers: session.iceServers,
      password: pairing?.credential,
      supportCode,
      onVideoPacket: (buffer) => {
        if (!isCurrentViewer()) return;
        const packet = parseVideoPacket(buffer);
        if (!packet) return;
        video.ingestVideoPacket(packet, isCurrentViewer);
      },
      onClipboard: (text) => {
        if (isCurrentViewer()) handleSessionEvent({ type: "clipboard", text });
      },
      onAudioPcm: ({ pcm, sample_rate, channels }) => {
        if (isCurrentViewer()) handleSessionEvent({ type: "audio_pcm", pcm, sample_rate, channels });
      },
      onDisplays: (displays) => {
        if (isCurrentViewer()) handleSessionEvent({ type: "displays", displays });
      },
      onDisplaySelection: (event) => {
        if (isCurrentViewer()) handleSessionEvent(event);
      },
      onCollabCursor: (cursor) => {
        if (isCurrentViewer()) handleSessionEvent({ type: "collab_cursor", ...cursor });
      },
      onFileEvent: (event) => {
        if (isCurrentViewer()) handleSessionEvent(event);
      },
      onE2ee: ({ mode, videoKey, videoCodec }) => {
        // Identity guard: a viewer that was already replaced (or torn down) must
        // not touch session state — its handshake result is stale.
        if (!isCurrentViewer()) return;
        state.e2eeMode = mode;
        if (mode === "webrtc-native-fs" && videoKey) {
          decoder.setCodec(videoCodec ?? null);
          state.sessionCryptoKey = videoKey;
          state.e2eeReady = true;
          state.ecdheActive = true;
          state.connected = true;
          setBrowserShareMode(browserScreen);
          if (state.connectMode === "relay" && pairing) rememberRelayDeviceFn(pairing.deviceId);
          stopAutoReconnect();
          if (!browserScreen) sessionAudio?.enableAudioSupport();
          view.setStatus(browserScreen ? "Connected · View only" : "Connected via relay · native FS E2EE", "ok");
          view.setPathChip("Relay · FS");
          view.showOverlay("Waiting for video…", true);
          sendControlFrame(encodeControlListDisplays());
          els.canvas?.focus();
        }
      },
      onConnectionState: (connectionState) => {
        // Identity guard: only the viewer that still owns the session reacts.
        // The transport retires itself before reporting its terminal state.
        if (viewer !== state.webrtc || attempt !== runtime.connectionAttempt) return;
        if (connectionState === "connected" && !state.e2eeReady) {
          view.setStatus("Verifying computer…", "connecting");
        }
        if (connectionState === "comparing") {
          view.showOverlay("Waiting for the person sharing to confirm…", true);
        }
        if (connectionState === "recovering") {
          getInput?.()?.releaseHeldInput();
          state.connected = false;
          view.setStatus("Restoring network connection…", "connecting");
          if (browserScreen && state.e2eeReady) view.showOverlay("Reconnecting to the shared screen…", true);
        }
        if (connectionState === "connected" && state.e2eeReady) {
          state.connected = true;
          view.setStatus(browserScreen ? "Connected · View only" : "Connected", "ok");
          if (browserScreen) view.showOverlay("Waiting for video…", true);
        }
        if (connectionState === "failed" || connectionState === "disconnected" || connectionState === "closed") {
          state.connected = false;
          sessionAudio?.resetAudioState();
          sessionFiles.clearFileTransfers();
          view.setStatus("Relay connection lost", "error");
          if (!browserScreen || state.e2eeReady) scheduleAutoReconnect("Relay connection lost");
        }
      },
    });

    const isCurrentViewer = () => viewer === state.webrtc && !viewer.closed && attempt === runtime.connectionAttempt;

    state.webrtc = viewer;
    view.setStatus("Negotiating WebRTC…", "connecting");
    view.setPathChip("Relay");
    try {
      await viewer.connect();
      if (attempt !== runtime.connectionAttempt || viewer !== state.webrtc) {
        viewer.disconnect();
        return;
      }
      // Refresh TURN REST credentials before expiry on long sessions. Wormhole
      // codes are one-time (there is no reusable credential), so skip them.
      const expiry = session.turnCredentialExpiry
        ?? earliestTurnExpiryFromSession(session.iceServers ?? []);
      if (expiry && state.connectMode !== "wormhole") {
        viewer.scheduleIceRefresh(expiry, async () => {
          const refreshed = await fetchIceServers(session.relayEndpoint, session.token, viewer.signaling.signal);
          return refreshed ?? null;
        });
      }
    } catch (error) {
      console.warn("webrtc connect failed", error);
      if (viewer !== state.webrtc || attempt !== runtime.connectionAttempt) return;
      state.connected = false;
      sessionAudio?.resetAudioState();
      sessionFiles.clearFileTransfers();
      const message = error instanceof Error ? error.message : String(error);
      if (error instanceof ProtocolVersionError) {
        runtime.suppressAutoReconnect = true;
        stopAutoReconnect();
      }
      view.setStatus(message || "WebRTC connect failed", "error");
      view.showOverlay(message || "Could not establish WebRTC session", true, { showReconnect: !(error instanceof ProtocolVersionError), showBack: true });
      throw error;
    }
  }

  /**
   * @param {string} deviceId
   * @param {string} password
   * @param {import("./viewer-types.js").EndpointPairing | null} [pairing]
   */
  async function connectRelay(deviceId, password, pairing = state.lastEndpointPairing) {
    if (!isRelayDeviceId(deviceId) || !password) {
      showFieldError(els.relayPassword ?? null, byId("relay-password-error"), "Enter the password shown on the computer you want to control.");
      if (els.relayPasswordRow) els.relayPasswordRow.hidden = false;
      els.relayPassword?.focus();
      return;
    }
    if (!pairing || pairing.deviceId !== deviceId || pairing.credential === password ||
        (pairing.expiresAtEpochMs !== undefined && pairing.expiresAtEpochMs <= Date.now())) {
      showFieldError(els.hostInput ?? null, byId("host-input-error"), "Paste the pairing link from this computer, then connect.");
      return;
    }
    const attempt = ++runtime.connectionAttempt;
    if (!(await video.ensureCodecs(() => attempt === runtime.connectionAttempt))) return;

    if (pairing.relayUrl) {
      setRelayBaseUrl(pairing.relayUrl);
      if (els.relayUrl) els.relayUrl.value = pairing.relayUrl;
      void refreshSso?.();
    }
    state.lastRelayPassword = password;
    state.lastEndpointPairing = pairing;
    beginRelayConnect({
      hostLabel: deviceId,
      pathChip: "Relay",
      overlay: "Connecting via relay…",
      mode: "relay",
    });

    try {
      const relayOrigin = relayBaseUrl();
      const oidcToken = getRelayToken(relayOrigin);
      const session = await requestRelaySessionWithTotp(
        (totpCode) => fetchRelaySession((signal) => connectToRelayDevice(deviceId, password, relayOrigin, { oidcToken, totpCode, signal })),
        (instruction) => relayTotpPrompt.open(instruction),
        () => attempt === runtime.connectionAttempt,
      );
      if (attempt !== runtime.connectionAttempt) return;
      if (!session) {
        disconnect();
        return;
      }
      await connectRelaySession(/** @type {import("./viewer-types.js").RelaySessionDescriptor} */ (session), pairing, attempt);
    } catch (error) {
      if (attempt !== runtime.connectionAttempt) return;
      console.warn("relay connect failed", error);
      const message = error instanceof Error ? error.message : String(error);
      view.setStatus(message || "Relay connect failed", "error");
      view.showOverlay(message || "Could not connect via relay", true, { showReconnect: !(error instanceof ProtocolVersionError), showBack: true });
    }
  }

  /**
   * A link supplies its own credential. Bare codes require attended verification.
   *
   * @param {string} code
   * @param {import("./viewer-types.js").EndpointPairing | null} [pairing]
   */
  async function connectWormhole(code, pairing = null) {
    const attempt = ++runtime.connectionAttempt;
    if (!(await video.ensureCodecs(() => attempt === runtime.connectionAttempt))) return;

    beginRelayConnect({
      hostLabel: "shared screen",
      pathChip: "Invitation",
      overlay: "Finding the sharing computer…",
      mode: "wormhole",
    });

    try {
      const session = await fetchRelaySession((signal) => connectSupportCode(relayBaseUrl(), code, { signal }));
      if (attempt !== runtime.connectionAttempt) return;
      if (!session?.deviceId || (pairing && session.deviceId !== pairing.deviceId)) throw new Error("This invitation is for another computer. Use its pairing link.");
      await connectRelaySession(session, pairing, attempt, pairing ? undefined : code);
    } catch (error) {
      if (attempt !== runtime.connectionAttempt) return;
      disconnect();

      const message = error instanceof Error ? error.message : String(error);
      view.setStatus(message || "Could not connect with that support code.", "error");
      els.hostInput?.focus();
      els.hostInput?.select();
    }
  }

  return {
    fetchRelaySession,
    beginRelayConnect,
    connectRelaySession,
    connectRelay,
    connectWormhole,
    connect: gateway.connect,
  };
}
