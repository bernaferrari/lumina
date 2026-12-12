/**
 * DOM element bindings, view helpers, dialogs, and theme state for the web viewer.
 */

import { clearFieldError, connectionRequest } from "./connect-form.js";
import { gatewayUrlForHost } from "./connect.js";

import { THEME_STORAGE_KEY, storedTheme } from "./theme.js";
export { THEME_STORAGE_KEY };

/**
 * Query and return typed DOM references for the web viewer shell.
 *
 * @param {Document} [doc]
 */
export function queryViewerElements(doc = document) {
  /** @param {string} id */
  const byId = (id) => doc.getElementById(id);
  return {
    connectCard: /** @type {HTMLElement} */ (byId("connect-card")),
    canvasWrap: /** @type {HTMLElement} */ (byId("canvas-wrap")),
    canvas: /** @type {HTMLCanvasElement} */ (byId("stream-canvas")),
    collabCursors: /** @type {HTMLElement} */ (byId("collab-cursors")),
    overlay: /** @type {HTMLElement} */ (byId("canvas-overlay")),
    overlayMessage: /** @type {HTMLElement} */ (byId("overlay-message")),
    statusLabel: /** @type {HTMLElement} */ (byId("status-label")),
    metrics: /** @type {HTMLElement} */ (byId("metrics")),
    healthSummary: /** @type {HTMLButtonElement | null} */ (byId("health-summary")),
    healthPanel: /** @type {HTMLElement} */ (byId("health-panel")),
    hdRtt: /** @type {HTMLElement | null} */ (byId("hd-rtt")),
    hdFps: /** @type {HTMLElement | null} */ (byId("hd-fps")),
    hdBitrate: /** @type {HTMLElement | null} */ (byId("hd-bitrate")),
    signalBars: /** @type {HTMLElement | null} */ (byId("signal-bars")),
    rttSparkline: /** @type {HTMLCanvasElement | null} */ (byId("rtt-sparkline")),
    displaySelect: /** @type {HTMLSelectElement | null} */ (byId("display-select")),
    themeToggle: /** @type {HTMLButtonElement | null} */ (byId("theme-toggle")),
    btnHelp: /** @type {HTMLButtonElement | null} */ (byId("btn-help")),
    helpDialog: /** @type {HTMLDialogElement | null} */ (byId("help-dialog")),
    helpClose: /** @type {HTMLButtonElement | null} */ (byId("help-close")),
    btnDisconnect: /** @type {HTMLButtonElement} */ (byId("btn-disconnect")),
    bottomBar: /** @type {HTMLElement} */ (byId("bottom-bar")),
    connectButton: /** @type {HTMLButtonElement} */ (byId("btn-connect")),
    invitationMessage: /** @type {HTMLElement} */ (byId("invitation-message")),
    invitationSetup: /** @type {HTMLAnchorElement} */ (byId("invitation-setup")),
    connectForm: /** @type {HTMLFormElement} */ (byId("connect-form")),
    hostInput: /** @type {HTMLInputElement} */ (byId("host-input")),
    recentHosts: /** @type {HTMLUListElement} */ (byId("recent-hosts")),
    relayDevices: /** @type {HTMLUListElement} */ (byId("relay-devices")),
    relayPasswordRow: /** @type {HTMLElement} */ (byId("relay-password-row")),
    relayPassword: /** @type {HTMLInputElement} */ (byId("relay-password")),
    pathChip: /** @type {HTMLElement | null} */ (byId("path-chip")),
    wsUrl: /** @type {HTMLInputElement} */ (byId("ws-url")),
    relayUrl: /** @type {HTMLInputElement | null} */ (byId("relay-url")),
    advanced: /** @type {HTMLDetailsElement} */ (byId("advanced")),
    smoothScaling: /** @type {HTMLInputElement} */ (byId("smooth-scaling")),
    btnPaste: /** @type {HTMLButtonElement} */ (byId("btn-paste")),
    btnKeyboard: /** @type {HTMLButtonElement} */ (byId("btn-keyboard")),
    btnAudio: /** @type {HTMLButtonElement} */ (byId("btn-audio")),
    btnMic: /** @type {HTMLButtonElement} */ (byId("btn-mic")),
    btnDisplay: /** @type {HTMLButtonElement} */ (byId("btn-display")),
    btnFiles: /** @type {HTMLButtonElement} */ (byId("btn-files")),
    btnCollab: /** @type {HTMLButtonElement} */ (byId("btn-collab")),
    btnWatch: /** @type {HTMLButtonElement} */ (byId("btn-watch")),
    inputMode: /** @type {HTMLSelectElement} */ (byId("input-mode")),
    btnDrag: /** @type {HTMLButtonElement} */ (byId("btn-drag")),
    btnFit: /** @type {HTMLButtonElement} */ (byId("btn-fit")),
    fileInput: /** @type {HTMLInputElement | null} */ (byId("file-input")),
    fileStatus: /** @type {HTMLElement} */ (byId("file-status")),
    fileAnnouncement: /** @type {HTMLElement} */ (byId("file-announcement")),
    btnSaveDownload: /** @type {HTMLButtonElement} */ (byId("btn-save-download")),
    btnCancelDownloads: /** @type {HTMLButtonElement} */ (byId("btn-cancel-downloads")),
    displayDialog: /** @type {HTMLDialogElement} */ (byId("display-dialog")),
    displayForm: /** @type {HTMLFormElement} */ (byId("display-form")),
    displayList: /** @type {HTMLUListElement} */ (byId("display-list")),
    displayCancel: /** @type {HTMLButtonElement} */ (byId("display-cancel")),
    btnInstall: /** @type {HTMLButtonElement} */ (byId("btn-install")),
    btnReconnect: /** @type {HTMLButtonElement} */ (byId("btn-reconnect")),
    btnReconnectCancel: /** @type {HTMLButtonElement} */ (byId("btn-reconnect-cancel")),
    textDialog: /** @type {HTMLDialogElement} */ (byId("text-dialog")),
    textForm: /** @type {HTMLFormElement} */ (byId("text-form")),
    textInput: /** @type {HTMLTextAreaElement} */ (byId("text-input")),
    textCancel: /** @type {HTMLButtonElement} */ (byId("text-cancel")),
    textFeedback: /** @type {HTMLElement} */ (byId("text-feedback")),
    textRebind: /** @type {HTMLButtonElement} */ (byId("text-rebind")),
    textTarget: /** @type {HTMLElement} */ (byId("text-target")),
    btnRemoteClipboard: /** @type {HTMLButtonElement} */ (byId("btn-remote-clipboard")),
    clipboardDialog: /** @type {HTMLDialogElement} */ (byId("clipboard-dialog")),
    clipboardPreview: /** @type {HTMLTextAreaElement} */ (byId("clipboard-preview")),
    clipboardStatus: /** @type {HTMLElement} */ (byId("clipboard-status")),
    clipboardCopy: /** @type {HTMLButtonElement} */ (byId("clipboard-copy")),
    clipboardClose: /** @type {HTMLButtonElement} */ (byId("clipboard-close")),
    btnShare: /** @type {HTMLButtonElement} */ (byId("btn-share")),
    shareDialog: /** @type {HTMLDialogElement} */ (byId("share-dialog")),
    shareQr: /** @type {HTMLElement} */ (byId("share-qrcode")),
    shareCodeText: /** @type {HTMLElement} */ (byId("share-code")),
    shareCopyCode: byId("share-copy-code"),
    shareRenew: byId("share-renew"),
    shareExpiry: byId("share-expiry"),
    shareViewerAddress: byId("share-viewer-address"),
    shareRelayHint: byId("share-relay-hint"),
    shareUrl: /** @type {HTMLInputElement} */ (byId("share-url")),
    btnShareCopy: /** @type {HTMLButtonElement} */ (byId("btn-share-copy")),
    shareStatus: /** @type {HTMLElement} */ (byId("share-status")),
    shareDone: /** @type {HTMLButtonElement} */ (byId("share-done")),
    screenShareStatus: byId("screen-share-status"),
    screenShareLabel: byId("screen-share-label"),
    btnScreenShare: /** @type {HTMLButtonElement} */ (byId("btn-screen-share")),
    hostEnrollment: /** @type {HTMLElement} */ (byId("host-enrollment")),
    hostEnrollmentDestination: /** @type {HTMLElement} */ (byId("host-enrollment-destination")),
    hostEnrollmentToken: /** @type {HTMLInputElement} */ (byId("host-enrollment-token")),
    hostCard: /** @type {HTMLElement} */ (byId("host-card")),
    hostDeviceId: /** @type {HTMLElement} */ (byId("host-device-id")),
    hostHeading: byId("host-heading"),
    hostStatus: /** @type {HTMLElement} */ (byId("host-status")),
    btnStopShare: /** @type {HTMLButtonElement} */ (byId("btn-stop-share")),
    btnCopyDeviceId: /** @type {HTMLButtonElement} */ (byId("btn-copy-device-id")),
    hostQuality: /** @type {HTMLElement} */ (byId("host-quality")),
    hostConnInfo: /** @type {HTMLElement} */ (byId("host-conn-info")),
    relayTotpDialog: /** @type {HTMLDialogElement | null} */ (byId("relay-totp-dialog")),
    relayTotpForm: /** @type {HTMLFormElement | null} */ (byId("relay-totp-form")),
    relayTotpCode: /** @type {HTMLInputElement | null} */ (byId("relay-totp-code")),
    relayTotpMessage: /** @type {HTMLElement | null} */ (byId("relay-totp-message")),
    relayTotpCancel: /** @type {HTMLButtonElement | null} */ (byId("relay-totp-cancel")),
  };
}

/** @typedef {ReturnType<typeof queryViewerElements>} ViewerElements */

/**
 * Check whether an event target is an editable form control.
 * @param {EventTarget | null} target
 * @returns {boolean}
 */
export function isTypingTarget(target) {
  if (!target || typeof target !== "object") return false;
  const el = /** @type {HTMLElement} */ (target);
  const tag = el.tagName;
  return tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || !!el.isContentEditable;
}

/**
 * Create view-layer DOM helpers (status, overlay, dialogs, theme) bound to `els`.
 *
 * @param {{ els: ViewerElements, doc?: Document, win?: Window }} deps
 */
export function createViewerView({ els, doc = document, win = window }) {
  /** @param {string} id */
  const byId = (id) => doc.getElementById(id);

  function resolveWsUrl() {
    const advancedOpen = els.advanced.open;
    const customWs = els.wsUrl.value.trim();
    if (advancedOpen && customWs) return customWs;
    return gatewayUrlForHost(els.hostInput.value.trim());
  }

  /**
   * @param {string} text
   * @param {string} [tone="muted"]
   */
  function setStatus(text, tone = "muted") {
    els.statusLabel.textContent = text;
    const feedback = byId("connection-feedback");
    if (feedback && !els.connectCard.hidden) {
      feedback.hidden = !["error", "connecting", "instruction"].includes(tone);
      feedback.dataset.tone = tone;
      feedback.textContent = feedback.hidden ? "" : text;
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

  /** @param {boolean} pending */
  function setGatewayPending(pending) {
    const cancel = byId("btn-cancel-connect");
    if (cancel) cancel.hidden = !pending;
    els.connectForm.setAttribute("aria-busy", String(pending));
    els.connectButton.disabled = pending;
    els.connectButton.textContent = pending ? "Connecting…" : "Connect";
  }

  /** @param {boolean} visible */
  function showSession(visible) {
    setGatewayPending(false);
    byId("app")?.classList.toggle("session-open", visible);
    els.connectCard.hidden = visible;
    els.canvasWrap.hidden = !visible;
    els.bottomBar.hidden = !visible;
    els.btnDisconnect.hidden = !visible;
    els.metrics.hidden = !visible;
    const scalingControl = byId("scaling-control");
    if (scalingControl) scalingControl.hidden = !visible;
  }

  /** @param {boolean} enabled @param {boolean} ready */
  function showWatchLayout(enabled, ready) {
    const app = byId("app");
    const optionsButton = byId("watch-options-toggle");
    if (optionsButton) optionsButton.hidden = !enabled || !ready;
    if (enabled) {
      els.btnDisconnect.textContent = ready ? "Leave" : "Cancel";
      const label = byId("watch-mode-label");
      if (label) label.textContent = ready ? "View only" : "Connecting…";
    }
    if (!app || app.classList.contains("watching-screen") === enabled) return;
    app.classList.toggle("watching-screen", enabled);
    const diagnostics = /** @type {HTMLDetailsElement} */ (byId("watch-diagnostics"));
    const readings = byId("health-readings");
    if (enabled) {
      diagnostics.append(els.metrics);
      if (readings) els.healthSummary?.before(readings);
      const fullscreen = byId("watch-fullscreen");
      if (fullscreen) fullscreen.hidden = !doc.fullscreenEnabled;
    } else {
      els.btnDisconnect.textContent = "Disconnect";
      byId("watch-options")?.hidePopover?.();
      if (doc.fullscreenElement === app) doc.exitFullscreen().catch(() => {});
      diagnostics.open = false;
      if (readings) els.healthSummary?.prepend(readings);
      app.querySelector(".top-actions")?.before(els.metrics);
    }
    if (els.healthPanel) els.healthPanel.hidden = true;
    if (els.healthSummary) els.healthSummary.hidden = enabled;
    els.healthSummary?.setAttribute("aria-expanded", "false");
  }

  /**
   * @param {string} message
   * @param {boolean} [visible=true]
   * @param {{ showReconnect?: boolean, showBack?: boolean }} [opts]
   */
  function showOverlay(message, visible = true, { showReconnect = false, showBack = showReconnect } = {}) {
    els.overlay.hidden = !visible;
    els.overlayMessage.textContent = message;
    els.btnReconnect.hidden = !showReconnect;
    const back = byId("btn-back-to-computers");
    if (back) back.hidden = !showBack;
  }

  /** @param {string} label */
  function setPathChip(label) {
    if (els.pathChip) els.pathChip.textContent = label;
  }

  function updateConnectionActions() {
    const host = els.hostInput.value.trim();
    const result = connectionRequest({ host });
    const action = result.handoff;
    const panel = byId("invitation-action");
    const open = /** @type {HTMLAnchorElement | null} */ (byId("invitation-open"));
    if (panel && open) {
      panel.hidden = !action;
      els.connectButton.hidden = Boolean(action);
      if (action) {
        open.href = action.url;
        open.textContent = action.label;
        els.invitationMessage.textContent = action.message;
        els.invitationSetup.hidden = !action.native;
      } else {
        open.removeAttribute("href");
      }
    }
    const show = result.field === "relay-password";
    els.relayPasswordRow.hidden = !show;
    if (!show) clearFieldError(els.relayPassword, byId("relay-password-error"));
  }

  function anyDialogOpen() {
    const options = byId("watch-options");
    if (options?.showPopover && options.matches(":popover-open")) return true;
    return Array.from(doc.querySelectorAll("dialog")).some((d) => d.open);
  }

  function openHelp() {
    if (!els.helpDialog) return;
    const app = byId("app");
    const viewing = !!app?.classList.contains("session-open");
    const sharing = !viewing && els.hostCard?.hidden === false;
    const watching = !!app?.classList.contains("watching-screen");
    const title = byId("help-title");
    if (title) title.textContent = viewing ? "Viewing controls" : sharing ? "Sharing help" : "Connection help";
    byId("help-connect")?.toggleAttribute("hidden", viewing || sharing);
    byId("help-share")?.toggleAttribute("hidden", !sharing);
    byId("help-view")?.toggleAttribute("hidden", !viewing);
    byId("help-watch")?.toggleAttribute("hidden", !watching);
    const keys = /** @type {HTMLDetailsElement | null} */ (byId("help-keys"));
    if (keys) keys.open = viewing && !!win.matchMedia?.("(pointer: fine)").matches;
    if (typeof els.helpDialog.showModal === "function") els.helpDialog.showModal();
    else els.helpDialog.setAttribute("open", "");
  }

  function closeHelp() {
    if (!els.helpDialog) return;
    if (typeof els.helpDialog.close === "function") els.helpDialog.close();
    else els.helpDialog.removeAttribute("open");
  }

  function toggleFullscreen() {
    const app = byId("app");
    const el = app?.classList.contains("watching-screen") ? app : els.canvasWrap || doc.documentElement;
    try {
      if (!doc.fullscreenElement) el?.requestFullscreen?.().catch(() => {});
      else doc.exitFullscreen?.().catch(() => {});
    } catch {
      /* fullscreen may be blocked — ignore */
    }
  }

  function resolveInitialTheme() {
    const stored = storedTheme();
    if (stored) return stored;
    // No pinned choice -> follow the system (light match -> light, else dark).
    return win.matchMedia?.("(prefers-color-scheme: light)").matches ? "light" : "dark";
  }

  /** @param {string} theme */
  function applyTheme(theme) {
    if (theme !== "dark" && theme !== "light") return;
    doc.documentElement.dataset.theme = theme;
    if (els.themeToggle) {
      els.themeToggle.textContent = theme === "dark" ? "☀" : "☾";
      els.themeToggle.setAttribute("aria-pressed", String(theme === "dark"));
    }
  }

  function initTheme() {
    applyTheme(resolveInitialTheme());
  }

  function toggleTheme() {
    const current = doc.documentElement.dataset.theme || resolveInitialTheme();
    const next = current === "dark" ? "light" : "dark";
    applyTheme(next);
    try { localStorage.setItem(THEME_STORAGE_KEY, next); } catch { /* The current page still switches. */ }
  }

  return {
    resolveWsUrl,
    setStatus,
    showSession,
    showWatchLayout,
    showOverlay,
    setPathChip,
    setGatewayPending,
    updateConnectionActions,
    anyDialogOpen,
    isTypingTarget,
    openHelp,
    closeHelp,
    toggleFullscreen,
    resolveInitialTheme,
    applyTheme,
    initTheme,
    toggleTheme,
  };
}
