/**
 * Viewer chrome bindings: connection form, recent hosts & relay devices lists,
 * bottom toolbar controls, dialogs, SSO status chip, and PWA install prompt.
 */

import { connectionRequest, showFieldError, clearFieldError } from "./connect-form.js";
import { GATEWAY_TOKEN_KEY, GATEWAY_TOKEN_URL_KEY, writeSessionCredential } from "./credentials.js";
import { pasteText } from "./protocol.js";
import { getRecentHosts, getRecentRelayDevices } from "./connect.js";
import { relayBaseUrl, setRelayBaseUrl } from "./relay.js";
import { consumeSsoFragment, fetchSsoConfig, getSsoIdentity, isSsoAuthenticated, startSsoLogin } from "./sso.js";

/**
 * Create the viewer chrome controller encapsulating form submission, toolbar
 * actions, recent lists, SSO state, and PWA install prompt ownership.
 *
 * @param {any} deps
 */
export function createViewerChrome({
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
  doc = document,
  win = window,
}) {
  /** @type {any} */
  let deferredInstallPrompt = null;

  /** @param {string} id */
  const byId = (id) => doc.getElementById(id);

  function updateSsoChip() {
    const chip = byId("sso-user-chip");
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

  async function refreshSso() {
    updateSsoChip();
    const button = /** @type {HTMLButtonElement | null} */ (byId("btn-sso"));
    if (!button) return;
    button.hidden = true;
    button.onclick = null;
    const origin = relayBaseUrl();
    const config = await fetchSsoConfig(origin);
    if (relayBaseUrl() !== origin || !config.enabled) return;
    button.onclick = () => startSsoLogin(origin);
    button.hidden = false;
  }

  function initSso() {
    // Handle the SSO callback redirect: a relay token in the URL fragment (set by
    // /v1/auth/sso/callback) or a ?sso_error flag.
    const { error } = consumeSsoFragment();
    if (error) view.setStatus(error, "error");
    void refreshSso();
  }

  function renderRelayDevices() {
    /** @type {Map<string, string | null>} */
    const devices = new Map();
    for (const device of hostPanel.discoveredDevices()) devices.set(device.id, device.name);
    for (const entry of getRecentRelayDevices()) {
      if (!devices.has(entry.deviceId)) devices.set(entry.deviceId, null);
    }

    els.relayDevices.innerHTML = "";
    els.relayDevices.hidden = !devices.size;
    updateKnownComputers();
    for (const [id, name] of devices) {
      const item = doc.createElement("li");
      const button = doc.createElement("button");
      button.type = "button";
      button.className = "recent-chip";
      button.textContent = name ? `${name} · ${id}` : id;
      button.addEventListener("click", () => {
        view.setStatus(`Paste the invitation for ${id} to connect.`, "instruction");
        els.hostInput.focus();
      });
      item.appendChild(button);
      els.relayDevices.appendChild(item);
    }
  }

  function renderRecentHosts() {
    const recents = getRecentHosts();
    els.recentHosts.innerHTML = "";
    els.recentHosts.hidden = !recents.length;
    updateKnownComputers();
    for (const host of recents) {
      const item = doc.createElement("li");
      const button = doc.createElement("button");
      button.type = "button";
      button.className = "recent-chip";
      button.textContent = host;
      button.addEventListener("click", () => {
        els.hostInput.value = host;
        els.wsUrl.value = "";
        view.updateConnectionActions();
        els.connectForm.requestSubmit();
      });
      item.appendChild(button);
      els.recentHosts.appendChild(item);
    }
  }

  function updateKnownComputers() {
    const list = byId("known-computers");
    if (list) list.hidden = els.recentHosts.hidden && els.relayDevices.hidden;
  }

  function bind() {
    let submitting = false;
    const fields = [els.hostInput, els.relayPassword, els.wsUrl];
    const clearErrors = () => fields.forEach((input) => clearFieldError(input, byId(`${input.id}-error`)));
    const request = () => connectionRequest({
      host: els.hostInput.value,
      password: els.relayPassword.value,
      gateway: els.wsUrl.value,
      advanced: els.advanced.open,
    });
    fields.forEach((input) => input.addEventListener("input", () => {
      if (els.connectForm.getAttribute("aria-busy") === "true") viewerSession.disconnect();
      clearFieldError(input, byId(`${input.id}-error`));
      const feedback = byId("connection-feedback");
      if (feedback) feedback.hidden = true;
    }));

    els.connectForm.addEventListener("submit", async (/** @type {SubmitEvent} */ event) => {
      event.preventDefault();
      if (submitting) return;
      clearErrors();
      const result = request();
      if (result.handoff) {
        view.updateConnectionActions();
        byId("invitation-open")?.focus();
        return;
      }
      if (result.error) {
        const input = /** @type {HTMLElement | null} */ (byId(result.field));
        if (result.field === "relay-password") els.relayPasswordRow.hidden = false;
        showFieldError(input, byId(`${result.field}-error`), result.error);
        input?.focus();
        return;
      }
      submitting = true;
      const button = /** @type {HTMLButtonElement | null} */ (byId("btn-connect"));
      if (button) {
        button.disabled = true;
        button.textContent = "Connecting…";
      }
      try {
        if (result.supportCode || result.share || result.target?.mode === "paired-relay") {
          try {
            const invitationRelay = result.target?.mode === "paired-relay" ? result.target.relayUrl : result.share?.relayUrl;
            setRelayBaseUrl(invitationRelay || els.relayUrl?.value || "");
            clearFieldError(els.relayUrl, byId("relay-url-error"));
          } catch (error) {
            els.advanced.open = true;
            showFieldError(els.relayUrl, byId("relay-url-error"), error instanceof Error ? error.message : String(error));
            els.relayUrl?.focus();
            return;
          }
          if (result.share) {
            els.hostInput.value = "";
            await viewerSession.connectWormhole(result.share.code, result.share);
          } else if (result.supportCode) {
            await viewerSession.connectWormhole(result.supportCode);
          } else if (result.target?.mode === "paired-relay") {
            await viewerSession.connectRelay(result.target.deviceId, result.password, result.target);
          }
        } else if (result.target?.mode === "gateway") {
          if (result.token) {
            writeSessionCredential(GATEWAY_TOKEN_KEY, result.token);
            writeSessionCredential(GATEWAY_TOKEN_URL_KEY, result.wsUrl);
            els.hostInput.value = result.wsUrl;
            els.wsUrl.value = "";
          }
          await viewerSession.connect(result.wsUrl, result.target.host);
        }
      } catch {
        view.setStatus("Couldn’t connect. Check that sharing is on and the computer is reachable, then try again.", "error");
        if (els.connectCard.hidden) {
          view.showOverlay("Couldn’t reach this computer. Check sharing and your network, then reconnect.", true, { showReconnect: true });
        }
      } finally {
        submitting = false;
        if (button && els.connectForm.getAttribute("aria-busy") !== "true") {
          button.disabled = false;
          button.textContent = "Connect";
        }
      }
    });

    els.hostInput.addEventListener("input", () => {
      view.updateConnectionActions();
    });

    els.relayUrl?.addEventListener("change", () => {
      try {
        setRelayBaseUrl(els.relayUrl.value);
        void refreshSso();
        clearFieldError(els.relayUrl, byId("relay-url-error"));
        localStorage.setItem("lumina.relayBaseUrl", els.relayUrl.value);
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        showFieldError(els.relayUrl, byId("relay-url-error"), message);
      }
    });

    byId("btn-cancel-connect")?.addEventListener("click", viewerSession.disconnect);
    byId("btn-back-to-computers")?.addEventListener("click", viewerSession.disconnect);
    els.btnDisconnect.addEventListener("click", (/** @type {PointerEvent} */ event) => {
      const leftSharedScreen = state.connectMode === "wormhole" && state.e2eeReady;
      viewerSession.disconnect();
      if (leftSharedScreen) {
        els.hostInput.value = "";
        view.updateConnectionActions();
        view.setStatus("You left the shared screen.", "instruction");
      }
      if (event.pointerType === "touch" || event.pointerType === "pen") {
        byId(leftSharedScreen ? "connection-feedback" : "connect-heading")?.focus();
      } else {
        els.hostInput.focus();
        els.hostInput.select();
      }
    });
    els.btnReconnect.addEventListener("click", () => {
      viewerSession.stopAutoReconnect();
      viewerSession.reconnect();
    });
    els.btnReconnectCancel.addEventListener("click", viewerSession.cancelReconnect);

    els.themeToggle?.addEventListener("click", view.toggleTheme);
    const zoomIn = /** @type {HTMLButtonElement | null} */ (byId("watch-zoom"));
    const zoomOut = /** @type {HTMLButtonElement | null} */ (byId("watch-zoom-out"));
    const fit = /** @type {HTMLButtonElement | null} */ (byId("watch-fit"));
    const level = byId("watch-zoom-level");
    function updateZoom() {
      if (zoomIn) zoomIn.disabled = !state.connected || stream.zoom >= 4;
      if (zoomOut) zoomOut.disabled = !state.connected || stream.zoom <= 1;
      if (fit) fit.disabled = !state.connected || stream.zoom <= 1;
      if (level) level.textContent = Math.round(stream.zoom * 100) + "%";
    }
    const zoomLevels = [1, 1.5, 2, 3, 4];
    for (const button of [zoomIn, zoomOut]) {
      button?.addEventListener("click", () => {
        const next = button === zoomIn
          ? zoomLevels.find(value => value > stream.zoom)
          : zoomLevels.filter(value => value < stream.zoom).pop();
        if (next === undefined) return;
        const rect = els.canvas.getBoundingClientRect();
        stream.zoomAt(rect.left + rect.width / 2, rect.top + rect.height / 2, next / stream.zoom);
        updateZoom();
        if (button.disabled) (button === zoomIn ? zoomOut : zoomIn)?.focus();
      });
    }
    byId("watch-fit")?.addEventListener("click", () => {
      byId("watch-options")?.hidePopover();
      els.btnFit.click();
    });
    byId("watch-fullscreen")?.addEventListener("click", () => {
      byId("watch-options")?.hidePopover();
      view.toggleFullscreen();
    });
    byId("watch-help")?.addEventListener("click", () => {
      byId("watch-options")?.hidePopover();
      byId("watch-options-toggle")?.focus();
      view.openHelp();
    });
    byId("watch-options")?.addEventListener("beforetoggle", () => {
      updateZoom();
      const fullscreen = byId("watch-fullscreen");
      if (fullscreen) fullscreen.textContent = document.fullscreenElement ? "Exit full screen" : "Full screen";
    });

    if (els.btnHelp) {
      els.btnHelp.addEventListener("click", view.openHelp);
      els.btnHelp.disabled = false;
    }
    els.helpClose?.addEventListener("click", view.closeHelp);
    // Native <dialog>: clicking the backdrop (the dialog element itself, not its
    // form) closes the help overlay.
    els.helpDialog?.addEventListener("click", (/** @type {MouseEvent} */ event) => {
      if (event.target === els.helpDialog) view.closeHelp();
    });

    els.healthSummary?.addEventListener("click", () => {
      const open = !els.healthPanel.hidden;
      els.healthPanel.hidden = open;
      els.healthSummary.setAttribute("aria-expanded", String(!open));
      if (!open) health.drawSparkline();
    });
    const diagnostics = /** @type {HTMLDetailsElement | null} */ (byId("watch-diagnostics"));
    const options = byId("watch-options");
    const updateHistory = () => {
      if (!diagnostics?.contains(els.metrics) || !options) return;
      els.healthPanel.hidden = !diagnostics.open || !options.matches(":popover-open");
      if (!els.healthPanel.hidden) health.drawSparkline();
    };
    diagnostics?.addEventListener("toggle", updateHistory);
    options?.addEventListener("toggle", updateHistory);

    els.displaySelect?.addEventListener("change", () => {
      const index = Number(els.displaySelect.value);
      if (Number.isFinite(index)) sessionDisplays.selectDisplay(index);
    });

    els.smoothScaling.addEventListener("change", (/** @type {Event} */ event) => {
      const target = /** @type {HTMLInputElement} */ (event.target);
      stream.setSmoothScaling(target.checked);
    });

    els.btnWatch.addEventListener("click", () => {
      viewerInput.releaseHeldInput();
      state.watchOnly = !state.watchOnly;
      els.btnWatch.setAttribute("aria-pressed", String(state.watchOnly));
      els.btnWatch.textContent = state.watchOnly ? "Watch only · on" : "Watch only";
    });

    els.btnAudio.addEventListener("click", async () => {
      if (!sessionAudio?.audioSupported) return;
      const enabled = await sessionAudio.toggleAudio(
        () => remoteAudio.start(48_000, 2),
        () => remoteAudio.stop(),
      );
      els.btnAudio.setAttribute("aria-pressed", String(enabled));
      els.btnAudio.textContent = enabled ? "Audio · on" : "Audio";
    });

    els.btnMic.addEventListener("click", () => sessionAudio.toggleMicrophone());

    els.btnDisplay.addEventListener("click", () => {
      sessionDisplays.renderDisplayPicker();
      els.displayDialog.showModal();
    });

    els.displayCancel.addEventListener("click", () => els.displayDialog.close());

    els.btnSaveDownload.hidden = typeof win.showSaveFilePicker !== "function";
    els.btnSaveDownload.addEventListener("click", () => void sessionFiles.prepareDownloadDestination());
    els.btnCancelDownloads.addEventListener("click", () => sessionFiles.cancelDownloads());

    /** @type {((file: File) => Promise<void>) | null} */
    let sendSelectedFile = null;
    els.btnFiles.addEventListener("click", () => {
      sendSelectedFile = sessionFiles.captureFileSelection();
      if (sendSelectedFile) els.fileInput?.click();
    });
    els.fileInput?.addEventListener("cancel", () => {
      sendSelectedFile = null;
    });

    els.fileInput?.addEventListener("change", async () => {
      const file = els.fileInput.files?.[0];
      const send = sendSelectedFile;
      sendSelectedFile = null;
      els.fileInput.value = "";
      if (file && send) await send(file);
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
      } catch {
        view.setStatus("Clipboard blocked — allow paste permission", "error");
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
    els.textForm.addEventListener("submit", (/** @type {SubmitEvent} */ event) => {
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

    hostPanel.bind();

    win.addEventListener("resize", () => {
      stream.resizeToDisplay();
      sessionCollab.renderCollabCursors();
    });

    win.addEventListener("beforeinstallprompt", (/** @type {Event} */ event) => {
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

  return {
    bind,
    renderRecentHosts,
    renderRelayDevices,
    initSso,
    refreshSso,
    updateSsoChip,
  };
}
