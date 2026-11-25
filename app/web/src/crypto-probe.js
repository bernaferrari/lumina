/**
 * Robust ChaCha20-Poly1305 feature detection.
 *
 * `crypto.subtle.decrypt` exists on every browser that ships SubtleCrypto, but
 * Firefox and Safari do NOT implement the ChaCha20-Poly1305 algorithm — so a
 * mere presence check (the old sync `supportsChaCha20Poly1305` in crypto.js) is
 * a false positive and lets the E2EE handshake proceed only to fail mid-stream.
 *
 * This probe actually attempts a ChaCha20-Poly1305 import + decrypt and reports
 * whether the browser can really handle it. It is async (a real feature probe
 * cannot be synchronous under WebCrypto); callers should `await` it before
 * trusting E2EE readiness.
 */

const PROBE_KEY = new Uint8Array(32); // 32 zero bytes is a valid ChaCha20 key

/**
 * @returns {Promise<boolean>} `true` only if the browser can actually perform
 *   ChaCha20-Poly1305 (import + decrypt).
 */
export async function probeChaCha20Poly1305() {
  if (typeof crypto === "undefined" || !crypto.subtle?.importKey || !crypto.subtle?.decrypt) {
    return false;
  }
  try {
    const key = await crypto.subtle.importKey(
      "raw",
      PROBE_KEY,
      { name: "ChaCha20-Poly1305" },
      false,
      ["decrypt"],
    );
    // A too-short/bogus ciphertext exercises the algorithm dispatch path.
    // On supporting browsers this throws OperationError (bad tag/length), NOT
    // NotSupportedError; on Firefox/Safari the importKey above already throws
    // NotSupportedError because the algorithm is unknown.
    await crypto.subtle.decrypt(
      { name: "ChaCha20-Poly1305", iv: new Uint8Array(12) },
      key,
      new Uint8Array(16),
    );
    return true;
  } catch (error) {
    // OperationError => algorithm IS supported, the input was just invalid.
    if (error && typeof error === "object" && "name" in error && error.name === "OperationError") return true;
    // NotSupportedError (or anything else) => ChaCha20-Poly1305 unavailable.
    return false;
  }
}
