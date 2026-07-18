import assert from "node:assert/strict";
import { createCipheriv, createDecipheriv } from "node:crypto";
import {
  chacha20Poly1305Decrypt,
  chacha20Poly1305Encrypt,
  decryptVideoRecordJs,
  encryptVideoRecordJs,
} from "../src/chacha20-poly1305.js";
import { decryptWithSessionKey, importSessionKeyHandle } from "../src/session-key.js";
import { decryptVideoPayload, importSessionKey } from "../src/crypto.js";

const KEY = Buffer.alloc(32, 7);
const NONCE = Buffer.alloc(12);
NONCE.writeUInt32LE(0, 4); // counter=0 in low bytes of 12-byte nonce layout used by host
const PLAIN = Buffer.from("hello lumina chacha fallback");

// RFC-shaped encrypt/decrypt via OpenSSL vs pure JS
{
  const cipher = createCipheriv("chacha20-poly1305", KEY, NONCE, { authTagLength: 16 });
  const body = Buffer.concat([cipher.update(PLAIN), cipher.final()]);
  const tag = cipher.getAuthTag();
  const opensslBlob = Buffer.concat([body, tag]);

  const jsPlain = chacha20Poly1305Decrypt(
    new Uint8Array(KEY),
    new Uint8Array(NONCE),
    new Uint8Array(opensslBlob),
  );
  assert.equal(Buffer.from(jsPlain).toString(), PLAIN.toString());

  const jsCt = chacha20Poly1305Encrypt(
    new Uint8Array(KEY),
    new Uint8Array(NONCE),
    new Uint8Array(PLAIN),
  );
  const decipher = createDecipheriv("chacha20-poly1305", KEY, NONCE, { authTagLength: 16 });
  decipher.setAuthTag(Buffer.from(jsCt.subarray(jsCt.length - 16)));
  const opensslPlain = Buffer.concat([
    decipher.update(Buffer.from(jsCt.subarray(0, jsCt.length - 16))),
    decipher.final(),
  ]);
  assert.equal(opensslPlain.toString(), PLAIN.toString());
  console.log("chacha20-poly1305.test.mjs ok (OpenSSL parity)");
}

// Video record format: nonce || ciphertext || tag
{
  const record = encryptVideoRecordJs(new Uint8Array(KEY), new Uint8Array(PLAIN), new Uint8Array(NONCE));
  assert.equal(record.length, 12 + PLAIN.length + 16);
  const plain = decryptVideoRecordJs(new Uint8Array(KEY), record);
  assert.equal(Buffer.from(plain).toString(), PLAIN.toString());
}

// session-key handle + crypto.js façade always decrypt (WebCrypto or JS)
{
  const record = encryptVideoRecordJs(new Uint8Array(KEY), new Uint8Array(PLAIN), new Uint8Array(NONCE));
  const handle = await importSessionKeyHandle(new Uint8Array(KEY));
  const plain = await decryptWithSessionKey(handle, record);
  assert.equal(Buffer.from(plain).toString(), PLAIN.toString());

  const handle2 = await importSessionKey(new Uint8Array(KEY));
  const plain2 = await decryptVideoPayload(handle2, record);
  assert.equal(Buffer.from(plain2).toString(), PLAIN.toString());
  console.log("chacha20-poly1305.test.mjs ok (session-key handle)", handle.kind);
}

// Auth failure rejects
{
  const record = encryptVideoRecordJs(new Uint8Array(KEY), new Uint8Array(PLAIN), new Uint8Array(NONCE));
  record[record.length - 1] ^= 0xff;
  assert.throws(() => decryptVideoRecordJs(new Uint8Array(KEY), record));
}

console.log("chacha20-poly1305.test.mjs ok");
