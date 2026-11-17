/**
 * Browser VNC viewer via lumina-vnc-gateway WebSocket proxy + @novnc/novnc RFB client.
 */

const els = {
  connectCard: document.getElementById("connect-card"),
  connectForm: document.getElementById("connect-form"),
  hostInput: document.getElementById("host-input"),
  portInput: document.getElementById("port-input"),
  passwordInput: document.getElementById("password-input"),
  gatewayInput: document.getElementById("gateway-input"),
  vncContainer: document.getElementById("vnc-container"),
  vncScreen: document.getElementById("vnc-screen"),
  statusLabel: document.getElementById("status-label"),
  btnDisconnect: document.getElementById("btn-disconnect"),
  btnConnect: document.getElementById("btn-connect"),
  feedback: document.getElementById("connection-feedback"),
};

let gatewaySocket = null;
let rfb = null;
let attemptId = 0;

function setStatus(text, error = false) {
  els.statusLabel.textContent = text;
  els.feedback.textContent = text;
  els.feedback.hidden = !error;
}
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

function buildSocketUrl(gatewayWs, host, port) {
  const url = new URL(gatewayWs);
  url.searchParams.set("host", host);
  url.searchParams.set("port", String(port));
  return url.toString();
}

const gatewayFailureMessages = new Map([
  ["gateway authentication failed", "The gateway rejected its access token. Check the token and try again."],
  ["invalid VNC connect request", "Check the computer address and VNC port."],
  ["could not resolve the VNC host", "The gateway could not resolve this computer’s address."],
  ["destination not allowed by gateway policy", "The gateway does not allow this destination."],
  ["could not reach the VNC server", "The gateway could not reach VNC on this computer. Check the port and sharing settings."],
  ["destination is not a VNC (RFB) server", "This port did not respond as a VNC server."],
]);

class GatewaySocket {
  constructor(wsUrl, host, port, token = "") {
    this.token = token;
    this.host = host;
    this.port = port;
    this.url = wsUrl;
    this._ws = null;
    this._binaryType = "arraybuffer";
    this.closeReason = "";
    this.onopen = null;
    this.onclose = null;
    this.onerror = null;
    this.onmessage = null;
    this.readyState = WebSocket.CONNECTING;
  }

  get protocol() { return this._ws?.protocol ?? ""; }

  get binaryType() { return this._binaryType; }

  set binaryType(value) {
    this._binaryType = value;
    if (this._ws) this._ws.binaryType = value;
  }

  open() {
    this._ws = new WebSocket(this.url);
    this._ws.binaryType = this._binaryType;
    this._ws.onopen = () => {
      if (this.token) this._ws.send(JSON.stringify({ type: "authenticate", token: this.token }));
      this._ws.send(JSON.stringify({ host: this.host, port: this.port }));
    };
    this._ws.onmessage = (event) => {
      if (typeof event.data === "string") {
        try {
          const payload = JSON.parse(event.data);
          if (payload.type === "vnc_ready") {
            this.readyState = WebSocket.OPEN;
            this.onopen?.();
            return;
          }
        } catch {
          // fall through
        }
      }
      this.onmessage?.({ data: event.data });
    };
    this._ws.onclose = (event) => {
      this.closeReason = event.reason;
      this.readyState = WebSocket.CLOSED;
      this.onclose?.(event);
    };
    this._ws.onerror = (error) => this.onerror?.(error);
  }

  send(data) {
    if (this._ws?.readyState === WebSocket.OPEN) {
      this._ws.send(data);
    }
  }

  close() {
    this._ws?.close();
  }
}

els.connectForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (els.btnConnect.disabled) return;
  const host = els.hostInput.value.trim();
  const port = Number(els.portInput.value) || 5900;
  const password = els.passwordInput.value;
  const gateway = els.gatewayInput.value.trim();
  try {
    const url = new URL(gateway);
    if (!["ws:", "wss:"].includes(url.protocol) || url.username || url.password) throw new Error();
  } catch {
    els.gatewayInput.closest("details").open = true;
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
    gatewaySocket = new GatewaySocket(gateway, host, port, document.getElementById("gateway-token")?.value || "");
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
    const reason = gatewaySocket?.closeReason;
    disconnect();
    setStatus(gatewayFailureMessages.get(reason) ?? "Connection ended. Check that the computer is awake, VNC sharing is on, and your gateway is reachable.", true);
  });

  rfb.addEventListener("securityfailure", (e) => {
    if (rfb !== connection) return;
    disconnect();
    setStatus(`Access was refused. ${e.detail?.reason || "Check the computer password and try again."}`, true);
    els.passwordInput.focus();
  });
});

els.btnDisconnect.addEventListener("click", disconnect);

const params = new URLSearchParams(window.location.search);
if (!params.get("gateway")) els.gatewayInput.closest("details").open = true;
if (params.get("host")) {
  els.hostInput.value = params.get("host");
  if (params.get("port")) els.portInput.value = params.get("port");
}
if (params.get("gateway")) els.gatewayInput.value = params.get("gateway");
