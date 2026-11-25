/**
 * A draft belongs to the transport on which its editor was opened.
 * @param {{
 *   captureTransport: () => { isCurrent: () => boolean, sendInput: (payload: string) => boolean },
 *   canSend: () => boolean,
 *   encode: (value: string) => string,
 * }} deps
 */
export function createTextDraft({ captureTransport, canSend, encode }) {
  /** @type {{ isCurrent: () => boolean, sendInput: (payload: string) => boolean } | null} */
  let owner = null;
  return {
    /** @param {string} value */
    open(value) {
      if (!owner || !value) owner = captureTransport();
    },
    useCurrentConnection() { owner = captureTransport(); },
    /** @param {string} value */
    send(value) {
      if (!value) return { sent: false, message: "Enter text to send." };
      if (!owner?.isCurrent()) return { sent: false, stale: true, message: "This draft belongs to an earlier connection. Check the computer shown below, then choose Use this connection to retry without losing your text." };
      if (!canSend()) return { sent: false, message: "Turn off Watch only to send this draft." };
      if (!owner.sendInput(encode(value))) return { sent: false, message: "Text was not sent. Your draft is kept here. Retry when the connection is ready." };
      owner = null;
      return { sent: true, message: "" };
    },
  };
}
