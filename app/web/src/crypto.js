/**
 * End-to-end encryption for the web viewer.
 *
 * **Primary model (always available):** the video channel key is derived from the
 * shared device password via HKDF-SHA256 (salt "lumina-flex-pw-v1", info
 * "lumina-flex-v1/video/s2c"). This matches `lumina_crypto::password_video_key`
 * on the Rust host path, so the relay (which only stores a scrypt hash) cannot
 * derive the key. This path has **no forward secrecy** — compromise of the
 * device password recovers past web-session video keys.
 *
 * **Optional experimental upgrade:** {@link performEcdheHandshake} attempts a
 * browser P-256 ECDHE over a JSON control channel. It is **not** the same
 * protocol as native X25519 `lumina-crypto::handshake` (different curve, no
 * mutual AuthProof, no transcript binding). Hosts that only speak the native
 * handshake will not complete it; the viewer then stays on the password key.
 * Do not treat a successful browser ECDHE as equivalent to native E2EE until a
 * shared cross-platform handshake is implemented end-to-end.
 *
 * Record format: 12-byte nonce || ChaCha20-Poly1305 ciphertext+tag.
 */

import { decodeServerHello, encodeClientHello } from "./protocol.js";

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
 * @returns {Promise<Uint8Array>} plaintext (empty for empty/trivial input)
 */
export async function decryptVideoPayload(cryptoKey, blob) {
  const { decryptWithSessionKey } = await import("./session-key.js");
  return decryptWithSessionKey(cryptoKey, blob);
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
// --- Experimental browser ECDHE (NOT native parity) -------------------------
//
// Optional upgrade: ephemeral P-256 ECDHE over JSON control messages so a
// future host bridge can offer forward-secret web sessions. This is **not**
// wire-compatible with rust/lumina-crypto::handshake (X25519 + AuthProof +
// transcript). Until hosts implement the matching P-256 JSON responder (or the
// browser speaks X25519 frames), performEcdheHandshake times out and callers
// keep the password-derived key — which is the supported production path.

// HKDF-SHA256 info labels — identical to rust/lumina-crypto::keys
// (LABEL_VIDEO_S2C / LABEL_AUDIO_S2C / LABEL_CTRL_S2C). Each AEAD channel gets
// its own 32-byte key so independent monotonic nonce counters never collide.
const ECDHE_VIDEO_INFO = new TextEncoder().encode("lumina-flex-v1/video/s2c");
const ECDHE_AUDIO_INFO = new TextEncoder().encode("lumina-flex-v1/audio/s2c");
const ECDHE_CONTROL_INFO = new TextEncoder().encode("lumina-flex-v1/ctrl/s2c");

/** 3-second ceiling for the ServerHello, matching the host-side wait window. */
const ECDHE_HELLO_TIMEOUT_MS = 3000;

/**
 * Base64-encode an ArrayBuffer or typed array.
 * @param {ArrayBuffer | Uint8Array} bytes
 * @returns {string}
 */
function bytesToBase64(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = "";
  for (let i = 0; i < view.length; i += 1) {
    binary += String.fromCharCode(view[i]);
  }
  return btoa(binary);
}

/**
 * Decode a base64 string into a fresh Uint8Array.
 * @param {string} b64
 * @returns {Uint8Array}
 */
function base64ToBytes(b64) {
  const binary = atob(b64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

/**
 * Derive a 32-byte channel key from an ECDHE shared secret bound to the shared
 * credential, using HKDF-SHA256. Mirrors the Rust derivation in
 * `SessionSecret::derive` + `SessionSecret::key`: HKDF-Extract with the ECDHE
 * shared secret as the salt and the credential (device password) as the input
 * keying material, then HKDF-Expand with the channel label as `info`.
 *
 * An attacker who observes the whole handshake but does not know the credential
 * (e.g. a relaying MITM that only ever stores the password's scrypt hash) cannot
 * reproduce the PRK and therefore cannot derive any channel key.
 *
 * @param {Uint8Array} sharedSecret 32-byte ECDH shared secret.
 * @param {string} credential       Device password / access code ("" for none).
 * @param {Uint8Array} info         Channel label (e.g. ECDHE_VIDEO_INFO).
 * @returns {Promise<Uint8Array>} 32-byte channel key.
 */
export async function deriveEcdheChannelKey(sharedSecret, credential, info) {
  const ikm = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(credential),
    "HKDF",
    false,
    ["deriveBits"],
  );
  const bits = await crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt: sharedSecret, info },
    ikm,
    256,
  );
  return new Uint8Array(bits);
}

/**
 * Control-channel adapter contract used by {@link performEcdheHandshake}.
 * @typedef {Object} EcdheControlChannel
 * @property {(text: string) => void} send Emit a text message over the channel.
 * @property {(timeoutMs: number) => Promise<string | null>} waitForMessage
 *   Resolve the next inbound text message, or `null` on timeout / channel loss.
 */

/**
 * Run a P-256 ECDHE key agreement over a JSON control channel and derive
 * per-channel ChaCha20-Poly1305 keys (video / audio / control).
 *
 * Flow:
 *   1. Generate an ephemeral P-256 keypair.
 *   2. Send `{type:"client_hello", publicKey}` (SPKI, base64).
 *   3. Wait ≤ 3 s for `{type:"server_hello", publicKey}`.
 *   4. ECDH → shared secret; HKDF-SHA256 → three 32-byte channel keys.
 *   5. Import each as a ChaCha20-Poly1305 key.
 *
 * @param {EcdheControlChannel} controlChannel
 * @param {string} password Device password / access code mixed into HKDF-Extract.
 * @returns {Promise<{videoKey: CryptoKey, audioKey: CryptoKey, controlKey: CryptoKey} | null>}
 *   `null` when the handshake does not complete (timeout, malformed reply, or
 *   missing ChaCha20-Poly1305 support) — the caller then falls back to the
 *   password-derived key.
 */
export async function performEcdheHandshake(controlChannel, password) {
  try {
    // 1. Ephemeral P-256 ECDH keypair (forward secrecy).
    const keyPair = await crypto.subtle.generateKey(
      { name: "ECDH", namedCurve: "P-256" },
      true,
      ["deriveBits"],
    );

    // 2. Announce our public key (SPKI, base64) as a ClientHello.
    const spki = await crypto.subtle.exportKey("spki", keyPair.publicKey);
    controlChannel.send(encodeClientHello(bytesToBase64(spki)));

    // 3. Await the host ServerHello (3 s ceiling).
    const raw = await controlChannel.waitForMessage(ECDHE_HELLO_TIMEOUT_MS);
    const serverHello = raw ? decodeServerHello(raw) : null;
    if (!serverHello) return null;

    // 4. Import the host public key and compute the ECDHE shared secret.
    const serverPublicKey = await crypto.subtle.importKey(
      "spki",
      base64ToBytes(serverHello.publicKey),
      { name: "ECDH", namedCurve: "P-256" },
      false,
      [],
    );
    const sharedBits = await crypto.subtle.deriveBits(
      { name: "ECDH", public: serverPublicKey },
      keyPair.privateKey,
      256,
    );
    const sharedSecret = new Uint8Array(sharedBits);

    // 5. HKDF-SHA256 → per-channel keys (same labels as Rust), imported as
    //    ChaCha20-Poly1305 keys ready for decryptVideoPayload etc.
    const credential = password ?? "";
    const [videoRaw, audioRaw, controlRaw] = await Promise.all([
      deriveEcdheChannelKey(sharedSecret, credential, ECDHE_VIDEO_INFO),
      deriveEcdheChannelKey(sharedSecret, credential, ECDHE_AUDIO_INFO),
      deriveEcdheChannelKey(sharedSecret, credential, ECDHE_CONTROL_INFO),
    ]);

    return {
      videoKey: await importSessionKey(videoRaw),
      audioKey: await importSessionKey(audioRaw),
      controlKey: await importSessionKey(controlRaw),
    };
  } catch (error) {
    // Any crypto/transport failure (bad key, missing ChaCha20, channel closed)
    // means we cannot complete ECDHE — signal the caller to use the fallback.
    console.warn("ECDHE handshake failed, falling back to password key", error);
    return null;
  }
}
