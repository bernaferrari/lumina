/**
 * End-to-end encryption for the web viewer.
 *
 * **Password-derived video key (always available):** HKDF-SHA256 with salt
 * "lumina-pw-v1" and info "lumina-v1/video/s2c". Matches
 * `lumina_crypto::password_video_key` on the Rust host path so the relay
 * (which only stores a scrypt hash) cannot derive the key. **No forward secrecy.**
 *
 * **Native FS on WebRTC:** see `native-handshake.js` (X25519 + AuthProof over
 * MSG_HANDSHAKE control frames) — that is the production forward-secret path
 * for browser WAN sessions.
 *
 * Record format: 12-byte nonce || ChaCha20-Poly1305 ciphertext+tag.
 */

const PW_SALT = new TextEncoder().encode("lumina-pw-v1");
const VIDEO_INFO = new TextEncoder().encode("lumina-v1/video/s2c");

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

/** @param {string} certB64 */
export function certDerFromBase64(certB64) {
  const binary = atob(certB64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

/**
 * Import a 32-byte session key. Returns a SessionKeyHandle (WebCrypto or raw JS).
 * Kept name `importSessionKey` for call-site compatibility; value is opaque.
 * @param {Uint8Array | ArrayBuffer} rawKey
 * @returns {Promise<import("./session-key.js").SessionKeyHandle>}
 */
export async function importSessionKey(rawKey) {
  const { importSessionKeyHandle } = await import("./session-key.js");
  return importSessionKeyHandle(rawKey);
}

/**
 * Decrypt a host-produced video record (12-byte nonce prefix || ciphertext).
 * Uses WebCrypto ChaCha20-Poly1305 when available; otherwise pure-JS fallback.
 * @param {import("./session-key.js").SessionKeyHandle | CryptoKey} cryptoKey
 * @param {ArrayBuffer | Uint8Array} blob
 * @param {any} [packet]
 * @returns {Promise<Uint8Array>} plaintext (empty for empty/trivial input)
 */
export async function decryptVideoPayload(cryptoKey, blob, packet) {
  const { decryptWithSessionKey } = await import("./session-key.js");
  const aad = packet ? (await import("./protocol.js")).authenticatedVideoHeader(packet) : new Uint8Array(0);
  return decryptWithSessionKey(cryptoKey, blob, aad);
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
