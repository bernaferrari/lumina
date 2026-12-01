/**
 * Native-parity X25519 ECDHE handshake for the browser WebRTC control channel.
 *
 * Wire-compatible with rust/lumina-crypto::handshake + lumina-transport::handshake:
 *   ClientHello / ServerHello / AuthProof as MSG_HANDSHAKE (18) LMNC frames.
 *   SessionSecret = HKDF-Extract(salt=ECDHE_shared, IKM=credential)
 *   channel key   = HKDF-Expand(PRK, info=label||transcript, 32)
 *   AuthProof     = HMAC-SHA256(key=auth_key, data=transcript||role)
 *
 * Requires WebCrypto X25519 (Chromium / recent Node). Falls back by returning null.
 */

import { encodeControlMessage } from "./protocol.js";
import { importSessionKey } from "./crypto.js";

export const MSG_HANDSHAKE = 18;
export const HANDSHAKE_VERSION = 2;
export const HANDSHAKE_RANDOM_LEN = 32;

export const LABEL_VIDEO_S2C = new TextEncoder().encode("lumina-v1/video/s2c");
export const LABEL_CTRL_S2C = new TextEncoder().encode("lumina-v1/ctrl/s2c");
export const LABEL_CTRL_C2S = new TextEncoder().encode("lumina-v1/ctrl/c2s");
export const LABEL_AUTH = new TextEncoder().encode("lumina-v1/auth");
export const ROLE_CLIENT = new TextEncoder().encode("client");
export const ROLE_SERVER = new TextEncoder().encode("server");

const HELLO_TIMEOUT_MS = 3000;

/**
 * @returns {boolean}
 */
export function supportsNativeX25519() {
  return typeof crypto !== "undefined"
    && typeof crypto.subtle?.generateKey === "function";
}

/**
 * @param {ArrayBuffer | Uint8Array} bytes
 * @returns {string}
 */
export function bytesToBase64(bytes) {
  const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let binary = "";
  for (let i = 0; i < view.length; i += 1) {
    binary += String.fromCharCode(view[i]);
  }
  return btoa(binary);
}

/**
 * @param {string} b64
 * @returns {Uint8Array<ArrayBuffer>}
 */
export function base64ToBytes(b64) {
  const binary = atob(b64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i += 1) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

/**
 * @param {ArrayBuffer} buffer
 * @returns {{ kind: number, payload: Uint8Array } | null}
 */
export function parseControlEnvelope(buffer) {
  if (!(buffer instanceof ArrayBuffer) || buffer.byteLength < 9) return null;
  const view = new DataView(buffer);
  const magic = String.fromCharCode(
    view.getUint8(0),
    view.getUint8(1),
    view.getUint8(2),
    view.getUint8(3),
  );
  if (magic !== "LMNC") return null;
  const kind = view.getUint8(4);
  const payloadLen = view.getUint32(5, true);
  if (buffer.byteLength !== 9 + payloadLen) return null;
  return {
    kind,
    payload: new Uint8Array(buffer, 9, payloadLen),
  };
}

/**
 * @param {object} message
 * @returns {ArrayBuffer}
 */
export function encodeHandshakeFrame(message) {
  const payload = new TextEncoder().encode(JSON.stringify(message));
  return encodeControlMessage(MSG_HANDSHAKE, payload);
}

/**
 * Canonical transcript: version || cli_pub || cli_rand || version || srv_pub || srv_rand
 * @param {{ version: number, pubkey: string, random: string }} client
 * @param {{ version: number, pubkey: string, random: string }} server
 * @returns {Uint8Array}
 */
export function buildTranscript(client, server) {
  const cp = base64ToBytes(client.pubkey);
  const cr = base64ToBytes(client.random);
  const sp = base64ToBytes(server.pubkey);
  const sr = base64ToBytes(server.random);
  const out = new Uint8Array(2 + cp.length + cr.length + sp.length + sr.length);
  let o = 0;
  out[o++] = client.version & 0xff;
  out.set(cp, o); o += cp.length;
  out.set(cr, o); o += cr.length;
  out[o++] = server.version & 0xff;
  out.set(sp, o); o += sp.length;
  out.set(sr, o);
  return out;
}

/**
 * Concatenate Uint8Arrays.
 * @param {...Uint8Array} parts
 * @returns {Uint8Array<ArrayBuffer>}
 */
function concatBytes(...parts) {
  let len = 0;
  for (const p of parts) len += p.length;
  const out = new Uint8Array(len);
  let o = 0;
  for (const p of parts) {
    out.set(p, o);
    o += p.length;
  }
  return out;
}

/**
 * HKDF-Extract(salt=sharedSecret, IKM=credential) then Expand(info=label||transcript, 32).
 * Mirrors SessionSecret::derive + SessionSecret::key.
 *
 * @param {Uint8Array} sharedSecret
 * @param {Uint8Array} credential
 * @param {Uint8Array} label
 * @param {Uint8Array} transcript
 * @returns {Promise<Uint8Array<ArrayBuffer>>}
 */
export async function deriveSessionChannelKey(sharedSecret, credential, label, transcript) {
  const ikm = await crypto.subtle.importKey("raw", /** @type {BufferSource} */ (credential), "HKDF", false, ["deriveBits"]);
  const info = concatBytes(label, transcript);
  const bits = await crypto.subtle.deriveBits(
    { name: "HKDF", hash: "SHA-256", salt: /** @type {BufferSource} */ (sharedSecret), info },
    ikm,
    256,
  );
  return new Uint8Array(bits);
}

/**
 * HMAC-SHA256 auth proof: key = key(LABEL_AUTH), data = transcript || role.
 * @param {Uint8Array} authKey
 * @param {Uint8Array} transcript
 * @param {Uint8Array} role
 * @returns {Promise<Uint8Array<ArrayBuffer>>}
 */
export async function computeAuthProof(authKey, transcript, role) {
  const key = await crypto.subtle.importKey(
    "raw",
    /** @type {BufferSource} */ (authKey),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const data = concatBytes(transcript, role);
  const sig = await crypto.subtle.sign("HMAC", key, data);
  return new Uint8Array(sig);
}

/**
 * Constant-time-ish equality.
 * @param {Uint8Array} a
 * @param {Uint8Array} b
 */
function bytesEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) diff |= a[i] ^ b[i];
  return diff === 0;
}

/** @param {any} hello */
function validHello(hello) {
  if (hello?.version !== HANDSHAKE_VERSION) {
    const error = new Error("Update Lumina on both devices to establish this secure connection.");
    error.name = "ProtocolVersionError";
    throw error;
  }
  return hello?.version === HANDSHAKE_VERSION && typeof hello.pubkey === "string" && typeof hello.random === "string"
    && base64ToBytes(hello.pubkey).length === 32 && base64ToBytes(hello.random).length === HANDSHAKE_RANDOM_LEN;
}

/**
 * @typedef {Object} NativeHandshakeControl
 * @property {(buffer: ArrayBuffer) => boolean | void} send
 * @property {(timeoutMs: number) => Promise<ArrayBuffer | null>} waitForBinary
 */

/**
 * Run native X25519 client handshake over a binary control channel.
 *
 * @param {NativeHandshakeControl} control
 * @param {string} password Device password mixed into HKDF ("" for ECDHE-only).
 * @returns {Promise<{
 *   videoKey: import("./session-key.js").SessionKeyHandle,
 *   videoRaw: Uint8Array<ArrayBuffer>,
 *   controlRaw: Uint8Array<ArrayBuffer>,
 *   controlSendRaw: Uint8Array<ArrayBuffer>,
 * } | null>}
 */
export async function performNativeClientHandshake(control, password) {
  let sharedSecret;
  let authKey;
  let credential;
  try {
    if (!supportsNativeX25519()) return null;

    /** @type {CryptoKeyPair} */
    let keyPair;
    try {
      keyPair = /** @type {CryptoKeyPair} */ (await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]));
    } catch {
      return null; // browser lacks X25519
    }

    const pubRaw = new Uint8Array(await crypto.subtle.exportKey("raw", keyPair.publicKey));
    const random = crypto.getRandomValues(new Uint8Array(HANDSHAKE_RANDOM_LEN));
    const clientHello = {
      version: HANDSHAKE_VERSION,
      pubkey: bytesToBase64(pubRaw),
      random: bytesToBase64(random),
    };

    if (control.send(encodeHandshakeFrame(clientHello)) === false) {
      return null;
    }

    const serverBuf = await control.waitForBinary(HELLO_TIMEOUT_MS);
    if (!serverBuf) return null;
    const envelope = parseControlEnvelope(serverBuf);
    if (!envelope || envelope.kind !== MSG_HANDSHAKE) return null;

    let serverHello;
    try {
      serverHello = JSON.parse(new TextDecoder().decode(envelope.payload));
    } catch {
      return null;
    }
    if (
      !validHello(serverHello)
    ) {
      return null;
    }

    const serverPub = await crypto.subtle.importKey(
      "raw",
      base64ToBytes(serverHello.pubkey),
      { name: "X25519" },
      false,
      [],
    );
    const sharedBits = await crypto.subtle.deriveBits(
      { name: "X25519", public: serverPub },
      keyPair.privateKey,
      256,
    );
    sharedSecret = new Uint8Array(sharedBits);
    if (sharedSecret.every(byte => byte === 0)) return null;
    const transcript = buildTranscript(clientHello, serverHello);
    credential = new TextEncoder().encode(password ?? "");

    const [videoRaw, controlRaw, controlSendRaw, derivedAuthKey] = await Promise.all([
      deriveSessionChannelKey(sharedSecret, credential, LABEL_VIDEO_S2C, transcript),
      deriveSessionChannelKey(sharedSecret, credential, LABEL_CTRL_S2C, transcript),
      deriveSessionChannelKey(sharedSecret, credential, LABEL_CTRL_C2S, transcript),
      deriveSessionChannelKey(sharedSecret, credential, LABEL_AUTH, transcript),
    ]);
    authKey = derivedAuthKey;

    const clientProof = await computeAuthProof(authKey, transcript, ROLE_CLIENT);
    if (control.send(encodeHandshakeFrame({ proof: bytesToBase64(clientProof) })) === false) {
      return null;
    }

    const proofBuf = await control.waitForBinary(HELLO_TIMEOUT_MS);
    if (!proofBuf) return null;
    const proofEnv = parseControlEnvelope(proofBuf);
    if (!proofEnv || proofEnv.kind !== MSG_HANDSHAKE) return null;
    let serverProofMsg;
    try {
      serverProofMsg = JSON.parse(new TextDecoder().decode(proofEnv.payload));
    } catch {
      return null;
    }
    if (typeof serverProofMsg?.proof !== "string") return null;
    const expectedServer = await computeAuthProof(authKey, transcript, ROLE_SERVER);
    const gotServer = base64ToBytes(serverProofMsg.proof);
    if (!bytesEqual(expectedServer, gotServer)) {
      console.warn("native handshake: server AuthProof failed");
      return null;
    }

    return {
      videoKey: await importSessionKey(videoRaw),
      videoRaw,
      controlRaw,
      controlSendRaw,
    };
  } catch (error) {
    if (error instanceof Error && error.name === "ProtocolVersionError") throw error;
    console.warn("native X25519 handshake failed", error);
    return null;
  } finally {
    sharedSecret?.fill(0);
    authKey?.fill(0);
    credential?.fill(0);
  }
}

/**
 * Host parity with lumina_transport::server_handshake_io. Credentials stay local.
 * @param {NativeHandshakeControl} control
 * @param {string} credential
 * @param {ArrayBuffer} [firstFrame] Already received client hello.
 */
export async function performNativeServerHandshake(control, credential, firstFrame) {
  let shared;
  let authKey;
  let secret;
  try {
    if (!credential || !supportsNativeX25519()) return null;
    const clientBuffer = firstFrame ?? await control.waitForBinary(HELLO_TIMEOUT_MS);
    if (!clientBuffer) return null;
    const clientEnvelope = parseControlEnvelope(clientBuffer);
    if (clientEnvelope?.kind !== MSG_HANDSHAKE) return null;
    const clientHello = JSON.parse(new TextDecoder().decode(clientEnvelope.payload));
    if (!validHello(clientHello)) return null;
    const pair = /** @type {CryptoKeyPair} */ (await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]));
    const hello = {
      version: HANDSHAKE_VERSION,
      pubkey: bytesToBase64(await crypto.subtle.exportKey("raw", pair.publicKey)),
      random: bytesToBase64(crypto.getRandomValues(new Uint8Array(HANDSHAKE_RANDOM_LEN))),
    };
    if (control.send(encodeHandshakeFrame(hello)) === false) return null;
    const clientPublic = await crypto.subtle.importKey("raw", base64ToBytes(clientHello.pubkey), { name: "X25519" }, false, []);
    shared = new Uint8Array(await crypto.subtle.deriveBits({ name: "X25519", public: clientPublic }, pair.privateKey, 256));
    if (shared.every(byte => byte === 0)) return null;
    const transcript = buildTranscript(clientHello, hello);
    secret = new TextEncoder().encode(credential);
    const [videoRaw, controlSendRaw, controlRaw, derivedAuthKey] = await Promise.all([
      deriveSessionChannelKey(shared, secret, LABEL_VIDEO_S2C, transcript),
      deriveSessionChannelKey(shared, secret, LABEL_CTRL_S2C, transcript),
      deriveSessionChannelKey(shared, secret, LABEL_CTRL_C2S, transcript),
      deriveSessionChannelKey(shared, secret, LABEL_AUTH, transcript),
    ]);
    authKey = derivedAuthKey;
    const proofBuffer = await control.waitForBinary(HELLO_TIMEOUT_MS);
    if (!proofBuffer) return null;
    const proofEnvelope = parseControlEnvelope(proofBuffer);
    if (proofEnvelope?.kind !== MSG_HANDSHAKE) return null;
    const proof = JSON.parse(new TextDecoder().decode(proofEnvelope.payload));
    if (typeof proof?.proof !== "string") return null;
    if (!bytesEqual(base64ToBytes(proof.proof), await computeAuthProof(authKey, transcript, ROLE_CLIENT))) return null;
    if (control.send(encodeHandshakeFrame({ proof: bytesToBase64(await computeAuthProof(authKey, transcript, ROLE_SERVER)) })) === false) return null;
    return { videoRaw, controlSendRaw, controlRaw };
  } catch {
    return null;
  } finally {
    shared?.fill(0);
    authKey?.fill(0);
    secret?.fill(0);
  }
}
