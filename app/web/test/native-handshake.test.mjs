import assert from "node:assert/strict";
import {
  HANDSHAKE_VERSION,
  LABEL_AUTH,
  LABEL_VIDEO_S2C,
  ROLE_CLIENT,
  ROLE_SERVER,
  base64ToBytes,
  buildTranscript,
  bytesToBase64,
  computeAuthProof,
  deriveSessionChannelKey,
  encodeHandshakeFrame,
  parseControlEnvelope,
  supportsNativeX25519,
} from "../src/native-handshake.js";

// Capability: Node 22+ / Chromium expose X25519.
{
  // Just ensure the helper does not throw.
  const ok = supportsNativeX25519();
  console.log("supportsNativeX25519:", ok);
}

// Transcript binding matches rust/lumina-crypto::handshake::transcript shape.
{
  const client = {
    version: HANDSHAKE_VERSION,
    pubkey: bytesToBase64(new Uint8Array(32).fill(1)),
    random: bytesToBase64(new Uint8Array(32).fill(2)),
  };
  const server = {
    version: HANDSHAKE_VERSION,
    pubkey: bytesToBase64(new Uint8Array(32).fill(3)),
    random: bytesToBase64(new Uint8Array(32).fill(4)),
  };
  const t = buildTranscript(client, server);
  assert.equal(t.length, 1 + 32 + 32 + 1 + 32 + 32);
  assert.equal(t[0], HANDSHAKE_VERSION);
  assert.equal(t[1], 1);
  assert.equal(t[33], 2);
  assert.equal(t[65], HANDSHAKE_VERSION);
  assert.equal(t[66], 3);
  assert.equal(t[98], 4);
}

// LMNC MSG_HANDSHAKE framing.
{
  const frame = encodeHandshakeFrame({ version: 1, pubkey: "AA==", random: "BB==" });
  const env = parseControlEnvelope(frame);
  assert.ok(env);
  assert.equal(env.kind, 18);
  const body = JSON.parse(new TextDecoder().decode(env.payload));
  assert.equal(body.version, 1);
  assert.equal(body.pubkey, "AA==");
}

// End-to-end X25519 + HKDF + AuthProof agreement (browser-side both peers).
if (supportsNativeX25519()) {
  try {
    const clientKp = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
    const serverKp = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
    const clientPub = new Uint8Array(await crypto.subtle.exportKey("raw", clientKp.publicKey));
    const serverPub = new Uint8Array(await crypto.subtle.exportKey("raw", serverKp.publicKey));
    const clientRandom = crypto.getRandomValues(new Uint8Array(32));
    const serverRandom = crypto.getRandomValues(new Uint8Array(32));
    const clientHello = {
      version: 1,
      pubkey: bytesToBase64(clientPub),
      random: bytesToBase64(clientRandom),
    };
    const serverHello = {
      version: 1,
      pubkey: bytesToBase64(serverPub),
      random: bytesToBase64(serverRandom),
    };
    const transcript = buildTranscript(clientHello, serverHello);
    const credential = new TextEncoder().encode("test-password");

    const serverPubKey = await crypto.subtle.importKey(
      "raw",
      base64ToBytes(serverHello.pubkey),
      { name: "X25519" },
      false,
      [],
    );
    const clientPubKey = await crypto.subtle.importKey(
      "raw",
      base64ToBytes(clientHello.pubkey),
      { name: "X25519" },
      false,
      [],
    );

    const sharedClient = new Uint8Array(
      await crypto.subtle.deriveBits(
        { name: "X25519", public: serverPubKey },
        clientKp.privateKey,
        256,
      ),
    );
    const sharedServer = new Uint8Array(
      await crypto.subtle.deriveBits(
        { name: "X25519", public: clientPubKey },
        serverKp.privateKey,
        256,
      ),
    );
    assert.deepEqual(sharedClient, sharedServer);

    const videoClient = await deriveSessionChannelKey(
      sharedClient,
      credential,
      LABEL_VIDEO_S2C,
      transcript,
    );
    const videoServer = await deriveSessionChannelKey(
      sharedServer,
      credential,
      LABEL_VIDEO_S2C,
      transcript,
    );
    assert.deepEqual(videoClient, videoServer);
    assert.equal(videoClient.length, 32);

    const authClient = await deriveSessionChannelKey(
      sharedClient,
      credential,
      LABEL_AUTH,
      transcript,
    );
    const proofC = await computeAuthProof(authClient, transcript, ROLE_CLIENT);
    const proofS = await computeAuthProof(authClient, transcript, ROLE_SERVER);
    assert.equal(proofC.length, 32);
    assert.equal(proofS.length, 32);
    assert.notDeepEqual(proofC, proofS);

    console.log("native-handshake.test.mjs ok (X25519 agreement + AuthProof)");
  } catch (error) {
    if (String(error).includes("X25519") || String(error).includes("Unrecognized")) {
      console.log("native-handshake.test.mjs skip (no X25519 in this runtime)");
    } else {
      throw error;
    }
  }
} else {
  console.log("native-handshake.test.mjs skip (no WebCrypto)");
}

console.log("native-handshake.test.mjs ok");
