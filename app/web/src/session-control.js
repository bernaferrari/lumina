/**
 * Control-frame / input send helpers for the web viewer (extracted from app.js).
 */

import { encodeControlInput } from "./protocol.js";

/**
 * @param {{ getState: () => object }} deps
 */
export function createSessionControl({ getState }) {
  // Async work must retain its original endpoint. A later connection may use
  // the same mutable state object, so retaining that object is not sufficient.
  function captureTransport() {
    const state = getState();
    const transport = state.transport;
    const endpoint = transport === "relay" ? state.webrtc : state.socket;
    function isCurrent() {
      const current = getState();
      return Boolean(endpoint && current.connected && current.transport === transport
        && (transport === "relay" ? current.webrtc : current.socket) === endpoint);
    }
    function send(buffer) {
      if (!isCurrent()) return false;
      try {
        if (transport === "relay") return endpoint.sendControl(buffer);
        if (endpoint.readyState !== WebSocket.OPEN) return false;
        endpoint.send(buffer);
        return true;
      } catch {
        return false;
      }
    }
    async function sendDrained(buffer, stillActive = () => true) {
      const allowed = () => isCurrent() && stillActive();
      if (!allowed()) return false;
      try {
        if (transport === "relay") {
          return await endpoint.sendControlWithBackpressure(buffer, allowed);
        }
        return allowed() && send(buffer);
      } catch {
        return false;
      }
    }
    function sendInput(payload) {
      if (!isCurrent()) return false;
      try {
        if (transport === "relay") return endpoint.sendControl(encodeControlInput(payload));
        if (endpoint.readyState !== WebSocket.OPEN) return false;
        endpoint.send(payload);
        return true;
      } catch { return false; }
    }
    return { isCurrent, send, sendDrained, sendInput };
  }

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

  /**
   * Variant of {@link sendControlFrame} that first waits for SCTP backpressure
   * to drain on the WebRTC path. Bulk uploads must use this so the data channel
   * buffer stays bounded; the WebSocket path is unaffected.
   *
   * @param {ArrayBuffer} buffer
   * @returns {Promise<boolean>}
   */
  function sendControlFrameDrained(buffer) {
    const state = getState();
    if (state.transport === "relay" && state.webrtc) {
      return state.webrtc.sendControlWithBackpressure(buffer);
    }
    return Promise.resolve(sendControlFrame(buffer));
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
    sendControlFrameDrained,
    isWatchOnly,
    setWatchOnly,
    toggleWatchOnly,
    captureTransport,
  };
}
