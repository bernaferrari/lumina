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

  /**
   * @param {string | null} [ssoToken]
   * @param {string | null} [enrollmentToken]
   */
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
        const err = /** @type {any} */ (error);
        setStatus(err?.name === "NotAllowedError" ? "Screen sharing was not allowed. Choose a screen to try again." :
          (err?.message || "Could not start screen sharing."), "error");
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
      void refreshDevices().catch(() => {});
      setStatus("Relay ready. Choose the screen you want to share.");
    } catch (error) {
      if (webHost !== host) return;
      console.warn("screen share failed", error);
      stopScreenShare();
      const err = /** @type {any} */ (error);
      if (err?.code === "enrollment_required" && els.hostEnrollment) {
        els.hostEnrollmentDestination.textContent = `Enroll with ${relayBaseUrl()}`;
        els.hostEnrollment.dataset.relay = relayBaseUrl();
        els.hostEnrollment.hidden = false;
      }
      const message = err?.name === "NotAllowedError"
        ? "Screen sharing was not allowed. Choose Share screen again and allow the screen you want to share."
        : err?.name === "NotSupportedError" || !navigator.mediaDevices?.getDisplayMedia
          ? "This browser cannot share a screen. Use a supported desktop browser or the Lumina host app."
          : `Could not start screen sharing. ${err?.message || "Check your connection server and try again."}`;
      setStatus(message, "error");
    }
  }

  function stopScreenShare() {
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
    els.btnScreenShare.textContent = "Share screen (view only)";
    if (els.hostEnrollment) els.hostEnrollment.hidden = true;
    if (els.hostEnrollmentToken) els.hostEnrollmentToken.value = "";
  }

  /** @param {string | null} deviceId */
  function showHostCard(deviceId) {
    els.connectCard.hidden = true;
    els.hostCard.hidden = false;
    els.hostDeviceId.textContent = deviceId || "—";
    els.btnScreenShare.disabled = true;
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

  // Relay routing codes never substitute for the screen owner's credential.
  async function openShareDialog() {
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
    if (!els.shareDialog.open) els.shareDialog.showModal();
    const request = Symbol();
    pendingInvitation = request;
    const isCurrent = () => pendingInvitation === request && webHost === sharingHost
      && sharingHost.capturing && sharingHost.token === registration.token && els.shareDialog.open;
    els.shareQr.innerHTML = "";
    els.shareUrl.value = "";
    els.shareCodeText.textContent = "—";
    setShareStatus("Generating support code…");

    try {
      const { code, expiresInSec } = await issueSupportCode(registration.issuer, registration.deviceId, registration.token);
      if (!isCurrent()) return;
      const invitation = sharingHost.createInvitation(expiresInSec);
      if (!invitation?.credential) throw new Error("Could not create screen invitation");
      const url = generateEndpointShareUrl(pageUrl(), code, registration.deviceId, invitation.credential, registration.issuer);
      els.shareCodeText.textContent = code;
      els.shareUrl.value = url;
      els.shareQr.innerHTML = renderQrSvg(url);
      setShareStatus("Send this invitation link to your viewer. Screen access expires in a few minutes. Creating another link revokes the previous invitation.");
    } catch (error) {
      if (!isCurrent()) return;
      console.warn("support code failed", error);
      const message = error instanceof Error ? error.message : String(error);
      setShareStatus(message || "Could not generate a support code", true);
    }
  }

  async function copyShareLink() {
    const url = els.shareUrl.value;
    if (!url) return;
    const request = pendingInvitation;
    const isCurrent = () => pendingInvitation === request && els.shareDialog.open;
    try {
      await navigator.clipboard.writeText(url);
      if (isCurrent()) setShareStatus("Link copied to clipboard");
    } catch {
      if (isCurrent()) {
        els.shareUrl.select();
        setShareStatus("Copy with Ctrl+C");
      }
    }
  }

  /**
   * @param {string} text
   * @param {boolean} [isError]
   */
  function setShareStatus(text, isError = false) {
    if (!els.shareStatus) return;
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
    els.btnScreenShare?.addEventListener("click", () => startScreenShare(getRelayToken(relayBaseUrl())));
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

    els.btnShare?.addEventListener("click", openShareDialog);
    els.btnShareCopy?.addEventListener("click", copyShareLink);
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
