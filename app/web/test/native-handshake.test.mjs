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
  combineHybridSalt,
  computeAuthProof,
  deriveSessionChannelKey,
  encodeHandshakeFrame,
  parseControlEnvelope,
  supportsNativeX25519,
} from "../src/native-handshake.js";
import {
  ML_KEM_768_CT_LEN,
  ML_KEM_768_EK_LEN,
  mlKem768Decaps,
  mlKem768Encaps,
  mlKem768KeyGen,
} from "../src/ml-kem-768.js";

// Capability: Node 22+ / Chromium expose X25519.
{
  const ok = supportsNativeX25519();
  console.log("supportsNativeX25519:", ok);
}

// Transcript binding matches rust/lumina-crypto::handshake::transcript shape.
{
  const client = {
    version: HANDSHAKE_VERSION,
    pubkey: bytesToBase64(new Uint8Array(32).fill(1)),
    random: bytesToBase64(new Uint8Array(32).fill(2)),
    kem_pubkey: bytesToBase64(new Uint8Array(ML_KEM_768_EK_LEN).fill(5)),
  };
  const server = {
    version: HANDSHAKE_VERSION,
    pubkey: bytesToBase64(new Uint8Array(32).fill(3)),
    random: bytesToBase64(new Uint8Array(32).fill(4)),
    kem_ciphertext: bytesToBase64(new Uint8Array(ML_KEM_768_CT_LEN).fill(6)),
  };
  const t = buildTranscript(client, server);
  assert.equal(t.length, 4 + 32 + 32 + ML_KEM_768_EK_LEN + 32 + 32 + ML_KEM_768_CT_LEN);
  assert.equal(t[0], HANDSHAKE_VERSION);
  assert.equal(t[1], 0);
  assert.equal(t[2], 1);
  assert.equal(t[34], 2);
  assert.equal(t[66], 5);
  const srvOff = 2 + 32 + 32 + ML_KEM_768_EK_LEN;
  assert.equal(t[srvOff], HANDSHAKE_VERSION);
  assert.equal(t[srvOff + 1], 0);
  assert.equal(t[srvOff + 2], 3);
  assert.equal(t[srvOff + 34], 4);
  assert.equal(t[srvOff + 66], 6);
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

// End-to-end X25519 + ML-KEM-768 + HKDF + AuthProof agreement (browser-side both peers).
if (supportsNativeX25519()) {
  try {
    const clientKp = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
    const serverKp = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
    const clientPq = mlKem768KeyGen();
    const { ciphertext, sharedSecret: serverPqSs } = mlKem768Encaps(clientPq.encapsulationKey);
    const clientPqSs = mlKem768Decaps(clientPq.decapsulationKey, ciphertext);
    assert.deepEqual(clientPqSs, serverPqSs);

    const clientPub = new Uint8Array(await crypto.subtle.exportKey("raw", clientKp.publicKey));
    const serverPub = new Uint8Array(await crypto.subtle.exportKey("raw", serverKp.publicKey));
    const clientRandom = crypto.getRandomValues(new Uint8Array(32));
    const serverRandom = crypto.getRandomValues(new Uint8Array(32));
    const clientHello = {
      version: HANDSHAKE_VERSION,
      pubkey: bytesToBase64(clientPub),
      random: bytesToBase64(clientRandom),
      kem_pubkey: bytesToBase64(clientPq.encapsulationKey),
    };
    const serverHello = {
      version: HANDSHAKE_VERSION,
      pubkey: bytesToBase64(serverPub),
      random: bytesToBase64(serverRandom),
      kem_ciphertext: bytesToBase64(ciphertext),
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

    const saltClient = combineHybridSalt(sharedClient, clientPqSs);
    const saltServer = combineHybridSalt(sharedServer, serverPqSs);
    assert.deepEqual(saltClient, saltServer);

    const videoClient = await deriveSessionChannelKey(
      saltClient,
      credential,
      LABEL_VIDEO_S2C,
      transcript,
    );
    const videoServer = await deriveSessionChannelKey(
      saltServer,
      credential,
      LABEL_VIDEO_S2C,
      transcript,
    );
    assert.deepEqual(videoClient, videoServer);
    assert.equal(videoClient.length, 32);

    const authClient = await deriveSessionChannelKey(
      saltClient,
      credential,
      LABEL_AUTH,
      transcript,
    );
    const proofC = await computeAuthProof(authClient, transcript, ROLE_CLIENT);
    const proofS = await computeAuthProof(authClient, transcript, ROLE_SERVER);
    assert.equal(proofC.length, 32);
    assert.equal(proofS.length, 32);
    assert.notDeepEqual(proofC, proofS);

    console.log("native-handshake.test.mjs ok (X25519 + ML-KEM-768 agreement + AuthProof)");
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
