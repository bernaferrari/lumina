/**
 * Browser VNC viewer via lumina-vnc-gateway WebSocket proxy + @novnc/novnc RFB client.
 */
import RFB from "https://esm.sh/@novnc/novnc@1.5.0/core/rfb.js";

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
};

let gatewaySocket = null;
let rfb = null;

function setStatus(text) {
  els.statusLabel.textContent = text;
}

function disconnect() {
  if (rfb) {
    rfb.disconnect();
    rfb = null;
  }
  if (gatewaySocket) {
    gatewaySocket.close();
    gatewaySocket = null;
  }
  els.vncContainer.hidden = true;
  els.connectCard.hidden = false;
  els.btnDisconnect.hidden = true;
  setStatus("VNC · Screen Sharing");
}

function buildSocketUrl(gatewayWs, host, port) {
  const url = new URL(gatewayWs);
  url.searchParams.set("host", host);
  url.searchParams.set("port", String(port));
  return url.toString();
}

class GatewaySocket {
  constructor(wsUrl, host, port) {
    this.host = host;
    this.port = port;
    this.url = wsUrl;
    this._ws = null;
    this.onopen = null;
    this.onclose = null;
    this.onerror = null;
    this.onmessage = null;
    this.readyState = WebSocket.CONNECTING;
  }

  open() {
    this._ws = new WebSocket(this.url);
    this._ws.binaryType = "arraybuffer";
    this._ws.onopen = () => {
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

els.connectForm.addEventListener("submit", (event) => {
  event.preventDefault();
  const host = els.hostInput.value.trim();
  const port = Number(els.portInput.value) || 5900;
  const password = els.passwordInput.value;
  const gateway = els.gatewayInput.value.trim() || "ws://127.0.0.1:8091";

  disconnect();

  gatewaySocket = new GatewaySocket(gateway, host, port);
  gatewaySocket.open();

  rfb = new RFB(els.vncScreen, gatewaySocket, { credentials: { password } });
  rfb.scaleViewport = true;
  rfb.resizeSession = false;
  rfb.showDotCursor = true;
  rfb.background = "#111";

  rfb.addEventListener("connect", () => {
    els.connectCard.hidden = true;
    els.vncContainer.hidden = false;
    els.btnDisconnect.hidden = false;
    setStatus(`Connected to ${host}:${port}`);
  });

  rfb.addEventListener("disconnect", () => {
    setStatus("Disconnected");
    disconnect();
  });

  rfb.addEventListener("securityfailure", (e) => {
    setStatus(`Auth failed: ${e.detail?.reason || "check password"}`);
  });
});

els.btnDisconnect.addEventListener("click", disconnect);

const params = new URLSearchParams(window.location.search);
if (params.get("host")) {
  els.hostInput.value = params.get("host");
  if (params.get("port")) els.portInput.value = params.get("port");
  if (params.get("gateway")) els.gatewayInput.value = params.get("gateway");
}