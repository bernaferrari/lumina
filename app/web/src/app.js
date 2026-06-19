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
  encodeControlInput,
  encodeControlSelectDisplay,
  encodeControlListDisplays,
  encodeControlFileStart,
  encodeControlFileChunk,
  encodeControlCollabCursor,
  encodeControlAudioFrame,
  FILE_CHUNK_SIZE,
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
import { connectToRelayDevice, listRelayDevices } from "./relay.js";
import { LuminaWebRtcViewer } from "./webrtc.js";
import { RemoteAudioPlayer } from "./audio.js";
import {
  certDerFromBase64,
  decryptVideoPayload,
  importSessionKey,
  sessionKeyFromCert,
  supportsChaCha20Poly1305,
} from "./crypto.js";

const $ = (id) => document.getElementById(id);

const remoteAudio = new RemoteAudioPlayer();
let audioSupported = false;
let audioEnabled = false;
let micStream = null;
let micContext = null;
let micProcessor = null;

function updateAudioUi() {
  if (!els.btnAudio) return;
  const available = audioSupported && state.connected;
  els.btnAudio.hidden = !available;
  els.btnAudio.disabled = !available;
  els.btnAudio.setAttribute("aria-pressed", String(audioEnabled));
  els.btnAudio.textContent = audioEnabled ? "Audio · on" : "Audio";
}

function stopMicCapture() {
  micProcessor?.disconnect();
  micProcessor = null;
  micStream?.getTracks().forEach((track) => track.stop());
  micStream = null;
  if (micContext) {
    micContext.close().catch(() => {});
    micContext = null;
  }
}

async function startMicCapture() {
  stopMicCapture();
  if (!navigator.mediaDevices?.getUserMedia) return;
  try {
    micStream = await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
    micContext = new AudioContext({ sampleRate: 48_000 });
    const source = micContext.createMediaStreamSource(micStream);
    micProcessor = micContext.createScriptProcessor(4096, 1, 1);
    micProcessor.onaudioprocess = (event) => {
      const input = event.inputBuffer.getChannelData(0);
      const pcm = new Int16Array(input.length);
      for (let i = 0; i < input.length; i += 1) {
        const sample = Math.max(-1, Math.min(1, input[i]));
        pcm[i] = sample < 0 ? sample * 32768 : sample * 32767;
      }
      sendControlFrame(
        encodeControlAudioFrame({
          timestamp_us: Math.round(performance.now() * 1000),
          sample_rate: 48_000,
          channels: 1,
          samples: pcm,
        }),
      );
    };
    source.connect(micProcessor);
    micProcessor.connect(micContext.destination);
  } catch (error) {
    console.warn("mic capture failed", error);
  }
}

function resetAudioState() {
  audioEnabled = false;
  audioSupported = false;
  stopMicCapture();
  remoteAudio.stop();
  updateAudioUi();
}

function enableAudioSupport() {
  audioSupported = true;
  updateAudioUi();
}
let collabEnabled = false;
let selectedDisplayIndex = 0;
let nextTransferId = 1;
let participantId = `web-${Math.random().toString(36).slice(2, 10)}`;
let participantName = "Web viewer";

const sessionUi = {
  displays: [],
  collabCursors: new Map(),
  fileTransfers: new Map(),
  incomingFiles: new Map(),
};

const state = {
  socket: null,
  webrtc: null,
  transport: "gateway",
  watchOnly: false,
  connected: false,
  lastWsUrl: null,
  lastHostLabel: null,
  lastRelayPassword: null,
  sessionCryptoKey: null,
  e2eeReady: false,
};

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
};

const stream = new StreamCanvas(els.canvas, { smoothScaling: true });
const decoder = new Av1Decoder((frame) => stream.present(frame));
const latestVideoSlot = new LatestVideoSlot();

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
  els.statusLabel.style.color =
    tone === "ok" ? "var(--success)" : tone === "error" ? "var(--danger)" : "";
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

function sendInput(payload) {
  if (state.watchOnly) return;
  if (state.transport === "relay" && state.webrtc) {
    state.webrtc.sendControl(encodeControlInput(payload));
    return;
  }
  if (state.socket && state.socket.readyState === WebSocket.OPEN) {
    state.socket.send(payload);
  }
}

function sendControlFrame(buffer) {
  if (state.transport === "relay" && state.webrtc) {
    return state.webrtc.sendControl(buffer);
  }
  if (state.socket && state.socket.readyState === WebSocket.OPEN) {
    state.socket.send(buffer);
    return true;
  }
  return false;
}

function resetSessionUi() {
  sessionUi.displays = [];
  sessionUi.collabCursors.clear();
  sessionUi.fileTransfers.clear();
  sessionUi.incomingFiles.clear();
  selectedDisplayIndex = 0;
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

function updateDisplayButton() {
  const count = sessionUi.displays.length;
  els.btnDisplay.hidden = count <= 1;
  if (count > 1) {
    const current = sessionUi.displays.find((display) => display.index === selectedDisplayIndex);
    els.btnDisplay.textContent = current?.name ? `Display · ${current.name}` : "Display";
  }
}

function updateFileStatus(text) {
  if (!els.fileStatus) return;
  els.fileStatus.hidden = !text;
  els.fileStatus.textContent = text;
}

function frameLayout() {
  const rect = els.canvas.getBoundingClientRect();
  const frameWidth = stream.frameWidth || rect.width;
  const frameHeight = stream.frameHeight || rect.height;
  const scale = Math.min(rect.width / frameWidth, rect.height / frameHeight);
  const drawW = frameWidth * scale;
  const drawH = frameHeight * scale;
  return {
    offsetX: (rect.width - drawW) / 2,
    offsetY: (rect.height - drawH) / 2,
    drawW,
    drawH,
  };
}

function renderCollabCursors() {
  if (!els.collabCursors) return;
  els.collabCursors.innerHTML = "";
  const layout = frameLayout();
  for (const cursor of sessionUi.collabCursors.values()) {
    if (!cursor.active) continue;
    const marker = document.createElement("div");
    marker.className = "collab-cursor";
    marker.style.left = `${layout.offsetX + cursor.x * layout.drawW}px`;
    marker.style.top = `${layout.offsetY + cursor.y * layout.drawH}px`;

    const dot = document.createElement("span");
    dot.className = "collab-cursor-dot";
    marker.appendChild(dot);

    if (cursor.name) {
      const label = document.createElement("span");
      label.className = "collab-cursor-label";
      label.textContent = cursor.name;
      marker.appendChild(label);
    }

    els.collabCursors.appendChild(marker);
  }
}

function renderDisplayPicker() {
  if (!els.displayList) return;
  els.displayList.innerHTML = "";
  for (const display of sessionUi.displays) {
    const item = document.createElement("li");
    const button = document.createElement("button");
    button.type = "button";
    button.className = "display-option";
    button.setAttribute("aria-pressed", String(display.index === selectedDisplayIndex));
    button.textContent = display.name || `Display ${display.index + 1}`;
    const meta = document.createElement("span");
    meta.className = "display-option-meta";
    meta.textContent = `${display.width}×${display.height}${display.primary ? " · Primary" : ""}`;
    button.appendChild(meta);
    button.addEventListener("click", () => {
      selectDisplay(display.index);
      els.displayDialog.close();
    });
    item.appendChild(button);
    els.displayList.appendChild(item);
  }
}

function selectDisplay(index) {
  selectedDisplayIndex = index;
  updateDisplayButton();
  renderDisplayPicker();
  if (sendControlFrame(encodeControlSelectDisplay(index))) {
    const current = sessionUi.displays.find((display) => display.index === index);
    setStatus(`Switched to ${current?.name ?? `display ${index + 1}`}`, "ok");
  }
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
      if (audioEnabled) {
        if (event.pcm) {
          remoteAudio.playPcmInt16(event.pcm, event.sample_rate ?? 48_000, event.channels ?? 2);
        } else if (event.pcm_b64) {
          remoteAudio.playPcmBase64(event.pcm_b64, event.sample_rate ?? 48_000, event.channels ?? 2);
        }
      }
      break;
    case "displays": {
      const displays = event.displays ?? (Array.isArray(event) ? event : []);
      sessionUi.displays = displays;
      if (!displays.some((display) => display.index === selectedDisplayIndex) && displays[0]) {
        selectedDisplayIndex = displays[0].index;
      }
      updateDisplayButton();
      renderDisplayPicker();
      if (displays.length > 1) {
        setStatus(`Connected · ${displays.length} displays`, "ok");
      }
      break;
    }
    case "collab_cursor": {
      const id = event.participant_id || "unknown";
      if (!event.active) {
        sessionUi.collabCursors.delete(id);
      } else {
        sessionUi.collabCursors.set(id, {
          participant_id: id,
          name: event.name || "Collaborator",
          x: Number(event.x ?? 0),
          y: Number(event.y ?? 0),
          active: true,
        });
      }
      renderCollabCursors();
      break;
    }
    case "collab_participant":
      if (!event.joined && event.participant_id) {
        sessionUi.collabCursors.delete(event.participant_id);
        renderCollabCursors();
      }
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

function handleFileStart(start) {
  const transferId = start.transfer_id;
  if (!transferId) return;
  if (String(start.direction).toUpperCase() === "DOWNLOAD") {
    sessionUi.incomingFiles.set(transferId, {
      fileName: start.file_name || "download.bin",
      totalBytes: Number(start.total_bytes ?? 0),
      chunks: new Map(),
      received: 0,
    });
    updateFileStatus(`Receiving ${start.file_name ?? "file"}…`);
    return;
  }
  sessionUi.fileTransfers.set(transferId, {
    fileName: start.file_name || "upload.bin",
    totalBytes: Number(start.total_bytes ?? 0),
    sent: 0,
  });
  updateFileStatus(`Sending ${start.file_name ?? "file"}…`);
}

function handleFileChunk(chunk) {
  const transferId = chunk.transfer_id;
  if (!transferId) return;

  if (chunk.data_b64) {
    const binary = atob(chunk.data_b64);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) {
      bytes[i] = binary.charCodeAt(i);
    }
    chunk.data = bytes;
  }

  const incoming = sessionUi.incomingFiles.get(transferId);
  if (incoming && chunk.data) {
    incoming.chunks.set(Number(chunk.offset ?? 0), chunk.data);
    incoming.received = Array.from(incoming.chunks.values()).reduce((sum, part) => sum + part.length, 0);
    const pct = incoming.totalBytes
      ? Math.round((incoming.received / incoming.totalBytes) * 100)
      : 0;
    updateFileStatus(`Receiving ${incoming.fileName} · ${pct}%`);
    if (chunk.eof) {
      finishIncomingDownload(transferId, incoming);
    }
  }
}

function finishIncomingDownload(transferId, incoming) {
  const parts = Array.from(incoming.chunks.entries()).sort((a, b) => a[0] - b[0]);
  const blob = new Blob(parts.map(([, data]) => data));
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = incoming.fileName;
  anchor.click();
  URL.revokeObjectURL(url);
  sessionUi.incomingFiles.delete(transferId);
  updateFileStatus(`Saved ${incoming.fileName}`);
  window.setTimeout(() => updateFileStatus(""), 4000);
}

function handleFileAck(ack) {
  const transfer = sessionUi.fileTransfers.get(ack.transfer_id);
  if (!transfer) return;
  transfer.sent = Number(ack.bytes_received ?? transfer.sent);
  const pct = transfer.totalBytes
    ? Math.round((transfer.sent / transfer.totalBytes) * 100)
    : 0;
  updateFileStatus(`Sending ${transfer.fileName} · ${pct}%`);
  if (transfer.sent >= transfer.totalBytes) {
    sessionUi.fileTransfers.delete(ack.transfer_id);
    updateFileStatus(`Sent ${transfer.fileName}`);
    window.setTimeout(() => updateFileStatus(""), 4000);
  }
}

async function uploadSelectedFile(file) {
  if (!file) return;
  const canTransfer =
    (state.transport === "relay" && state.webrtc) ||
    (state.transport === "gateway" && state.socket?.readyState === WebSocket.OPEN);
  if (!canTransfer) {
    setStatus("Connect to a host before sending files", "error");
    return;
  }

  const transferId = `xfer_${nextTransferId}`;
  nextTransferId += 1;
  const buffer = await file.arrayBuffer();
  const bytes = new Uint8Array(buffer);
  const start = {
    transfer_id: transferId,
    file_name: file.name,
    total_bytes: bytes.length,
    direction: "UPLOAD",
  };

  if (!sendControlFrame(encodeControlFileStart(start))) {
    setStatus("Could not start file transfer", "error");
    return;
  }

  handleFileStart(start);
  let offset = 0;
  while (offset < bytes.length) {
    const end = Math.min(offset + FILE_CHUNK_SIZE, bytes.length);
    const chunk = bytes.slice(offset, end);
    const eof = end >= bytes.length;
    if (!sendControlFrame(encodeControlFileChunk(transferId, offset, chunk, eof))) {
      setStatus("File transfer interrupted", "error");
      return;
    }
    offset = end;
  }
}

function reportCollabCursor(clientX, clientY, active) {
  if (!collabEnabled) return;
  if (state.transport === "relay" && !state.webrtc) return;
  if (state.transport === "gateway" && state.socket?.readyState !== WebSocket.OPEN) return;
  const mapped = stream.mapEventNormalized?.(clientX, clientY);
  if (!mapped) {
    if (!active) {
      sendControlFrame(
        encodeControlCollabCursor({
          participant_id: participantId,
          name: participantName,
          x: 0,
          y: 0,
          active: false,
        }),
      );
    }
    return;
  }
  sendControlFrame(
    encodeControlCollabCursor({
      participant_id: participantId,
      name: participantName,
      x: mapped.x,
      y: mapped.y,
      active,
    }),
  );
}

function handleJsonMessage(data) {
  switch (data.type) {
    case "gateway_ready":
      setStatus(`Gateway ready · ${data.host ?? "host"}`);
      if (data.e2ee && data.host_cert_b64) {
        prepareE2ee(data.host_cert_b64).catch((error) => {
          console.warn("e2ee init failed", error);
          setStatus("Encrypted stream setup failed", "error");
        });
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

async function prepareE2ee(certB64) {
  if (!supportsChaCha20Poly1305()) {
    throw new Error("Browser lacks ChaCha20-Poly1305 support");
  }
  const certDer = certDerFromBase64(certB64);
  const sessionKey = await sessionKeyFromCert(certDer);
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

async function connectRelay(deviceId, password) {
  if (!isRelayDeviceId(deviceId) || !password) {
    setStatus("Enter a 9-digit device ID and password", "error");
    return;
  }
  const codecs = await probeDecoderSupport();
  if (codecs.length === 0) {
    setStatus("This browser lacks WebCodecs (AV1/VP9/VP8)", "error");
    return;
  }

  teardownTransports();
  resetSessionUi();
  rememberRelayDevice(deviceId);
  state.transport = "relay";
  state.lastHostLabel = deviceId;
  state.lastRelayPassword = password;
  state.sessionCryptoKey = null;
  state.e2eeReady = false;

  showSession(true);
  showOverlay("Connecting via relay…", true);
  setStatus(`Connecting to ${deviceId}…`);
  setPathChip("Relay");

  try {
    const session = await connectToRelayDevice(deviceId, password);
    if (session.hostCertB64) {
      await prepareE2ee(session.hostCertB64);
    }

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
  } catch (error) {
    console.warn("relay connect failed", error);
    setStatus(error.message || "Relay connect failed", "error");
    showOverlay(error.message || "Could not connect via relay", true, { showReconnect: true });
  }
}

function teardownTransports() {
  if (collabEnabled) {
    reportCollabCursor(0, 0, false);
  }
  state.socket?.close();
  state.socket = null;
  state.webrtc?.disconnect();
  state.webrtc = null;
  latestVideoSlot.clear();
  decoder.close();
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
    setStatus("This browser lacks WebCodecs (AV1/VP9/VP8)", "error");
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
    if (collabEnabled) reportCollabCursor(event.clientX, event.clientY, true);
  });

  els.canvas.addEventListener("pointermove", (event) => {
    if (state.watchOnly) return;
    const mapped = pointer(event);
    if (!mapped) return;
    sendInput(mouseMove(mapped.x, mapped.y));
    if (collabEnabled) reportCollabCursor(event.clientX, event.clientY, true);
  });

  const releasePointer = (event) => {
    if (state.watchOnly) return;
    const button = activeButtons.get(event.pointerId);
    if (button == null) return;
    activeButtons.delete(event.pointerId);
    sendInput(mouseButton(button, false));
    if (collabEnabled) reportCollabCursor(event.clientX, event.clientY, false);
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

  els.canvas.addEventListener("dragover", (event) => {
    if (!state.connected || state.watchOnly) return;
    event.preventDefault();
  });

  els.canvas.addEventListener("drop", async (event) => {
    if (!state.connected || state.watchOnly) return;
    event.preventDefault();
    const file = event.dataTransfer?.files?.[0];
    if (file) await uploadSelectedFile(file);
  });
}

function bindChrome() {
  els.connectForm.addEventListener("submit", (event) => {
    event.preventDefault();
    const parsed = parseHostInput(els.hostInput.value.trim());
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
    const parsed = parseHostInput(els.hostInput.value.trim());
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

  els.btnAudio.addEventListener("click", () => {
    if (!audioSupported) return;
    audioEnabled = !audioEnabled;
    els.btnAudio.setAttribute("aria-pressed", String(audioEnabled));
    els.btnAudio.textContent = audioEnabled ? "Audio · on" : "Audio";
    if (audioEnabled) {
      remoteAudio.start();
      startMicCapture();
    } else {
      stopMicCapture();
      remoteAudio.stop();
    }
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
    collabEnabled = !collabEnabled;
    els.btnCollab.setAttribute("aria-pressed", String(collabEnabled));
    els.btnCollab.textContent = collabEnabled ? "Collab · on" : "Collab";
    if (!collabEnabled) reportCollabCursor(0, 0, false);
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
  if (params.get("password")) {
    els.relayPassword.value = params.get("password");
  }
  updateRelayPasswordVisibility();

  renderRecentHosts();
  renderRelayDevices();
  loadRelayDeviceList().catch(() => {});
  bindInput();
  bindChrome();
  registerServiceWorker();

  if (shouldAutoConnect()) {
    const parsed = parseHostInput(host);
    if (!parsed) return;
    if (parsed.mode === "relay") {
      const password = params.get("password") || els.relayPassword.value.trim();
      if (password) connectRelay(parsed.deviceId, password);
      return;
    }
    connect(resolveWsUrl() || parsed.wsUrl, parsed.host);
  }
}

bootstrap();