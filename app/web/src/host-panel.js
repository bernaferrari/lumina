import { WebHost } from "./host.js";
import { listRelayDevices } from "./relay.js";
import { getRelayToken } from "./sso.js";
import { createSupportCode, generateEndpointShareUrl } from "./wormhole.js";
import { renderQrSvg } from "./qr.js";

/**
 * Browser sharing and its relay registration belong to one panel lifetime.
 * @param {{
 *   els: any,
 *   relayBaseUrl: () => string,
 *   setStatus: (text: string, tone?: string) => void,
 *   qualityButtons?: Iterable<HTMLElement> | ArrayLike<HTMLElement>,
 *   onDevicesChanged?: () => void,
 *   createHost?: (options: any) => WebHost,
 *   listDevices?: typeof listRelayDevices,
 *   issueSupportCode?: typeof createSupportCode,
 *   pageUrl?: () => string,
 * }} deps
 */
export function createHostPanel({
  els,
  relayBaseUrl,
  setStatus,
  qualityButtons = [],
  onDevicesChanged = () => {},
  createHost = (options) => new WebHost(options),
  listDevices = listRelayDevices,
  issueSupportCode = createSupportCode,
  pageUrl = () => location.origin + location.pathname,
}) {
  // === Web Host Mode — share your screen from the browser ===

  /** @type {WebHost | null} */
  let webHost = null;
  /** @type {any[]} */
  let discoveredRelayDevices = [];
  /** @type {symbol | null} */
  let pendingInvitation = null;
  const qualityButtonList = Array.from(qualityButtons);

  /** @param {string} message @param {boolean} [error] */
  function sharingFeedback(message, error = false) {
    const status = els.screenShareStatus;
    if (status) {
      status.textContent = message;
      status.hidden = !message;
      status.dataset.tone = error ? "error" : "instruction";
    } else if (message) {
      setStatus(message, error ? "error" : "instruction");
    }
  }

  /**
   * @param {string | null} [ssoToken]
   * @param {string | null} [enrollmentToken]
   */
  async function startScreenShare(ssoToken = null, enrollmentToken = null) {
    if (els.btnScreenShare.disabled) return;
    if (els.hostEnrollment) els.hostEnrollment.hidden = true;
    els.btnScreenShare.disabled = true;
    sharingFeedback("");
    if (webHost?.deviceId && !webHost.capturing) {
      const host = webHost;
      try {
        await host.startCapture({ width: 1920, height: 1080, fps: 30, bitrate: 4_000_000 });
        if (webHost === host) showHostCard(host.getDeviceId());
      } catch (error) {
        if (webHost !== host) return;
        els.btnScreenShare.disabled = false;
        const err = /** @type {any} */ (error);
        const cancelled = err?.name === "NotAllowedError";
        sharingFeedback(cancelled ? "Screen selection closed. Choose a screen when you’re ready." :
          (err?.message || "Could not start screen sharing."), !cancelled);
      }
      return;
    }
    if (webHost) return;

    const host = createHost({
      relayBaseUrl: relayBaseUrl(),
      onStatus: (/** @type {string} */ msg, /** @type {boolean} */ isError) => { if (webHost === host) setHostStatus(msg, isError); },
      onState: (/** @type {string} */ st) => { if (webHost === host) updateHostUI(st); },
      onViewer: (/** @type {boolean} */ connected) => {
        if (webHost !== host) return;
        if (els.hostHeading) els.hostHeading.textContent = connected ? "Your screen is live" : "Ready to share";
        if (els.btnCopyDeviceId) els.btnCopyDeviceId.hidden = connected;
        if (els.shareDialog?.open && (connected || !host.endpointCredential)) els.shareDialog.close();
        if (connected) {
          setHostStatus("Viewer connected — streaming your screen");
          showHostQuality(true);
        } else {
          setHostStatus("Viewer disconnected. Invite someone again when you’re ready.");
          showHostQuality(false);
        }
      },
    });
    webHost = host;

    try {
      sharingFeedback("Preparing screen sharing…");
      await host.registerDevice({ ssoToken, enrollmentToken });
      if (webHost !== host) return;
      if (els.screenShareLabel) els.screenShareLabel.textContent = "Choose what to share";
      els.btnScreenShare.disabled = false;
      void refreshDevices().catch(() => {});
      sharingFeedback("Ready. Choose what to share in your browser.");
    } catch (error) {
      if (webHost !== host) return;
      console.warn("screen share failed", error);
      stopScreenShare();
      const err = /** @type {any} */ (error);
      if (err?.code === "enrollment_required" && els.hostEnrollment) {
        els.hostEnrollmentDestination.textContent = `Enroll with ${relayBaseUrl()}`;
        els.hostEnrollment.dataset.relay = relayBaseUrl();
        els.hostEnrollment.hidden = false;
        els.hostEnrollmentToken.focus();
        sharingFeedback("This relay requires an enrollment token to share a screen.");
        return;
      }
      const message = err?.name === "NotAllowedError"
        ? "Screen sharing was not allowed. Choose Share screen again and allow the screen you want to share."
        : err?.name === "NotSupportedError" || !navigator.mediaDevices?.getDisplayMedia
          ? "This browser cannot share a screen. Use a supported desktop browser or the Lumina host app."
          : `Could not start screen sharing. ${err?.message || "Check your connection server and try again."}`;
      sharingFeedback(message, true);
    }
  }

  function stopScreenShare() {
    const wasSharing = !els.hostCard.hidden;
    const host = webHost;
    webHost = null;
    pendingInvitation = null;
    if (els.shareDialog?.open) els.shareDialog.close();
    host?.stop();
    discoveredRelayDevices = [];
    onDevicesChanged();
    els.hostCard.hidden = true;
    els.connectCard.hidden = false;
    els.btnScreenShare.disabled = false;
    if (els.screenShareLabel) els.screenShareLabel.textContent = "Share my screen";
    sharingFeedback("");
    if (els.hostEnrollment) els.hostEnrollment.hidden = true;
    if (els.hostEnrollmentToken) els.hostEnrollmentToken.value = "";
    if (wasSharing) els.btnScreenShare.focus?.();
  }

  /** @param {string | null} deviceId */
  function showHostCard(deviceId) {
    els.connectCard.hidden = true;
    els.hostCard.hidden = false;
    els.hostDeviceId.textContent = deviceId || "—";
    const settings = els.hostCard.querySelector?.(".host-details");
    if (settings) settings.open = false;
    els.btnScreenShare.disabled = true;
    if (els.hostHeading) els.hostHeading.textContent = "Ready to share";
    if (els.btnCopyDeviceId) {
      els.btnCopyDeviceId.hidden = false;
      els.btnCopyDeviceId.focus?.();
    }
    showHostQuality(false);
    qualityButtonList.forEach((b) => {
      const active = b.dataset.quality === "balanced";
      b.classList.toggle("active", active);
      b.setAttribute("aria-pressed", String(active));
    });
  }

  /**
   * @param {string} msg
   * @param {boolean} [isError]
   */
  function setHostStatus(msg, isError = false) {
    els.hostStatus.textContent = msg;
    els.hostStatus.dataset.tone = isError ? "error" : "muted";
  }
  function updateHostConnInfo() {
    if (!els.hostConnInfo || !webHost) return;
    const codec = webHost.codecChoice?.name || "—";
    const mbps = (webHost.effectiveBitrate / 1_000_000).toFixed(1);
    const limited = webHost.effectiveBitrate < webHost.bitrate;
    els.hostConnInfo.textContent = `${codec} · ${mbps} Mbps${limited ? " (viewer limit)" : ""}`;
  }

  /** @param {boolean} visible */
  function showHostQuality(visible) {
    if (els.hostQuality) els.hostQuality.hidden = !visible;
    if (els.hostConnInfo) els.hostConnInfo.hidden = !visible;
    if (visible) updateHostConnInfo();
  }

  /** @param {string} state */
  function updateHostUI(state) {
    switch (state) {
      case "capturing":
        setHostStatus("Invite someone to watch the screen you selected.");
        break;
      case "waiting":
        if (els.shareDialog?.open && !webHost?.endpointCredential) els.shareDialog.close();
        setHostStatus("Waiting for a viewer to connect…");
        break;
      case "streaming":
        setHostStatus("A viewer is watching your screen.");
        break;
      case "stopped":
        stopScreenShare();
        break;
      default:
        break;
    }
  }

  // Relay routing codes never substitute for the screen owner's credential.
  async function openShareDialog(replace = false) {
    const sharingHost = webHost;
    const registration = sharingHost?.capturing ? {
      issuer: sharingHost.relayBaseUrl,
      deviceId: sharingHost.deviceId,
      token: sharingHost.token,
    } : null;
    if (!sharingHost || !registration || !registration.deviceId || !registration.token) {
      setStatus("Start sharing your screen, then create an invitation link.", "error");
      return;
    }
    if (sharingHost.pc || sharingHost.pendingViewerSession) {
      if (els.shareDialog.open) setShareStatus("A viewer is already connecting.");
      else setHostStatus("A viewer is already connecting.");
      return;
    }
    const reusable = replace ? null : sharingHost.getInvitation();
    if (!els.shareDialog.open) els.shareDialog.showModal();
    const viewerPage = new URL(pageUrl());
    if (els.shareViewerAddress) els.shareViewerAddress.textContent = viewerPage.host + viewerPage.pathname.replace(/\/$/, "");
    if (els.shareRelayHint) {
      els.shareRelayHint.hidden = registration.issuer === viewerPage.origin;
      els.shareRelayHint.textContent = els.shareRelayHint.hidden ? "" : `Under Advanced connection, the viewer needs to set Relay server to ${registration.issuer}.`;
    }
    const request = Symbol();
    pendingInvitation = request;
    const isCurrent = () => pendingInvitation === request && webHost === sharingHost
      && sharingHost.capturing && sharingHost.token === registration.token && els.shareDialog.open;
    els.shareQr.innerHTML = "";
    const alternative = els.shareDialog.querySelector?.(".share-alternative");
    if (alternative) alternative.open = false;
    if (els.btnShareCopy) {
      els.btnShareCopy.textContent = "Copy link";
      els.btnShareCopy.disabled = true;
    }
    if (els.shareCopyCode) {
      els.shareCopyCode.textContent = "Copy";
      els.shareCopyCode.disabled = true;
    }
    if (els.shareRenew) els.shareRenew.disabled = true;
    if (els.shareExpiry) els.shareExpiry.textContent = "";
    els.shareUrl.value = "";
    els.shareCodeText.textContent = "—";
    setShareStatus("Creating invitation…");

    try {
      let invitation = reusable;
      if (!invitation?.code) {
        const issued = await issueSupportCode(registration.issuer, registration.deviceId, registration.token);
        if (!isCurrent()) return;
        if (sharingHost.pc || sharingHost.pendingViewerSession) {
          els.shareDialog.close();
          return;
        }
        invitation = sharingHost.createInvitation(issued.expiresInSec, issued.code);
      }
      if (!invitation?.credential || !invitation.code) throw new Error("Could not create screen invitation");
      const { code } = invitation;
      const url = generateEndpointShareUrl(viewerPage.href, code, registration.deviceId, invitation.credential, registration.issuer);
      els.shareCodeText.textContent = code.slice(0, 3) + " " + code.slice(3);
      els.shareUrl.value = url;
      if (els.btnShareCopy) els.btnShareCopy.disabled = false;
      if (els.shareCopyCode) els.shareCopyCode.disabled = false;
      if (els.shareRenew) els.shareRenew.textContent = "Replace code";
      els.shareQr.innerHTML = renderQrSvg(url);
      const expires = new Date(invitation.expiresAt);
      if (els.shareExpiry) els.shareExpiry.textContent = "Access expires at " + expires.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }) + ".";
      setShareStatus(replace ? "New code ready. The previous invitation has expired." : "");
    } catch (error) {
      if (!isCurrent()) return;
      console.warn("support code failed", error);
      const message = error instanceof Error ? error.message : String(error);
      setShareStatus(message || "Could not generate a support code", true);
      if (els.shareRenew) els.shareRenew.textContent = "Try again";
    } finally {
      if (isCurrent() && els.shareRenew) els.shareRenew.disabled = false;
    }
  }

  async function copyInvitation(codeOnly = false) {
    const url = els.shareUrl.value;
    if (!url) return;
    const request = pendingInvitation;
    const isCurrent = () => pendingInvitation === request && els.shareDialog.open;
    try {
      const value = codeOnly ? els.shareCodeText.textContent.replace(/\s/g, "") : url;
      await navigator.clipboard.writeText(value);
      if (isCurrent()) {
        const button = codeOnly ? els.shareCopyCode : els.btnShareCopy;
        button.textContent = "Copied";
        setShareStatus(codeOnly ? "Code copied." : "Link copied.", false, true);
      }
    } catch {
      if (isCurrent()) {
        if (codeOnly) {
          const range = document.createRange();
          range.selectNodeContents(els.shareCodeText);
          const selection = document.getSelection();
          selection?.removeAllRanges();
          selection?.addRange(range);
        } else els.shareUrl.select();
        setShareStatus("Use your device’s Copy command to copy the selection.");
      }
    }
  }

  /**
   * @param {string} text
   * @param {boolean} [isError]
   * @param {boolean} [announceOnly]
   */
  function setShareStatus(text, isError = false, announceOnly = false) {
    if (!els.shareStatus) return;
    els.shareStatus.classList.toggle("assistive-status", announceOnly);
    els.shareStatus.textContent = text;
    els.shareStatus.dataset.tone = isError ? "error" : "muted";
  }

  async function refreshDevices() {
    const owner = webHost;
    if (!owner?.deviceId || !owner.token || owner.relayBaseUrl !== relayBaseUrl()) return;
    const devices = await listDevices(owner.relayBaseUrl, { deviceId: owner.deviceId, token: owner.token });
    if (webHost !== owner || owner.relayBaseUrl !== relayBaseUrl()) return;
    discoveredRelayDevices = devices.filter((/** @type {any} */ device) => device.online && device.id !== owner.deviceId);
    onDevicesChanged();
  }


  function bind() {
    if (els.btnScreenShare) {
      els.btnScreenShare.hidden = !globalThis.navigator?.mediaDevices?.getDisplayMedia || typeof VideoEncoder === "undefined";
      els.btnScreenShare.addEventListener("click", () => startScreenShare(getRelayToken(relayBaseUrl())));
    }
    els.hostEnrollment?.addEventListener("submit", (/** @type {SubmitEvent} */ event) => {
      event.preventDefault();
      const token = els.hostEnrollmentToken.value.trim();
      els.hostEnrollmentToken.value = "";
      if (els.hostEnrollment.hidden || els.hostEnrollment.dataset.relay !== relayBaseUrl()) {
        els.hostEnrollment.hidden = true;
        sharingFeedback("The relay changed. Start screen sharing again to enroll with this relay.", true);
        return;
      }
      if (!token) {
        els.hostEnrollmentToken.focus();
        return;
      }
      void startScreenShare(null, token);
    });
    els.btnStopShare?.addEventListener("click", stopScreenShare);
    els.btnCopyDeviceId?.addEventListener("click", () => openShareDialog());
    qualityButtonList.forEach((btn) => {
      btn.addEventListener("click", () => {
        qualityButtonList.forEach((b) => {
          b.classList.remove("active");
          b.setAttribute("aria-pressed", "false");
        });
        btn.classList.add("active");
        btn.setAttribute("aria-pressed", "true");
        webHost?.setQualityPreset(/** @type {"quality" | "balanced" | "data-saver"} */ (btn.dataset.quality));
        updateHostConnInfo();
      });
    });

    els.btnShare?.addEventListener("click", () => openShareDialog());
    els.btnShareCopy?.addEventListener("click", () => copyInvitation());
    els.shareCopyCode?.addEventListener("click", () => copyInvitation(true));
    els.shareRenew?.addEventListener("click", () => openShareDialog(true));
    els.shareDone?.addEventListener("click", () => els.shareDialog.close());
    els.shareDialog?.addEventListener("close", () => { if (!els.shareDialog.open) pendingInvitation = null; });
  }

  return {
    bind,
    startScreenShare,
    stopScreenShare,
    openShareDialog,
    refreshDevices,
    currentHost: () => webHost,
    discoveredDevices: () => webHost?.relayBaseUrl === relayBaseUrl() ? discoveredRelayDevices : [],
  };
}
