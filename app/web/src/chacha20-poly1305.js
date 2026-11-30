/**
 * Pure-JS ChaCha20-Poly1305 (RFC 8439) for browsers without WebCrypto support
 * (Firefox / Safari). Matches the host record format:
 *   nonce(12) || ciphertext || tag(16)
 *
 * Prefer WebCrypto when available — this path is the fallback only.
 */


/** @param {Uint8Array} key @param {Uint8Array} nonce */
function assertKeyAndNonce(key, nonce) {
  if (!(key instanceof Uint8Array) || key.length !== 32) throw new RangeError("chacha20-poly1305: key must be 32 bytes");
  if (!(nonce instanceof Uint8Array) || nonce.length !== 12) throw new RangeError("chacha20-poly1305: nonce must be 12 bytes");
}

/** @param {number} v @param {number} n */
const ROTATE = (v, n) => (v << n) | (v >>> (32 - n));

/** @param {Uint8Array} bytes @param {number} [offset] */
function u8ToU32LE(bytes, offset = 0) {
  return (
    bytes[offset]
    | (bytes[offset + 1] << 8)
    | (bytes[offset + 2] << 16)
    | (bytes[offset + 3] << 24)
  ) >>> 0;
}

/** @param {Uint8Array} out @param {number} offset @param {number} value */
function u32ToU8LE(out, offset, value) {
  out[offset] = value & 0xff;
  out[offset + 1] = (value >>> 8) & 0xff;
  out[offset + 2] = (value >>> 16) & 0xff;
  out[offset + 3] = (value >>> 24) & 0xff;
}

/** @param {Uint32Array} s @param {number} a @param {number} b @param {number} c @param {number} d */
function quarterRound(s, a, b, c, d) {
  s[a] = (s[a] + s[b]) >>> 0; s[d] = ROTATE(s[d] ^ s[a], 16);
  s[c] = (s[c] + s[d]) >>> 0; s[b] = ROTATE(s[b] ^ s[c], 12);
  s[a] = (s[a] + s[b]) >>> 0; s[d] = ROTATE(s[d] ^ s[a], 8);
  s[c] = (s[c] + s[d]) >>> 0; s[b] = ROTATE(s[b] ^ s[c], 7);
}

/**
 * ChaCha20 block function. counter is a 32-bit block counter (RFC 8439).
 * @param {Uint8Array} key 32 bytes
 * @param {number} counter
 * @param {Uint8Array} nonce 12 bytes
 * @returns {Uint8Array} 64-byte keystream block
 */
export function chacha20Block(key, counter, nonce) {
  assertKeyAndNonce(key, nonce);
  const state = new Uint32Array(16);
  // "expand 32-byte k"
  state[0] = 0x61707865;
  state[1] = 0x3320646e;
  state[2] = 0x79622d32;
  state[3] = 0x6b206574;
  for (let i = 0; i < 8; i += 1) {
    state[4 + i] = u8ToU32LE(key, i * 4);
  }
  state[12] = counter >>> 0;
  state[13] = u8ToU32LE(nonce, 0);
  state[14] = u8ToU32LE(nonce, 4);
  state[15] = u8ToU32LE(nonce, 8);

  const working = new Uint32Array(state);
  for (let i = 0; i < 10; i += 1) {
    // column rounds
    quarterRound(working, 0, 4, 8, 12);
    quarterRound(working, 1, 5, 9, 13);
    quarterRound(working, 2, 6, 10, 14);
    quarterRound(working, 3, 7, 11, 15);
    // diagonal rounds
    quarterRound(working, 0, 5, 10, 15);
    quarterRound(working, 1, 6, 11, 12);
    quarterRound(working, 2, 7, 8, 13);
    quarterRound(working, 3, 4, 9, 14);
  }
  const out = new Uint8Array(64);
  for (let i = 0; i < 16; i += 1) {
    u32ToU8LE(out, i * 4, (working[i] + state[i]) >>> 0);
  }
  return out;
}

/**
 * @param {Uint8Array} key
 * @param {Uint8Array} nonce 12 bytes
 * @param {Uint8Array} data
 * @param {number} [counter=1]
 */
export function chacha20Xor(key, nonce, data, counter = 1) {
  const out = new Uint8Array(data.length);
  let off = 0;
  let ctr = counter >>> 0;
  while (off < data.length) {
    const block = chacha20Block(key, ctr, nonce);
    const n = Math.min(64, data.length - off);
    for (let i = 0; i < n; i += 1) {
      out[off + i] = data[off + i] ^ block[i];
    }
    off += n;
    ctr = (ctr + 1) >>> 0;
  }
  return out;
}

// --- Poly1305 ---------------------------------------------------------------

/** @param {Uint8Array} r */
function poly1305ClampR(r) {
  r[3] &= 15;
  r[7] &= 15;
  r[11] &= 15;
  r[15] &= 15;
  r[4] &= 252;
  r[8] &= 252;
  r[12] &= 252;
}

/**
 * @param {Uint8Array} key 32 bytes (r||s)
 * @param {Uint8Array} msg
 * @returns {Uint8Array} 16-byte tag
 */
export function poly1305(key, msg) {
  const r = new Uint8Array(key.subarray(0, 16));
  poly1305ClampR(r);
  const s = key.subarray(16, 32);

  // Use BigInt limb math for clarity and correctness.
  let rVal = 0n;
  let sVal = 0n;
  for (let i = 0; i < 16; i += 1) {
    rVal |= BigInt(r[i]) << (8n * BigInt(i));
    sVal |= BigInt(s[i]) << (8n * BigInt(i));
  }
  const p = (1n << 130n) - 5n;
  let acc = 0n;

  for (let offset = 0; offset < msg.length; offset += 16) {
    const blockLen = Math.min(16, msg.length - offset);
    let n = 0n;
    for (let i = 0; i < blockLen; i += 1) {
      n |= BigInt(msg[offset + i]) << (8n * BigInt(i));
    }
    n |= 1n << (8n * BigInt(blockLen));
    acc = (acc + n) * rVal % p;
  }
  acc = (acc + sVal) & ((1n << 128n) - 1n);

  const tag = new Uint8Array(16);
  for (let i = 0; i < 16; i += 1) {
    tag[i] = Number((acc >> (8n * BigInt(i))) & 0xffn);
  }
  return tag;
}

/** @param {Uint8Array} data */
function pad16(data) {
  const rem = data.length & 15;
  if (rem === 0) return data;
  const out = new Uint8Array(data.length + (16 - rem));
  out.set(data);
  return out;
}

/** @param {number} len */
function encodeLen(len) {
  const out = new Uint8Array(8);
  let n = len;
  for (let i = 0; i < 8; i += 1) {
    out[i] = n & 0xff;
    n = Math.floor(n / 256);
  }
  return out;
}

/**
 * @param {Uint8Array} key 32 bytes
 * @param {Uint8Array} nonce 12 bytes
 * @param {Uint8Array} aad
 * @param {Uint8Array} ciphertext
 * @returns {Uint8Array} 16-byte tag
 */
function poly1305Tag(key, nonce, aad, ciphertext) {
  const otk = chacha20Block(key, 0, nonce).subarray(0, 32);
  const macData = new Uint8Array(
    pad16(aad).length + pad16(ciphertext).length + 16,
  );
  let o = 0;
  const aadPad = pad16(aad);
  const ctPad = pad16(ciphertext);
  macData.set(aadPad, o); o += aadPad.length;
  macData.set(ctPad, o); o += ctPad.length;
  macData.set(encodeLen(aad.length), o); o += 8;
  macData.set(encodeLen(ciphertext.length), o);
  return poly1305(otk, macData);
}

/** @param {Uint8Array} a @param {Uint8Array} b */
function constantTimeEqual(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i += 1) diff |= a[i] ^ b[i];
  return diff === 0;
}

/**
 * Encrypt: returns ciphertext||tag (no nonce prefix).
 * @param {Uint8Array} key
 * @param {Uint8Array} nonce 12 bytes
 * @param {Uint8Array} plaintext
 * @param {Uint8Array} [aad]
 */
export function chacha20Poly1305Encrypt(key, nonce, plaintext, aad = new Uint8Array(0)) {
  assertKeyAndNonce(key, nonce);
  const ciphertext = chacha20Xor(key, nonce, plaintext, 1);
  const tag = poly1305Tag(key, nonce, aad, ciphertext);
  const out = new Uint8Array(ciphertext.length + 16);
  out.set(ciphertext, 0);
  out.set(tag, ciphertext.length);
  return out;
}

/**
 * Decrypt ciphertext||tag. Throws on auth failure.
 * @param {Uint8Array} key
 * @param {Uint8Array} nonce 12 bytes
 * @param {Uint8Array} ciphertextAndTag
 * @param {Uint8Array} [aad]
 */
export function chacha20Poly1305Decrypt(key, nonce, ciphertextAndTag, aad = new Uint8Array(0)) {
  assertKeyAndNonce(key, nonce);
  if (ciphertextAndTag.length < 16) {
    throw new Error("chacha20-poly1305: ciphertext too short");
  }
  const ctLen = ciphertextAndTag.length - 16;
  const ciphertext = ciphertextAndTag.subarray(0, ctLen);
  const tag = ciphertextAndTag.subarray(ctLen);
  const expected = poly1305Tag(key, nonce, aad, ciphertext);
  if (!constantTimeEqual(tag, expected)) {
    throw new Error("chacha20-poly1305: authentication failed");
  }
  return chacha20Xor(key, nonce, ciphertext, 1);
}

/**
 * Decrypt a Lumina video record: nonce(12) || ciphertext || tag(16).
 * @param {Uint8Array} key 32 bytes
 * @param {Uint8Array} record
 * @param {Uint8Array} [aad]
 * @returns {Uint8Array} plaintext
 */
export function decryptVideoRecordJs(key, record, aad = new Uint8Array(0)) {
  if (record.length < 12 + 16) {
    throw new Error("chacha20-poly1305: record too short");
  }
  const nonce = record.subarray(0, 12);
  const body = record.subarray(12);
  return chacha20Poly1305Decrypt(key, nonce, body, aad);
}

/**
 * Encrypt a Lumina video record (for tests): nonce(12) || ciphertext || tag.
 * @param {Uint8Array} key
 * @param {Uint8Array} plaintext
 * @param {Uint8Array} [nonce]
 * @param {Uint8Array} [aad]
 */
export function encryptVideoRecordJs(key, plaintext, nonce, aad = new Uint8Array(0)) {
  const n = nonce ?? new Uint8Array(12);
  const body = chacha20Poly1305Encrypt(key, n, plaintext, aad);
  const out = new Uint8Array(12 + body.length);
  out.set(n, 0);
  out.set(body, 12);
  return out;
}
