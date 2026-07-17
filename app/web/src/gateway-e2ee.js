/**
 * Gateway WebSocket E2EE helpers for the browser viewer.
 *
 * Supported production path: password-derived video key (no forward secrecy).
 * When the local web-gateway is started with `--device-password` /
 * `LUMINA_DEVICE_PASSWORD`, it completes the **native X25519** handshake with
 * the host and decrypts video before shipping frames to the browser
 * (`e2ee_mode: "gateway-native-fs"`). The browser then receives plaintext
 * packets and does not need a browser-side decryptor.
 *
 * Experimental: optional browser P-256 ECDHE (not native parity) remains in
 * crypto.js for future host bridges.
 */

import {
  importSessionKey,
  probeChaCha20Poly1305,
  sessionKeyFromPassword,
  performEcdheHandshake,
} from "./crypto.js";

/**
 * @typedef {Object} GatewayE2eeState
 * @property {CryptoKey|null} sessionCryptoKey
 * @property {CryptoKey|null} audioCryptoKey
 * @property {CryptoKey|null} controlCryptoKey
 * @property {boolean} e2eeReady
 * @property {boolean} ecdheActive
 * @property {string|null} e2eeMode
 * @property {((text: string) => void)|null} handshakeResolve
 */

/**
 * Apply gateway_ready / connected E2EE mode signaling.
 * @param {object} data JSON event
 * @param {GatewayE2eeState} state
 * @param {{ getPassword: () => string, setStatus: (t: string, tone?: string) => void }} ui
 */
export async function applyGatewayE2eeEvent(data, state, ui) {
  if (data.e2ee_mode) {
    state.e2eeMode = data.e2ee_mode;
  }
  if (data.type === "gateway_ready" && data.e2ee && !state.ecdheActive) {
    if (data.e2ee_mode === "gateway-native-fs") {
      // Gateway terminated native FS handshake and will decrypt video for us.
      state.sessionCryptoKey = null;
      state.e2eeReady = true;
      ui.setStatus(`Gateway ready · native FS E2EE · ${data.host ?? "host"}`, "ok");
      return;
    }
    const password = ui.getPassword().trim();
    if (password) {
      try {
        await preparePasswordE2ee(password, state);
      } catch (error) {
        console.warn("e2ee init failed", error);
        ui.setStatus("Encrypted stream setup failed", "error");
      }
    } else {
      console.warn("gateway E2EE requires the device password (or gateway --device-password)");
    }
  }
  if (data.type === "connected" && data.e2ee_mode === "gateway-native-fs") {
    state.e2eeReady = true;
    ui.setStatus("Connected · native FS (gateway)", "ok");
  }
}

/**
 * Password-derived ChaCha20-Poly1305 video key (supported browser path).
 * @param {string} password
 * @param {GatewayE2eeState} state
 */
export async function preparePasswordE2ee(password, state) {
  if (!(await probeChaCha20Poly1305())) {
    throw new Error("Browser lacks ChaCha20-Poly1305 support");
  }
  const sessionKey = await sessionKeyFromPassword(password);
  state.sessionCryptoKey = await importSessionKey(sessionKey);
  state.e2eeReady = true;
  state.e2eeMode = state.e2eeMode || "password-browser";
}

/**
 * Optional experimental browser P-256 ECDHE (not native X25519 parity).
 * Prefer gateway-native-fs when available.
 *
 * @param {WebSocket} socket
 * @param {GatewayE2eeState} state
 * @param {{ getPassword: () => string, setStatus: (t: string, tone?: string) => void }} ui
 */
export async function attemptExperimentalBrowserEcdhe(socket, state, ui) {
  if (state.e2eeMode === "gateway-native-fs") {
    return;
  }
  const password = ui.getPassword().trim();
  if (!password) {
    console.info("E2EE: no device password — skipping experimental browser ECDHE");
    return;
  }
  if (!(await probeChaCha20Poly1305())) {
    console.info("E2EE: browser lacks ChaCha20-Poly1305 — using password-derived keys");
    return;
  }

  const controlChannel = {
    send: (text) => {
      if (socket.readyState === WebSocket.OPEN) socket.send(text);
    },
    waitForMessage: (timeoutMs) =>
      new Promise((resolve) => {
        const claim = (text) => {
          clearTimeout(timer);
          resolve(text);
        };
        const timer = setTimeout(() => {
          if (state.handshakeResolve === claim) state.handshakeResolve = null;
          resolve(null);
        }, timeoutMs);
        state.handshakeResolve = claim;
      }),
  };

  const keys = await performEcdheHandshake(controlChannel, password);
  if (socket.readyState === WebSocket.CLOSED) return;

  if (keys) {
    state.sessionCryptoKey = keys.videoKey;
    state.audioCryptoKey = keys.audioKey;
    state.controlCryptoKey = keys.controlKey;
    state.ecdheActive = true;
    state.e2eeReady = true;
    state.e2eeMode = "experimental-browser-p256";
    console.info("E2EE: experimental browser ECDHE keys active (not native handshake parity)");
    ui.setStatus("Connected · E2EE (experimental ECDHE)", "ok");
  } else {
    console.info(
      "E2EE: using password-derived keys (supported path; browser ECDHE unavailable)",
    );
  }
}
