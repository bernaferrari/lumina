import { Av1Decoder, probeDecoderSupport } from "./decoder.js";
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
} from "./connect.js";
import { connectToRelayDevice, listRelayDevices, relayBaseUrl } from "./relay.js";
import { LuminaWebRtcViewer } from "./webrtc.js";
import { RemoteAudioPlayer } from "./audio.js";
import {
  decryptVideoPayload,
  importSessionKey,
  probeChaCha20Poly1305,
  sessionKeyFromPassword,
} from "./crypto.js";
import { createSessionAudio } from "./session-audio.js";
import {
  createDefaultSessionUi,
  createDefaultTransportState,
  makeParticipantId,
} from "./session-state.js";
import { createSessionControl } from "./session-control.js";
import { createSessionCollab } from "./session-collab.js";
import { createSessionFiles, setupDragDrop } from "./session-files.js";
import { createSessionDisplays } from "./session-displays.js";
import {
  parseShareCode,
  connectSupportCode,
  createSupportCode,
  generateShareUrl,
  getStoredHostRegistration,
} from "./wormhole.js";
import { renderQrSvg } from "./qr.js";
import { WebHost } from "./host.js";

const $ = (id) => document.getElementById(id);

const remoteAudio = new RemoteAudioPlayer();
const participantId = makeParticipantId();
const participantName = "Web viewer";

const sessionUi = createDefaultSessionUi();
const state = createDefaultTransportState();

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
  metricFps: $("metric-fps"),
  metricBitrate: $("metric-bitrate"),
  metricLatency: $("metric-latency"),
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
  advanced: $("advanced"),
  smoothScaling: $("smooth-scaling"),
  btnPaste: $("btn-paste"),
  btnKeyboard: $("btn-keyboard"),
  btnAudio: $("btn-audio"),
  btnDisplay: $("btn-display"),
  btnFiles: $("btn-files"),
  btnCollab: $("btn-collab"),
  btnWatch: $("btn-watch"),
  fileInput: $("file-input"),
  fileStatus: $("file-status"),
  displayDialog: $("display-dialog"),
  displayForm: $("display-form"),
  displayList: $("display-list"),
  displayCancel: $("display-cancel"),
  btnInstall: $("btn-install"),
  btnReconnect: $("btn-reconnect"),
  textDialog: $("text-dialog"),
  textForm: $("text-form"),
  textInput: $("text-input"),
  textCancel: $("text-cancel"),
  btnShare: $("btn-share"),
  shareDialog: $("share-dialog"),
  shareQr: $("share-qrcode"),
  shareCodeText: $("share-code"),
  shareUrl: $("share-url"),
  btnShareCopy: $("btn-share-copy"),
  shareStatus: $("share-status"),
  shareDone: $("share-done"),
  btnScreenShare: $("btn-screen-share"),
  hostCard: $("host-card"),
  hostDeviceId: $("host-device-id"),
  hostStatus: $("host-status"),
  btnStopShare: $("btn-stop-share"),
  btnCopyDeviceId: $("btn-copy-device-id"),
  hostQuality: $("host-quality"),
  hostConnInfo: $("host-conn-info"),
};

const stream = new StreamCanvas(els.canvas, { smoothScaling: true });
const decoder = new Av1Decoder((frame) => stream.present(frame));
const latestVideoSlot = new LatestVideoSlot();

const sessionControl = createSessionControl({ getState: () => state });
const { sendInput, sendControlFrame } = sessionControl;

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
  getState: () => state,
  getSessionUi: () => sessionUi,
  sendControlFrame,
  setStatus,
});
const {
  updateFileStatus,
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
});
const {
  updateDisplayButton,
  renderDisplayPicker,
  applyDisplaysEvent,
} = sessionDisplays;

// sendControlFrame is available above; bind via thunk for audio module.
sessionAudio = createSessionAudio({
  remoteAudio,
  encodeControlAudioFrame,
  sendControlFrame: (frame) => sendControlFrame(frame),
  getEls: () => els,
  getState: () => state,
});

async function ingestVideoPacket(packet) {
  latestVideoSlot.publish(packet, async (latest) => {
    const decoded = await decodePacket(latest);
    if (!decoded) return;
    if (await decoder.decode(decoded)) {
      showOverlay("", false);
      renderCollabCursors();
    }
  });
}

let deferredInstallPrompt = null;

function resolveWsUrl() {
  const advancedOpen = els.advanced.open;
  const customWs = els.wsUrl.value.trim();
  if (advancedOpen && customWs) return customWs;
  return gatewayUrlForHost(els.hostInput.value.trim());
}

function setStatus(text, tone = "muted") {
  els.statusLabel.textContent = text;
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
}

function showOverlay(message, visible = true, { showReconnect = false } = {}) {
  els.overlay.hidden = !visible;
  els.overlayMessage.textContent = message;
  els.btnReconnect.hidden = !showReconnect;
}

function resetSessionUi() {
  sessionUi.displays = [];
  sessionUi.collabCursors.clear();
  sessionUi.fileTransfers.clear();
  sessionUi.incomingFiles.clear();
  sessionDisplays.selectedDisplayIndex = 0;
  renderCollabCursors();
  renderDisplayPicker();
  updateDisplayButton();
  updateFileStatus("");
}

function setPathChip(label) {
  if (els.pathChip) els.pathChip.textContent = label;
}

function updateRelayPasswordVisibility() {
  const show = isRelayDeviceId(els.hostInput.value.trim());
  els.relayPasswordRow.hidden = !show;
}

function handleSessionEvent(event) {
  switch (event.type) {
    case "clipboard":
      if (event.text) {
        navigator.clipboard?.writeText(event.text).catch(() => {});
      }
      if (event.image_b64 && event.mime_type) {
        const binary = atob(event.image_b64);
        const bytes = new Uint8Array(binary.length);
        for (let i = 0; i < binary.length; i += 1) {
          bytes[i] = binary.charCodeAt(i);
        }
        const blob = new Blob([bytes], { type: event.mime_type });
        const item = new ClipboardItem({ [event.mime_type]: blob });
        navigator.clipboard?.write([item]).catch(() => {});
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

function handleJsonMessage(data) {
  switch (data.type) {
    case "gateway_ready":
      setStatus(`Gateway ready · ${data.host ?? "host"}`);
      if (data.e2ee) {
        // Browser E2EE over the gateway derives the video key from the device
        // password (relay-style, matching rust password_video_key). The native
        // apps perform a full ECDHE handshake; a browser gateway handshake is a
        // tracked follow-up.
        const password = els.relayPassword.value.trim();
        if (password) {
          prepareE2ee(password).catch((error) => {
            console.warn("e2ee init failed", error);
            setStatus("Encrypted stream setup failed", "error");
          });
        } else {
          console.warn("gateway E2EE requires the device password");
        }
      }
      break;
    case "connected":
      state.connected = true;
      enableAudioSupport();
      setStatus("Connected", "ok");
      showOverlay("Waiting for video…", true);
      els.canvas.focus();
      break;
    case "metrics":
      els.metricFps.textContent = `${data.fps ?? "—"} fps`;
      els.metricBitrate.textContent = `${data.bitrate_mbps ?? "—"} Mbps`;
      els.metricLatency.textContent = `${data.latency_ms ?? "—"} ms`;
      break;
    case "clipboard":
    case "audio_pcm":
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
  if (!(await probeChaCha20Poly1305())) {
    throw new Error("Browser lacks ChaCha20-Poly1305 support");
  }
  const sessionKey = await sessionKeyFromPassword(password);
  state.sessionCryptoKey = await importSessionKey(sessionKey);
  state.e2eeReady = true;
}

async function decodePacket(packet) {
  if (!packet.encrypted) {
    return packet;
  }
  if (!state.sessionCryptoKey) {
    showOverlay("Encrypted stream — waiting for session keys…", true);
    return null;
  }
  try {
    const plain = await decryptVideoPayload(state.sessionCryptoKey, packet.payload);
    return {
      ...packet,
      encrypted: false,
      payload: plain.buffer.slice(plain.byteOffset, plain.byteOffset + plain.byteLength),
    };
  } catch (error) {
    console.warn("decrypt failed", error);
    showOverlay("Could not decrypt video frame", true);
    return null;
  }
}

async function ensureCodecs() {
  const codecs = await probeDecoderSupport();
  if (codecs.length === 0) {
    setStatus("This browser lacks WebCodecs video decode (H264/H265/AV1/VP9/VP8)", "error");
    return false;
  }
  return true;
}

// Shared WebRTC connect path for both the regular relay connect and the
// one-time wormhole (support-code) flow. Both end with a relay session
// ({ sessionId, token, relayEndpoint, iceServers }) that the viewer signs in
// with; the difference is only how that session was obtained.
async function connectRelaySession(session) {
  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: session.relayEndpoint,
    sessionId: session.sessionId,
    token: session.token,
    iceServers: session.iceServers,
    onVideoPacket: (buffer) => {
      const packet = parseVideoPacket(buffer);
      if (!packet) return;
      ingestVideoPacket(packet);
    },
    onClipboard: (text) => {
      handleSessionEvent({ type: "clipboard", text });
    },
    onAudioPcm: ({ pcm, sample_rate, channels }) => {
      handleSessionEvent({ type: "audio_pcm", pcm, sample_rate, channels });
    },
    onDisplays: (displays) => {
      handleSessionEvent({ type: "displays", displays });
    },
    onCollabCursor: (cursor) => {
      handleSessionEvent({ type: "collab_cursor", ...cursor });
    },
    onFileEvent: (event) => {
      handleSessionEvent(event);
    },
    onConnectionState: (connectionState) => {
      if (connectionState === "connected") {
        state.connected = true;
        enableAudioSupport();
        setStatus("Connected via relay", "ok");
        sendControlFrame(encodeControlListDisplays());
        els.canvas.focus();
      }
      if (connectionState === "failed" || connectionState === "disconnected") {
        state.connected = false;
        resetAudioState();
        setStatus("Relay connection lost", "error");
        showOverlay("Relay connection lost — tap Reconnect", true, { showReconnect: true });
      }
    },
  });

  state.webrtc = viewer;
  await viewer.connect();
  state.connected = true;
  enableAudioSupport();
  setStatus("Connected via relay", "ok");
  els.canvas.focus();
}

// Common relay-session preamble: probe codecs, tear down any prior transport,
// reset UI/state, and flip into the session view with a connecting overlay.
function beginRelayConnect({ hostLabel, pathChip, overlay }) {
  teardownTransports();
  resetSessionUi();
  state.transport = "relay";
  state.lastHostLabel = hostLabel;
  state.sessionCryptoKey = null;
  state.e2eeReady = false;

  showSession(true);
  setupDragDrop(els.canvas, sessionFiles);
  showOverlay(overlay, true);
  setStatus(`Connecting to ${hostLabel}…`);
  setPathChip(pathChip);
}

async function connectRelay(deviceId, password) {
  if (!isRelayDeviceId(deviceId) || !password) {
    setStatus("Enter a 9-digit device ID and password", "error");
    return;
  }
  if (!(await ensureCodecs())) return;

  rememberRelayDevice(deviceId);
  state.lastRelayPassword = password;
  beginRelayConnect({
    hostLabel: deviceId,
    pathChip: "Relay",
    overlay: "Connecting via relay…",
  });

  try {
    await prepareE2ee(password);
    // FIX: the previous code built the WebRTC viewer from an undefined
    // `session`. Actually obtain one from the relay connect endpoint first,
    // then sign in through the shared path used by both flows below.
    const session = await connectToRelayDevice(deviceId, password);
    await connectRelaySession(session);
  } catch (error) {
    console.warn("relay connect failed", error);
    setStatus(error.message || "Relay connect failed", "error");
    showOverlay(error.message || "Could not connect via relay", true, { showReconnect: true });
  }
}

// Zero-install wormhole: a host shares `<relay>#code=XXXXXX`, and opening that
// URL auto-connects via the relay's one-time support-code flow — no device ID
// or password required. The code authorises the session directly, so unlike the
// regular relay flow there is no password to derive an E2EE key from.
async function connectWormhole(code) {
  if (!(await ensureCodecs())) return;

  beginRelayConnect({
    hostLabel: `code ${code}`,
    pathChip: "Wormhole",
    overlay: "Connecting via wormhole…",
  });

  try {
    const session = await connectSupportCode(relayBaseUrl(), code);
    await connectRelaySession(session);
  } catch (error) {
    console.warn("wormhole connect failed", error);
    setStatus(error.message || "Wormhole connect failed", "error");
    showOverlay(error.message || "Could not connect with that code", true);
  }
}

// Host-side "Share this computer": mint a one-time support code from a stored
// relay registration and present the share URL + QR code for hand-off.
async function openShareDialog() {
  const registration = getStoredHostRegistration();
  if (!registration) {
    setStatus("Register this device with a relay to share a code", "error");
    return;
  }
  els.shareDialog.showModal();
  els.shareQr.innerHTML = "";
  els.shareUrl.value = "";
  els.shareCodeText.textContent = "—";
  setShareStatus("Generating support code…");

  try {
    const { code } = await createSupportCode(relayBaseUrl(), registration.deviceId, registration.token);
    const url = generateShareUrl(relayBaseUrl(), code);
    els.shareCodeText.textContent = code;
    els.shareUrl.value = url;
    els.shareQr.innerHTML = renderQrSvg(url);
    setShareStatus("Share the link or code — it expires in a few minutes.");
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

  teardownTransports();
  resetSessionUi();

  const gatewayCodecs = await probeDecoderSupport();
  if (gatewayCodecs.length === 0) {
    setStatus("This browser lacks WebCodecs video decode (H264/H265/AV1/VP9/VP8)", "error");
    return;
  }

  if (hostLabel) rememberHost(hostLabel);

  state.transport = "gateway";
  state.lastWsUrl = wsUrl;
  state.lastHostLabel = hostLabel || wsUrl;
  state.lastRelayPassword = null;
  state.sessionCryptoKey = null;
  state.e2eeReady = false;

  showSession(true);
  setupDragDrop(els.canvas, sessionFiles);
  showOverlay("Connecting…", true);
  setStatus(`Connecting to ${hostLabel || wsUrl}…`);
  setPathChip("Direct");

  const socket = new WebSocket(wsUrl);
  socket.binaryType = "arraybuffer";
  state.socket = socket;

  socket.addEventListener("open", () => {
    localStorage.setItem("lumina.wsUrl", wsUrl);
    els.wsUrl.value = wsUrl;
  });

  socket.addEventListener("message", async (event) => {
    if (typeof event.data === "string") {
      try {
        handleJsonMessage(JSON.parse(event.data));
      } catch (error) {
        console.warn("bad json", error);
      }
      return;
    }

    const packet = parseVideoPacket(event.data);
    if (!packet) return;
    ingestVideoPacket(packet);
  });

  socket.addEventListener("close", () => {
    state.connected = false;
    resetAudioState();
    decoder.close();
    setStatus("Disconnected", "error");
    showOverlay("Disconnected — tap Reconnect or go back", true, { showReconnect: true });
  });

  socket.addEventListener("error", () => {
    setStatus("Connection failed — is Lumina running on that computer?", "error");
    showOverlay("Could not reach the gateway. Start the host and web gateway.", true, {
      showReconnect: true,
    });
  });
}

function reconnect() {
  if (state.transport === "relay" && state.lastHostLabel && state.lastRelayPassword) {
    connectRelay(state.lastHostLabel, state.lastRelayPassword);
    return;
  }
  if (!state.lastWsUrl) return;
  connect(state.lastWsUrl, state.lastHostLabel);
}

function disconnect() {
  teardownTransports();
  resetAudioState();
  state.connected = false;
  state.transport = "gateway";
  showSession(false);
  setStatus("Remote desktop");
  setPathChip("Direct");
  renderRecentHosts();
  renderRelayDevices();
  loadRelayDeviceList().catch(() => {});
}

async function loadRelayDeviceList() {
  const devices = await listRelayDevices();
  const online = devices.filter((device) => device.online);
  els.relayDevices.innerHTML = "";
  if (!online.length) {
    els.relayDevices.hidden = true;
    return;
  }
  els.relayDevices.hidden = false;
  for (const device of online) {
    const item = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.className = "recent-chip";
    button.textContent = `${device.name} · ${device.id}`;
    button.addEventListener("click", () => {
      els.hostInput.value = device.id;
      updateRelayPasswordVisibility();
      els.relayPassword.focus();
    });
    item.appendChild(button);
    els.relayDevices.appendChild(item);
  }
}

function renderRelayDevices() {
  const recents = getRecentRelayDevices();
  if (els.relayDevices.childElementCount > 0) return;
  els.relayDevices.innerHTML = "";
  if (!recents.length) {
    els.relayDevices.hidden = true;
    return;
  }
  els.relayDevices.hidden = false;
  for (const entry of recents) {
    const item = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.className = "recent-chip";
    button.textContent = entry.deviceId;
    button.addEventListener("click", () => {
      els.hostInput.value = entry.deviceId;
      updateRelayPasswordVisibility();
      els.relayPassword.focus();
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
  const activeButtons = new Map();

  const pointer = (event) => {
    stream.resizeToDisplay();
    return stream.mapEvent(event.clientX, event.clientY);
  };

  els.canvas.addEventListener("pointerdown", (event) => {
    if (state.watchOnly) return;
    event.preventDefault();
    els.canvas.focus();
    els.canvas.setPointerCapture(event.pointerId);
    const mapped = pointer(event);
    if (!mapped) return;
    const button = hostMouseButton(event.button);
    activeButtons.set(event.pointerId, button);
    sendInput(mouseMove(mapped.x, mapped.y));
    sendInput(mouseButton(button, true));
    if (sessionCollab.collabEnabled) reportCollabCursor(event.clientX, event.clientY, true);
  });

  els.canvas.addEventListener("pointermove", (event) => {
    if (state.watchOnly) return;
    const mapped = pointer(event);
    if (!mapped) return;
    sendInput(mouseMove(mapped.x, mapped.y));
    if (sessionCollab.collabEnabled) reportCollabCursor(event.clientX, event.clientY, true);
  });

  const releasePointer = (event) => {
    if (state.watchOnly) return;
    const button = activeButtons.get(event.pointerId);
    if (button == null) return;
    activeButtons.delete(event.pointerId);
    sendInput(mouseButton(button, false));
    if (sessionCollab.collabEnabled) reportCollabCursor(event.clientX, event.clientY, false);
  };

  els.canvas.addEventListener("pointerup", releasePointer);
  els.canvas.addEventListener("pointercancel", releasePointer);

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
    if (state.watchOnly || !state.connected) return;
    if (!shouldCaptureKey(event)) return;
    const code = hostKeyCode(event);
    if (code == null) return;
    event.preventDefault();
    sendInput(keyEvent(code, event.type === "keydown"));
  };

  els.canvas.addEventListener("keydown", forwardKey);
  els.canvas.addEventListener("keyup", forwardKey);

}

function bindChrome() {
  els.connectForm.addEventListener("submit", (event) => {
    event.preventDefault();
    let parsed;
    try {
      parsed = parseHostInput(els.hostInput.value.trim());
    } catch (e) {
      setStatus(e.message || "Invalid host", "error");
      return;
    }
    if (!parsed) return;
    if (parsed.mode === "relay") {
      connectRelay(parsed.deviceId, els.relayPassword.value.trim());
      return;
    }
    const wsUrl = resolveWsUrl() || parsed.wsUrl;
    connect(wsUrl, parsed.host);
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

  els.btnDisconnect.addEventListener("click", disconnect);
  els.btnReconnect.addEventListener("click", reconnect);

  els.smoothScaling.addEventListener("change", (event) => {
    stream.setSmoothScaling(event.target.checked);
  });

  els.btnWatch.addEventListener("click", () => {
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

  els.btnDisplay.addEventListener("click", () => {
    renderDisplayPicker();
    els.displayDialog.showModal();
  });

  els.displayCancel.addEventListener("click", () => els.displayDialog.close());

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
      const text = await navigator.clipboard.readText();
      if (text) sendInput(pasteText(text));
    } catch (_) {
      setStatus("Clipboard blocked — allow paste permission", "error");
    }
  });

  els.btnKeyboard.addEventListener("click", () => {
    if (state.watchOnly) return;
    els.textDialog.showModal();
    els.textInput.focus();
  });

  els.textCancel.addEventListener("click", () => els.textDialog.close());
  els.textForm.addEventListener("submit", (event) => {
    event.preventDefault();
    const value = els.textInput.value;
    if (value) sendInput(textInput(value));
    els.textInput.value = "";
    els.textDialog.close();
  });

  els.btnShare?.addEventListener("click", openShareDialog);
  els.btnShareCopy?.addEventListener("click", copyShareLink);
  els.shareDone?.addEventListener("click", () => els.shareDialog.close());

// === Web Host Mode — share your screen from the browser ===

let webHost = null;

async function startScreenShare() {
  if (webHost) return;

  webHost = new WebHost({
    relayBaseUrl: relayBaseUrl(),
    onStatus: (msg, isError) => setHostStatus(msg, isError),
    onState: (st) => updateHostUI(st),
    onViewer: (connected) => {
      if (connected) {
        setHostStatus("Viewer connected — streaming your screen");
        showHostQuality(true);
      } else {
        setHostStatus("Viewer disconnected — waiting for new viewer…");
        showHostQuality(false);
      }
    },
  });

  try {
    await webHost.registerDevice();
    await webHost.startCapture({ width: 1920, height: 1080, fps: 30, bitrate: 4_000_000 });
    showHostCard(webHost.getDeviceId());
    await webHost.waitForViewer();
  } catch (error) {
    console.warn("screen share failed", error);
    setHostStatus(error.message || "Screen share failed", true);
    stopScreenShare();
  }
}

function stopScreenShare() {
  webHost?.stop();
  webHost = null;
  els.hostCard.hidden = true;
  els.connectCard.hidden = false;
  els.btnScreenShare.disabled = false;
}

function showHostCard(deviceId) {
  els.connectCard.hidden = true;
  els.hostCard.hidden = false;
  els.hostDeviceId.textContent = deviceId || "—";
  els.btnScreenShare.disabled = true;
  showHostQuality(false);
  document.querySelectorAll("[data-quality]").forEach((b) => {
    b.classList.toggle("active", b.dataset.quality === "balanced");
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
      setHostStatus("Screen captured — registering with relay…");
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

els.btnScreenShare?.addEventListener("click", startScreenShare);
els.btnStopShare?.addEventListener("click", stopScreenShare);
els.btnCopyDeviceId?.addEventListener("click", async () => {
  const id = webHost?.getDeviceId();
  if (!id) return;
  try {
    await navigator.clipboard.writeText(id);
    setHostStatus("Device ID copied — share it so someone can connect");
  } catch {
    setHostStatus("Copy failed — select the device ID manually", true);
  }
});
document.querySelectorAll("[data-quality]").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll("[data-quality]").forEach((b) => b.classList.remove("active"));
    btn.classList.add("active");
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

function registerServiceWorker() {
  if (!("serviceWorker" in navigator)) return;
  navigator.serviceWorker.register("/sw.js").catch((error) => {
    console.warn("service worker registration failed", error);
  });
}

function bootstrap() {
  const params = new URLSearchParams(location.search);
  const host = params.get("device") || defaultHost();
  els.hostInput.value = host;
  els.wsUrl.value = localStorage.getItem("lumina.wsUrl") || gatewayUrlForHost(host) || "";
  updateRelayPasswordVisibility();

  // Zero-install wormhole: a `#code=XXXXXX` share link auto-connects. Read it
  // early so it can short-circuit the normal connect screen below.
  const wormholeCode = parseShareCode(location.hash);

  renderRecentHosts();
  renderRelayDevices();
  loadRelayDeviceList().catch(() => {});
  bindInput();
  bindChrome();
  registerServiceWorker();

  if (wormholeCode) {
    // The code is one-time — strip it from the URL so a refresh doesn't replay
    // a dead code into "invalid or expired".
    history.replaceState(null, "", location.pathname + location.search);
    connectWormhole(wormholeCode);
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
    connect(resolveWsUrl() || parsed.wsUrl, parsed.host);
  }
}

bootstrap();
