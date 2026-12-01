/**
 * Browser VNC viewer via lumina-vnc-gateway WebSocket proxy + @novnc/novnc RFB client.
 */

import { validateVncEndpoint, gatewayFailureMessages, GatewaySocket } from "./vnc-gateway.js";
import { clearFieldError, showFieldError } from "./connect-form.js";

const elementIds = {
  connectCard: "connect-card",
  connectForm: "connect-form",
  hostInput: "host-input",
  portInput: "port-input",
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
  gatewayInput: required(elementIds.gatewayInput, HTMLInputElement),
  vncContainer: required(elementIds.vncContainer, HTMLElement),
  vncScreen: required(elementIds.vncScreen, HTMLElement),
  statusLabel: required(elementIds.statusLabel, HTMLElement),
  btnDisconnect: required(elementIds.btnDisconnect, HTMLButtonElement),
  btnConnect: required(elementIds.btnConnect, HTMLButtonElement),
  feedback: required(elementIds.feedback, HTMLElement),
};

const backLink = required("back-computers", HTMLAnchorElement);
const credentialsCard = required("credentials-card", HTMLElement);
const credentialsForm = required("credentials-form", HTMLFormElement);
const credentialsHost = required("credentials-host", HTMLElement);
const credentials = {
  username: required("username-input", HTMLInputElement),
  password: required("password-input", HTMLInputElement),
  target: required("target-input", HTMLInputElement),
};
/** @type {HTMLInputElement | null} */
let invalidInput = null;

function clearValidation() {
  if (invalidInput) clearFieldError(invalidInput, els.feedback);
  invalidInput = null;
}

/** @param {HTMLInputElement} field @param {string} message */
function invalid(field, message) {
  invalidInput = field;
  showFieldError(field, els.feedback, message);
  field.focus();
}

els.connectForm.addEventListener("input", event => {
  if (event.target === invalidInput) clearValidation();
});

credentialsForm.addEventListener("submit", event => {
  event.preventDefault();
  if (!rfb || credentialsCard.hidden) return;
  const values = Object.fromEntries(Object.entries(credentials)
    .filter(([, input]) => !input.disabled)
    .map(([name, input]) => [name, input.value]));
  credentialsCard.hidden = true;
  credentialsForm.reset();
  els.connectCard.hidden = false;
  els.btnConnect.textContent = "Signing in…";
  setStatus("Signing in…");
  els.btnDisconnect.focus();
  rfb.sendCredentials(values);
});

/** @type {GatewaySocket | null} */
let gatewaySocket = null;
/** @type {import("./vendor/novnc-rfb.js").default | null} */
let rfb = null;
let attemptId = 0;

/** @param {string} text @param {boolean} [error] */
function setStatus(text, error = false) {
  els.statusLabel.textContent = error ? "VNC viewer" : text;
  els.feedback.textContent = error ? text : "";
  els.feedback.hidden = !error;
}
/** @param {boolean} value */
function setConnecting(value) {
  for (const field of els.connectForm.querySelectorAll("input")) field.readOnly = value;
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
  credentialsCard.hidden = true;
  credentialsForm.reset();
  backLink.hidden = false;
  els.vncContainer.hidden = true;
  els.connectCard.hidden = false;
  els.btnDisconnect.hidden = true;
  setConnecting(false);
  setStatus("VNC viewer");
}

els.connectForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (els.btnConnect.disabled) return;
  clearValidation();
  const endpoint = validateVncEndpoint(els.hostInput.value, els.portInput.value);
  if (!endpoint.ok) {
    const input = endpoint.field === "port" ? els.portInput : els.hostInput;
    const advanced = input.closest("details");
    if (advanced) advanced.open = true;
    invalid(input,
      endpoint.field === "port"
        ? "Enter a whole VNC port from 1 through 65535."
        : "Enter the computer name or address without spaces.",
    );
    return;
  }
  const host = endpoint.host;
  const port = endpoint.port;
  const gateway = els.gatewayInput.value.trim();
  try {
    const url = new URL(gateway);
    if (!["ws:", "wss:"].includes(url.protocol) || url.username || url.password || url.hash) throw new Error();
  } catch {
    invalid(els.gatewayInput, "Enter the ws:// or wss:// gateway URL from your VNC setup.");
    return;
  }

  disconnect();

  const attempt = attemptId;
  setConnecting(true);
  backLink.hidden = true;
  els.btnDisconnect.textContent = "Cancel";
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
    connection = new RFB(els.vncScreen, gatewaySocket);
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

  rfb.addEventListener("credentialsrequired", event => {
    if (rfb !== connection) return;
    const types = event.detail.types;
    if (!Array.isArray(types) || !types.length || types.some(type => !Object.hasOwn(credentials, type))) {
      disconnect();
      setStatus("This VNC sign-in method needs a different VNC client.", true);
      return;
    }
    setStatus("VNC viewer");
    credentialsHost.textContent = host;
    for (const [name, input] of Object.entries(credentials)) {
      input.disabled = !types.includes(name);
      input.closest("label")?.toggleAttribute("hidden", input.disabled);
    }
    els.connectCard.hidden = true;
    credentialsCard.hidden = false;
    Object.values(credentials).find(input => !input.disabled)?.focus();
  });
  rfb.addEventListener("serververification", () => {
    if (rfb !== connection) return;
    disconnect();
    setStatus("This server requires identity verification. Open it in a VNC client that supports server verification.", true);
  });
  rfb.addEventListener("connect", () => {
    if (rfb !== connection) return;
    setConnecting(false);
    els.connectCard.hidden = true;
    els.vncContainer.hidden = false;
    els.btnDisconnect.hidden = false;
    els.btnDisconnect.textContent = "Leave";
    setStatus(`Connected to ${host}:${port}`);
    connection.focus();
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
    els.btnConnect.focus();
  });
});

els.btnDisconnect.addEventListener("click", event => {
  const wasConnected = !els.vncContainer.hidden;
  disconnect();
  setStatus(wasConnected ? "Left the VNC session." : "Connection canceled.");
  if (event.pointerType === "touch" || event.pointerType === "pen") els.statusLabel.focus();
  else els.hostInput.focus();
});

if (typeof window !== "undefined") {
  const params = new URLSearchParams(window.location.search);
  const hostParam = params.get("host");
  if (hostParam) {
    els.hostInput.value = hostParam;
    const portParam = params.get("port");
    if (portParam) els.portInput.value = portParam;
  }
  const gatewayParam = params.get("gateway");
  if (gatewayParam) els.gatewayInput.value = gatewayParam;
}
