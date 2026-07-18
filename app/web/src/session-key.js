/**
 * Session key handle: WebCrypto CryptoKey when available, else raw 32-byte key
 * for the pure-JS ChaCha20-Poly1305 path (Firefox / Safari).
 */

import { decryptVideoRecordJs } from "./chacha20-poly1305.js";
import { probeChaCha20Poly1305 } from "./crypto-probe.js";

/** @typedef {{ kind: 'webcrypto', key: CryptoKey } | { kind: 'raw', key: Uint8Array }} SessionKeyHandle */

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
    ? rawKey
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
 * @returns {Promise<Uint8Array>}
 */
export async function decryptWithSessionKey(handle, blob) {
  if (!handle) {
    throw new Error("missing session key");
  }
  if (!blob || blob.byteLength < 13) {
    return new Uint8Array(0);
  }

  // Legacy CryptoKey path (callers that still hold a bare CryptoKey).
  if (typeof CryptoKey !== "undefined" && handle instanceof CryptoKey) {
    const view = blob instanceof ArrayBuffer ? blob : blob.buffer;
    const offset = blob.byteOffset ?? 0;
    const length = blob.byteLength ?? blob.length;
    const nonce = new Uint8Array(view, offset, 12);
    const ciphertext = new Uint8Array(view, offset + 12, length - 12);
    const plain = await crypto.subtle.decrypt(
      { name: "ChaCha20-Poly1305", iv: nonce },
      handle,
      ciphertext,
    );
    return new Uint8Array(plain);
  }

  if (handle.kind === "webcrypto") {
    const view = blob instanceof ArrayBuffer ? blob : blob.buffer;
    const offset = blob.byteOffset ?? 0;
    const length = blob.byteLength ?? blob.length;
    const nonce = new Uint8Array(view, offset, 12);
    const ciphertext = new Uint8Array(view, offset + 12, length - 12);
    const plain = await crypto.subtle.decrypt(
      { name: "ChaCha20-Poly1305", iv: nonce },
      handle.key,
      ciphertext,
    );
    return new Uint8Array(plain);
  }

  if (handle.kind === "raw") {
    const record = blob instanceof Uint8Array
      ? blob
      : new Uint8Array(blob);
    return decryptVideoRecordJs(handle.key, record);
  }

  throw new Error("unknown session key handle");
}
