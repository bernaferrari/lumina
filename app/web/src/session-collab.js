/**
 * Collaboration cursors + participant helpers for the web viewer (extracted from app.js).
 */

import { encodeControlCollabCursor } from "./protocol.js";
import { makeParticipantId } from "./session-state.js";

/**
 * @param {{
 *   getEls: () => any,
 *   getState: () => any,
 *   getSessionUi: () => any,
 *   getStream: () => any,
 *   sendControlFrame: (buffer: ArrayBuffer) => boolean,
 *   participantId?: string,
 *   participantName?: string,
 * }} deps
 */
export function createSessionCollab({
  getEls,
  getState,
  getSessionUi,
  getStream,
  sendControlFrame,
  participantId = makeParticipantId(),
  participantName = "Web viewer",
}) {
  let collabEnabled = false;
  /** @type {Map<string, { marker: HTMLDivElement, label: HTMLSpanElement }>} */
  const markers = new Map();

  function frameLayout() {
    const els = getEls();
    const stream = getStream();
    const rect = els.canvas.getBoundingClientRect();
    if (stream.frameWidth && typeof stream.layout === "function") return stream.layout(rect.width, rect.height);
    const frameWidth = stream.frameWidth || rect.width;
    const frameHeight = stream.frameHeight || rect.height;
    const scale = Math.min(rect.width / frameWidth, rect.height / frameHeight);
    const drawW = frameWidth * scale;
    const drawH = frameHeight * scale;
    return {
      offsetX: (rect.width - drawW) / 2,
      offsetY: (rect.height - drawH) / 2,
      drawW,
      drawH,
    };
  }

  function renderCollabCursors() {
    const els = getEls();
    if (!els.collabCursors) return;
    const cursors = getSessionUi().collabCursors;
    for (const [id, { marker }] of markers) {
      if (!cursors.get(id)?.active) {
        marker.remove();
        markers.delete(id);
      }
    }
    if (!cursors.size) return;
    const layout = frameLayout();
    for (const [id, cursor] of cursors) {
      if (!cursor.active) continue;
      let entry = markers.get(id);
      if (!entry) {
        const marker = document.createElement("div");
        marker.className = "collab-cursor";
        const dot = document.createElement("span");
        dot.className = "collab-cursor-dot";
        marker.appendChild(dot);
        const label = document.createElement("span");
        label.className = "collab-cursor-label";
        marker.appendChild(label);
        entry = { marker, label };
        markers.set(id, entry);
        els.collabCursors.appendChild(marker);
      }
      const { marker, label } = entry;
      marker.style.left = `${layout.offsetX + cursor.x * layout.drawW}px`;
      marker.style.top = `${layout.offsetY + cursor.y * layout.drawH}px`;
      if (label.textContent !== cursor.name) label.textContent = cursor.name;
    }
  }

  /** @param {any} event */
  function applyCollabCursorEvent(event) {
    const sessionUi = getSessionUi();
    const id = event.participant_id || "unknown";
    if (!event.active) {
      sessionUi.collabCursors.delete(id);
    } else {
      sessionUi.collabCursors.set(id, {
        participant_id: id,
        name: event.name || "Collaborator",
        x: Number(event.x ?? 0),
        y: Number(event.y ?? 0),
        active: true,
      });
    }
    renderCollabCursors();
  }

  /** @param {any} event */
  function applyCollabParticipantEvent(event) {
    if (!event.joined && event.participant_id) {
      getSessionUi().collabCursors.delete(event.participant_id);
      renderCollabCursors();
    }
  }

  function clearCollabCursors() {
    getSessionUi().collabCursors.clear();
    renderCollabCursors();
  }

  /**
   * @param {number} clientX
   * @param {number} clientY
   * @param {boolean} active
   */
  function reportCollabCursor(clientX, clientY, active) {
    if (!collabEnabled) return;
    const state = getState();
    if (state.transport === "relay" && !state.webrtc) return;
    if (state.transport === "gateway" && state.socket?.readyState !== WebSocket.OPEN) return;
    const stream = getStream();
    const mapped = stream.mapEventNormalized?.(clientX, clientY);
    if (!mapped) {
      if (!active) {
        sendControlFrame(
          encodeControlCollabCursor({
            participant_id: participantId,
            name: participantName,
            x: 0,
            y: 0,
            active: false,
          }),
        );
      }
      return;
    }
    sendControlFrame(
      encodeControlCollabCursor({
        participant_id: participantId,
        name: participantName,
        x: mapped.x,
        y: mapped.y,
        active,
      }),
    );
  }

  /** @param {boolean} enabled */
  function setCollabEnabled(enabled) {
    const next = Boolean(enabled);
    if (collabEnabled && !next) reportCollabCursor(0, 0, false);
    collabEnabled = next;
    return collabEnabled;
  }

  function toggleCollabEnabled() {
    return setCollabEnabled(!collabEnabled);
  }

  function isCollabEnabled() {
    return collabEnabled;
  }

  return {
    frameLayout,
    renderCollabCursors,
    applyCollabCursorEvent,
    applyCollabParticipantEvent,
    clearCollabCursors,
    reportCollabCursor,
    setCollabEnabled,
    toggleCollabEnabled,
    isCollabEnabled,
    get collabEnabled() {
      return collabEnabled;
    },
    set collabEnabled(value) {
      setCollabEnabled(value);
    },
    participantId,
    participantName,
  };
}
