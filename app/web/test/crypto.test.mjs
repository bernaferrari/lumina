import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createCipheriv, createDecipheriv, createHmac, webcrypto } from "node:crypto";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import { decryptVideoPayload, importSessionKey, sessionKeyFromPassword } from "../src/crypto.js";

// Shared AEAD parity vector (shared/test-vectors/e2ee.json). It now carries
// only `plaintext`; the record format is nonce(12) || ciphertext || tag(16),
// nonce = 4 zero bytes || u64 little-endian counter (counter = 0). We exercise
// the round-trip with a deterministic 32-byte key, self-consistent across the
// OpenSSL fallback (Node has no WebCrypto ChaCha20) and the WebCrypto path.
const vectors = JSON.parse(
  readFileSync(join(dirname(fileURLToPath(import.meta.url)), "../../../shared/test-vectors/e2ee.json"), "utf8"),
);

const plaintext = new TextEncoder().encode(vectors.plaintext);
const SESSION_KEY = Buffer.alloc(32, 7); // deterministic 32-byte key

async function subtleSupportsChaCha() {
  try {
    await webcrypto.subtle.importKey(
      "raw",
      SESSION_KEY,
      { name: "ChaCha20-Poly1305" },
      false,
      ["decrypt"],
    );
    return true;
  } catch {
    return false;
  }
}

function encryptLikeRustNode(sessionKey, plaintext) {
  const nonce = Buffer.alloc(12);
  nonce.writeUInt32LE(0, 4);
  const cipher = createCipheriv("chacha20-poly1305", sessionKey, nonce, { authTagLength: 16 });
  const body = Buffer.concat([cipher.update(plaintext), cipher.final()]);
  return Buffer.concat([nonce, body, cipher.getAuthTag()]);
}

function decryptLikeRustNode(sessionKey, blob) {
  const nonce = blob.subarray(0, 12);
  const ciphertext = blob.subarray(12);
  const tagStart = ciphertext.length - 16;
  const decipher = createDecipheriv("chacha20-poly1305", sessionKey, nonce, { authTagLength: 16 });
  decipher.setAuthTag(ciphertext.subarray(tagStart));
  return Buffer.concat([decipher.update(ciphertext.subarray(0, tagStart)), decipher.final()]);
}

async function encryptLikeRustWeb(sessionKey, plaintext) {
  const key = await importSessionKey(sessionKey);
  const nonce = new Uint8Array(12);
  new DataView(nonce.buffer).setUint32(4, 0, true);
  const ciphertext = await webcrypto.subtle.encrypt(
    { name: "ChaCha20-Poly1305", iv: nonce },
    key,
    plaintext,
  );
  const blob = new Uint8Array(12 + ciphertext.byteLength);
  blob.set(nonce, 0);
  blob.set(new Uint8Array(ciphertext), 12);
  return blob;
}

if (await subtleSupportsChaCha()) {
  const blob = await encryptLikeRustWeb(SESSION_KEY, plaintext);
  const cryptoKey = await importSessionKey(SESSION_KEY);
  const plain = await decryptVideoPayload(cryptoKey, blob.buffer);
  assert.equal(new TextDecoder().decode(plain), vectors.plaintext);
  console.log("crypto.test.mjs ok (WebCrypto roundtrip)");
} else {
  const blob = encryptLikeRustNode(SESSION_KEY, plaintext);
  const decoded = decryptLikeRustNode(SESSION_KEY, blob);
  assert.equal(decoded.toString(), vectors.plaintext);
  console.log("crypto.test.mjs ok (OpenSSL roundtrip)");
}

// Parity with rust/lumina_crypto::password_video_key:
// HKDF-Extract(salt="lumina-flex-pw-v1", ikm=password) -> HKDF-Expand(info="lumina-flex-v1/video/s2c", 32).
function rustPasswordVideoKey(password) {
  const salt = Buffer.from("lumina-flex-pw-v1");
  const prk = createHmac("sha256", salt).update(Buffer.from(password)).digest();
  const info = Buffer.from("lumina-flex-v1/video/s2c");
  const t1 = createHmac("sha256", prk).update(Buffer.concat([info, Buffer.from([1])])).digest();
  return t1.subarray(0, 32);
}
{
  const password = "correct horse battery staple";
  const expected = rustPasswordVideoKey(password);
  const actual = await sessionKeyFromPassword(password);
  assert.equal(actual.byteLength, 32);
  assert.deepEqual(Buffer.from(actual), expected);
  console.log("crypto.test.mjs ok (password-key parity with rust password_video_key)");
}
