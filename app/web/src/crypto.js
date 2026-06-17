/**
 * E2EE aligned with rust/lumina-crypto session.rs + cipher.rs
 * Session key = SHA-256(host_cert_der)[0..32]
 * Payload = 12-byte nonce || ChaCha20-Poly1305 ciphertext
 */

export async function sessionKeyFromCert(certDer) {
  const bytes = certDer instanceof ArrayBuffer ? new Uint8Array(certDer) : certDer;
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return new Uint8Array(digest).slice(0, 32);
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
  return crypto.subtle.importKey(
    "raw",
    rawKey,
    { name: "ChaCha20-Poly1305" },
    false,
    ["decrypt"],
  );
}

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

export function supportsChaCha20Poly1305() {
  return typeof crypto !== "undefined" && typeof crypto.subtle?.decrypt === "function";
}