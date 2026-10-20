/** Held input belongs to the connection that accepted the press, including its release. */
export function createHeldInput({ captureTransport, keyEvent, mouseButton }) {
  const keys = new Map();
  const buttons = new Map();

  function press(map, id, code, encode) {
    const existing = map.get(id);
    if (existing?.owner.isCurrent()) return existing.owner.sendInput(encode(code, true));
    const owner = captureTransport();
    if (!owner.sendInput(encode(code, true))) return false;
    map.set(id, { code, owner });
    return true;
  }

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
    pressKey: (id, code) => press(keys, id, code, keyEvent),
    releaseKey: id => release(keys, id, keyEvent),
    pressButton: (id, code) => press(buttons, id, code, mouseButton),
    releaseButton: id => release(buttons, id, mouseButton),
    releaseAll,
  };
}
