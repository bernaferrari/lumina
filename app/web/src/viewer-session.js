/**
 * Viewer session lifecycle orchestrator: reconnect scheduling, session UI
 * resets, teardown, and public API delegating video, event dispatch, and
 * transport concerns to `viewer-video.js`, `viewer-events.js`, and
 * `viewer-transport.js`.
 */

import { probeDecoderSupport } from "./decoder.js";
import { rememberHost, rememberRelayDevice } from "./connect.js";
import { readSessionCredential } from "./credentials.js";
import { LuminaWebRtcViewer } from "./webrtc.js";
import { createReconnectScheduler, canReconnectState } from "./reconnect.js";
import { setupDragDrop } from "./session-files.js";
import { createViewerVideo } from "./viewer-video.js";
import { createViewerEvents } from "./viewer-events.js";
import { createViewerTransport } from "./viewer-transport.js";

/**
 * Create the viewer session lifecycle controller owning connection attempt
 * generations, reconnect flags, browser-share watch state, and transport teardown.
 *
 * @param {import("./viewer-types.js").ViewerSessionDeps} deps
 */
export function createViewerSession({
  els,
  state,
  sessionUi,
  view,
  stream,
  decoder,
  latestVideoSlot,
  remoteAudio,
  remoteClipboard,
  sessionAudio,
  sessionCollab,
  sessionFiles,
  sessionDisplays,
  sendControlFrame,
  relayTotpPrompt,
  health,
  getInput,
  onDisconnected,
  refreshSso,
  doc = typeof document !== "undefined" ? document : null,
  probeDecoderSupportFn = probeDecoderSupport,
  WebSocketClass = /** @type {typeof WebSocket} */ (globalThis.WebSocket),
  WebRtcViewerClass = LuminaWebRtcViewer,
  setupDragDropFn = setupDragDrop,
  rememberHostFn = rememberHost,
  rememberRelayDeviceFn = rememberRelayDevice,
  readSessionCredentialFn = readSessionCredential,
  storage = typeof localStorage !== "undefined" ? localStorage : null,
}) {
  /** @type {import("./viewer-types.js").ViewerRuntime} */
  const runtime = {
    connectionAttempt: 0,
    cursorFrameSize: "",
    relayConnectAbort: null,
    shareWatchState: null,
    suppressAutoReconnect: false,
    userInitiatedDisconnect: false,
  };

  /** @param {string} id */
  const byId = (id) => doc?.getElementById?.(id) ?? null;

  const reconnectScheduler = createReconnectScheduler({
    reconnect: () => reconnect(),
    canReconnect: () => canReconnectState(state),
    isConnected: () => state.connected,
    isSuppressed: () => runtime.suppressAutoReconnect,
    showCountdown(reason, remaining, attempt) {
      if (els.overlayMessage) {
        els.overlayMessage.textContent = `Reconnecting in ${remaining}s… (attempt ${attempt})`;
        els.overlayMessage.dataset.tone = "reconnecting";
      }
      if (els.overlay) els.overlay.hidden = false;
      if (els.btnReconnect) els.btnReconnect.hidden = true;
      if (els.btnReconnectCancel) els.btnReconnectCancel.hidden = false;
      view.setStatus(reason || "Reconnecting…", "connecting");
    },
    showWaiting() {
      if (els.overlayMessage) els.overlayMessage.textContent = "Waiting for the computer…";
      view.setStatus("Reconnecting…", "connecting");
    },
    showUnavailable() {
      view.setStatus("Reconnect unavailable", "error");
      view.showOverlay("Disconnected — tap Reconnect or go back", true, { showReconnect: true });
    },
    showExhausted() {
      view.setStatus("Reconnect exhausted — tap Retry", "error");
      view.showOverlay("Could not reconnect after several tries", true, { showReconnect: true });
    },
    onStopped() {
      if (els.btnReconnectCancel) els.btnReconnectCancel.hidden = true;
      if (els.overlayMessage) delete els.overlayMessage.dataset.tone;
      // On a successful reconnect, clear the reconnecting overlay.
      if (state.connected && els.overlay && !els.overlay.hidden) {
        view.showOverlay("", false);
      }
    },
  });

  function showWormholeExpired() {
    disconnect();
    view.setStatus("Screen sharing ended. Ask the person sharing for a new support code or invitation link.", "instruction");
    els.hostInput?.focus();
    els.hostInput?.select();
  }

  /** @param {string} [reason] */
  function scheduleAutoReconnect(reason) {
    // Wormhole codes are one-time: there is nothing to reconnect with.
    if (state.transport === "relay" && state.connectMode === "wormhole") {
      showWormholeExpired();
      return;
    }
    reconnectScheduler.scheduleAutoReconnect(reason);
  }

  function stopAutoReconnect() {
    reconnectScheduler.stopAutoReconnect();
  }

  function cancelReconnect() {
    runtime.suppressAutoReconnect = true;
    stopAutoReconnect();
    view.setStatus("Reconnect cancelled", "error");
    view.showOverlay("Reconnect cancelled — tap Reconnect or go back", true, { showReconnect: true });
  }

  const video = createViewerVideo({
    state,
    view,
    decoder,
    latestVideoSlot,
    sessionCollab,
    runtime,
    probeDecoderSupportFn,
  });

  const events = createViewerEvents({
    els,
    state,
    view,
    video,
    remoteAudio,
    remoteClipboard,
    sessionAudio,
    sessionCollab,
    sessionFiles,
    sessionDisplays,
    health,
    rememberHostFn,
    disconnect,
  });

  function resetSessionUi() {
    remoteClipboard.clear();
    sessionUi.collabCursors.clear();
    sessionFiles.clearFileTransfers();
    sessionDisplays.resetDisplays();
    sessionCollab.renderCollabCursors();
  }

  /** @param {boolean} enabled */
  function setBrowserShareMode(enabled) {
    if (enabled && runtime.shareWatchState === null) {
      runtime.shareWatchState = state.watchOnly;
      state.watchOnly = true;
    } else if (!enabled && runtime.shareWatchState !== null) {
      state.watchOnly = runtime.shareWatchState;
      runtime.shareWatchState = null;
    }
    const controls = [
      els.btnPaste,
      els.btnKeyboard,
      els.btnRemoteClipboard,
      els.btnFiles,
      els.btnWatch,
      els.inputMode,
      els.btnDrag,
      els.btnCollab,
    ];
    for (const element of controls) {
      if (element) element.disabled = enabled;
    }
    view.showWatchLayout?.(enabled, state.e2eeReady);
    els.helpDialog?.classList.toggle("screen-share-view", enabled);
    els.canvas?.setAttribute?.("aria-label", enabled
      ? "Shared screen, view only."
      : "Remote desktop. Click here, then type. Press Control Alt Escape to return to viewer controls.");
  }

  function teardownTransports() {
    health.stop();
    setBrowserShareMode(false);
    runtime.relayConnectAbort?.abort();
    relayTotpPrompt.cancel();
    getInput?.()?.releaseHeldInput();
    getInput?.()?.resetTrackpadPosition();
    runtime.cursorFrameSize = "";
    state.connected = false;
    sessionAudio?.resetAudioState();
    if (sessionCollab.collabEnabled) {
      sessionCollab.reportCollabCursor(0, 0, false);
    }
    state.socket?.close();
    state.socket = null;
    state.webrtc?.disconnect();
    state.webrtc = null;
    video.reset();
    stream.dispose();
    remoteAudio.stop();
    resetSessionUi();
  }

  const transport = createViewerTransport({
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
    handleSessionEvent: events.handleSessionEvent,
    handleJsonMessage: events.handleJsonMessage,
    stopAutoReconnect,
    scheduleAutoReconnect,
    disconnect,
    WebSocketClass,
    WebRtcViewerClass,
    framesPresented: () => stream.framesPresented,
    setupDragDropFn,
    rememberRelayDeviceFn,
    readSessionCredentialFn,
    storage,
  });

  function reconnect() {
    if (state.transport === "relay") {
      // Wormhole codes are single-use: the session cannot be re-established,
      // so surface the expired-invitation overlay instead of retrying.
      if (state.connectMode === "wormhole") {
        showWormholeExpired();
        return;
      }
      if (state.lastHostLabel && state.lastRelayPassword) {
        transport.connectRelay(state.lastHostLabel, state.lastRelayPassword);
        return;
      }
    }
    if (!state.lastWsUrl) return;
    transport.connect(state.lastWsUrl, state.lastHostLabel ?? undefined, true);
  }

  function disconnect() {
    runtime.connectionAttempt += 1;
    runtime.suppressAutoReconnect = true;
    // Mark the teardown user-initiated BEFORE closing the transports so the
    // socket close event is fully ignored (no error status, no overlay).
    runtime.userInitiatedDisconnect = true;
    stopAutoReconnect();
    teardownTransports();
    state.transport = "gateway";
    state.connectMode = null;
    view.showSession(false);
    view.setStatus("Remote desktop");
    view.setPathChip("Direct");
    onDisconnected?.();
  }

  return {
    runtime,
    reconnectScheduler,
    videoStats: video.stats,
    ingestVideoPacket: video.ingestVideoPacket,
    decodePacket: video.decodePacket,
    handleSessionEvent: events.handleSessionEvent,
    handleJsonMessage: events.handleJsonMessage,
    prepareE2ee: events.prepareE2ee,
    ensureCodecs: video.ensureCodecs,
    setBrowserShareMode,
    fetchRelaySession: transport.fetchRelaySession,
    connectRelaySession: transport.connectRelaySession,
    beginRelayConnect: transport.beginRelayConnect,
    connectRelay: transport.connectRelay,
    connectWormhole: transport.connectWormhole,
    connect: transport.connect,
    reconnect,
    disconnect,
    teardownTransports,
    resetSessionUi,
    scheduleAutoReconnect,
    stopAutoReconnect,
    cancelReconnect,
    showWormholeExpired,
  };
}
