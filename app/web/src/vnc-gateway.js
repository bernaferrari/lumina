/**
 * DOM-independent VNC endpoint validation and gateway WebSocket transport.
 */

/**
 * Validate the endpoint before opening either the gateway socket or noVNC.
 * Empty ports mean the standard VNC port; explicit ports must be TCP ports.
 * @param {string} hostValue @param {string} portValue
 */
export function validateVncEndpoint(hostValue, portValue) {
  const host = String(hostValue ?? "").trim();
  const portText = String(portValue ?? "").trim();
  if (!host || /[\s\x00-\x1f\x7f-\x9f]/.test(host)) {
    return { ok: false, field: "host", host, port: 5900 };
  }
  if (portText === "") {
    return { ok: true, field: null, host, port: 5900 };
  }
  if (!/^\d+$/.test(portText)) {
    return { ok: false, field: "port", host, port: 5900 };
  }
  const port = Number(portText);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    return { ok: false, field: "port", host, port };
  }
  return { ok: true, field: null, host, port };
}

export const gatewayFailureMessages = new Map([
  ["gateway authentication failed", "The gateway rejected its access token. Check the token and try again."],
  ["invalid VNC connect request", "Check the computer address and VNC port."],
  ["could not resolve the VNC host", "The gateway could not resolve this computer’s address."],
  ["destination not allowed by gateway policy", "The gateway does not allow this destination."],
  ["could not reach the VNC server", "The gateway could not reach VNC on this computer. Check the port and sharing settings."],
  ["destination is not a VNC (RFB) server", "This port did not respond as a VNC server."],
  ["gateway connection timed out", "Connection timed out waiting for the VNC gateway. Check that the gateway and computer are reachable."],
]);

export class GatewaySocket {
  static CONNECT_TIMEOUT_MS = 15_000;

  /** @param {string} wsUrl @param {string} host @param {number} port @param {string} [token] @param {number} [connectTimeoutMs] */
  constructor(wsUrl, host, port, token = "", connectTimeoutMs = GatewaySocket.CONNECT_TIMEOUT_MS) {
    this.token = token;
    this.host = host;
    this.port = port;
    this.url = wsUrl;
    /** @type {WebSocket | null} */
    this._ws = null;
    /** @type {BinaryType} */
    this._binaryType = "arraybuffer";
    this.closeReason = "";
    this.connectTimeoutMs = connectTimeoutMs;
    /** @type {ReturnType<typeof setTimeout> | null} */
    this._connectTimer = null;
    /** @type {(() => void) | null} */
    this.onopen = null;
    /** @type {((event: CloseEvent) => void) | null} */
    this.onclose = null;
    /** @type {((error: Event) => void) | null} */
    this.onerror = null;
    /** @type {((event: { data: any }) => void) | null} */
    this.onmessage = null;
    /** @type {number} */
    this.readyState = WebSocket.CONNECTING;
  }

  get protocol() { return this._ws?.protocol ?? ""; }

  get binaryType() { return this._binaryType; }

  /** @param {BinaryType} value */
  set binaryType(value) {
    this._binaryType = value;
    if (this._ws) this._ws.binaryType = value;
  }

  _clearConnectTimeout() {
    if (this._connectTimer != null && typeof clearTimeout === "function") {
      clearTimeout(this._connectTimer);
    }
    this._connectTimer = null;
  }

  open() {
    this.close();
    const ws = new WebSocket(this.url);
    this._ws = ws;
    this.readyState = WebSocket.CONNECTING;
    ws.binaryType = this._binaryType;
    if (typeof setTimeout === "function") {
      this._connectTimer = setTimeout(() => {
        this._connectTimer = null;
        if (this._ws !== ws || this.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CLOSED) return;
        this.closeReason = "gateway connection timed out";
        this.readyState = WebSocket.CLOSED;
        this._ws = null;
        ws.onopen = ws.onmessage = ws.onclose = ws.onerror = null;
        try {
          ws.close();
        } catch {
          // Already closed.
        }
        this.onclose?.(/** @type {CloseEvent} */ ({ reason: this.closeReason }));
      }, this.connectTimeoutMs);
    }
    ws.onopen = () => {
      if (this.token) ws.send(JSON.stringify({ type: "authenticate", token: this.token }));
      ws.send(JSON.stringify({ host: this.host, port: this.port }));
    };
    ws.onmessage = (event) => {
      if (typeof event.data === "string") {
        try {
          const payload = JSON.parse(event.data);
          if (payload.type === "vnc_ready") {
            this._clearConnectTimeout();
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
    ws.onclose = (event) => {
      if (this._ws !== ws) return;
      this._clearConnectTimeout();
      this.closeReason = event.reason;
      this.readyState = WebSocket.CLOSED;
      this._ws = null;
      this.onclose?.(event);
    };
    ws.onerror = (error) => this.onerror?.(error);
  }

  /** @param {string | Blob | BufferSource} data */
  send(data) {
    if (this._ws?.readyState === WebSocket.OPEN) {
      this._ws.send(data);
    }
  }

  close() {
    this._clearConnectTimeout();
    const ws = this._ws;
    this._ws = null;
    this.readyState = WebSocket.CLOSED;
    if (!ws) return;
    ws.onopen = ws.onmessage = ws.onclose = ws.onerror = null;
    try {
      ws.close();
    } catch {
      // Already closed.
    }
  }
}

export const CONNECT_TIMEOUT_MS = GatewaySocket.CONNECT_TIMEOUT_MS;
