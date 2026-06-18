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
let audioEnabled = true;
let remoteDisplays = [];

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
  btnWatch: $("btn-watch"),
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

function setPathChip(label) {
  if (els.pathChip) els.pathChip.textContent = label;
}

function updateRelayPasswordVisibility() {
  const show = isRelayDeviceId(els.hostInput.value.trim());
  els.relayPasswordRow.hidden = !show;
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
      if (data.text) {
        navigator.clipboard?.writeText(data.text).catch(() => {});
      }
      break;
    case "audio_pcm":
      if (audioEnabled && data.pcm_b64) {
        remoteAudio.playPcmBase64(data.pcm_b64, data.sample_rate ?? 48_000, data.channels ?? 2);
      }
      break;
    case "displays":
      remoteDisplays = Array.isArray(data) ? data : [];
      if (remoteDisplays.length > 1) {
        setStatus(`Connected · ${remoteDisplays.length} displays`, "ok");
      }
      break;
    case "collab_cursor":
      break;
    case "collab_participant":
      break;
    case "file_start":
    case "file_chunk":
    case "file_ack":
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
        navigator.clipboard?.writeText(text).catch(() => {});
      },
      onConnectionState: (connectionState) => {
        if (connectionState === "connected") {
          state.connected = true;
          setStatus("Connected via relay", "ok");
          els.canvas.focus();
        }
        if (connectionState === "failed" || connectionState === "disconnected") {
          state.connected = false;
          setStatus("Relay connection lost", "error");
          showOverlay("Relay connection lost — tap Reconnect", true, { showReconnect: true });
        }
      },
    });

    state.webrtc = viewer;
    await viewer.connect();
    state.connected = true;
    setStatus("Connected via relay", "ok");
    els.canvas.focus();
  } catch (error) {
    console.warn("relay connect failed", error);
    setStatus(error.message || "Relay connect failed", "error");
    showOverlay(error.message || "Could not connect via relay", true, { showReconnect: true });
  }
}

function teardownTransports() {
  state.socket?.close();
  state.socket = null;
  state.webrtc?.disconnect();
  state.webrtc = null;
  latestVideoSlot.clear();
  decoder.close();
  remoteAudio.stop();
}

async function connect(wsUrl, hostLabel) {
  if (!wsUrl) {
    setStatus("Enter a computer name or IP", "error");
    return;
  }

  teardownTransports();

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
  });

  els.canvas.addEventListener("pointermove", (event) => {
    if (state.watchOnly) return;
    const mapped = pointer(event);
    if (!mapped) return;
    sendInput(mouseMove(mapped.x, mapped.y));
  });

  const releasePointer = (event) => {
    if (state.watchOnly) return;
    const button = activeButtons.get(event.pointerId);
    if (button == null) return;
    activeButtons.delete(event.pointerId);
    sendInput(mouseButton(button, false));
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

  window.addEventListener("resize", () => stream.resizeToDisplay());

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