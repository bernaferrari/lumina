export function parseVideoPacket(buffer) {
  if (buffer.byteLength < 25) return null;
  const view = new DataView(buffer);
  const magic = String.fromCharCode(
    view.getUint8(0),
    view.getUint8(1),
    view.getUint8(2),
    view.getUint8(3),
  );
  if (magic !== "LMN1") return null;

  const flags = view.getUint8(4);
  const timestampUs = Number(view.getBigUint64(5, true));
  const width = view.getUint32(13, true);
  const height = view.getUint32(17, true);
  const payloadLen = view.getUint32(21, true);
  if (buffer.byteLength < 25 + payloadLen) return null;

  return {
    keyframe: (flags & 0x01) !== 0,
    encrypted: (flags & 0x02) !== 0,
    timestampUs,
    width,
    height,
    payload: buffer.slice(25, 25 + payloadLen),
  };
}

export function mouseMove(x, y) {
  return JSON.stringify({ type: "mouse_move", x, y });
}

export function mouseButton(button, pressed) {
  return JSON.stringify({ type: "mouse_button", button, pressed });
}

export function keyEvent(code, pressed) {
  return JSON.stringify({ type: "key", code, pressed });
}

export function mouseScroll(dx, dy) {
  return JSON.stringify({ type: "mouse_scroll", dx, dy });
}

export function pasteText(text) {
  return JSON.stringify({ type: "paste_text", text });
}

export function textInput(text) {
  return JSON.stringify({ type: "text", text });
}