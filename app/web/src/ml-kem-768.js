/**
 * Pure-JS NIST FIPS 203 ML-KEM-768 (post-quantum KEM) and FIPS 202 SHA-3 / SHAKE.
 *
 * Wire-compatible with Rust `lumina-crypto::pq` (`ml-kem` 0.3.4, FIPS 203).
 * Zero external dependencies so `app/web` remains a static ES module bundle.
 *
 * Parameters (ML-KEM-768, FIPS 203 Table 2):
 *   n = 256, q = 3329, k = 3, eta1 = 2, eta2 = 2, du = 10, dv = 4
 *   encapsulation key = 1184 B, decapsulation key = 2400 B,
 *   ciphertext = 1088 B, shared secret = 32 B.
 */

export const ML_KEM_768_EK_LEN = 1184;
export const ML_KEM_768_DK_LEN = 2400;
export const ML_KEM_768_CT_LEN = 1088;
export const ML_KEM_768_SS_LEN = 32;

const N = 256;
const Q = 3329;
const K = 3;
const INV_128 = 3303; // 128^-1 mod 3329
const MASK64 = 0xffffffffffffffffn;

// ---- FIPS 202 Keccak-f[1600] ------------------------------------------------

const KECCAK_RC = (() => {
  const rc = new BigUint64Array(24);
  let r = 1;
  for (let round = 0; round < 24; round += 1) {
    let val = 0n;
    for (let j = 0; j < 7; j += 1) {
      const bit = r & 1;
      r = (r << 1) ^ ((r & 0x80) ? 0x71 : 0);
      r &= 0xff;
      if (bit) val |= 1n << BigInt((1 << j) - 1);
    }
    rc[round] = val;
  }
  return rc;
})();

const KECCAK_RHO = (() => {
  const rho = new Uint8Array(25);
  let x = 1;
  let y = 0;
  for (let t = 0; t < 24; t += 1) {
    rho[x + 5 * y] = (((t + 1) * (t + 2)) >> 1) & 63;
    const nx = y;
    const ny = (2 * x + 3 * y) % 5;
    x = nx;
    y = ny;
  }
  return rho;
})();

/**
 * @param {bigint} v
 * @param {number} n
 */
function rotl64(v, n) {
  if (n === 0) return v;
  const bn = BigInt(n);
  return ((v << bn) | (v >> (64n - bn))) & MASK64;
}

/** @param {BigUint64Array} state */
function keccakF1600(state) {
  const c = new BigUint64Array(5);
  const d = new BigUint64Array(5);
  const b = new BigUint64Array(25);

  for (let round = 0; round < 24; round += 1) {
    // Theta
    for (let x = 0; x < 5; x += 1) {
      c[x] = state[x] ^ state[x + 5] ^ state[x + 10] ^ state[x + 15] ^ state[x + 20];
    }
    for (let x = 0; x < 5; x += 1) {
      d[x] = c[(x + 4) % 5] ^ rotl64(c[(x + 1) % 5], 1);
    }
    for (let x = 0; x < 5; x += 1) {
      for (let y = 0; y < 25; y += 5) {
        state[x + y] ^= d[x];
      }
    }
    // Rho and Pi
    for (let x = 0; x < 5; x += 1) {
      for (let y = 0; y < 5; y += 1) {
        const idx = x + 5 * y;
        const dst = y + 5 * ((2 * x + 3 * y) % 5);
        b[dst] = rotl64(state[idx], KECCAK_RHO[idx]);
      }
    }
    // Chi
    for (let y = 0; y < 25; y += 5) {
      for (let x = 0; x < 5; x += 1) {
        state[x + y] = b[x + y] ^ ((~b[((x + 1) % 5) + y] & MASK64) & b[((x + 2) % 5) + y]);
      }
    }
    // Iota
    state[0] ^= KECCAK_RC[round];
  }
}

/**
 * @param {Uint8Array} input
 * @param {number} rate
 * @param {number} suffix
 * @param {number} outLen
 * @returns {Uint8Array<ArrayBuffer>}
 */
function sponge(input, rate, suffix, outLen) {
  const state = new BigUint64Array(25);
  const block = new Uint8Array(rate);
  let pos = 0;

  for (let i = 0; i < input.length; i += 1) {
    block[pos++] = input[i];
    if (pos === rate) {
      absorbBlock(state, block, rate);
      keccakF1600(state);
      pos = 0;
    }
  }
  block.fill(0, pos);
  block[pos] = suffix;
  block[rate - 1] |= 0x80;
  absorbBlock(state, block, rate);
  keccakF1600(state);

  const out = new Uint8Array(outLen);
  let offset = 0;
  while (offset < outLen) {
    const chunk = Math.min(rate, outLen - offset);
    for (let i = 0; i < chunk; i += 1) {
      const lane = state[i >> 3];
      out[offset + i] = Number((lane >> BigInt((i & 7) << 3)) & 0xffn);
    }
    offset += chunk;
    if (offset < outLen) keccakF1600(state);
  }
  return out;
}

/**
 * @param {BigUint64Array} state
 * @param {Uint8Array} block
 * @param {number} rate
 */
function absorbBlock(state, block, rate) {
  for (let i = 0; i < rate; i += 8) {
    let lane = 0n;
    for (let j = 0; j < 8; j += 1) {
      lane |= BigInt(block[i + j]) << BigInt(j << 3);
    }
    state[i >> 3] ^= lane;
  }
}

/** @param {Uint8Array} msg */
export function sha3_256(msg) {
  return sponge(msg, 136, 0x06, 32);
}

/** @param {Uint8Array} msg */
export function sha3_512(msg) {
  return sponge(msg, 72, 0x06, 64);
}

/**
 * @param {Uint8Array} msg
 * @param {number} outLen
 */
export function shake128(msg, outLen) {
  return sponge(msg, 168, 0x1f, outLen);
}

/**
 * @param {Uint8Array} msg
 * @param {number} outLen
 */
export function shake256(msg, outLen) {
  return sponge(msg, 136, 0x1f, outLen);
}

// ---- FIPS 203 NTT & Polynomial Arithmetic -----------------------------------

/** @param {number} x */
function bitRev7(x) {
  let r = 0;
  for (let i = 0; i < 7; i += 1) {
    r = (r << 1) | ((x >> i) & 1);
  }
  return r;
}

/**
 * @param {number} base
 * @param {number} exp
 */
function modPow(base, exp) {
  let res = 1;
  let b = base % Q;
  let e = exp;
  while (e > 0) {
    if (e & 1) res = (res * b) % Q;
    b = (b * b) % Q;
    e >>= 1;
  }
  return res;
}

const ZETAS = new Int32Array(128);
const ZETAS_BASEMUL = new Int32Array(128);
for (let i = 0; i < 128; i += 1) {
  const br = bitRev7(i);
  ZETAS[i] = modPow(17, br);
  ZETAS_BASEMUL[i] = modPow(17, 2 * br + 1);
}

/**
 * Algorithm 9: NTT (in-place on copy).
 * @param {Int32Array} input
 * @returns {Int32Array}
 */
function ntt(input) {
  const f = Int32Array.from(input);
  let i = 1;
  for (let len = 128; len >= 2; len >>= 1) {
    for (let start = 0; start < N; start += 2 * len) {
      const zeta = ZETAS[i++];
      for (let j = start; j < start + len; j += 1) {
        const t = (zeta * f[j + len]) % Q;
        f[j + len] = (f[j] - t + Q) % Q;
        f[j] = (f[j] + t) % Q;
      }
    }
  }
  return f;
}

/**
 * Algorithm 10: NTT^-1 (in-place on copy).
 * @param {Int32Array} input
 * @returns {Int32Array}
 */
function invNtt(input) {
  const f = Int32Array.from(input);
  let i = 127;
  for (let len = 2; len <= 128; len <<= 1) {
    for (let start = 0; start < N; start += 2 * len) {
      const zeta = ZETAS[i--];
      for (let j = start; j < start + len; j += 1) {
        const t = f[j];
        f[j] = (t + f[j + len]) % Q;
        f[j + len] = (zeta * (f[j + len] - t + Q)) % Q;
      }
    }
  }
  for (let j = 0; j < N; j += 1) {
    f[j] = (f[j] * INV_128) % Q;
  }
  return f;
}

/**
 * Algorithms 11 & 12: MultiplyNTTs.
 * @param {Int32Array} a
 * @param {Int32Array} b
 * @returns {Int32Array}
 */
function multiplyNtts(a, b) {
  const h = new Int32Array(N);
  for (let i = 0; i < 128; i += 1) {
    const gamma = ZETAS_BASEMUL[i];
    const a0 = a[2 * i];
    const a1 = a[2 * i + 1];
    const b0 = b[2 * i];
    const b1 = b[2 * i + 1];
    h[2 * i] = (a0 * b0 + ((a1 * b1) % Q) * gamma) % Q;
    h[2 * i + 1] = (a0 * b1 + a1 * b0) % Q;
  }
  return h;
}

/**
 * @param {Int32Array} a
 * @param {Int32Array} b
 */
function polyAdd(a, b) {
  const out = new Int32Array(N);
  for (let i = 0; i < N; i += 1) out[i] = (a[i] + b[i]) % Q;
  return out;
}

/**
 * @param {Int32Array} a
 * @param {Int32Array} b
 */
function polySub(a, b) {
  const out = new Int32Array(N);
  for (let i = 0; i < N; i += 1) out[i] = (a[i] - b[i] + Q) % Q;
  return out;
}

// ---- FIPS 203 Sampling, Compression & Serialization -------------------------

/**
 * Algorithm 7: SampleNTT(rho || j || i).
 * @param {Uint8Array} rho
 * @param {number} j
 * @param {number} i
 */
function sampleNtt(rho, j, i) {
  const seed = new Uint8Array(34);
  seed.set(rho, 0);
  seed[32] = j;
  seed[33] = i;

  // Incremental SHAKE128 squeeze via Sponge state.
  const state = new BigUint64Array(25);
  const block = new Uint8Array(168);
  block.set(seed, 0);
  block[34] = 0x1f;
  block[167] |= 0x80;
  absorbBlock(state, block, 168);

  const a = new Int32Array(N);
  const buf = new Uint8Array(168);
  let pos = 168;
  let coeff = 0;

  while (coeff < N) {
    if (pos + 3 > 168) {
      keccakF1600(state);
      for (let k = 0; k < 168; k += 1) {
        buf[k] = Number((state[k >> 3] >> BigInt((k & 7) << 3)) & 0xffn);
      }
      pos = 0;
    }
    const b0 = buf[pos++];
    const b1 = buf[pos++];
    const b2 = buf[pos++];
    const d1 = b0 | ((b1 & 0x0f) << 8);
    const d2 = (b1 >> 4) | (b2 << 4);
    if (d1 < Q) a[coeff++] = d1;
    if (d2 < Q && coeff < N) a[coeff++] = d2;
  }
  return a;
}

/**
 * Algorithm 8: SamplePolyCBD_2 (eta = 2, 128 input bytes).
 * @param {Uint8Array} bytes
 */
function samplePolyCbd2(bytes) {
  const f = new Int32Array(N);
  for (let i = 0; i < N; i += 1) {
    const bitBase = i * 4;
    const byteVal = bytes[bitBase >> 3];
    const shift = bitBase & 7;
    const nibble = (byteVal >> shift) & 0x0f;
    const x = (nibble & 1) + ((nibble >> 1) & 1);
    const y = ((nibble >> 2) & 1) + ((nibble >> 3) & 1);
    f[i] = (x - y + Q) % Q;
  }
  return f;
}

/**
 * @param {Uint8Array} sigma
 * @param {number} nonce
 */
function prf2(sigma, nonce) {
  const input = new Uint8Array(33);
  input.set(sigma, 0);
  input[32] = nonce;
  return shake256(input, 128);
}

/**
 * Compress_d(x) = round((2^d / q) * x) mod 2^d.
 * @param {number} x
 * @param {number} d
 */
function compress(x, d) {
  return Math.floor((x * (1 << (d + 1)) + Q) / (2 * Q)) & ((1 << d) - 1);
}

/**
 * Decompress_d(y) = round((q / 2^d) * y).
 * @param {number} y
 * @param {number} d
 */
function decompress(y, d) {
  return (Q * y + (1 << (d - 1))) >> d;
}

/**
 * Algorithm 5: ByteEncode_d(F).
 * @param {Int32Array} f
 * @param {number} d
 * @returns {Uint8Array}
 */
function byteEncode(f, d) {
  const out = new Uint8Array(32 * d);
  let bitPos = 0;
  for (let i = 0; i < N; i += 1) {
    let a = f[i];
    for (let j = 0; j < d; j += 1) {
      if ((a >> j) & 1) {
        out[bitPos >> 3] |= 1 << (bitPos & 7);
      }
      bitPos += 1;
    }
  }
  return out;
}

/**
 * Algorithm 6: ByteDecode_d(B). If strictModQ is true (d = 12 ek check),
 * throws if any decoded coefficient >= Q.
 * @param {Uint8Array} bytes
 * @param {number} d
 * @param {boolean} [strictModQ]
 * @returns {Int32Array}
 */
function byteDecode(bytes, d, strictModQ = false) {
  const f = new Int32Array(N);
  let bitPos = 0;
  for (let i = 0; i < N; i += 1) {
    let val = 0;
    for (let j = 0; j < d; j += 1) {
      const bit = (bytes[bitPos >> 3] >> (bitPos & 7)) & 1;
      val |= bit << j;
      bitPos += 1;
    }
    if (d === 12) {
      if (strictModQ && val >= Q) {
        throw new Error("ML-KEM-768 encapsulation key has non-canonical coefficient");
      }
      f[i] = val % Q;
    } else {
      f[i] = val;
    }
  }
  return f;
}

/** @param {...Uint8Array} parts */
function concat(...parts) {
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

// ---- K-PKE (FIPS 203 Section 5) ---------------------------------------------

/** @param {Uint8Array} d */
function kpkeKeyGen(d) {
  const gIn = new Uint8Array(33);
  gIn.set(d, 0);
  gIn[32] = K;
  const g = sha3_512(gIn);
  const rho = g.subarray(0, 32);
  const sigma = g.subarray(32, 64);

  /** @type {Int32Array[][]} */
  const aHat = Array.from({ length: K }, (_, i) =>
    Array.from({ length: K }, (_, j) => sampleNtt(rho, j, i)),
  );

  let nonce = 0;
  /** @type {Int32Array[]} */
  const s = Array.from({ length: K }, () => samplePolyCbd2(prf2(sigma, nonce++)));
  /** @type {Int32Array[]} */
  const e = Array.from({ length: K }, () => samplePolyCbd2(prf2(sigma, nonce++)));

  const sHat = s.map(ntt);
  const eHat = e.map(ntt);

  const tHat = Array.from({ length: K }, (_, i) => {
    let acc = eHat[i];
    for (let j = 0; j < K; j += 1) {
      acc = polyAdd(acc, multiplyNtts(aHat[i][j], sHat[j]));
    }
    return acc;
  });

  const ekParts = tHat.map((poly) => byteEncode(poly, 12));
  ekParts.push(rho);
  const ekPke = concat(...ekParts);
  const dkPke = concat(...sHat.map((poly) => byteEncode(poly, 12)));
  return { ekPke, dkPke };
}

/**
 * @param {Uint8Array} ekPke
 * @param {Uint8Array} m
 * @param {Uint8Array} r
 */
function kpkeEncrypt(ekPke, m, r) {
  const tHat = Array.from({ length: K }, (_, i) =>
    byteDecode(ekPke.subarray(i * 384, (i + 1) * 384), 12, true),
  );
  const rho = ekPke.subarray(K * 384, K * 384 + 32);

  /** @type {Int32Array[][]} */
  const aHat = Array.from({ length: K }, (_, i) =>
    Array.from({ length: K }, (_, j) => sampleNtt(rho, j, i)),
  );

  let nonce = 0;
  const y = Array.from({ length: K }, () => samplePolyCbd2(prf2(r, nonce++)));
  const e1 = Array.from({ length: K }, () => samplePolyCbd2(prf2(r, nonce++)));
  const e2 = samplePolyCbd2(prf2(r, nonce++));

  const yHat = y.map(ntt);

  // u = NTT^-1(A^T * yHat) + e1
  const u = Array.from({ length: K }, (_, i) => {
    let acc = new Int32Array(N);
    for (let j = 0; j < K; j += 1) {
      acc = polyAdd(acc, multiplyNtts(aHat[j][i], yHat[j]));
    }
    return polyAdd(invNtt(acc), e1[i]);
  });

  const muBits = byteDecode(m, 1);
  const mu = new Int32Array(N);
  for (let i = 0; i < N; i += 1) mu[i] = decompress(muBits[i], 1);

  let ty = new Int32Array(N);
  for (let i = 0; i < K; i += 1) {
    ty = polyAdd(ty, multiplyNtts(tHat[i], yHat[i]));
  }
  const v = polyAdd(polyAdd(invNtt(ty), e2), mu);

  const c1Parts = u.map((poly) => {
    const comp = new Int32Array(N);
    for (let i = 0; i < N; i += 1) comp[i] = compress(poly[i], 10);
    return byteEncode(comp, 10);
  });
  const vComp = new Int32Array(N);
  for (let i = 0; i < N; i += 1) vComp[i] = compress(v[i], 4);
  const c2 = byteEncode(vComp, 4);

  return concat(...c1Parts, c2);
}

/**
 * @param {Uint8Array} dkPke
 * @param {Uint8Array} c
 */
function kpkeDecrypt(dkPke, c) {
  const u = Array.from({ length: K }, (_, i) => {
    const comp = byteDecode(c.subarray(i * 320, (i + 1) * 320), 10);
    const poly = new Int32Array(N);
    for (let j = 0; j < N; j += 1) poly[j] = decompress(comp[j], 10);
    return poly;
  });
  const vComp = byteDecode(c.subarray(K * 320, K * 320 + 128), 4);
  const v = new Int32Array(N);
  for (let j = 0; j < N; j += 1) v[j] = decompress(vComp[j], 4);

  const sHat = Array.from({ length: K }, (_, i) =>
    byteDecode(dkPke.subarray(i * 384, (i + 1) * 384), 12),
  );
  const uHat = u.map(ntt);

  let su = new Int32Array(N);
  for (let i = 0; i < K; i += 1) {
    su = polyAdd(su, multiplyNtts(sHat[i], uHat[i]));
  }
  const w = polySub(v, invNtt(su));
  const wBits = new Int32Array(N);
  for (let i = 0; i < N; i += 1) wBits[i] = compress(w[i], 1);
  return byteEncode(wBits, 1);
}

// ---- Public ML-KEM-768 API (FIPS 203 Section 7) -----------------------------

/**
 * Generate an ephemeral ML-KEM-768 keypair using WebCrypto CSPRNG.
 * @returns {{ encapsulationKey: Uint8Array<ArrayBuffer>, decapsulationKey: Uint8Array<ArrayBuffer> }}
 */
export function mlKem768KeyGen() {
  const d = crypto.getRandomValues(new Uint8Array(32));
  const z = crypto.getRandomValues(new Uint8Array(32));
  try {
    return mlKem768KeyGenInternal(d, z);
  } finally {
    d.fill(0);
    z.fill(0);
  }
}

/**
 * Deterministic FIPS 203 Algorithm 16 (exposed for Known-Answer Tests).
 * @param {Uint8Array} d 32-byte seed
 * @param {Uint8Array} z 32-byte implicit rejection seed
 */
export function mlKem768KeyGenInternal(d, z) {
  const { ekPke, dkPke } = kpkeKeyGen(d);
  const ek = new Uint8Array(ekPke);
  const dk = concat(dkPke, ekPke, sha3_256(ekPke), z);
  return { encapsulationKey: ek, decapsulationKey: dk };
}

/**
 * Validate `encapsulationKey` per FIPS 203 Section 7.2 and encapsulate a fresh
 * 32-byte shared secret.
 * @param {Uint8Array} encapsulationKey 1184-byte ML-KEM-768 encapsulation key
 * @returns {{ ciphertext: Uint8Array<ArrayBuffer>, sharedSecret: Uint8Array<ArrayBuffer> }}
 */
export function mlKem768Encaps(encapsulationKey) {
  const m = crypto.getRandomValues(new Uint8Array(32));
  try {
    return mlKem768EncapsInternal(encapsulationKey, m);
  } finally {
    m.fill(0);
  }
}

/**
 * Deterministic FIPS 203 Algorithm 17 + Section 7.2 key validation.
 * @param {Uint8Array} ek
 * @param {Uint8Array} m 32-byte randomness
 */
export function mlKem768EncapsInternal(ek, m) {
  if (!(ek instanceof Uint8Array) || ek.length !== ML_KEM_768_EK_LEN) {
    throw new Error("invalid ML-KEM-768 encapsulation key length");
  }
  // Strict modulus check on all 3*256 12-bit coefficients (FIPS 203 §7.2).
  for (let i = 0; i < K; i += 1) {
    byteDecode(ek.subarray(i * 384, (i + 1) * 384), 12, true);
  }
  const g = sha3_512(concat(m, sha3_256(ek)));
  const sharedSecret = new Uint8Array(g.subarray(0, 32));
  const r = g.subarray(32, 64);
  const ciphertext = new Uint8Array(kpkeEncrypt(ek, m, r));
  g.fill(0);
  return { ciphertext, sharedSecret };
}

/**
 * Decapsulate a 1088-byte ML-KEM-768 ciphertext using `decapsulationKey`,
 * returning the 32-byte shared secret (or constant-time implicit rejection).
 * @param {Uint8Array} dk 2400-byte decapsulation key
 * @param {Uint8Array} ciphertext 1088-byte ciphertext
 * @returns {Uint8Array<ArrayBuffer>}
 */
export function mlKem768Decaps(dk, ciphertext) {
  if (!(dk instanceof Uint8Array) || dk.length !== ML_KEM_768_DK_LEN) {
    throw new Error("invalid ML-KEM-768 decapsulation key length");
  }
  if (!(ciphertext instanceof Uint8Array) || ciphertext.length !== ML_KEM_768_CT_LEN) {
    throw new Error("invalid ML-KEM-768 ciphertext length");
  }
  const dkPke = dk.subarray(0, 384 * K);
  const ekPke = dk.subarray(384 * K, 768 * K + 32);
  const h = dk.subarray(768 * K + 32, 768 * K + 64);
  const z = dk.subarray(768 * K + 64, 768 * K + 96);

  const mPrime = kpkeDecrypt(dkPke, ciphertext);
  const g = sha3_512(concat(mPrime, h));
  const kPrime = g.subarray(0, 32);
  const rPrime = g.subarray(32, 64);
  const kBar = shake256(concat(z, ciphertext), 32);
  const cPrime = kpkeEncrypt(ekPke, mPrime, rPrime);

  // Constant-time comparison of c and cPrime (implicit rejection).
  let diff = 0;
  for (let i = 0; i < ML_KEM_768_CT_LEN; i += 1) {
    diff |= ciphertext[i] ^ cPrime[i];
  }
  const mask = ((diff | -diff) >> 31) & 0xff; // 0x00 if equal, 0xff if unequal
  const out = new Uint8Array(ML_KEM_768_SS_LEN);
  for (let i = 0; i < ML_KEM_768_SS_LEN; i += 1) {
    out[i] = (kPrime[i] & ~mask) | (kBar[i] & mask);
  }
  mPrime.fill(0);
  g.fill(0);
  kBar.fill(0);
  return out;
}
