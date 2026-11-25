/**
 * Control-frame / input send helpers for the web viewer (extracted from app.js).
 */

import { encodeControlInput } from "./protocol.js";

/**
 * @param {{ getState: () => any, presentedFrame?: () => number | null }} deps
 */
export function createSessionControl({ getState, presentedFrame = () => null }) {
  // Async work must retain its original endpoint. A later connection may use
  // the same mutable state object, so retaining that object is not sufficient.
  function captureTransport() {
    const state = getState();
    const transport = state.transport;
    const endpoint = transport === "relay" ? state.webrtc : state.socket;
    function ownsEndpoint() {
      const current = getState();
      return Boolean(endpoint && current.transport === transport
        && (transport === "relay" ? current.webrtc : current.socket) === endpoint);
    }
    function isCurrent() {
      return ownsEndpoint() && Boolean(getState().connected);
    }
    /** @param {ArrayBuffer | Uint8Array} buffer */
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
    /**
     * @param {ArrayBuffer | Uint8Array} buffer
     * @param {() => boolean} [stillActive]
     */
    async function sendDrained(buffer, stillActive = () => true) {
      const allowed = () => isCurrent() && stillActive();
      if (!allowed()) return false;
      try {
        if (transport === "relay") {
          return await endpoint.sendControlWithBackpressure(buffer, allowed);
        }
        // WebSocket has no bufferedamountlow event. Keep bulk sends bounded
        // while allowing cancellation/connection replacement to retire the wait.
        while (allowed() && endpoint.readyState === WebSocket.OPEN && endpoint.bufferedAmount > 1_048_576) {
          await new Promise(resolve => setTimeout(resolve, 20));
        }
        return allowed() && send(buffer);
      } catch {
        return false;
      }
    }
    /** @param {string} payload */
    function sendInput(payload) {
      if (!isCurrent()) return false;
      try {
        const stamp = presentedFrame();
        if (stamp !== null && Number.isSafeInteger(stamp) && stamp > 0) {
          payload = payload.trimEnd().slice(0, -1) + `,"presented_frame_us":${stamp}}`;
        }
        if (transport === "relay") return endpoint.sendControl(encodeControlInput(payload));
        if (endpoint.readyState !== WebSocket.OPEN) return false;
        endpoint.send(payload);
        return true;
      } catch { return false; }
    }
    return { ownsEndpoint, isCurrent, send, sendDrained, sendInput };
  }

  /** @param {string} payload */
  function sendInput(payload) {
    if (getState().watchOnly) return false;
    return captureTransport().sendInput(payload);
  }

  /** @param {ArrayBuffer | Uint8Array} buffer */
  function sendControlFrame(buffer) {
    return captureTransport().send(buffer);
  }

  /**
   * Bulk sends keep the endpoint and connection checks across backpressure.
   * @param {ArrayBuffer | Uint8Array} buffer
   */
  function sendControlFrameDrained(buffer) {
    return captureTransport().sendDrained(buffer);
  }

  function isWatchOnly() {
    return Boolean(getState().watchOnly);
  }

  /** @param {boolean} enabled */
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
