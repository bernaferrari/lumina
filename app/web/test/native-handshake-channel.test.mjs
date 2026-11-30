import assert from "node:assert/strict";
import test from "node:test";
import {
  HANDSHAKE_VERSION,
  base64ToBytes,
  bytesToBase64,
  encodeHandshakeFrame,
  performNativeClientHandshake,
  performNativeServerHandshake,
  supportsNativeX25519,
} from "../src/native-handshake.js";

function messageQueue() {
  const items = [];
  const waiters = [];
  return {
    push(item) {
      const waiter = waiters.shift();
      if (waiter) waiter(item);
      else items.push(item);
    },
    shift(timeoutMs) {
      if (items.length) return Promise.resolve(items.shift());
      return new Promise((resolve) => {
        const timer = setTimeout(() => resolve(null), timeoutMs);
        waiters.push((item) => {
          clearTimeout(timer);
          resolve(item);
        });
      });
    },
  };
}

function endpoint(inbox, outbox) {
  return {
    send(buffer) {
      outbox.push(buffer);
      return true;
    },
    waitForBinary(timeoutMs) {
      return inbox.shift(timeoutMs);
    },
  };
}

async function clientHello() {
  const pair = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
  return {
    version: HANDSHAKE_VERSION,
    pubkey: bytesToBase64(await crypto.subtle.exportKey("raw", pair.publicKey)),
    random: bytesToBase64(crypto.getRandomValues(new Uint8Array(32))),
  };
}

test("native client and server handshakes agree on directional channel keys", async (t) => {
  if (!supportsNativeX25519()) {
    t.skip("WebCrypto X25519 unavailable");
    return;
  }
  const clientIn = messageQueue();
  const serverIn = messageQueue();
  const client = endpoint(clientIn, serverIn);
  const server = endpoint(serverIn, clientIn);
  const [serverResult, clientResult] = await Promise.all([
    performNativeServerHandshake(server, "correct horse battery staple"),
    performNativeClientHandshake(client, "correct horse battery staple"),
  ]);
  assert.ok(serverResult);
  assert.ok(clientResult);
  assert.deepEqual(serverResult.videoRaw, clientResult.videoRaw);
  assert.deepEqual(serverResult.controlSendRaw, clientResult.controlRaw);
  assert.deepEqual(serverResult.controlRaw, clientResult.controlSendRaw);
});

test("server rejects a non-string AuthProof before base64 decoding", async (t) => {
  if (!supportsNativeX25519()) {
    t.skip("WebCrypto X25519 unavailable");
    return;
  }
  const serverIn = messageQueue();
  const clientIn = messageQueue();
  const server = endpoint(serverIn, clientIn);
  serverIn.push(encodeHandshakeFrame(await clientHello()));
  const pending = performNativeServerHandshake(server, "password");
  await new Promise(resolve => setTimeout(resolve, 20));
  serverIn.push(encodeHandshakeFrame({ proof: 12345 }));
  assert.equal(await pending, null);
});

test("server rejects an all-zero X25519 public key", async (t) => {
  if (!supportsNativeX25519()) {
    t.skip("WebCrypto X25519 unavailable");
    return;
  }
  const serverIn = messageQueue();
  const clientIn = messageQueue();
  const server = endpoint(serverIn, clientIn);
  serverIn.push(encodeHandshakeFrame({
    version: HANDSHAKE_VERSION,
    pubkey: bytesToBase64(new Uint8Array(32)),
    random: bytesToBase64(new Uint8Array(32).fill(1)),
  }));
  assert.equal(await performNativeServerHandshake(server, "password"), null);
});

assert.equal(base64ToBytes("AA==").length, 1);
