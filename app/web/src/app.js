import { Av1Decoder } from "./decoder.js";
import { StreamCanvas } from "./canvas.js";
import {
  parseVideoPacket,
  mouseMove,
  mouseButton,
  mouseScroll,
  pasteText,
  textInput,
  keyEvent,
} from "./protocol.js";
import { hostKeyCode, shouldCaptureKey } from "./keyboard.js";
import {
  defaultHost,
  shouldAutoConnect,
  parseHostInput,
  getRecentHosts,
  rememberHost,
  gatewayUrlForHost,
} from "./connect.js";
import {
  certDerFromBase64,
  decryptVideoPayload,
  importSessionKey,
  sessionKeyFromCert,
  supportsChaCha20Poly1305,
} from "./crypto.js";

const $ = (id) => document.getElementById(id);

const state = {
  socket: null,
  watchOnly: false,
  connected: false,
  lastWsUrl: null,
  lastHostLabel: null,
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
  if (!state.socket || state.socket.readyState !== WebSocket.OPEN || state.watchOnly) {
    return;
  }
  state.socket.send(payload);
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

function connect(wsUrl, hostLabel) {
  if (!wsUrl) {
    setStatus("Enter a computer name or IP", "error");
    return;
  }

  if (state.socket) {
    state.socket.close();
  }

  if (!("VideoDecoder" in window)) {
    setStatus("This browser lacks WebCodecs AV1 support", "error");
    return;
  }

  if (hostLabel) rememberHost(hostLabel);

  state.lastWsUrl = wsUrl;
  state.lastHostLabel = hostLabel || wsUrl;
  state.sessionCryptoKey = null;
  state.e2eeReady = false;

  showSession(true);
  showOverlay("Connecting…", true);
  setStatus(`Connecting to ${hostLabel || wsUrl}…`);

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
    const decoded = await decodePacket(packet);
    if (!decoded) return;
    if (decoder.decode(decoded)) {
      showOverlay("", false);
    }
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
  if (!state.lastWsUrl) return;
  connect(state.lastWsUrl, state.lastHostLabel);
}

function disconnect() {
  state.socket?.close();
  state.socket = null;
  decoder.close();
  showSession(false);
  setStatus("Remote desktop");
  renderRecentHosts();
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
    const wsUrl = resolveWsUrl() || parsed.wsUrl;
    connect(wsUrl, parsed.host);
  });

  els.hostInput.addEventListener("input", () => {
    const parsed = parseHostInput(els.hostInput.value.trim());
    if (parsed) els.wsUrl.value = parsed.wsUrl;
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
  const host = defaultHost();
  els.hostInput.value = host;
  els.wsUrl.value = localStorage.getItem("lumina.wsUrl") || gatewayUrlForHost(host) || "";

  renderRecentHosts();
  bindInput();
  bindChrome();
  registerServiceWorker();

  if (shouldAutoConnect()) {
    const parsed = parseHostInput(host);
    if (parsed) connect(resolveWsUrl() || parsed.wsUrl, parsed.host);
  }
}

bootstrap();