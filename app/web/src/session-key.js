/**
 * Session key handle: WebCrypto CryptoKey when available, else raw 32-byte key
 * for the pure-JS ChaCha20-Poly1305 path (Firefox / Safari).
 */

import { decryptVideoRecordJs } from "./chacha20-poly1305.js";
import { probeChaCha20Poly1305 } from "./crypto-probe.js";

/** @typedef {{ kind: 'webcrypto', key: CryptoKey } | { kind: 'raw', key: Uint8Array }} SessionKeyHandle */

// The key object owns receive ordering. Serializing WebCrypto operations prevents
// two asynchronous decrypts from admitting the same sequence before either commits.
const receiveStates = new WeakMap();

/** @type {Promise<boolean> | null} */
let webcryptoChaCha = null;

/**
 * @returns {Promise<boolean>}
 */
export async function hasWebCryptoChaCha() {
  if (webcryptoChaCha == null) {
    webcryptoChaCha = probeChaCha20Poly1305();
  }
  return webcryptoChaCha;
}

/**
 * Import a 32-byte raw session key for decrypt.
 * @param {Uint8Array | ArrayBuffer} rawKey
 * @returns {Promise<SessionKeyHandle>}
 */
export async function importSessionKeyHandle(rawKey) {
  const bytes = rawKey instanceof Uint8Array
    ? new Uint8Array(rawKey)
    : new Uint8Array(rawKey);
  if (bytes.length !== 32) {
    throw new Error(`session key must be 32 bytes (got ${bytes.length})`);
  }
  if (await hasWebCryptoChaCha()) {
    const key = await crypto.subtle.importKey(
      "raw",
      bytes,
      { name: "ChaCha20-Poly1305" },
      false,
      ["decrypt"],
    );
    return { kind: "webcrypto", key };
  }
  // Copy so callers can zero their buffer later without breaking decrypt.
  return { kind: "raw", key: new Uint8Array(bytes) };
}

/**
 * Decrypt nonce(12)||ciphertext||tag using the session key handle.
 * @param {SessionKeyHandle | CryptoKey | null | undefined} handle
 * @param {ArrayBuffer | Uint8Array} blob
 * @param {Uint8Array} [aad]
 * @returns {Promise<Uint8Array>}
 */
export async function decryptWithSessionKey(handle, blob, aad = new Uint8Array(0)) {
  if (!handle || typeof handle !== "object") throw new Error("missing session key");
  const record = blob instanceof Uint8Array ? new Uint8Array(blob) : new Uint8Array(blob ?? 0);
  if (record.byteLength < 29) throw new Error("Nonempty authenticated video record required");
  if (record.subarray(0, 4).some(byte => byte !== 0)) throw new Error("Invalid video nonce");
  const sequence = new DataView(record.buffer, record.byteOffset, 12).getBigUint64(4, true);
  let state = receiveStates.get(handle);
  if (!state) {
    state = { highest: null, tail: Promise.resolve() };
    receiveStates.set(handle, state);
  }
  const operation = state.tail.then(async () => {
    if (state.highest !== null && sequence <= state.highest) throw new Error("Video replay rejected");
    const plaintext = await decryptRecord(handle, record, new Uint8Array(aad));
    state.highest = sequence; // Failed authentication must not consume a valid record.
    return plaintext;
  });
  state.tail = operation.then(() => undefined, () => undefined);
  return operation;
}

/**
 * @param {SessionKeyHandle | CryptoKey} handle
 * @param {Uint8Array} blob
 * @param {Uint8Array<ArrayBuffer>} aad
 */
async function decryptRecord(handle, blob, aad) {
  if (!handle) {
    throw new Error("missing session key");
  }
  if (!blob || blob.byteLength < 28) throw new Error("Authenticated video record required");

  if ("kind" in handle && handle.kind === "webcrypto") {
    const view = /** @type {ArrayBuffer} */ (blob.buffer);
    const offset = blob.byteOffset ?? 0;
    const length = blob.byteLength ?? blob.length;
    const nonce = new Uint8Array(view, offset, 12);
    const ciphertext = new Uint8Array(view, offset + 12, length - 12);
    const plain = await crypto.subtle.decrypt(
      { name: "ChaCha20-Poly1305", iv: nonce, additionalData: aad },
      handle.key,
      ciphertext,
    );
    return new Uint8Array(plain);
  }

  if ("kind" in handle && handle.kind === "raw") {
    return decryptVideoRecordJs(handle.key, blob, aad);
  }

  throw new Error("unknown session key handle");
}
