import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createCipheriv, createDecipheriv, webcrypto } from "node:crypto";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import {
  certDerFromBase64,
  decryptVideoPayload,
  importSessionKey,
  sessionKeyFromCert,
} from "../src/crypto.js";

const vectors = JSON.parse(
  readFileSync(join(dirname(fileURLToPath(import.meta.url)), "../../../shared/test-vectors/e2ee.json"), "utf8"),
);

const TEST_CERT_B64 = Buffer.from(vectors.cert_der).toString("base64");
const EXPECTED_SESSION_KEY = Uint8Array.from(vectors.expected_session_key);

async function subtleSupportsChaCha() {
  try {
    await webcrypto.subtle.importKey(
      "raw",
      EXPECTED_SESSION_KEY,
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

const sessionKey = await sessionKeyFromCert(certDerFromBase64(TEST_CERT_B64));
assert.deepEqual(sessionKey, EXPECTED_SESSION_KEY);

const plaintext = new TextEncoder().encode(vectors.plaintext);

if (await subtleSupportsChaCha()) {
  const blob = await encryptLikeRustWeb(sessionKey, plaintext);
  const cryptoKey = await importSessionKey(sessionKey);
  const plain = await decryptVideoPayload(cryptoKey, blob.buffer);
  assert.equal(new TextDecoder().decode(plain), vectors.plaintext);
  console.log("crypto.test.mjs ok (WebCrypto roundtrip)");
} else {
  const blob = encryptLikeRustNode(sessionKey, plaintext);
  const decoded = decryptLikeRustNode(sessionKey, blob);
  assert.equal(decoded.toString(), vectors.plaintext);
  console.log("crypto.test.mjs ok (session key + OpenSSL roundtrip)");
}