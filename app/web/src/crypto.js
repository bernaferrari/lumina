/**
 * End-to-end encryption for the web viewer, aligned with rust/lumina-crypto.
 *
 * Key model: the video channel key is derived from the shared device password
 * via HKDF-SHA256 (salt "lumina-flex-pw-v1", info "lumina-flex-v1/video/s2c").
 * This matches `lumina_crypto::password_video_key` on the Rust relay-host path,
 * so the relay (which only ever stores the password's scrypt hash) cannot
 * derive the key — real end-to-end confidentiality for the browser viewer.
 *
 * Record format: 12-byte nonce || ChaCha20-Poly1305 ciphertext+tag (the nonce
 * is a monotonic per-channel counter produced by the host Encryptor).
 */

const PW_SALT = new TextEncoder().encode("lumina-flex-pw-v1");
const VIDEO_INFO = new TextEncoder().encode("lumina-flex-v1/video/s2c");

/**
 * Derive the 32-byte video channel key from the shared device password.
 * @param {string} password
 * @returns {Promise<Uint8Array>}
 */
export async function sessionKeyFromPassword(password) {
  const baseKey = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(password),
    "HKDF",
    false,
    ["deriveBits"],
  );
  const bits = await crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt: PW_SALT, info: VIDEO_INFO },
    baseKey,
    256,
  );
  return new Uint8Array(bits);
}

export function certDerFromBase64(certB64) {
  const binary = atob(certB64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

export async function importSessionKey(rawKey) {
  return crypto.subtle.importKey("raw", rawKey, { name: "ChaCha20-Poly1305" }, false, ["decrypt"]);
}

/**
 * Decrypt a host-produced video record (12-byte nonce prefix || ciphertext).
 * @returns {Promise<Uint8Array>} plaintext (empty for empty/trivial input)
 */
export async function decryptVideoPayload(cryptoKey, blob) {
  if (!blob || blob.byteLength < 13) {
    return new Uint8Array(0);
  }
  const view = blob instanceof ArrayBuffer ? blob : blob.buffer;
  const offset = blob.byteOffset ?? 0;
  const length = blob.byteLength ?? blob.length;
  const nonce = new Uint8Array(view, offset, 12);
  const ciphertext = new Uint8Array(view, offset + 12, length - 12);
  const plain = await crypto.subtle.decrypt(
    { name: "ChaCha20-Poly1305", iv: nonce },
    cryptoKey,
    ciphertext,
  );
  return new Uint8Array(plain);
}

/**
 * Synchronous capability hint (checks WebCrypto + ChaCha20-Poly1305 presence).
 * For a real per-browser probe that avoids false positives on Firefox/Safari,
 * use `probeChaCha20Poly1305()` from crypto-probe.js (async, attempts a real op).
 */
export function supportsChaCha20Poly1305() {
  return typeof crypto !== "undefined" && typeof crypto.subtle?.decrypt === "function";
}

// Re-export the robust async probe so callers can import it from crypto.js.
export { probeChaCha20Poly1305 } from "./crypto-probe.js";
