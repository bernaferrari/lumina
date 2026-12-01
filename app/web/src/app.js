/**
 * Web viewer entrypoint: wires modular state, transport, input, health,
 * shortcut, chrome, and host-panel controllers, then bootstraps the page.
 */

import { StreamDecoder } from "./decoder.js";
import { LatestVideoSlot } from "./latest-slot.js";
import { StreamCanvas } from "./canvas.js";
import { textInput, encodeControlAudioFrame } from "./protocol.js";
import {
  defaultHost,
  shouldAutoConnect,
  parseHostInput,
  gatewayUrlForHost,
  parseGatewayFragment,
} from "./connect.js";
import {
  GATEWAY_TOKEN_KEY,
  GATEWAY_TOKEN_URL_KEY,
  purgeLegacyCredentials,
  writeSessionCredential,
} from "./credentials.js";
import { relayBaseUrl, setRelayBaseUrl } from "./relay.js";
import { createRelayTotpPrompt } from "./relay-totp-prompt.js";
import { RemoteAudioPlayer } from "./audio.js";
import { createSessionAudio } from "./session-audio.js";
import {
  createDefaultSessionUi,
  createDefaultTransportState,
  makeParticipantId,
} from "./session-state.js";
import { createSessionControl } from "./session-control.js";
import { createTextDraft } from "./text-draft.js";
import { createRemoteClipboard } from "./remote-clipboard.js";
import { createSessionCollab } from "./session-collab.js";
import { createSessionFiles } from "./session-files.js";
import { createSessionDisplays } from "./session-displays.js";
import { parseShareCode, parseEndpointShare } from "./wormhole.js";
import { createHostPanel } from "./host-panel.js";
import { queryViewerElements, createViewerView } from "./viewer-dom.js";
import { createHealthMonitor } from "./viewer-health.js";
import { createViewerInput } from "./viewer-input.js";
import { createViewerShortcuts } from "./viewer-shortcuts.js";
import { createViewerSession } from "./viewer-session.js";
import { createViewerChrome } from "./viewer-chrome.js";

const els = queryViewerElements(document);
const view = createViewerView({ els });

const remoteAudio = new RemoteAudioPlayer();
const participantId = makeParticipantId();
const participantName = "Web viewer";

const sessionUi = createDefaultSessionUi();
const state = createDefaultTransportState();

const stream = new StreamCanvas(els.canvas, { smoothScaling: true });
const decoder = new StreamDecoder((/** @type {VideoFrame} */ frame) => stream.present(frame));
/** @type {LatestVideoSlot<import("./viewer-types.js").VideoPacket>} */
const latestVideoSlot = new LatestVideoSlot();

const sessionControl = createSessionControl({
  getState: () => state,
  presentedFrame: () => stream.presentedFrameUs,
});
const { sendControlFrame } = sessionControl;

const textDraft = createTextDraft({
  captureTransport: sessionControl.captureTransport,
  canSend: () => !state.watchOnly,
  encode: textInput,
});

const remoteClipboard = createRemoteClipboard({
  async write(content) {
    if (content.image_b64 && content.mime_type) {
      const bytes = Uint8Array.from(atob(content.image_b64), (char) => char.charCodeAt(0));
      const item = new ClipboardItem({ [content.mime_type]: new Blob([bytes], { type: content.mime_type }) });
      await navigator.clipboard.write([item]);
    } else {
      await navigator.clipboard.writeText(content.text ?? "");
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

const sessionFiles = createSessionFiles({
  canUpload: () => state.connectMode !== "wormhole",
  getEls: () => els,
  getSessionUi: () => sessionUi,
  captureTransport: sessionControl.captureTransport,
  setStatus: view.setStatus,
});

const viewerInput = createViewerInput({
  els,
  state,
  stream,
  sessionControl,
  sessionCollab,
});

const sessionDisplays = createSessionDisplays({
  getEls: () => els,
  getSessionUi: () => sessionUi,
  sendControlFrame,
  setStatus: view.setStatus,
  releaseInput: () => viewerInput.releaseHeldInput(),
});

const sessionAudio = createSessionAudio({
  remoteAudio,
  encodeControlAudioFrame,
  captureTransport: sessionControl.captureTransport,
  getEls: () => els,
  getState: () => state,
});

const relayTotpPrompt = createRelayTotpPrompt({
  dialog: els.relayTotpDialog,
  form: els.relayTotpForm,
  input: els.relayTotpCode,
  message: els.relayTotpMessage,
  cancel: els.relayTotpCancel,
});

const health = createHealthMonitor({
  els,
  stream,
  getWebRtc: () => state.webrtc,
  setPathChip: view.setPathChip,
});

/** @type {ReturnType<typeof createViewerChrome> | null} */
let viewerChrome = null;

const hostPanel = createHostPanel({
  els,
  relayBaseUrl,
  setStatus: view.setStatus,
  qualityButtons: /** @type {NodeListOf<HTMLElement>} */ (document.querySelectorAll("[data-quality]")),
  onDevicesChanged: () => viewerChrome?.renderRelayDevices(),
});

const viewerSession = createViewerSession({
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
  getInput: () => viewerInput,
  refreshSso: () => viewerChrome?.refreshSso(),
  onDisconnected: () => {
    viewerChrome?.renderRecentHosts();
    viewerChrome?.renderRelayDevices();
    hostPanel.refreshDevices().catch(() => {});
  },
});

stream.onPresented = (first) => {
  if (!state.connected) return;
  if (first && state.transport === "gateway") viewerSession.stopAutoReconnect();
  if (!els.overlay.hidden) view.showOverlay("", false);
};

const viewerShortcuts = createViewerShortcuts({
  els,
  state,
  stream,
  sessionControl,
  view,
  hasCanvasFocus: () => viewerInput.hasCanvasFocus(),
  releaseHeldInput: () => viewerInput.releaseHeldInput(),
  disconnect: viewerSession.disconnect,
});

viewerChrome = createViewerChrome({
  els,
  state,
  view,
  stream,
  remoteAudio,
  remoteClipboard,
  textDraft,
  sessionControl,
  sessionAudio,
  sessionCollab,
  sessionFiles,
  sessionDisplays,
  health,
  viewerInput,
  viewerSession,
  hostPanel,
});

function registerServiceWorker() {
  if (!("serviceWorker" in navigator)) return;
  navigator.serviceWorker.register("/sw.js").catch((error) => {
    console.warn("service worker registration failed", error);
  });
}

function bootstrap() {
  // Bearer tokens are tab-scoped now; drop copies older builds persisted.
  purgeLegacyCredentials();
  const params = new URLSearchParams(location.search);
  // A browser gateway prints `<viewer>/#gateway=<ws url>&gatewayToken=<token>`.
  // The token goes to sessionStorage, bound to that gateway, never the URL.
  const fragment = new URLSearchParams(location.hash.replace(/^#\/?/, ""));
  const isShareLink = fragment.has("code") || fragment.has("key");
  const gatewayLink = isShareLink ? null : parseGatewayFragment(location.hash);
  if (gatewayLink?.token && gatewayLink.wsUrl) {
    writeSessionCredential(GATEWAY_TOKEN_KEY, gatewayLink.token);
    writeSessionCredential(GATEWAY_TOKEN_URL_KEY, gatewayLink.wsUrl);
  }
  const pairingFragment = isShareLink ? null : fragment.get("pairing");
  let host = pairingFragment || params.get("device") || defaultHost();
  if (gatewayLink?.token && gatewayLink.wsUrl) {
    try {
      if (parseHostInput(gatewayLink.wsUrl)) host = gatewayLink.wsUrl;
    } catch {
      /* keep default host */
    }
  }
  els.hostInput.value = host;
  try {
    els.wsUrl.placeholder = gatewayUrlForHost(host) || "ws://127.0.0.1:8090";
  } catch {
    els.wsUrl.value = "";
  }
  view.updateConnectionActions();

  // Keep the endpoint credential only in memory and strip it before HTTP calls.
  const invitation = parseEndpointShare(location.hash);
  const wormholeCode = parseShareCode(location.hash);
  if (pairingFragment || isShareLink || gatewayLink) history.replaceState(null, "", location.pathname + location.search);
  try {
    const relay = invitation?.relayUrl || localStorage.getItem("lumina.relayBaseUrl") || "";
    setRelayBaseUrl(relay);
    if (els.relayUrl) els.relayUrl.value = relay;
  } catch {
    setRelayBaseUrl("");
  }

  viewerChrome?.renderRecentHosts();
  viewerChrome?.renderRelayDevices();
  hostPanel.refreshDevices().catch(() => {});
  view.initTheme();
  viewerInput.bind();
  viewerChrome?.bind();
  viewerShortcuts.bind();
  registerServiceWorker();
  viewerChrome?.initSso();

  if (gatewayLink && (!gatewayLink.token || !gatewayLink.wsUrl)) {
    els.hostInput.value = "";
    view.updateConnectionActions();
    view.setStatus("This gateway link is incomplete. Paste the full viewer link printed by the gateway.", "error");
    els.hostInput.focus();
    return;
  }

  if (isShareLink && !wormholeCode) {
    els.hostInput.value = "";
    view.updateConnectionActions();
    view.setStatus("This invitation is incomplete. Ask the person sharing for a new support code or link.", "error");
    els.hostInput.focus();
    return;
  }
  if (wormholeCode) {
    // The code is one-time — strip it from the URL so a refresh doesn't replay
    // a dead code into "invalid or expired".
    if (invitation) viewerSession.connectWormhole(wormholeCode, invitation);
    else {
      els.hostInput.value = wormholeCode;
      view.updateConnectionActions();
      view.setStatus("Choose Connect to use this support code.", "instruction");
    }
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
      const message = e instanceof Error ? e.message : String(e);
      view.setStatus(message || "Invalid host", "error");
      return;
    }
    if (!parsed) return;
    if (parsed.mode === "relay") {
      const password = els.relayPassword.value.trim();
      if (password) viewerSession.connectRelay(parsed.deviceId, password);
      return;
    }
    view.setStatus(`Review the destination ${parsed.host}, then choose Connect.`, "instruction");
    els.hostInput.focus();
  }
}

// Opening another invitation in the same tab can change only the fragment.
// Run the same bootstrap and credential cleanup as a newly opened viewer.
window.addEventListener("hashchange", () => {
  const hash = location.hash;
  const fragment = new URLSearchParams(hash.replace(/^#\/?/, ""));
  if (parseGatewayFragment(hash) || ["pairing", "code", "key"].some(key => fragment.has(key))) {
    location.reload();
  }
});

bootstrap();
