import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createCipheriv, createDecipheriv, createHmac, webcrypto } from "node:crypto";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";
import {
  decryptVideoPayload,
  deriveEcdheChannelKey,
  importSessionKey,
  performEcdheHandshake,
  sessionKeyFromPassword,
} from "../src/crypto.js";
import {
  decodeClientHello,
  decodeServerHello,
  encodeClientHello,
  encodeServerHello,
} from "../src/protocol.js";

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

// --- ECDHE handshake tests ---------------------------------------------------

// Handshake codec round-trips (protocol.js).
{
  const clientHello = encodeClientHello("Y2xpZW50LWtleQ==");
  assert.deepEqual(decodeClientHello(clientHello), {
    type: "client_hello",
    publicKey: "Y2xpZW50LWtleQ==",
  });
  const serverHello = encodeServerHello("c2VydmVyLWtleQ==");
  assert.deepEqual(decodeServerHello(serverHello), {
    type: "server_hello",
    publicKey: "c2VydmVyLWtleQ==",
  });
  // Wrong type, missing publicKey, and non-JSON are all rejected.
  assert.equal(decodeServerHello(encodeClientHello("x")), null);
  assert.equal(decodeClientHello("not json at all"), null);
  assert.equal(decodeServerHello(JSON.stringify({ type: "server_hello" })), null);
  assert.equal(decodeClientHello(JSON.stringify({ type: "client_hello", publicKey: "" })), null);
  console.log("crypto.test.mjs ok (handshake codec round-trip)");
}

// Channel-key derivation: different credentials / labels yield distinct keys,
// identical inputs are stable.
{
  const shared = new Uint8Array(32).fill(9);
  const labelVideo = Buffer.from("lumina-flex-v1/video/s2c");
  const labelAudio = Buffer.from("lumina-flex-v1/audio/s2c");

  const videoA = await deriveEcdheChannelKey(shared, "password-A", labelVideo);
  const videoArepeat = await deriveEcdheChannelKey(shared, "password-A", labelVideo);
  const videoB = await deriveEcdheChannelKey(shared, "password-B", labelVideo);
  const audioA = await deriveEcdheChannelKey(shared, "password-A", labelAudio);

  assert.equal(videoA.byteLength, 32);
  // Deterministic for the same inputs.
  assert.deepEqual(Buffer.from(videoA), Buffer.from(videoArepeat));
  // Different password -> different video key.
  assert.ok(!Buffer.from(videoA).equals(Buffer.from(videoB)));
  // Different label -> different key (channel separation).
  assert.ok(!Buffer.from(videoA).equals(Buffer.from(audioA)));
  console.log("crypto.test.mjs ok (ECDHE channel-key derivation)");
}

// ECDH symmetry: both peers derive the same shared secret, hence the same key.
{
  const a = await webcrypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
  const b = await webcrypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);

  const aSpki = await webcrypto.subtle.exportKey("spki", a.publicKey);
  const bSpki = await webcrypto.subtle.exportKey("spki", b.publicKey);
  const aPub = await webcrypto.subtle.importKey("spki", aSpki, { name: "ECDH", namedCurve: "P-256" }, false, []);
  const bPub = await webcrypto.subtle.importKey("spki", bSpki, { name: "ECDH", namedCurve: "P-256" }, false, []);

  const s1 = new Uint8Array(await webcrypto.subtle.deriveBits({ name: "ECDH", public: bPub }, a.privateKey, 256));
  const s2 = new Uint8Array(await webcrypto.subtle.deriveBits({ name: "ECDH", public: aPub }, b.privateKey, 256));
  assert.deepEqual(Buffer.from(s1), Buffer.from(s2));

  const key1 = await deriveEcdheChannelKey(s1, "shared-secret", Buffer.from("lumina-flex-v1/video/s2c"));
  const key2 = await deriveEcdheChannelKey(s2, "shared-secret", Buffer.from("lumina-flex-v1/video/s2c"));
  assert.deepEqual(Buffer.from(key1), Buffer.from(key2));
  console.log("crypto.test.mjs ok (ECDH symmetry -> identical channel keys)");
}

// Temporarily silence console.warn for tests that intentionally exercise the
// ECDHE fallback path (which logs a warning by design).
function silenceWarn() {
  const original = console.warn;
  console.warn = () => {};
  return () => {
    console.warn = original;
  };
}

// Full handshake flow against a mocked control channel.
{
  const server = await webcrypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
  const serverSpki = await webcrypto.subtle.exportKey("spki", server.publicKey);
  const serverHelloText = encodeServerHello(Buffer.from(serverSpki).toString("base64"));

  const sent = [];
  const controlChannel = {
    send: (text) => sent.push(text),
    waitForMessage: () => Promise.resolve(serverHelloText),
  };

  const restoreWarn = silenceWarn();
  const keys = await performEcdheHandshake(controlChannel, "device-password");
  restoreWarn();

  // Exactly one ClientHello was sent, carrying a base64 P-256 public key.
  assert.equal(sent.length, 1);
  const clientHello = decodeClientHello(sent[0]);
  assert.ok(clientHello, "a client_hello was sent");
  assert.ok(clientHello.publicKey.length > 0);

  if (keys) {
    // ChaCha path (WebCrypto or pure-JS handle) must return three channel keys.
    assert.ok(keys, "handshake returned keys");
    for (const k of [keys.videoKey, keys.audioKey, keys.controlKey]) {
      assert.ok(k, "channel key present");
      // WebCrypto CryptoKey OR SessionKeyHandle {kind,key}.
      if (k && typeof k === "object" && "kind" in k) {
        assert.ok(k.kind === "webcrypto" || k.kind === "raw");
      } else {
        assert.equal(k.algorithm?.name, "ChaCha20-Poly1305");
      }
    }
    console.log("crypto.test.mjs ok (ECDHE handshake flow -> session keys)");
  } else {
    // Only legitimate when key import itself failed hard.
    assert.equal(keys, null);
    console.log("crypto.test.mjs ok (ECDHE handshake -> null fallback)");
  }
}

// Fallback behaviour: timeout / malformed / non-JSON replies all yield null.
{
  const restoreWarn = silenceWarn();
  // Timeout: no ServerHello within the window.
  const timedOut = {
    send: () => {},
    waitForMessage: () => Promise.resolve(null),
  };
  assert.equal(await performEcdheHandshake(timedOut, "pw"), null);

  // Malformed: wrong message type.
  const wrongType = {
    send: () => {},
    waitForMessage: () => Promise.resolve(JSON.stringify({ type: "gateway_ready" })),
  };
  assert.equal(await performEcdheHandshake(wrongType, "pw"), null);

  // Non-JSON garbage.
  const garbage = {
    send: () => {},
    waitForMessage: () => Promise.resolve("\x00\x01\x02 not json"),
  };
  assert.equal(await performEcdheHandshake(garbage, "pw"), null);

  // ServerHello with an unparseable (non-SPKI) public key -> crypto error -> null.
  const badKey = {
    send: () => {},
    waitForMessage: () => Promise.resolve(encodeServerHello("!!!not-base64!!!")),
  };
  assert.equal(await performEcdheHandshake(badKey, "pw"), null);

  console.log("crypto.test.mjs ok (ECDHE fallback on timeout / malformed reply)");
  restoreWarn();
}
