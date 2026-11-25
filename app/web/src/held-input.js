/**
 * Held input belongs to the connection that accepted the press, including its release.
 * @param {{
 *   captureTransport: () => { isCurrent: () => boolean, sendInput: (payload: string) => boolean },
 *   keyEvent: (code: number, pressed: boolean) => string,
 *   mouseButton: (button: number, pressed: boolean) => string,
 * }} deps
 */
export function createHeldInput({ captureTransport, keyEvent, mouseButton }) {
  /** @type {Map<string | number, { code: number, owner: { isCurrent: () => boolean, sendInput: (payload: string) => boolean } }>} */
  const keys = new Map();
  /** @type {Map<string | number, { code: number, owner: { isCurrent: () => boolean, sendInput: (payload: string) => boolean } }>} */
  const buttons = new Map();

  /**
   * @param {Map<string | number, { code: number, owner: { isCurrent: () => boolean, sendInput: (payload: string) => boolean } }>} map
   * @param {string | number} id
   * @param {number} code
   * @param {(code: number, pressed: boolean) => string} encode
   */
  function press(map, id, code, encode) {
    const existing = map.get(id);
    if (existing?.owner.isCurrent()) return existing.owner.sendInput(encode(code, true));
    const owner = captureTransport();
    if (!owner.sendInput(encode(code, true))) return false;
    map.set(id, { code, owner });
    return true;
  }

  /**
   * @param {Map<string | number, { code: number, owner: { isCurrent: () => boolean, sendInput: (payload: string) => boolean } }>} map
   * @param {string | number} id
   * @param {(code: number, pressed: boolean) => string} encode
   */
  function release(map, id, encode) {
    const held = map.get(id);
    if (!held) return;
    map.delete(id);
    // Both modifier keys and multiple pointers may map to the same host code.
    if ([...map.values()].some(other => other.code === held.code && other.owner.isCurrent())) return;
    held.owner.sendInput(encode(held.code, false));
  }

  function releaseAll() {
    for (const id of keys.keys()) release(keys, id, keyEvent);
    for (const id of buttons.keys()) release(buttons, id, mouseButton);
  }

  return {
    /** @param {string | number} id @param {number} code */
    pressKey: (id, code) => press(keys, id, code, keyEvent),
    /** @param {string | number} id */
    releaseKey: (id) => release(keys, id, keyEvent),
    /** @param {string | number} id @param {number} code */
    pressButton: (id, code) => press(buttons, id, code, mouseButton),
    /** @param {string | number} id */
    releaseButton: (id) => release(buttons, id, mouseButton),
    releaseAll,
  };
}
