/**
 * Gateway WebSocket E2EE helpers for the browser viewer.
 *
 * Supported production paths:
 * - **gateway-native-fs**: local web-gateway completes native X25519 with the
 *   host and decrypts video before WebSocket delivery.
 * - **password-browser**: browser derives ChaCha20-Poly1305 video key from the
 *   device password (or wormhole session secret) via HKDF.
 *
 * Relay WAN FS uses the WebRTC control-channel X25519 handshake in webrtc.js /
 * native-handshake.js (not this module).
 */

import {
  importSessionKey,
  sessionKeyFromPassword,
} from "./crypto.js";

/**
 * @typedef {Object} GatewayE2eeState
 * @property {unknown} sessionCryptoKey SessionKeyHandle or null
 * @property {unknown} audioCryptoKey
 * @property {unknown} controlCryptoKey
 * @property {boolean} e2eeReady
 * @property {boolean} ecdheActive
 * @property {string|null} e2eeMode
 * @property {((text: string) => void)|null} handshakeResolve
 */

/**
 * Apply gateway_ready / connected E2EE mode signaling.
 * @param {Record<string, any>} data JSON event
 * @param {GatewayE2eeState} state
 * @param {{ getPassword: () => string, setStatus: (t: string, tone?: string) => void, isCurrent?: () => boolean }} ui
 */
export async function applyGatewayE2eeEvent(data, state, ui) {
  const isCurrent = ui.isCurrent ?? (() => true);
  if (!isCurrent()) return;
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
    const password = ui.getPassword();
    if (password) {
      try {
        await preparePasswordE2ee(password, state, isCurrent);
      } catch (error) {
        console.warn("e2ee init failed", error);
        if (isCurrent()) ui.setStatus("Encrypted stream setup failed", "error");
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
export async function preparePasswordE2ee(password, state, isCurrent = () => true) {
  // importSessionKey selects WebCrypto or pure-JS ChaCha20-Poly1305 automatically.
  const sessionKey = await sessionKeyFromPassword(password);
  const imported = await importSessionKey(sessionKey);
  if (!isCurrent()) return;
  state.sessionCryptoKey = imported;
  state.e2eeReady = true;
  state.e2eeMode = state.e2eeMode || "password-browser";
}
