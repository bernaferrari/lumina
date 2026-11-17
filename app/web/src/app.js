import { connectionRequest, showFieldError, clearFieldError } from "./connect-form.js";
import { StreamDecoder, probeDecoderSupport } from "./decoder.js";
import { LatestVideoSlot } from "./latest-slot.js";
import { StreamCanvas } from "./canvas.js";
import {
  parseVideoPacket,
  mouseMove,
  mouseButton,
  mouseScroll,
  pasteText,
  textInput,
  keyEvent,
  encodeControlListDisplays,
  encodeControlAudioFrame,
} from "./protocol.js";
import { hostKeyCode, shouldCaptureKey } from "./keyboard.js";
import {
  defaultHost,
  shouldAutoConnect,
  parseHostInput,
  getRecentHosts,
  rememberHost,
  gatewayUrlForHost,
  isRelayDeviceId,
  rememberRelayDevice,
  getRecentRelayDevices,
  parseGatewayFragment,
  gatewayTokenFor,
} from "./connect.js";
import {
  GATEWAY_TOKEN_KEY,
  GATEWAY_TOKEN_URL_KEY,
  purgeLegacyCredentials,
  readSessionCredential,
  writeSessionCredential,
} from "./credentials.js";
import { connectToRelayDevice, listRelayDevices, relayBaseUrl, setRelayBaseUrl } from "./relay.js";
import {
  consumeSsoFragment,
  fetchSsoConfig,
  getRelayToken,
  getSsoIdentity,
  isSsoAuthenticated,
  startSsoLogin,
} from "./sso.js";
import {
  LuminaWebRtcViewer,
  earliestTurnExpiry as earliestTurnExpiryFromSession,
  fetchIceServers,
} from "./webrtc.js";
import { createReconnectScheduler, canReconnectState } from "./reconnect.js";
import { RemoteAudioPlayer } from "./audio.js";
import { decryptVideoPayload } from "./crypto.js";
import {
  applyGatewayE2eeEvent,
  preparePasswordE2ee,
} from "./gateway-e2ee.js";
import { createSessionAudio } from "./session-audio.js";
import {
  createDefaultSessionUi,
  createDefaultTransportState,
  makeParticipantId,
} from "./session-state.js";
import { createSessionControl } from "./session-control.js";
import { createHeldInput } from "./held-input.js";
import { createTouchInput } from "./touch-input.js";
import { createTextDraft } from "./text-draft.js";
import { createRemoteClipboard } from "./remote-clipboard.js";
import { createSessionCollab } from "./session-collab.js";
import { createSessionFiles, setupDragDrop } from "./session-files.js";
import { createSessionDisplays } from "./session-displays.js";
import {
  parseShareCode,
  parseEndpointShare,
  connectSupportCode,
  createSupportCode,
  generateEndpointShareUrl,
} from "./wormhole.js";
import { renderQrSvg } from "./qr.js";
import { WebHost } from "./host.js";

const $ = (id) => document.getElementById(id);

const remoteAudio = new RemoteAudioPlayer();
const participantId = makeParticipantId();
const participantName = "Web viewer";

const sessionUi = createDefaultSessionUi();
const state = createDefaultTransportState();
let releaseHeldInput = () => {};
let connectionAttempt = 0;

// Audio helpers are initialized after `els` (DOM refs) below; placeholders until then.
let sessionAudio = null;
function updateAudioUi() {
  sessionAudio?.updateAudioUi();
}
function stopMicCapture() {
  sessionAudio?.stopMicCapture();
}
async function startMicCapture() {
  await sessionAudio?.startMicCapture();
}
function resetAudioState() {
  sessionAudio?.resetAudioState();
}
function enableAudioSupport() {
  sessionAudio?.enableAudioSupport();
}
function getAudioEnabled() {
  return sessionAudio?.audioEnabled ?? false;
}
function getAudioSupported() {
  return sessionAudio?.audioSupported ?? false;
}

const els = {
  connectCard: $("connect-card"),
  canvasWrap: $("canvas-wrap"),
  canvas: $("stream-canvas"),
  collabCursors: $("collab-cursors"),
  overlay: $("canvas-overlay"),
  overlayMessage: $("overlay-message"),
  statusLabel: $("status-label"),
  metrics: $("metrics"),
  healthSummary: $("health-summary"),
  healthPanel: $("health-panel"),
  hdRtt: $("hd-rtt"),
  hdFps: $("hd-fps"),
  hdBitrate: $("hd-bitrate"),
  signalBars: $("signal-bars"),
  rttSparkline: $("rtt-sparkline"),
  displaySelect: $("display-select"),
  themeToggle: $("theme-toggle"),
  btnHelp: $("btn-help"),
  helpDialog: $("help-dialog"),
  helpClose: $("help-close"),
  btnDisconnect: $("btn-disconnect"),
  bottomBar: $("bottom-bar"),
  connectForm: $("connect-form"),
  hostInput: $("host-input"),
  recentHosts: $("recent-hosts"),
  relayDevices: $("relay-devices"),
  relayPasswordRow: $("relay-password-row"),
  relayPassword: $("relay-password"),
  pathChip: $("path-chip"),
  wsUrl: $("ws-url"),
  relayUrl: $("relay-url"),
  advanced: $("advanced"),
  smoothScaling: $("smooth-scaling"),
  btnPaste: $("btn-paste"),
  btnKeyboard: $("btn-keyboard"),
  btnAudio: $("btn-audio"),
  btnMic: $("btn-mic"),
  btnDisplay: $("btn-display"),
  btnFiles: $("btn-files"),
  btnCollab: $("btn-collab"),
  btnWatch: $("btn-watch"),
  inputMode: $("input-mode"),
  btnDrag: $("btn-drag"),
  btnFit: $("btn-fit"),
  fileInput: $("file-input"),
  fileStatus: $("file-status"),
  btnSaveDownload: $("btn-save-download"),
  btnCancelDownloads: $("btn-cancel-downloads"),
  displayDialog: $("display-dialog"),
  displayForm: $("display-form"),
  displayList: $("display-list"),
  displayCancel: $("display-cancel"),
  btnInstall: $("btn-install"),
  btnReconnect: $("btn-reconnect"),
  btnReconnectCancel: $("btn-reconnect-cancel"),
  textDialog: $("text-dialog"),
  textForm: $("text-form"),
  textInput: $("text-input"),
  textCancel: $("text-cancel"),
  textFeedback: $("text-feedback"),
  textRebind: $("text-rebind"),
  textTarget: $("text-target"),
  btnRemoteClipboard: $("btn-remote-clipboard"),
  clipboardDialog: $("clipboard-dialog"),
  clipboardPreview: $("clipboard-preview"),
  clipboardStatus: $("clipboard-status"),
  clipboardCopy: $("clipboard-copy"),
  clipboardClose: $("clipboard-close"),
  btnShare: $("btn-share"),
  shareDialog: $("share-dialog"),
  shareQr: $("share-qrcode"),
  shareCodeText: $("share-code"),
  shareUrl: $("share-url"),
  btnShareCopy: $("btn-share-copy"),
  shareStatus: $("share-status"),
  shareDone: $("share-done"),
  btnScreenShare: $("btn-screen-share"),
  hostEnrollment: $("host-enrollment"),
  hostEnrollmentDestination: $("host-enrollment-destination"),
  hostEnrollmentToken: $("host-enrollment-token"),
  btnHostEnroll: $("btn-host-enroll"),
  hostCard: $("host-card"),
  hostDeviceId: $("host-device-id"),
  hostStatus: $("host-status"),
  btnStopShare: $("btn-stop-share"),
  btnCopyDeviceId: $("btn-copy-device-id"),
  hostQuality: $("host-quality"),
  hostConnInfo: $("host-conn-info"),
};

const stream = new StreamCanvas(els.canvas, { smoothScaling: true });
const decoder = new StreamDecoder((frame) => stream.present(frame));
const latestVideoSlot = new LatestVideoSlot();

const sessionControl = createSessionControl({ getState: () => state, presentedFrame: () => stream.presentedFrameUs });
const { sendInput, sendControlFrame } = sessionControl;
const textDraft = createTextDraft({
  captureTransport: sessionControl.captureTransport,
  canSend: () => !state.watchOnly,
  encode: textInput,
});
const remoteClipboard = createRemoteClipboard({
  async write(content) {
    if (content.image_b64 && content.mime_type) {
      const bytes = Uint8Array.from(atob(content.image_b64), char => char.charCodeAt(0));
      const item = new ClipboardItem({ [content.mime_type]: new Blob([bytes], { type: content.mime_type }) });
      await navigator.clipboard.write([item]);
    } else {
      await navigator.clipboard.writeText(content.text);
    }
  },
  changed(content, message) {
    els.btnRemoteClipboard.hidden = !content;
    els.btnRemoteClipboard.textContent = message.startsWith("Copied") ? "Remote clipboard · copied" : "Copy from remote";
    els.clipboardPreview.value = content?.text ?? (content ? "Image from remote clipboard" : "");
    els.clipboardStatus.textContent = message;
  },
});
const sessionCollab = createSessionCollab({
  getEls: () => els,
  getState: () => state,
  getSessionUi: () => sessionUi,
  getStream: () => stream,
  sendControlFrame,
  participantId,
  participantName,
});
const {
  renderCollabCursors,
  reportCollabCursor,
  applyCollabCursorEvent,
  applyCollabParticipantEvent,
} = sessionCollab;

const sessionFiles = createSessionFiles({
  getEls: () => els,
  getSessionUi: () => sessionUi,
  captureTransport: sessionControl.captureTransport,
  setStatus,
});
const {
  handleFileStart,
  handleFileChunk,
  handleFileAck,
  uploadSelectedFile,
} = sessionFiles;

const sessionDisplays = createSessionDisplays({
  getEls: () => els,
  getSessionUi: () => sessionUi,
  sendControlFrame,
  setStatus,
  releaseInput: () => releaseHeldInput(),
});
const {
  updateDisplayButton,
  renderDisplayPicker,
  applyDisplaysEvent,
  selectDisplay,
} = sessionDisplays;

sessionAudio = createSessionAudio({
  remoteAudio,
  encodeControlAudioFrame,
  captureTransport: sessionControl.captureTransport,
  getEls: () => els,
  getState: () => state,
});

let cursorFrameSize = "";
async function ingestVideoPacket(packet, isCurrent = () => true) {
  const attempt = connectionAttempt;
  const current = () => attempt === connectionAttempt && isCurrent();
  latestVideoSlot.publish(packet, async (latest) => {
    if (!current()) return;
    const decoded = await decodePacket(latest, current);
    if (!decoded || !current()) return;
    if (await decoder.decode(decoded) && current()) {
      showOverlay("", false);
      const size = `${decoded.width}x${decoded.height}`;
      if (size !== cursorFrameSize) {
        cursorFrameSize = size;
        renderCollabCursors();
      }
    }
  });
}

let deferredInstallPrompt = null;
let relayConnectAbort = null;
let resetTrackpadPosition = () => {};

async function fetchRelaySession(request) {
  const controller = new AbortController();
  relayConnectAbort?.abort();
  relayConnectAbort = controller;
  const deadline = setTimeout(() => controller.abort(new Error("The relay did not respond. Try again.")), 10_000);
  try {
    return await request(controller.signal);
  } catch (error) {
    if (controller.signal.aborted) throw controller.signal.reason;
    throw error;
  } finally {
    clearTimeout(deadline);
    if (relayConnectAbort === controller) relayConnectAbort = null;
  }
}

function resolveWsUrl() {
  const advancedOpen = els.advanced.open;
  const customWs = els.wsUrl.value.trim();
  if (advancedOpen && customWs) return customWs;
  return gatewayUrlForHost(els.hostInput.value.trim());
}

function setStatus(text, tone = "muted") {
  els.statusLabel.textContent = text;
  const feedback = $("connection-feedback");
  if (feedback && !els.connectCard.hidden) {
    feedback.hidden = tone !== "error";
    feedback.textContent = tone === "error" ? text : "";
  }
  const dataTone =
    tone === "ok" || tone === "success"
      ? "success"
      : tone === "error"
        ? "error"
        : tone === "connecting"
          ? "connecting"
          : "";
  if (dataTone) {
    els.statusLabel.dataset.tone = dataTone;
  } else {
    delete els.statusLabel.dataset.tone;
  }
  els.statusLabel.style.color = "";
}

function showSession(visible) {
  els.connectCard.hidden = visible;
  els.canvasWrap.hidden = !visible;
  els.bottomBar.hidden = !visible;
  els.btnDisconnect.hidden = !visible;
  els.metrics.hidden = !visible;
  $("scaling-control").hidden = !visible;
}

function showOverlay(message, visible = true, { showReconnect = false } = {}) {
  els.overlay.hidden = !visible;
  els.overlayMessage.textContent = message;
  els.btnReconnect.hidden = !showReconnect;
}

function resetSessionUi() {
  remoteClipboard.clear();
  sessionUi.collabCursors.clear();
  sessionFiles.clearFileTransfers();
  sessionDisplays.resetDisplays();
  renderCollabCursors();
}

function setPathChip(label) {
  if (els.pathChip) els.pathChip.textContent = label;
}

function updateRelayPasswordVisibility() {
  const show = els.hostInput.value.trim().startsWith("lumina://host?");
  els.relayPasswordRow.hidden = !show;
  if (!show) clearFieldError(els.relayPassword, $("relay-password-error"));
}

function handleSessionEvent(event) {
  switch (event.type) {
    case "clipboard":
      if (typeof event.text === "string" || (event.image_b64 && event.mime_type)) {
        void remoteClipboard.receive(event);
      }
      break;
    case "audio_pcm":
      if (getAudioEnabled()) {
        if (event.pcm) {
          remoteAudio.playPcmInt16(event.pcm, event.sample_rate ?? 48_000, event.channels ?? 2);
        } else if (event.pcm_b64) {
          remoteAudio.playPcmBase64(event.pcm_b64, event.sample_rate ?? 48_000, event.channels ?? 2);
        }
      }
      break;
    case "displays": {
      const displays = event.displays ?? (Array.isArray(event) ? event : []);
      applyDisplaysEvent(displays);
      if (displays.length > 1) {
        setStatus(`Connected · ${displays.length} displays`, "ok");
      }
      break;
    }
    case "display_selection":
      sessionDisplays.applyDisplaySelection(event);
      break;
    case "collab_cursor":
      applyCollabCursorEvent(event);
      break;
    case "collab_participant":
      applyCollabParticipantEvent(event);
      break;
    case "file_start":
      handleFileStart(event);
      break;
    case "file_chunk":
      handleFileChunk(event);
      break;
    case "file_ack":
      handleFileAck(event);
      break;
    default:
      break;
  }
}

function handleJsonMessage(data, isCurrent = () => true) {
  if (!isCurrent()) return;
  switch (data.type) {
    case "gateway_ready":
      setStatus(`Gateway ready · ${data.host ?? "host"}`);
      applyGatewayE2eeEvent(data, state, {
        getPassword: () => els.relayPassword?.value ?? "",
        setStatus,
        isCurrent,
      }).catch((error) => console.warn("gateway e2ee event failed", error));
      break;
    case "connected":
      try {
        if (!data.video_codec) throw new Error("Missing video codec");
        decoder.setCodec(data.video_codec);
      } catch {
        disconnect();
        setStatus("Update Lumina on the computer to use this video connection.", "error");
        return;
      }
      state.connected = true;
      if (state.transport === "gateway" && state.lastHostLabel) rememberHost(state.lastHostLabel);
      stopAutoReconnect();
      enableAudioSupport();
      applyGatewayE2eeEvent(data, state, {
        getPassword: () => els.relayPassword?.value ?? "",
        setStatus,
        isCurrent,
      }).catch(() => {});
      if (state.e2eeMode !== "gateway-native-fs") {
        setStatus("Connected", "ok");
      }
      showOverlay("Waiting for video…", true);
      els.canvas.focus();
      break;
    case "metrics":
      latestMetrics.fps = data.fps ?? null;
      latestMetrics.bitrateMbps = data.bitrate_mbps ?? null;
      latestMetrics.latencyMs = data.latency_ms ?? null;
      break;
    case "clipboard":
    case "audio_pcm":
    case "display_selection":
      handleSessionEvent(data);
      break;
    case "displays": {
      let displays = [];
      if (Array.isArray(data.displays)) {
        displays = data.displays;
      } else {
        displays = Object.keys(data)
          .filter((key) => /^\d+$/.test(key))
          .sort((a, b) => Number(a) - Number(b))
          .map((key) => data[key]);
      }
      handleSessionEvent({ type: "displays", displays });
      break;
    }
    case "collab_cursor":
    case "collab_participant":
    case "file_start":
    case "file_chunk":
    case "file_ack":
      handleSessionEvent(data);
      break;
    default:
      break;
  }
}

async function prepareE2ee(password) {
  await preparePasswordE2ee(password, state);
}


async function decodePacket(packet, isCurrent = () => true) {
  if (!isCurrent()) return null;
  if (!packet.encrypted) {
    return state.webrtc && state.e2eeReady ? null : packet;
  }
  if (!state.sessionCryptoKey) {
    showOverlay("Encrypted stream — waiting for session keys…", true);
    return null;
  }
  try {
    const plain = await decryptVideoPayload(state.sessionCryptoKey, packet.payload, packet);
    return {
      ...packet,
      encrypted: false,
      payload: plain.buffer.slice(plain.byteOffset, plain.byteOffset + plain.byteLength),
    };
  } catch (error) {
    console.warn("decrypt failed", error);
    if (isCurrent()) showOverlay("Could not decrypt video frame", true);
    return null;
  }
}

async function ensureCodecs(isCurrent = () => true) {
  const codecs = await probeDecoderSupport();
  if (!isCurrent()) return false;
  if (codecs.length === 0) {
    setStatus("This browser cannot display the remote screen. Try an up-to-date browser or the native Lumina app.", "error");
    return false;
  }
  return true;
}

// Shared WebRTC connect path for both the regular relay connect and the
// one-time wormhole (support-code) flow. Both end with a relay session
// ({ sessionId, token, relayEndpoint, iceServers }) that the viewer signs in
// with; the difference is only how that session was obtained.
let shareWatchState = null;

function setBrowserShareMode(enabled) {
  if (enabled && shareWatchState === null) {
    shareWatchState = state.watchOnly;
    state.watchOnly = true;
  } else if (!enabled && shareWatchState !== null) {
    state.watchOnly = shareWatchState;
    shareWatchState = null;
  }
  for (const element of [els.btnPaste, els.btnKeyboard, els.btnRemoteClipboard, els.btnFiles, els.btnWatch, els.inputMode, els.btnDrag]) {
    if (element) element.disabled = enabled;
  }
}

async function connectRelaySession(session, pairing = state.lastEndpointPairing, attempt = connectionAttempt) {
  if (attempt !== connectionAttempt) return;
  const password = pairing?.credential;
  if (!password) throw new Error("Use this computer's pairing link to connect securely.");

  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: session.relayEndpoint,
    sessionId: session.sessionId,
    token: session.token,
    iceServers: session.iceServers,
    password,
    onVideoPacket: (buffer) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      const packet = parseVideoPacket(buffer);
      if (!packet) return;
      ingestVideoPacket(packet, () => viewer === state.webrtc && !viewer.closed && attempt === connectionAttempt);
    },
    onClipboard: (text) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      handleSessionEvent({ type: "clipboard", text });
    },
    onAudioPcm: ({ pcm, sample_rate, channels }) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      handleSessionEvent({ type: "audio_pcm", pcm, sample_rate, channels });
    },
    onDisplays: (displays) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      handleSessionEvent({ type: "displays", displays });
    },
    onDisplaySelection: (event) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      handleSessionEvent(event);
    },
    onCollabCursor: (cursor) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      handleSessionEvent({ type: "collab_cursor", ...cursor });
    },
    onFileEvent: (event) => {
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      handleSessionEvent(event);
    },
    onE2ee: ({ mode, videoKey, videoCodec }) => {
      // Identity guard: a viewer that was already replaced (or torn down) must
      // not touch session state — its handshake result is stale.
      if (viewer !== state.webrtc || viewer.closed || attempt !== connectionAttempt) return;
      state.e2eeMode = mode;
      if (mode === "webrtc-native-fs" && videoKey) {
        const browserScreen = Boolean(pairing.code && !pairing.certificate);
        setBrowserShareMode(browserScreen);
        decoder.setCodec(videoCodec);
        state.sessionCryptoKey = videoKey;
        state.e2eeReady = true;
        state.ecdheActive = true;
        state.connected = true;
        if (state.connectMode === "relay") rememberRelayDevice(pairing.deviceId);
        stopAutoReconnect();
        if (!browserScreen) enableAudioSupport();
        setStatus(browserScreen ? "Connected · View only" : "Connected via relay · native FS E2EE", "ok");
        setPathChip("Relay · FS");
        showOverlay("Waiting for video…", true);
        sendControlFrame(encodeControlListDisplays());
        els.canvas.focus();
      }
    },
    onConnectionState: (connectionState) => {
      // Identity guard: only the viewer that still owns the session reacts.
      // The transport retires itself before reporting its terminal state.
      if (viewer !== state.webrtc || attempt !== connectionAttempt) return;
      if (connectionState === "connected") {
        setStatus("Verifying computer…", "connecting");
      }
      if (connectionState === "recovering") {
        releaseHeldInput();
        state.connected = false;
        setStatus("Restoring network connection…", "connecting");
      }
      if (connectionState === "connected" && state.e2eeReady) {
        state.connected = true;
        setStatus("Connected", "ok");
      }
      if (connectionState === "failed" || connectionState === "disconnected" || connectionState === "closed") {
        state.connected = false;
        resetAudioState();
        sessionFiles.clearFileTransfers();
        setStatus("Relay connection lost", "error");
        scheduleAutoReconnect("Relay connection lost");
      }
    },
  });

  state.webrtc = viewer;
  setStatus("Negotiating WebRTC…", "connecting");
  setPathChip("Relay");
  try {
    await viewer.connect();
    if (attempt !== connectionAttempt || viewer !== state.webrtc) { viewer.disconnect(); return; }
    // Refresh TURN REST credentials before expiry on long sessions. Wormhole
    // codes are one-time (there is no reusable credential), so skip them.
    const expiry = session.turnCredentialExpiry
      ?? earliestTurnExpiryFromSession(session.iceServers);
    if (expiry && state.connectMode !== "wormhole") {
      viewer.scheduleIceRefresh(expiry, async () => {
        const refreshed = await fetchIceServers(session.relayEndpoint, session.token, viewer.signaling.signal);
        return refreshed ?? null;
      });
    }
  } catch (error) {
    console.warn("webrtc connect failed", error);
    if (viewer !== state.webrtc || attempt !== connectionAttempt) return;
    state.connected = false;
    resetAudioState();
    sessionFiles.clearFileTransfers();
    setStatus(error.message || "WebRTC connect failed", "error");
    showOverlay(error.message || "Could not establish WebRTC session", true, {
      showReconnect: true,
    });
    throw error;
  }
}

// Common relay-session preamble: probe codecs, tear down any prior transport,
// reset UI/state, and flip into the session view with a connecting overlay.
function beginRelayConnect({ hostLabel, pathChip, overlay, mode = "relay" }) {
  suppressAutoReconnect = false;
  userInitiatedDisconnect = false;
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

  showSession(true);
  startHealthLoop();
  setupDragDrop(els.canvas, sessionFiles);
  showOverlay(overlay, true);
  setStatus(`Connecting to ${hostLabel}…`);
  setPathChip(pathChip);
}

async function connectRelay(deviceId, password, pairing = state.lastEndpointPairing) {
  if (!isRelayDeviceId(deviceId) || !password) {
    showFieldError(els.relayPassword, $("relay-password-error"), "Enter the password shown on the computer you want to control.");
    els.relayPasswordRow.hidden = false;
    els.relayPassword.focus();
    return;
  }
  if (!pairing || pairing.deviceId !== deviceId || pairing.credential === password ||
      (pairing.expiresAtEpochMs !== undefined && pairing.expiresAtEpochMs <= Date.now())) {
    showFieldError(els.hostInput, $("host-input-error"), "Paste the pairing link from this computer, then connect.");
    return;
  }
  const attempt = ++connectionAttempt;
  if (!(await ensureCodecs(() => attempt === connectionAttempt))) return;

  if (pairing.relayUrl) {
    setRelayBaseUrl(pairing.relayUrl);
    if (els.relayUrl) els.relayUrl.value = pairing.relayUrl;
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
    // FIX: the previous code built the WebRTC viewer from an undefined
    // `session`. Actually obtain one from the relay connect endpoint first,
    // then sign in through the shared path used by both flows below.
    const session = await fetchRelaySession(signal => connectToRelayDevice(deviceId, password, relayBaseUrl(), {
      oidcToken: getRelayToken(), signal,
    }));
    if (attempt !== connectionAttempt) return;
    await connectRelaySession(session, pairing, attempt);
  } catch (error) {
    if (attempt !== connectionAttempt) return;
    console.warn("relay connect failed", error);
    setStatus(error.message || "Relay connect failed", "error");
    showOverlay(error.message || "Could not connect via relay", true, { showReconnect: true });
  }
}

// Zero-install wormhole: a host shares `<relay>#code=XXXXXX`, and opening that
// URL auto-connects via the relay's one-time support-code flow — no device ID
// or long-lived password required. The relay mints a **per-session e2eeSecret**
// so the helper can decrypt video without learning the device password.
async function connectWormhole(code) {
  if (!state.lastEndpointPairing) {
    showFieldError(els.hostInput, $("host-input-error"), "Ask the computer owner for its pairing link, then paste it here.");
    return;
  }
  const attempt = ++connectionAttempt;
  const pairing = state.lastEndpointPairing;
  if (!(await ensureCodecs(() => attempt === connectionAttempt))) return;

  beginRelayConnect({
    hostLabel: `code ${code}`,
    pathChip: "Invitation",
    overlay: "Connecting via wormhole…",
    mode: "wormhole",
  });

  try {
    const session = await fetchRelaySession(signal => connectSupportCode(relayBaseUrl(), code, { signal }));
    if (attempt !== connectionAttempt) return;
    if (session?.deviceId !== pairing.deviceId) throw new Error("This invitation is for another computer. Use its pairing link.");
    await connectRelaySession(session, pairing, attempt);
  } catch (error) {
    if (attempt !== connectionAttempt) return;
    console.warn("wormhole connect failed", error);
    setStatus(error.message || "Wormhole connect failed", "error");
    showOverlay(error.message || "Could not connect with that code", true);
  }
}

// Relay routing codes never substitute for the screen owner's credential.
async function openShareDialog() {
  const sharingHost = webHost;
  const registration = sharingHost?.capturing ? { deviceId: sharingHost.deviceId, token: sharingHost.token } : null;
  if (!registration) {
    setStatus("Start sharing your screen, then create an invitation link.", "error");
    return;
  }
  els.shareDialog.showModal();
  els.shareQr.innerHTML = "";
  els.shareUrl.value = "";
  els.shareCodeText.textContent = "—";
  setShareStatus("Generating support code…");

  try {
    const { code, expiresInSec } = await createSupportCode(relayBaseUrl(), registration.deviceId, registration.token);
    if (webHost !== sharingHost || !sharingHost.capturing) return;
    const invitation = sharingHost.createInvitation(expiresInSec);
    const url = generateEndpointShareUrl(location.origin + location.pathname, code, registration.deviceId, invitation.credential, relayBaseUrl());
    els.shareCodeText.textContent = code;
    els.shareUrl.value = url;
    els.shareQr.innerHTML = renderQrSvg(url);
    setShareStatus("Send this invitation link to your viewer. Screen access expires in a few minutes. Creating another link revokes the previous invitation.");
  } catch (error) {
    console.warn("support code failed", error);
    setShareStatus(error.message || "Could not generate a support code", true);
  }
}

async function copyShareLink() {
  const url = els.shareUrl.value;
  if (!url) return;
  try {
    await navigator.clipboard.writeText(url);
    setShareStatus("Link copied to clipboard");
  } catch (_) {
    els.shareUrl.select();
    setShareStatus("Copy with Ctrl+C");
  }
}

function setShareStatus(text, isError = false) {
  if (!els.shareStatus) return;
  els.shareStatus.textContent = text;
  els.shareStatus.dataset.tone = isError ? "error" : "muted";
}

function teardownTransports() {
  stopHealthLoop();
  setBrowserShareMode(false);
  relayConnectAbort?.abort();
  releaseHeldInput();
  resetTrackpadPosition();
  cursorFrameSize = "";
  state.connected = false;
  resetAudioState();
  if (sessionCollab.collabEnabled) {
    reportCollabCursor(0, 0, false);
  }
  state.socket?.close();
  state.socket = null;
  state.webrtc?.disconnect();
  state.webrtc = null;
  latestVideoSlot.clear();
  decoder.close();
  stream.dispose();
  remoteAudio.stop();
  resetSessionUi();
}

async function connect(wsUrl, hostLabel) {
  if (!wsUrl) {
    setStatus("Enter a computer name or IP", "error");
    return;
  }

  const attempt = ++connectionAttempt;
  suppressAutoReconnect = false;
  userInitiatedDisconnect = false;
  // Only retire the countdown timers; a reconnect cycle in flight keeps its
  // attempt budget (see beginRelayConnect).
  reconnectScheduler.clearTimers();
  teardownTransports();
  resetSessionUi();

  const gatewayCodecs = await probeDecoderSupport();
  if (attempt !== connectionAttempt) return;
  if (gatewayCodecs.length === 0) {
    setStatus("This browser cannot display the remote screen. Try an up-to-date browser or the native Lumina app.", "error");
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

  showSession(true);
  startHealthLoop();
  setupDragDrop(els.canvas, sessionFiles);
  showOverlay("Connecting…", true);
  setStatus(`Connecting to ${hostLabel || wsUrl}…`);
  setPathChip("Direct");

  const socket = new WebSocket(wsUrl);
  socket.binaryType = "arraybuffer";
  state.socket = socket;
  socket.addEventListener("open", () => {
    if (socket !== state.socket || attempt !== connectionAttempt) return;
    localStorage.setItem("lumina.wsUrl", wsUrl);
    els.wsUrl.value = wsUrl;
    // Tab-scoped (sessionStorage) and only for the gateway that issued it.
    const gatewayToken = gatewayTokenFor(
      wsUrl,
      readSessionCredential(GATEWAY_TOKEN_KEY),
      readSessionCredential(GATEWAY_TOKEN_URL_KEY),
    );
    if (gatewayToken) {
      socket.send(JSON.stringify({ type: "authenticate", token: gatewayToken }));
    }
    // Password E2EE (or gateway-native-fs) is established from gateway_ready /
    // connected events — no experimental P-256 hello on the wire.
  });

  socket.addEventListener("message", async (event) => {
    if (socket !== state.socket || attempt !== connectionAttempt) return;
    const current = () => socket === state.socket && attempt === connectionAttempt;
    if (typeof event.data === "string") {
      try {
        handleJsonMessage(JSON.parse(event.data), current);
      } catch (error) {
        console.warn("bad json", error);
      }
      return;
    }

    const packet = parseVideoPacket(event.data);
    if (!packet) return;
    ingestVideoPacket(packet, current);
  });

  socket.addEventListener("close", () => {
    // Stale socket from a superseded connect — the current session owns the UI.
    if (socket !== state.socket || attempt !== connectionAttempt) return;
    // Intentional disconnect: fully ignore the close event (no error status,
    // no overlay) — the user already went back to the connect screen.
    if (userInitiatedDisconnect) return;
    state.connected = false;
    resetAudioState();
    sessionFiles.clearFileTransfers();
    decoder.close();
    if (suppressAutoReconnect) {
      setStatus("Disconnected", "error");
      showOverlay("Disconnected — tap Reconnect or go back", true, { showReconnect: true });
    } else {
      scheduleAutoReconnect("Connection lost");
    }
  });

  socket.addEventListener("error", () => {
    if (socket !== state.socket || attempt !== connectionAttempt) return;
    setStatus("Connection failed — is Lumina running on that computer?", "error");
    // The close handler (which always follows) drives the overlay/reconnect.
  });
}

function showWormholeExpired() {
  setStatus("Invitation expired", "error");
  showOverlay("Invitation expired — ask for a new code", true);
}

function reconnect() {
  if (state.transport === "relay") {
    // Wormhole codes are single-use: the session cannot be re-established,
    // so surface the expired-invitation overlay instead of retrying.
    if (state.connectMode === "wormhole") {
      showWormholeExpired();
      return;
    }
    if (state.lastHostLabel && state.lastRelayPassword) {
      connectRelay(state.lastHostLabel, state.lastRelayPassword);
      return;
    }
  }
  if (!state.lastWsUrl) return;
  connect(state.lastWsUrl, state.lastHostLabel);
}

function disconnect() {
  connectionAttempt += 1;
  suppressAutoReconnect = true;
  // Mark the teardown user-initiated BEFORE closing the transports so the
  // socket close event is fully ignored (no error status, no overlay).
  userInitiatedDisconnect = true;
  stopAutoReconnect();
  teardownTransports();
  state.transport = "gateway";
  state.connectMode = null;
  showSession(false);
  setStatus("Remote desktop");
  setPathChip("Direct");
  renderRecentHosts();
  renderRelayDevices();
  loadRelayDeviceList().catch(() => {});
}

async function loadRelayDeviceList() {
  const owner = webHost;
  if (!owner?.deviceId || !owner.token || owner.relayBaseUrl !== relayBaseUrl()) return;
  const devices = await listRelayDevices(owner.relayBaseUrl, owner);
  if (webHost !== owner || owner.relayBaseUrl !== relayBaseUrl()) return;
  discoveredRelayDevices = devices.filter(device => device.online && device.id !== owner.deviceId);
  renderRelayDevices();
}

function renderRelayDevices() {
  const devices = new Map();
  if (webHost?.relayBaseUrl === relayBaseUrl()) {
    for (const device of discoveredRelayDevices) devices.set(device.id, device.name);
  }
  for (const entry of getRecentRelayDevices()) {
    if (!devices.has(entry.deviceId)) devices.set(entry.deviceId, null);
  }

  els.relayDevices.innerHTML = "";
  els.relayDevices.hidden = !devices.size;
  for (const [id, name] of devices) {
    const item = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.className = "recent-chip";
    button.textContent = name ? `${name} · ${id}` : id;
    button.addEventListener("click", () => {
      setStatus(`Paste the invitation for ${id} to connect.`);
      els.hostInput.focus();
    });
    item.appendChild(button);
    els.relayDevices.appendChild(item);
  }
}

function renderRecentHosts() {
  const recents = getRecentHosts();
  els.recentHosts.innerHTML = "";
  if (!recents.length) {
    els.recentHosts.hidden = true;
    return;
  }

  els.recentHosts.hidden = false;
  for (const host of recents) {
    const item = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.className = "recent-chip";
    button.textContent = host;
    button.addEventListener("click", () => {
      els.hostInput.value = host;
      connect(gatewayUrlForHost(host), host);
    });
    item.appendChild(button);
    els.recentHosts.appendChild(item);
  }
}

function hostMouseButton(eventButton) {
  if (eventButton === 2) return 1;
  if (eventButton === 1) return 2;
  return 0;
}

function bindInput() {
  const held = createHeldInput({ captureTransport: sessionControl.captureTransport, keyEvent, mouseButton });
  let remotePoint = null;
  const moveRemote = (x, y) => {
    remotePoint = { x: Math.max(0, Math.min(stream.frameWidth - 1, x)), y: Math.max(0, Math.min(stream.frameHeight - 1, y)) };
    sendInput(mouseMove(Math.round(remotePoint.x), Math.round(remotePoint.y), stream.frameWidth, stream.frameHeight));
  };
  const touch = createTouchInput({
    moveTo(x, y) { const point = stream.mapEvent(x, y); if (point) moveRemote(point.x, point.y); },
    moveBy(dx, dy) {
      const rect = els.canvas.getBoundingClientRect();
      const scale = Math.min(rect.width / stream.frameWidth, rect.height / stream.frameHeight) * stream.zoom;
      const point = remotePoint || { x: stream.frameWidth / 2, y: stream.frameHeight / 2 };
      moveRemote(point.x + dx / scale, point.y + dy / scale);
    },
    press(button) { held.pressButton("touch", button); },
    release() { held.releaseButton("touch"); },
    scroll(dx, dy) { sendInput(mouseScroll(dx, dy)); },
    zoom(x, y, factor, dx, dy) { stream.zoomAt(x, y, factor, dx, dy); renderCollabCursors(); },
  });
  resetTrackpadPosition = () => { remotePoint = null; };
  releaseHeldInput = () => { touch.cancel(); held.releaseAll(); };
  els.canvas.addEventListener("blur", releaseHeldInput);
  window.addEventListener("blur", releaseHeldInput);
  document.addEventListener("visibilitychange", () => { if (document.hidden) releaseHeldInput(); });
  els.inputMode.addEventListener("change", () => touch.setMode(els.inputMode.value));
  els.btnDrag.addEventListener("click", () => {
    const enabled = els.btnDrag.getAttribute("aria-pressed") !== "true";
    touch.setDrag(enabled);
    els.btnDrag.setAttribute("aria-pressed", String(enabled));
    els.btnDrag.textContent = enabled ? "Drag · on" : "Drag";
  });
  els.btnFit.addEventListener("click", () => { touch.cancel(); stream.resetViewport(); renderCollabCursors(); });
  // A key may be released over a toolbar after leaving the video surface.
  window.addEventListener("keyup", event => held.releaseKey(event.code));

  // Track focus inside the canvas container: while the video canvas is
  // focused, Esc is forwarded to the host (key 27) rather than disconnecting.
  els.canvasWrap.addEventListener("focusin", () => {
    canvasHasFocus = true;
  });
  els.canvasWrap.addEventListener("focusout", (event) => {
    // Focus may just be moving between elements inside the container.
    canvasHasFocus = event.relatedTarget != null && els.canvasWrap.contains(event.relatedTarget);
  });

  const pointer = (event) => {
    stream.resizeToDisplay();
    return stream.mapEvent(event.clientX, event.clientY);
  };

  els.canvas.addEventListener("pointerdown", (event) => {
    if (state.watchOnly || !state.connected) return;
    event.preventDefault();
    els.canvas.focus();
    els.canvas.setPointerCapture(event.pointerId);
    if (event.pointerType === "touch") {
      if (stream.mapEvent(event.clientX, event.clientY)) touch.down(event.pointerId, event.clientX, event.clientY);
      return;
    }
    const mapped = pointer(event);
    if (!mapped) return;
    const button = hostMouseButton(event.button);
    sendInput(mouseMove(mapped.x, mapped.y, stream.frameWidth, stream.frameHeight));
    held.pressButton(event.pointerId, button);
    if (sessionCollab.collabEnabled) reportCollabCursor(event.clientX, event.clientY, true);
  });

  els.canvas.addEventListener("pointermove", (event) => {
    if (state.watchOnly || !state.connected) return;
    if (event.pointerType === "touch") { touch.move(event.pointerId, event.clientX, event.clientY); return; }
    const mapped = pointer(event);
    if (!mapped) return;
    sendInput(mouseMove(mapped.x, mapped.y, stream.frameWidth, stream.frameHeight));
    if (sessionCollab.collabEnabled) reportCollabCursor(event.clientX, event.clientY, true);
  });

  const releasePointer = (event) => {
    if (event.pointerType === "touch") {
      if (event.type === "pointerup") touch.up(event.pointerId);
      else touch.cancel();
      return;
    }
    held.releaseButton(event.pointerId);
    if (sessionCollab.collabEnabled) reportCollabCursor(event.clientX, event.clientY, false);
  };

  els.canvas.addEventListener("pointerup", releasePointer);
  els.canvas.addEventListener("pointercancel", releasePointer);
  els.canvas.addEventListener("lostpointercapture", releasePointer);

  els.canvas.addEventListener(
    "wheel",
    (event) => {
      if (state.watchOnly) return;
      event.preventDefault();
      sendInput(mouseScroll(event.deltaX, event.deltaY));
    },
    { passive: false },
  );

  els.canvas.addEventListener("contextmenu", (event) => event.preventDefault());

  const forwardKey = (event) => {
    if (event.defaultPrevented || state.watchOnly || !state.connected) return;
    if (!shouldCaptureKey(event)) return;
    const code = hostKeyCode(event);
    if (code == null) return;
    event.preventDefault();
    if (event.type === "keydown") held.pressKey(event.code, code);
    else held.releaseKey(event.code);
  };

  els.canvas.addEventListener("keydown", forwardKey);
  els.canvas.addEventListener("keyup", forwardKey);

}

function bindChrome() {
  let submitting = false;
  const fields = [els.hostInput, els.relayPassword, els.wsUrl];
  const clearErrors = () => fields.forEach(input => clearFieldError(input, $(`${input.id}-error`)));
  const request = () => connectionRequest({
    host: els.hostInput.value, password: els.relayPassword.value,
    gateway: els.wsUrl.value, advanced: els.advanced.open,
  });
  fields.forEach(input => input.addEventListener("input", () => {
    if (input.getAttribute("aria-invalid") === "true") {
      const result = request();
      if (result.field !== input.id) clearFieldError(input, $(`${input.id}-error`));
    }
    $("connection-feedback").hidden = true;
  }));
  els.connectForm.addEventListener("submit", async (event) => {
    event.preventDefault();
    if (submitting) return;
    clearErrors();
    try { setRelayBaseUrl(els.relayUrl?.value || ""); }
    catch (error) {
      showFieldError(els.relayUrl, $("relay-url-error"), error.message);
      return;
    }
    const result = request();
    if (result.error) {
      const input = $(result.field);
      if (result.field === "relay-password") els.relayPasswordRow.hidden = false;
      showFieldError(input, $(`${input.id}-error`), result.error);
      input.focus();
      return;
    }
    submitting = true;
    const button = $("btn-connect");
    button.disabled = true;
    button.textContent = "Connecting…";
    try {
      if (result.target.mode === "paired-relay") await connectRelay(result.target.deviceId, result.password, result.target);
      else await connect(result.wsUrl, result.target.host);
    } catch {
      setStatus("Couldn’t connect. Check that sharing is on and the computer is reachable, then try again.", "error");
      if (els.connectCard.hidden) showOverlay("Couldn’t reach this computer. Check sharing and your network, then reconnect.", true, { showReconnect: true });
    } finally {
      submitting = false;
      button.disabled = false;
      button.textContent = "Connect";
    }
  });

  els.hostInput.addEventListener("input", () => {
    updateRelayPasswordVisibility();
    // Live preview only — ignore validation errors while typing; the submit
    // handler is where malformed input is surfaced to the user.
    let parsed;
    try {
      parsed = parseHostInput(els.hostInput.value.trim());
    } catch {
      return;
    }
    if (parsed?.mode === "gateway" && parsed.wsUrl) {
      els.wsUrl.value = parsed.wsUrl;
    }
  });
  els.relayUrl?.addEventListener("change", () => {
    try {
      setRelayBaseUrl(els.relayUrl.value);
      clearFieldError(els.relayUrl, $("relay-url-error"));
      localStorage.setItem("lumina.relayBaseUrl", els.relayUrl.value);
    } catch (error) {
      showFieldError(els.relayUrl, $("relay-url-error"), error.message);
    }
  });

  els.btnDisconnect.addEventListener("click", disconnect);
  els.btnReconnect.addEventListener("click", () => {
    stopAutoReconnect();
    reconnect();
  });
  els.btnReconnectCancel.addEventListener("click", cancelReconnect);

  els.themeToggle?.addEventListener("click", toggleTheme);

  els.btnHelp?.addEventListener("click", openHelp);
  els.helpClose?.addEventListener("click", closeHelp);
  // Native <dialog>: clicking the backdrop (the dialog element itself, not its
  // form) closes the help overlay.
  els.helpDialog?.addEventListener("click", (event) => {
    if (event.target === els.helpDialog) closeHelp();
  });

  els.healthSummary?.addEventListener("click", () => {
    const open = !els.healthPanel.hidden;
    els.healthPanel.hidden = open;
    els.healthSummary.setAttribute("aria-expanded", String(!open));
    if (!open) drawSparkline();
  });

  els.displaySelect?.addEventListener("change", () => {
    const index = Number(els.displaySelect.value);
    if (Number.isFinite(index)) selectDisplay(index);
  });

  els.smoothScaling.addEventListener("change", (event) => {
    stream.setSmoothScaling(event.target.checked);
  });

  els.btnWatch.addEventListener("click", () => {
    releaseHeldInput();
    state.watchOnly = !state.watchOnly;
    els.btnWatch.setAttribute("aria-pressed", String(state.watchOnly));
    els.btnWatch.textContent = state.watchOnly ? "Watch only · on" : "Watch only";
  });

  els.btnAudio.addEventListener("click", async () => {
    if (!getAudioSupported()) return;
    const enabled = await sessionAudio.toggleAudio(
      () => remoteAudio.start(48_000, 2),
      () => remoteAudio.stop(),
    );
    els.btnAudio.setAttribute("aria-pressed", String(enabled));
    els.btnAudio.textContent = enabled ? "Audio · on" : "Audio";
  });

  els.btnMic.addEventListener("click", () => sessionAudio.toggleMicrophone());

  els.btnDisplay.addEventListener("click", () => {
    renderDisplayPicker();
    els.displayDialog.showModal();
  });

  els.displayCancel.addEventListener("click", () => els.displayDialog.close());

  els.btnSaveDownload.hidden = typeof window.showSaveFilePicker !== "function";
  els.btnSaveDownload.addEventListener("click", () => void sessionFiles.prepareDownloadDestination());
  els.btnCancelDownloads.addEventListener("click", () => sessionFiles.cancelDownloads());
  els.btnFiles.addEventListener("click", () => {
    els.fileInput?.click();
  });

  els.fileInput?.addEventListener("change", async () => {
    const file = els.fileInput.files?.[0];
    els.fileInput.value = "";
    if (!file) return;
    await uploadSelectedFile(file);
  });

  els.btnCollab.addEventListener("click", () => {
    const enabled = sessionCollab.toggleCollabEnabled();
    els.btnCollab.setAttribute("aria-pressed", String(enabled));
    els.btnCollab.textContent = enabled ? "Collab · on" : "Collab";
  });

  els.btnPaste.addEventListener("click", async () => {
    if (state.watchOnly) return;
    try {
      const owner = sessionControl.captureTransport();
      const text = await navigator.clipboard.readText();
      if (text && !state.watchOnly) owner.sendInput(pasteText(text));
    } catch (_) {
      setStatus("Clipboard blocked — allow paste permission", "error");
    }
  });

  els.btnKeyboard.addEventListener("click", () => {
    if (state.watchOnly) return;
    textDraft.open(els.textInput.value);
    els.textFeedback.textContent = "";
    els.textRebind.hidden = true;
    els.textTarget.textContent = `Current computer: ${state.lastHostLabel || "not connected"}`;
    els.textDialog.showModal();
    els.textInput.focus();
  });

  els.textCancel.addEventListener("click", () => els.textDialog.close());
  els.textRebind.addEventListener("click", () => {
    textDraft.useCurrentConnection();
    els.textFeedback.textContent = "Draft assigned to this connection. Review your text, then choose Send.";
    els.textRebind.hidden = true;
    els.textTarget.textContent = `Current computer: ${state.lastHostLabel || "not connected"}`;
  });
  els.textForm.addEventListener("submit", (event) => {
    event.preventDefault();
    const value = els.textInput.value;
    const result = textDraft.send(value);
    els.textFeedback.textContent = result.message;
    els.textRebind.hidden = !result.stale;
    els.textTarget.textContent = `Current computer: ${state.lastHostLabel || "not connected"}`;
    if (result.sent) {
      els.textInput.value = "";
      els.textDialog.close();
    }
  });

  els.btnRemoteClipboard.addEventListener("click", () => els.clipboardDialog.showModal());
  els.clipboardCopy.addEventListener("click", () => void remoteClipboard.copy());
  els.clipboardClose.addEventListener("click", () => els.clipboardDialog.close());

  els.btnShare?.addEventListener("click", openShareDialog);
  els.btnShareCopy?.addEventListener("click", copyShareLink);
  els.shareDone?.addEventListener("click", () => els.shareDialog.close());

// === Web Host Mode — share your screen from the browser ===

let webHost = null;
let discoveredRelayDevices = [];

async function startScreenShare(ssoToken = null, enrollmentToken = null) {
  if (els.btnScreenShare.disabled) return;
  if (els.hostEnrollment) els.hostEnrollment.hidden = true;
  els.btnScreenShare.disabled = true;
  if (webHost?.deviceId && !webHost.capturing) {
    const host = webHost;
    try {
      await host.startCapture({ width: 1920, height: 1080, fps: 30, bitrate: 4_000_000 });
      if (webHost === host) showHostCard(host.getDeviceId());
    } catch (error) {
      if (webHost !== host) return;
      els.btnScreenShare.disabled = false;
      setStatus(error.name === "NotAllowedError" ? "Screen sharing was not allowed. Choose a screen to try again." :
        (error.message || "Could not start screen sharing."), "error");
    }
    return;
  }
  if (webHost) return;

  const host = new WebHost({
    relayBaseUrl: relayBaseUrl(),
    onStatus: (msg, isError) => { if (webHost === host) setHostStatus(msg, isError); },
    onState: (st) => { if (webHost === host) updateHostUI(st); },
    onViewer: (connected) => {
      if (webHost !== host) return;
      if (connected) {
        setHostStatus("Viewer connected — streaming your screen");
        showHostQuality(true);
      } else {
        setHostStatus("Viewer disconnected — waiting for new viewer…");
        showHostQuality(false);
      }
    },
  });
  webHost = host;

  try {
    await host.registerDevice({ ssoToken, enrollmentToken });
    if (webHost !== host) return;
    els.btnScreenShare.textContent = "Choose screen";
    els.btnScreenShare.disabled = false;
    if (els.relayDevices) void loadRelayDeviceList().catch(() => {});
    setStatus("Relay ready. Choose the screen you want to share.");
  } catch (error) {
    if (webHost !== host) return;
    console.warn("screen share failed", error);
    stopScreenShare();
    if (error.code === "enrollment_required" && els.hostEnrollment) {
      els.hostEnrollmentDestination.textContent = `Enroll with ${relayBaseUrl()}`;
      els.hostEnrollment.dataset.relay = relayBaseUrl();
      els.hostEnrollment.hidden = false;
    }
    const message = error.name === "NotAllowedError"
      ? "Screen sharing was not allowed. Choose Share screen again and allow the screen you want to share."
      : error.name === "NotSupportedError" || !navigator.mediaDevices?.getDisplayMedia
        ? "This browser cannot share a screen. Use a supported desktop browser or the Lumina host app."
        : `Could not start screen sharing. ${error.message || "Check your connection server and try again."}`;
    setStatus(message, "error");
  }
}

function stopScreenShare() {
  const host = webHost;
  webHost = null;
  host?.stop();
  if (els.relayDevices) {
    discoveredRelayDevices = [];
    renderRelayDevices();
  }
  els.hostCard.hidden = true;
  els.connectCard.hidden = false;
  els.btnScreenShare.disabled = false;
  els.btnScreenShare.textContent = "Share screen (view only)";
  if (els.hostEnrollment) els.hostEnrollment.hidden = true;
  if (els.hostEnrollmentToken) els.hostEnrollmentToken.value = "";
}

function showHostCard(deviceId) {
  els.connectCard.hidden = true;
  els.hostCard.hidden = false;
  els.hostDeviceId.textContent = deviceId || "—";
  els.btnScreenShare.disabled = true;
  showHostQuality(false);
  document.querySelectorAll("[data-quality]").forEach((b) => {
    const active = b.dataset.quality === "balanced";
    b.classList.toggle("active", active);
    b.setAttribute("aria-pressed", String(active));
  });
}

function setHostStatus(msg, isError = false) {
  els.hostStatus.textContent = msg;
  els.hostStatus.dataset.tone = isError ? "error" : "muted";
}
function updateHostConnInfo() {
  if (!els.hostConnInfo || !webHost) return;
  const codec = webHost.codecChoice?.name || "—";
  const mbps = webHost.bitrate ? (webHost.bitrate / 1_000_000).toFixed(1) : "—";
  els.hostConnInfo.textContent = `${codec} · ${mbps} Mbps`;
}

function showHostQuality(visible) {
  if (els.hostQuality) els.hostQuality.hidden = !visible;
  if (els.hostConnInfo) els.hostConnInfo.hidden = !visible;
  if (visible) updateHostConnInfo();
}

function updateHostUI(state) {
  switch (state) {
    case "capturing":
      setHostStatus("Screen captured. Ready to invite a viewer.");
      break;
    case "waiting":
      setHostStatus("Waiting for a viewer to connect…");
      break;
    case "streaming":
      setHostStatus("Streaming!");
      break;
    case "stopped":
      stopScreenShare();
      break;
    default:
      break;
  }
}

els.btnScreenShare?.addEventListener("click", () => startScreenShare(getRelayToken()));
els.btnHostEnroll?.addEventListener("click", () => {
  const token = els.hostEnrollmentToken.value.trim();
  els.hostEnrollmentToken.value = "";
  if (els.hostEnrollment.hidden || els.hostEnrollment.dataset.relay !== relayBaseUrl()) {
    els.hostEnrollment.hidden = true;
    setStatus("The relay changed. Start screen sharing again to enroll with this relay.", "error");
    return;
  }
  if (!token) {
    els.hostEnrollmentToken.focus();
    return;
  }
  void startScreenShare(null, token);
});
els.btnStopShare?.addEventListener("click", stopScreenShare);
els.btnCopyDeviceId?.addEventListener("click", openShareDialog);
document.querySelectorAll("[data-quality]").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll("[data-quality]").forEach((b) => {
      b.classList.remove("active");
      b.setAttribute("aria-pressed", "false");
    });
    btn.classList.add("active");
    btn.setAttribute("aria-pressed", "true");
    webHost?.setQualityPreset(btn.dataset.quality);
    updateHostConnInfo();
  });
});

  window.addEventListener("resize", () => {
    stream.resizeToDisplay();
    renderCollabCursors();
  });

  window.addEventListener("beforeinstallprompt", (event) => {
    event.preventDefault();
    deferredInstallPrompt = event;
    els.btnInstall.hidden = false;
  });

  els.btnInstall.addEventListener("click", async () => {
    if (!deferredInstallPrompt) return;
    deferredInstallPrompt.prompt();
    await deferredInstallPrompt.userChoice;
    deferredInstallPrompt = null;
    els.btnInstall.hidden = true;
  });
}

// ===========================================================================
// Feature: dark/light theme toggle (persisted in localStorage).
// ===========================================================================
const THEME_STORAGE_KEY = "lumina.theme";

function resolveInitialTheme() {
  const stored = localStorage.getItem(THEME_STORAGE_KEY);
  if (stored === "dark" || stored === "light") return stored;
  // No pinned choice → follow the system (light match → light, else dark).
  return window.matchMedia?.("(prefers-color-scheme: light)").matches ? "light" : "dark";
}

function applyTheme(theme) {
  if (theme !== "dark" && theme !== "light") return;
  document.documentElement.dataset.theme = theme;
  if (els.themeToggle) {
    els.themeToggle.textContent = theme === "dark" ? "☀" : "☾";
    els.themeToggle.setAttribute("aria-pressed", String(theme === "dark"));
  }
}

function initTheme() {
  applyTheme(resolveInitialTheme());
}

function toggleTheme() {
  const current = document.documentElement.dataset.theme || resolveInitialTheme();
  const next = current === "dark" ? "light" : "dark";
  applyTheme(next);
  localStorage.setItem(THEME_STORAGE_KEY, next);
}

// ===========================================================================
// Feature: connection health dashboard (RTT / FPS / Bitrate / signal bars +
// a 30-second RTT sparkline). Rendered once a second from the metrics stream.
// ===========================================================================
const latestMetrics = { fps: null, bitrateMbps: null, latencyMs: null };
const RTT_HISTORY_MAX = 30;
let rttHistory = [];
let healthTimer = null;

function rttTone(rtt) {
  if (rtt == null || !Number.isFinite(rtt)) return "";
  if (rtt < 50) return "good";
  if (rtt < 100) return "warn";
  return "bad";
}

function signalLevel(rtt) {
  if (rtt == null || !Number.isFinite(rtt)) return 0;
  if (rtt < 50) return 4;
  if (rtt < 100) return 3;
  if (rtt < 150) return 2;
  if (rtt < 250) return 1;
  return 0;
}

function cssVar(name) {
  return getComputedStyle(document.documentElement).getPropertyValue(name).trim();
}

function renderHealthDashboard() {
  const { fps, bitrateMbps, latencyMs } = latestMetrics;
  if (els.hdRtt) {
    els.hdRtt.textContent = latencyMs != null && Number.isFinite(latencyMs)
      ? `${Math.round(latencyMs)}`
      : "—";
    const tone = rttTone(latencyMs);
    if (tone) els.hdRtt.dataset.tone = tone;
    else delete els.hdRtt.dataset.tone;
  }
  if (els.hdFps) {
    els.hdFps.textContent = fps != null && Number.isFinite(fps) ? `${Math.round(fps)}` : "—";
  }
  if (els.hdBitrate) {
    els.hdBitrate.textContent =
      bitrateMbps != null && Number.isFinite(bitrateMbps) ? `${(+bitrateMbps).toFixed(1)}` : "—";
  }
  if (els.signalBars) {
    els.signalBars.dataset.level = String(signalLevel(latencyMs));
  }
}

function drawSparkline() {
  const canvas = els.rttSparkline;
  if (!canvas) return;
  const ctx = canvas.getContext?.("2d");
  if (!ctx) return;
  const w = canvas.width;
  const h = canvas.height;
  ctx.clearRect(0, 0, w, h);

  const samples = rttHistory.slice();
  while (samples.length < RTT_HISTORY_MAX) samples.unshift(null);
  const known = samples.filter((s) => s != null);
  const maxRtt = Math.max(50, ...known);
  const pad = 5;
  const innerH = h - pad * 2;
  const stepX = w / (RTT_HISTORY_MAX - 1);
  const yFor = (v) => (v == null ? null : h - pad - (Math.min(v, maxRtt) / maxRtt) * innerH);

  // Baseline.
  ctx.strokeStyle = cssVar("--border") || "rgba(127,127,127,0.3)";
  ctx.lineWidth = 1;
  ctx.beginPath();
  ctx.moveTo(0, h - pad);
  ctx.lineTo(w, h - pad);
  ctx.stroke();

  const accent = cssVar("--accent") || "#2f7dff";
  const pts = samples.map((v, i) => ({ x: i * stepX, y: yFor(v) })).filter((p) => p.y != null);
  if (pts.length >= 2) {
    // Area fill under the line.
    ctx.beginPath();
    ctx.moveTo(pts[0].x, h - pad);
    for (const p of pts) ctx.lineTo(p.x, p.y);
    ctx.lineTo(pts[pts.length - 1].x, h - pad);
    ctx.closePath();
    ctx.fillStyle = `${accent}33`;
    ctx.fill();

    // Line.
    ctx.beginPath();
    ctx.moveTo(pts[0].x, pts[0].y);
    for (const p of pts.slice(1)) ctx.lineTo(p.x, p.y);
    ctx.strokeStyle = accent;
    ctx.lineWidth = 1.75;
    ctx.stroke();
  }
}

function stopHealthLoop() {
  clearInterval(healthTimer);
  healthTimer = null;
  rttHistory = [];
  Object.assign(latestMetrics, { fps: null, bitrateMbps: null, latencyMs: null });
}

function startHealthLoop() {
  if (healthTimer != null) return;
  let lastTick = performance.now();
  let lastFrames = stream.framesPresented;
  let lastBytes = null;
  let sampling = false;
  healthTimer = setInterval(async () => {
    const now = performance.now();
    const intervalMs = now - lastTick;
    const viewer = state.webrtc;
    const timer = healthTimer;
    if (sampling) return;
    sampling = true;
    try {
      const path = await viewer?.selectedRouteMetrics();
      if (timer !== healthTimer || state.webrtc !== viewer) return;
      latestMetrics.fps = (stream.framesPresented - lastFrames) * 1000 / intervalMs;
      lastFrames = stream.framesPresented;
      lastTick = now;
      if (path) {
        latestMetrics.latencyMs = path.latencyMs;
        latestMetrics.bitrateMbps = lastBytes == null ? null : Math.max(0, path.bytesReceived - lastBytes) * 8 / (intervalMs * 1000);
        lastBytes = path.bytesReceived;
        setPathChip(path.relayed ? "TURN · FS" : "Peer to peer · FS");
      }
      renderHealthDashboard();
      const rtt = latestMetrics.latencyMs;
      rttHistory.push(rtt != null && Number.isFinite(rtt) ? rtt : null);
      if (rttHistory.length > RTT_HISTORY_MAX) rttHistory.shift();
      if (!els.healthPanel?.hidden) drawSparkline();
    } finally {
      sampling = false;
    }
  }, 1000);
}

// ===========================================================================
// Feature: auto-reconnection with exponential backoff.
// Backoff schedule: 2s, 4s, 8s, 16s, 30s — five tries then stop (manual Retry OK).
// The scheduling rules live in ./reconnect.js (storm-proofed: generation-guarded
// chains, one chain per cycle, budget never reset by a fresh connect()).
// ===========================================================================
let suppressAutoReconnect = false;
let userInitiatedDisconnect = false;
// True while focus sits inside the canvas container — Esc then belongs to the
// remote desktop (forwarded as key 27) instead of disconnecting the session.
let canvasHasFocus = false;

const reconnectScheduler = createReconnectScheduler({
  reconnect: () => reconnect(),
  canReconnect: () => canReconnectState(state),
  isConnected: () => state.connected,
  isSuppressed: () => suppressAutoReconnect,
  showCountdown(reason, remaining, attempt) {
    els.overlayMessage.textContent = `Reconnecting in ${remaining}s… (attempt ${attempt})`;
    els.overlayMessage.dataset.tone = "reconnecting";
    els.overlay.hidden = false;
    els.btnReconnect.hidden = true;
    els.btnReconnectCancel.hidden = false;
    setStatus(reason || "Reconnecting…", "connecting");
  },
  showWaiting() {
    els.overlayMessage.textContent = "Waiting for the computer…";
    setStatus("Reconnecting…", "connecting");
  },
  showUnavailable() {
    setStatus("Reconnect unavailable", "error");
    showOverlay("Disconnected — tap Reconnect or go back", true, { showReconnect: true });
  },
  showExhausted() {
    setStatus("Reconnect exhausted — tap Retry", "error");
    showOverlay("Could not reconnect after several tries", true, { showReconnect: true });
  },
  onStopped() {
    if (els.btnReconnectCancel) els.btnReconnectCancel.hidden = true;
    if (els.overlayMessage) delete els.overlayMessage.dataset.tone;
    // On a successful reconnect, clear the reconnecting overlay.
    if (state.connected && els.overlay && !els.overlay.hidden) {
      showOverlay("", false);
    }
  },
});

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
  suppressAutoReconnect = true;
  stopAutoReconnect();
  setStatus("Reconnect cancelled", "error");
  showOverlay("Reconnect cancelled — tap Reconnect or go back", true, { showReconnect: true });
}

// ===========================================================================
// Feature: keyboard-shortcut overlay + global viewer shortcuts.
// ===========================================================================
function isTypingTarget(target) {
  if (!target) return false;
  const tag = target.tagName;
  return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || !!target.isContentEditable;
}

function anyDialogOpen() {
  return Array.from(document.querySelectorAll("dialog")).some((d) => d.open);
}

function openHelp() {
  if (!els.helpDialog) return;
  if (typeof els.helpDialog.showModal === "function") els.helpDialog.showModal();
  else els.helpDialog.setAttribute("open", "");
}

function closeHelp() {
  if (!els.helpDialog) return;
  if (typeof els.helpDialog.close === "function") els.helpDialog.close();
  else els.helpDialog.removeAttribute("open");
}

function toggleFullscreen() {
  const el = els.canvasWrap || document.documentElement;
  try {
    if (!document.fullscreenElement) el?.requestFullscreen?.();
    else document.exitFullscreen?.();
  } catch (_) {
    /* fullscreen may be blocked — ignore */
  }
}

function screenshotCanvas() {
  const canvas = els.canvas;
  if (!canvas || typeof canvas.toBlob !== "function") return;
  try {
    canvas.toBlob((blob) => {
      if (!blob) return;
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `lumina-${new Date().toISOString().replace(/[:.]/g, "-")}.png`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(url), 2000);
      setStatus("Screenshot saved", "ok");
    }, "image/png");
  } catch (error) {
    setStatus("Could not capture screenshot", "error");
  }
}

function pasteLocalClipboard() {
  if (!state.connected || state.watchOnly) return;
  const owner = sessionControl.captureTransport();
  navigator.clipboard
    ?.readText()
    .then((text) => {
      if (text && !state.watchOnly) owner.sendInput(pasteText(text));
    })
    .catch(() => setStatus("Clipboard blocked — allow paste permission", "error"));
}

function handleGlobalKeydown(event) {
  // Help overlay: Esc closes it (native dialog does too; guard double-fire).
  if (els.helpDialog?.open) {
    if (event.key === "Escape" && !event.defaultPrevented) {
      closeHelp();
      event.preventDefault();
    }
    return;
  }
  // Let any other open dialog handle keys natively (Esc closes it, etc.).
  if (anyDialogOpen()) return;
  // Don't hijack shortcuts while typing in form fields.
  if (isTypingTarget(event.target)) return;

  // Release remote ownership without sending the escape chord to the host.
  if (event.ctrlKey && event.altKey && event.key === "Escape") {
    event.preventDefault();
    releaseHeldInput();
    els.btnDisconnect.focus();
    return;
  }
  // The focused remote desktop owns punctuation, shortcuts and function keys.
  if (canvasHasFocus) return;

  const mod = event.ctrlKey || event.metaKey;

  // Ctrl/Cmd+Shift+S → screenshot.
  if (mod && event.shiftKey && (event.code === "KeyS" || event.key === "S" || event.key === "s")) {
    event.preventDefault();
    screenshotCanvas();
    return;
  }
  // Ctrl/Cmd+V → paste local clipboard to remote.
  if (mod && !event.shiftKey && !event.altKey && (event.code === "KeyV" || event.key === "v" || event.key === "V")) {
    if (state.connected) {
      event.preventDefault();
      pasteLocalClipboard();
    }
    return;
  }
  // F11 → fullscreen (best effort; some browsers reserve it).
  if (event.key === "F11") {
    event.preventDefault();
    toggleFullscreen();
    return;
  }
  // Esc → disconnect — but ONLY when the video canvas is not focused; with the
  // canvas focused the key belongs to the remote desktop and the canvas key
  // handler forwards code 27 to the host.
  if (event.key === "Escape") {
    if (canvasHasFocus) return;
    if (state.connected) {
      event.preventDefault();
      disconnect();
    }
    return;
  }
  // ? (Shift+/) → help.
  if (event.key === "?" || (event.code === "Slash" && event.shiftKey)) {
    event.preventDefault();
    openHelp();
  }
}

function bindShortcuts() {
  window.addEventListener("keydown", handleGlobalKeydown, true);
}

function registerServiceWorker() {
  if (!("serviceWorker" in navigator)) return;
  navigator.serviceWorker.register("/sw.js").catch((error) => {
    console.warn("service worker registration failed", error);
  });
}

async function initSso() {
  // Handle the SSO callback redirect: a relay token in the URL fragment (set by
  // /v1/auth/sso/callback) or a ?sso_error flag.
  const { error } = consumeSsoFragment();
  if (error) setStatus(error, "error");
  updateSsoChip();

  // Reveal the "Sign in with SSO" button when the relay has SSO enabled.
  try {
    const cfg = await fetchSsoConfig();
    const btn = document.getElementById("btn-sso");
    if (btn && cfg.enabled) {
      btn.hidden = false;
      btn.addEventListener("click", () => startSsoLogin());
    }
  } catch {
    /* SSO unavailable — keep the button hidden. */
  }
}

function updateSsoChip() {
  const chip = document.getElementById("sso-user-chip");
  if (!chip) return;
  if (isSsoAuthenticated()) {
    const id = getSsoIdentity();
    const who = (id && (id.email || id.subject)) || "SSO user";
    chip.hidden = false;
    chip.textContent = `Signed in as ${who}`;
  } else {
    chip.hidden = true;
  }
}

function bootstrap() {
  // Bearer tokens are tab-scoped now; drop copies older builds persisted.
  purgeLegacyCredentials();
  const params = new URLSearchParams(location.search);
  // A browser gateway prints `<viewer>/#gateway=<ws url>&gatewayToken=<token>`.
  // The token goes to sessionStorage, bound to that gateway, never the URL.
  const gatewayLink = parseGatewayFragment(location.hash);
  if (gatewayLink?.token) {
    writeSessionCredential(GATEWAY_TOKEN_KEY, gatewayLink.token);
    writeSessionCredential(GATEWAY_TOKEN_URL_KEY, gatewayLink.wsUrl);
  }
  const pairingFragment = new URLSearchParams(location.hash.slice(1)).get("pairing");
  let host = pairingFragment || params.get("device") || defaultHost();
  if (gatewayLink?.wsUrl) {
    try { if (parseHostInput(gatewayLink.wsUrl)) host = gatewayLink.wsUrl; } catch { /* keep default host */ }
  }
  els.hostInput.value = host;
  try {
    els.wsUrl.value = gatewayLink?.wsUrl || localStorage.getItem("lumina.wsUrl") || gatewayUrlForHost(host) || "";
  } catch {
    els.wsUrl.value = gatewayLink?.wsUrl || "";
  }
  if (gatewayLink?.wsUrl) els.advanced.open = true;
  updateRelayPasswordVisibility();

  // Keep the endpoint credential only in memory and strip it before HTTP calls.
  const invitation = parseEndpointShare(location.hash);
  const wormholeCode = parseShareCode(location.hash);
  if (invitation) state.lastEndpointPairing = invitation;
  if (pairingFragment || invitation || wormholeCode || gatewayLink) history.replaceState(null, "", location.pathname + location.search);
  try {
    const relay = invitation?.relayUrl || localStorage.getItem("lumina.relayBaseUrl") || "";
    setRelayBaseUrl(relay);
    if (els.relayUrl) els.relayUrl.value = relay;
  } catch { setRelayBaseUrl(""); }

  renderRecentHosts();
  renderRelayDevices();
  loadRelayDeviceList().catch(() => {});
  initTheme();
  bindInput();
  bindChrome();
  bindShortcuts();
  registerServiceWorker();
  initSso();

  if (wormholeCode) {
    // The code is one-time — strip it from the URL so a refresh doesn't replay
    // a dead code into "invalid or expired".
    connectWormhole(wormholeCode);
    return;
  }

  if (pairingFragment) {
    // The form validates and keeps credentials out of query strings and storage.
    els.connectForm.requestSubmit();
    return;
  }
  if (shouldAutoConnect()) {
    let parsed;
    try {
      parsed = parseHostInput(host);
    } catch (e) {
      setStatus(e.message || "Invalid host", "error");
      return;
    }
    if (!parsed) return;
    if (parsed.mode === "relay") {
      const password = els.relayPassword.value.trim();
      if (password) connectRelay(parsed.deviceId, password);
      return;
    }
    setStatus(`Review the destination ${parsed.host}, then choose Connect.`);
    els.hostInput.focus();
  }
}

bootstrap();
