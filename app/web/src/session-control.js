/**
 * Control-frame / input send helpers for the web viewer (extracted from app.js).
 */

import { encodeControlInput } from "./protocol.js";

/**
 * @param {{ getState: () => object }} deps
 */
export function createSessionControl({ getState }) {
  function sendInput(payload) {
    const state = getState();
    if (state.watchOnly) return;
    if (state.transport === "relay" && state.webrtc) {
      state.webrtc.sendControl(encodeControlInput(payload));
      return;
    }
    if (state.socket && state.socket.readyState === WebSocket.OPEN) {
      state.socket.send(payload);
    }
  }

  function sendControlFrame(buffer) {
    const state = getState();
    if (state.transport === "relay" && state.webrtc) {
      return state.webrtc.sendControl(buffer);
    }
    if (state.socket && state.socket.readyState === WebSocket.OPEN) {
      state.socket.send(buffer);
      return true;
    }
    return false;
  }

  function isWatchOnly() {
    return Boolean(getState().watchOnly);
  }

  function setWatchOnly(enabled) {
    getState().watchOnly = Boolean(enabled);
    return getState().watchOnly;
  }

  function toggleWatchOnly() {
    const state = getState();
    state.watchOnly = !state.watchOnly;
    return state.watchOnly;
  }

  return {
    sendInput,
    sendControlFrame,
    isWatchOnly,
    setWatchOnly,
    toggleWatchOnly,
  };
}
