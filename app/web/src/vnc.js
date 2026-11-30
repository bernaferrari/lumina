/**
 * Browser VNC viewer via lumina-vnc-gateway WebSocket proxy + @novnc/novnc RFB client.
 */

import { validateVncEndpoint, gatewayFailureMessages, GatewaySocket } from "./vnc-gateway.js";

const elementIds = {
  connectCard: "connect-card",
  connectForm: "connect-form",
  hostInput: "host-input",
  portInput: "port-input",
  passwordInput: "password-input",
  gatewayInput: "gateway-input",
  vncContainer: "vnc-container",
  vncScreen: "vnc-screen",
  statusLabel: "status-label",
  btnDisconnect: "btn-disconnect",
  btnConnect: "btn-connect",
  feedback: "connection-feedback",
};

/** @template {HTMLElement} T @param {string} id @param {new () => T} kind @returns {T} */
function required(id, kind) {
  const el = document.getElementById(id);
  if (!(el instanceof kind)) throw new Error("Missing or invalid VNC element: " + id);
  return el;
}

const els = {
  connectCard: required(elementIds.connectCard, HTMLElement),
  connectForm: required(elementIds.connectForm, HTMLFormElement),
  hostInput: required(elementIds.hostInput, HTMLInputElement),
  portInput: required(elementIds.portInput, HTMLInputElement),
  passwordInput: required(elementIds.passwordInput, HTMLInputElement),
  gatewayInput: required(elementIds.gatewayInput, HTMLInputElement),
  vncContainer: required(elementIds.vncContainer, HTMLElement),
  vncScreen: required(elementIds.vncScreen, HTMLElement),
  statusLabel: required(elementIds.statusLabel, HTMLElement),
  btnDisconnect: required(elementIds.btnDisconnect, HTMLButtonElement),
  btnConnect: required(elementIds.btnConnect, HTMLButtonElement),
  feedback: required(elementIds.feedback, HTMLElement),
};

/** @type {GatewaySocket | null} */
let gatewaySocket = null;
/** @type {import("./vendor/novnc-rfb.js").default | null} */
let rfb = null;
let attemptId = 0;

/** @param {string} text @param {boolean} [error] */
function setStatus(text, error = false) {
  els.statusLabel.textContent = text;
  els.feedback.textContent = text;
  els.feedback.hidden = !error;
}
/** @param {boolean} value */
function setConnecting(value) {
  els.btnConnect.disabled = value;
  els.btnConnect.textContent = value ? "Connecting…" : "Connect";
}

function disconnect() {
  attemptId++;
  const previous = rfb;
  rfb = null;
  previous?.disconnect();
  if (gatewaySocket) {
    gatewaySocket.close();
    gatewaySocket = null;
  }
  els.vncContainer.hidden = true;
  els.connectCard.hidden = false;
  els.btnDisconnect.hidden = true;
  setConnecting(false);
  setStatus("VNC · Screen Sharing");
}

els.connectForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (els.btnConnect.disabled) return;
  els.hostInput.removeAttribute("aria-invalid");
  els.portInput.removeAttribute("aria-invalid");
  const endpoint = validateVncEndpoint(els.hostInput.value, els.portInput.value);
  if (!endpoint.ok) {
    const input = endpoint.field === "port" ? els.portInput : els.hostInput;
    input.setAttribute("aria-invalid", "true");
    input.setAttribute("aria-describedby", "connection-feedback");
    setStatus(
      endpoint.field === "port"
        ? "Enter a whole VNC port from 1 through 65535."
        : "Enter the computer name or address without spaces.",
      true,
    );
    input.focus();
    return;
  }
  const host = endpoint.host;
  const port = endpoint.port;
  const password = els.passwordInput.value;
  const gateway = els.gatewayInput.value.trim();
  try {
    const url = new URL(gateway);
    if (!["ws:", "wss:"].includes(url.protocol) || url.username || url.password) throw new Error();
  } catch {
    const details = els.gatewayInput.closest("details");
    if (details) details.open = true;
    els.gatewayInput.setAttribute("aria-invalid", "true");
    els.gatewayInput.setAttribute("aria-describedby", "connection-feedback");
    setStatus("Enter the ws:// or wss:// gateway address supplied by your administrator.", true);
    els.gatewayInput.focus();
    return;
  }
  els.gatewayInput.removeAttribute("aria-invalid");

  disconnect();

  const attempt = attemptId;
  setConnecting(true);
  els.btnDisconnect.hidden = false;
  setStatus("Starting screen viewer…");
  let RFB;
  try {
    ({ default: RFB } = await import("./vendor/novnc-rfb.js"));
  } catch {
    if (attempt !== attemptId) return;
    disconnect();
    setStatus("Couldn’t load the screen viewer. Reload the page and try again.", true);
    return;
  }
  if (attempt !== attemptId) return;
  let connection;
  try {
    const tokenEl = /** @type {HTMLInputElement | null} */ (document.getElementById("gateway-token"));
    gatewaySocket = new GatewaySocket(gateway, host, port, tokenEl?.value || "");
    gatewaySocket.open();
    connection = new RFB(els.vncScreen, gatewaySocket, { credentials: { password } });
  } catch {
    disconnect();
    setStatus("Couldn’t start screen sharing. Check your gateway address and browser connection permissions.", true);
    return;
  }
  rfb = connection;
  setConnecting(true);
  els.btnDisconnect.hidden = false;
  setStatus(`Connecting to ${host}…`);
  rfb.scaleViewport = true;
  rfb.resizeSession = false;
  rfb.showDotCursor = true;
  rfb.background = "#111";

  rfb.addEventListener("connect", () => {
    if (rfb !== connection) return;
    setConnecting(false);
    els.connectCard.hidden = true;
    els.vncContainer.hidden = false;
    els.btnDisconnect.hidden = false;
    setStatus(`Connected to ${host}:${port}`);
  });

  rfb.addEventListener("disconnect", () => {
    if (rfb !== connection) return;
    const reason = gatewaySocket?.closeReason ?? "";
    disconnect();
    setStatus(gatewayFailureMessages.get(reason) ?? "Connection ended. Check that the computer is awake, VNC sharing is on, and your gateway is reachable.", true);
  });

  rfb.addEventListener("securityfailure", (/** @type {any} */ e) => {
    if (rfb !== connection) return;
    disconnect();
    setStatus(`Access was refused. ${e.detail?.reason || "Check the computer password and try again."}`, true);
    els.passwordInput.focus();
  });
});

els.btnDisconnect.addEventListener("click", disconnect);

if (typeof window !== "undefined") {
  const params = new URLSearchParams(window.location.search);
  if (!params.get("gateway")) {
    const details = els.gatewayInput.closest("details");
    if (details) details.open = true;
  }
  const hostParam = params.get("host");
  if (hostParam) {
    els.hostInput.value = hostParam;
    const portParam = params.get("port");
    if (portParam) els.portInput.value = portParam;
  }
  const gatewayParam = params.get("gateway");
  if (gatewayParam) els.gatewayInput.value = gatewayParam;
}
