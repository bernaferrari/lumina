import assert from "node:assert/strict";
import { createCipheriv, createDecipheriv, webcrypto } from "node:crypto";
import {
  certDerFromBase64,
  decryptVideoPayload,
  importSessionKey,
  sessionKeyFromCert,
} from "../src/crypto.js";

const TEST_CERT_B64 = btoa("LuminaFlex-test-host-cert");
const EXPECTED_SESSION_KEY = Uint8Array.from([
  0x7b, 0x71, 0xf4, 0xca, 0x28, 0x57, 0xd7, 0x02, 0xfd, 0x33, 0xa9, 0xec, 0xcd, 0xb8, 0x48, 0x0d,
  0x3a, 0xb7, 0x02, 0x3a, 0xe6, 0x71, 0xa7, 0x63, 0xdd, 0xc2, 0x21, 0x41, 0x24, 0x9b, 0x0e, 0x7c,
]);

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

const plaintext = new TextEncoder().encode("av1-frame-payload");

if (await subtleSupportsChaCha()) {
  const blob = await encryptLikeRustWeb(sessionKey, plaintext);
  const cryptoKey = await importSessionKey(sessionKey);
  const plain = await decryptVideoPayload(cryptoKey, blob.buffer);
  assert.equal(new TextDecoder().decode(plain), "av1-frame-payload");
  console.log("crypto.test.mjs ok (WebCrypto roundtrip)");
} else {
  const blob = encryptLikeRustNode(sessionKey, plaintext);
  const decoded = decryptLikeRustNode(sessionKey, blob);
  assert.equal(decoded.toString(), "av1-frame-payload");
  console.log("crypto.test.mjs ok (session key + OpenSSL roundtrip)");
}