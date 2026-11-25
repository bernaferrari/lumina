/**
 * Display picker helpers for the web viewer (extracted from app.js).
 */

import { encodeControlSelectDisplay } from "./protocol.js";

/**
 * @param {{
 *   getEls: () => any,
 *   getSessionUi: () => any,
 *   sendControlFrame: (buffer: ArrayBuffer) => boolean,
 *   setStatus: (text: string, tone?: string) => void,
 *   releaseInput?: () => void,
 * }} deps
 */
export function createSessionDisplays({
  getEls,
  getSessionUi,
  sendControlFrame,
  setStatus,
  releaseInput = () => {},
}) {
  /** @type {number | null} */
  let selectedDisplayIndex = null;
  let nextRequestId = 0;
  /** @type {{ index: number, requestId: number, timeout: ReturnType<typeof setTimeout> } | null} */
  let pending = null;

  function clearPending() {
    if (pending) clearTimeout(pending.timeout);
    pending = null;
  }

  function updateDisplayButton() {
    const els = getEls();
    const sessionUi = getSessionUi();
    const count = sessionUi.displays.length;
    els.btnDisplay.hidden = count <= 1;
    if (count > 1) {
      const current = sessionUi.displays.find((/** @type {any} */ display) => display.index === selectedDisplayIndex);
      els.btnDisplay.textContent = current?.name ? `Display · ${current.name}` : "Display";
    }
  }

  function renderDisplayPicker() {
    const els = getEls();
    const sessionUi = getSessionUi();
    if (!els.displayList) return;
    els.displayList.innerHTML = "";
    for (const display of sessionUi.displays) {
      const item = document.createElement("li");
      const button = document.createElement("button");
      button.type = "button";
      button.className = "display-option";
      button.setAttribute("aria-pressed", String(display.index === selectedDisplayIndex));
      button.textContent = display.name || `Display ${display.index + 1}`;
      const meta = document.createElement("span");
      meta.className = "display-option-meta";
      meta.textContent = `${display.width}×${display.height}${display.primary ? " · Primary" : ""}`;
      button.appendChild(meta);
      button.addEventListener("click", () => {
        if (selectDisplay(display.index)) els.displayDialog.close();
      });
      item.appendChild(button);
      els.displayList.appendChild(item);
    }
  }

  function renderDisplayDropdown() {
    const els = getEls();
    if (!els.displaySelect) return;
    const sessionUi = getSessionUi();
    const count = sessionUi.displays.length;
    if (count <= 1) {
      els.displaySelect.hidden = true;
      els.displaySelect.innerHTML = "";
      return;
    }
    els.displaySelect.hidden = false;
    els.displaySelect.innerHTML = "";
    if (selectedDisplayIndex === null) {
      const placeholder = document.createElement("option");
      placeholder.value = "";
      placeholder.textContent = "Choose a display";
      placeholder.disabled = true;
      placeholder.selected = true;
      els.displaySelect.appendChild(placeholder);
    }
    for (const display of sessionUi.displays) {
      const option = document.createElement("option");
      option.value = String(display.index);
      option.textContent = display.name || `Display ${display.index + 1}`;
      if (display.width && display.height) {
        option.textContent += ` · ${display.width}×${display.height}`;
      }
      if (display.index === selectedDisplayIndex) option.selected = true;
      els.displaySelect.appendChild(option);
    }
  }

  /** @param {number} index */
  function selectDisplay(index) {
    const sessionUi = getSessionUi();
    const current = sessionUi.displays.find((/** @type {any} */ display) => display.index === index);
    if (!Number.isSafeInteger(index) || index < 0 || !current) {
      renderDisplayDropdown();
      setStatus("That display is no longer available", "error");
      return false;
    }
    if (pending) {
      renderDisplayDropdown();
      return false;
    }
    nextRequestId = nextRequestId === 0xffffffff ? 1 : nextRequestId + 1;
    const requestId = nextRequestId;
    releaseInput();
    if (!sendControlFrame(encodeControlSelectDisplay(index, requestId, current.name))) {
      // Native selects update themselves before their change callback runs.
      // Restore that control too, so it agrees with the unchanged stream.
      renderDisplayDropdown();
      setStatus("Couldn’t switch displays. Try again when connected.", "error");
      return false;
    }
    pending = {
      index,
      requestId,
      timeout: setTimeout(() => {
        clearPending();
        setStatus("The host hasn’t confirmed the display switch.", "error");
      }, 5000),
    };
    renderDisplayDropdown();
    setStatus(`Switching to ${current.name || `display ${index + 1}`}…`);
    return true;
  }

  /** @param {{ request_id: number, index: number, accepted: boolean }} event */
  function applyDisplaySelection({ request_id, index, accepted }) {
    const observation = request_id === 0;
    if (observation) {
      if (pending || accepted !== true) return;
    } else {
      if (!pending || pending.requestId !== request_id || pending.index !== index || typeof accepted !== "boolean") return;
      clearPending();
    }
    const display = getSessionUi().displays.find((/** @type {any} */ item) => item.index === index);
    if (!accepted || !display) {
      setStatus("The host could not select that display.", "error");
      return;
    }
    selectedDisplayIndex = index;
    updateDisplayButton();
    renderDisplayPicker();
    renderDisplayDropdown();
    if (!observation) setStatus(`Selected ${display.name || `display ${index + 1}`}`, "ok");
  }

  /** @param {any[]} displays */
  function applyDisplaysEvent(displays) {
    const sessionUi = getSessionUi();
    sessionUi.displays = displays;
    if (!displays.some((/** @type {any} */ display) => display.index === selectedDisplayIndex)) {
      selectedDisplayIndex = null;
    }
    updateDisplayButton();
    renderDisplayPicker();
    renderDisplayDropdown();
    return displays;
  }

  function clearDisplays() {
    clearPending();
    getSessionUi().displays = [];
    selectedDisplayIndex = null;
    updateDisplayButton();
    renderDisplayPicker();
    renderDisplayDropdown();
  }

  function resetDisplays() {
    clearDisplays();
  }

  return {
    updateDisplayButton,
    renderDisplayPicker,
    renderDisplayDropdown,
    selectDisplay,
    applyDisplaysEvent,
    applyDisplaySelection,
    clearDisplays,
    resetDisplays,
    get selectedDisplayIndex() {
      return selectedDisplayIndex;
    },
  };
}
