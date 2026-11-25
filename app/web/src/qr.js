/**
 * Pure-JS QR Code encoder (ISO/IEC 18004), no dependencies.
 *
 * Byte-mode encoding for versions 1-10 with all four error-correction levels
 * (L/M/Q/H). Output is a square module matrix rendered to SVG. QRs here encode
 * invitation URLs and ephemeral share links, so byte mode is the only mode we
 * need. The public surface mirrors the Kotlin implementation in shared/ui
 * (`QrEncoder` / `LuminaQrCode`) so both renderers stay in lock-step.
 */

/** Error-correction levels, indexed 0-3 in EC_BLOCKS entries. */
export const EC_LEVELS = ["L", "M", "Q", "H"];
/** 2-bit EC identifier written into the format-information field. */
const EC_BITS = { L: 0b01, M: 0b00, Q: 0b11, H: 0b10 };

/**
 * Per-version RS block configuration.
 * EC_BLOCKS[version-1][ecIndex] = [ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data]
 *   data codewords = g1Blocks*g1Data + g2Blocks*g2Data
 *   total codewords = dataCodewords + (g1Blocks+g2Blocks)*ecPerBlock
 */
const EC_BLOCKS = [
  [[7,1,19,0,0],[10,1,16,0,0],[13,1,13,0,0],[17,1,9,0,0]],
  [[10,1,34,0,0],[16,1,28,0,0],[22,1,22,0,0],[28,1,16,0,0]],
  [[15,1,55,0,0],[26,1,44,0,0],[18,2,17,0,0],[22,2,13,0,0]],
  [[20,1,80,0,0],[18,2,32,0,0],[26,2,24,0,0],[16,4,9,0,0]],
  [[26,1,108,0,0],[24,2,43,0,0],[18,2,15,2,16],[22,2,11,2,12]],
  [[18,2,68,0,0],[16,4,27,0,0],[24,4,19,0,0],[28,4,15,0,0]],
  [[20,2,78,0,0],[18,4,31,0,0],[18,2,14,4,15],[26,4,13,1,14]],
  [[24,2,97,0,0],[22,2,38,2,39],[22,4,18,2,19],[26,4,14,2,15]],
  [[30,2,116,0,0],[22,3,36,2,37],[20,4,16,4,17],[24,4,12,4,13]],
  [[18,2,68,2,69],[26,4,43,1,44],[24,6,19,2,20],[28,6,15,2,16]],
];

/** Alignment-pattern center coordinates per version (v1 has none). */
const ALIGNMENT = [
  [], [6,18], [6,22], [6,26], [6,30], [6,34], [6,22,38], [6,24,42],
  [6,26,46], [6,28,50],
];

// --- Galois field GF(256), primitive polynomial 0x11D ---------------------

const GF_EXP = new Uint8Array(512);
const GF_LOG = new Uint8Array(256);
(function buildGf() {
  let x = 1;
  for (let i = 0; i < 255; i++) {
    GF_EXP[i] = x;
    GF_LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i++) GF_EXP[i] = GF_EXP[i - 255];
})();

/** @param {number} a @param {number} b */
function gfMul(a, b) {
  if (a === 0 || b === 0) return 0;
  return GF_EXP[GF_LOG[a] + GF_LOG[b]];
}

/**
 * Generator polynomial (coeffs, low→high degree) for `degree` EC codewords.
 * @param {number} degree
 * @returns {number[]}
 */
function rsGenerator(degree) {
  let poly = [1]; // x^0
  for (let i = 0; i < degree; i++) {
    // poly := poly * (x + α^i)
    const next = new Array(poly.length + 1).fill(0);
    for (let j = 0; j < poly.length; j++) {
      next[j] ^= gfMul(poly[j], GF_EXP[i]); // constant term (× α^i, same degree)
      next[j + 1] ^= poly[j]; // × x (degree + 1)
    }
    poly = next;
  }
  return poly;
}

/**
 * Reed-Solomon: `ecLen` error-correction codewords for `data` (array of bytes).
 * @param {number[]} data
 * @param {number} ecLen
 * @returns {number[]}
 */
function rsRemainder(data, ecLen) {
  const gen = rsGenerator(ecLen);
  const buf = data.concat(new Array(ecLen).fill(0));
  for (let i = 0; i < data.length; i++) {
    const factor = buf[i];
    if (factor === 0) continue;
    for (let j = 0; j < gen.length; j++) {
      buf[i + j] ^= gfMul(gen[j], factor);
    }
  }
  return buf.slice(data.length);
}

// --- Bit stream -----------------------------------------------------------

class BitStream {
  constructor() {
    /** @type {number[]} */
    this.bits = [];
  }
  /** @param {number} value @param {number} length */
  put(value, length) {
    for (let i = length - 1; i >= 0; i--) this.bits.push((value >> i) & 1);
  }
  /** @param {number[]} bytes */
  putBytes(bytes) {
    for (const b of bytes) this.put(b, 8);
  }
  get length() {
    return this.bits.length;
  }
  /** @returns {number[]} */
  toBytes() {
    const out = [];
    for (let i = 0; i < this.bits.length; i += 8) {
      let b = 0;
      for (let j = 0; j < 8; j++) b = (b << 1) | (this.bits[i + j] || 0);
      out.push(b);
    }
    return out;
  }
}

const PAD_BYTES = [0xec, 0x11];

/**
 * Smallest version (1-10) that fits `dataLen` byte-mode bytes at `ecIndex`, else 0.
 * @param {number} dataLen
 * @param {number} ecIndex
 */
function chooseVersion(dataLen, ecIndex) {
  for (let v = 1; v <= 10; v++) {
    const cfg = EC_BLOCKS[v - 1][ecIndex];
    const dataCodewords = cfg[1] * cfg[2] + cfg[3] * cfg[4];
    const ccBits = v < 10 ? 8 : 16;
    const needed = 4 + ccBits + dataLen * 8;
    if (needed <= dataCodewords * 8) return v;
  }
  return 0;
}

/**
 * Encode UTF-8 bytes into the interleaved data+EC codeword stream.
 * @param {number[]} textBytes
 * @param {number} version
 * @param {number} ecIndex
 * @returns {number[]}
 */
function buildCodewords(textBytes, version, ecIndex) {
  const cfg = EC_BLOCKS[version - 1][ecIndex];
  const dataCodewords = cfg[1] * cfg[2] + cfg[3] * cfg[4];

  const stream = new BitStream();
  stream.put(0b0100, 4); // byte-mode indicator
  stream.put(textBytes.length, version < 10 ? 8 : 16);
  stream.putBytes(textBytes);

  const capacity = dataCodewords * 8;
  for (let i = 0; i < 4 && stream.length < capacity; i++) stream.put(0, 1); // terminator
  while (stream.length % 8 !== 0) stream.put(0, 1); // byte-align
  const bytes = stream.toBytes();
  for (let i = 0; bytes.length < dataCodewords; i++) bytes.push(PAD_BYTES[i % 2]);

  const [ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data] = cfg;
  /** @type {number[][]} */
  const dataBlocks = [];
  /** @type {number[][]} */
  const ecBlocks = [];
  let offset = 0;
  /** @param {number} count @param {number} size */
  const build = (count, size) => {
    for (let i = 0; i < count; i++) {
      const block = bytes.slice(offset, offset + size);
      offset += size;
      dataBlocks.push(block);
      ecBlocks.push(rsRemainder(block, ecPerBlock));
    }
  };
  build(g1Blocks, g1Data);
  build(g2Blocks, g2Data);

  const maxData = Math.max(g1Data, g2Data);
  /** @type {number[]} */
  const out = [];
  for (let i = 0; i < maxData; i++) {
    for (let b = 0; b < dataBlocks.length; b++) {
      if (i < dataBlocks[b].length) out.push(dataBlocks[b][i]);
    }
  }
  for (let i = 0; i < ecPerBlock; i++) {
    for (let b = 0; b < ecBlocks.length; b++) {
      if (i < ecBlocks[b].length) out.push(ecBlocks[b][i]);
    }
  }
  return out;
}

// --- Matrix construction ---------------------------------------------------

/** @param {Uint8Array} matrix @param {Uint8Array} reserved @param {number} size @param {number} r0 @param {number} c0 */
function placeFinder(matrix, reserved, size, r0, c0) {
  for (let dr = -1; dr <= 7; dr++) {
    for (let dc = -1; dc <= 7; dc++) {
      const r = r0 + dr;
      const c = c0 + dc;
      if (r < 0 || r >= size || c < 0 || c >= size) continue;
      reserved[r * size + c] = 1;
      const border = dr === 0 || dr === 6 || dc === 0 || dc === 6;
      const core = dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4;
      matrix[r * size + c] = border || core ? 1 : 0;
    }
  }
}

/** @param {Uint8Array} matrix @param {Uint8Array} reserved @param {number} size @param {number[]} centers */
function placeAlignment(matrix, reserved, size, centers) {
  for (const r of centers) {
    for (const c of centers) {
      // Skip the three corners occupied by finder patterns.
      if ((r === 6 && c === 6) || (r === 6 && c === size - 7) || (c === 6 && r === size - 7)) {
        continue;
      }
      for (let dr = -2; dr <= 2; dr++) {
        for (let dc = -2; dc <= 2; dc++) {
          const rr = r + dr;
          const cc = c + dc;
          reserved[rr * size + cc] = 1;
          matrix[rr * size + cc] = Math.max(Math.abs(dr), Math.abs(dc)) !== 1 ? 1 : 0;
        }
      }
    }
  }
}

/** @param {Uint8Array} matrix @param {Uint8Array} reserved @param {number} size @param {number} version */
function reserveFunctionModules(matrix, reserved, size, version) {
  // Timing patterns (alternating dark/light) along row 6 and column 6 — only the
  // stretch between the finders; the finder corners already paint their own cells.
  for (let i = 8; i <= size - 9; i++) {
    const v = i % 2 === 0 ? 1 : 0;
    matrix[6 * size + i] = v;
    matrix[i * size + 6] = v;
  }
  // Reserve the whole of row 6 / column 6 so data placement never lands here.
  for (let i = 0; i < size; i++) {
    reserved[6 * size + i] = 1;
    reserved[i * size + 6] = 1;
  }
  // Dark module at (row = size-8, col = 8) — always dark.
  reserved[(size - 8) * size + 8] = 1;
  // Format info: the cross of row 8 / col 8 around the top-left finder.
  for (let i = 0; i <= 8; i++) {
    reserved[8 * size + i] = 1; // row 8, cols 0..8
    reserved[i * size + 8] = 1; // col 8, rows 0..8
  }
  // Format info second copy: row 8 (cols size-1..size-8) and col 8 (rows size-7..size-1).
  for (let i = 0; i < 8; i++) reserved[8 * size + (size - 1 - i)] = 1;
  for (let i = 0; i < 7; i++) reserved[(size - 1 - i) * size + 8] = 1;
  if (version < 7) return;
  // Version info blocks (v7+): two 6×3 regions.
  for (let i = 0; i < 6; i++) {
    for (let j = 0; j < 3; j++) {
      reserved[i * size + (size - 11 + j)] = 1; // top-right
      reserved[(size - 11 + j) * size + i] = 1; // bottom-left
    }
  }
}

/** @param {Uint8Array} matrix @param {Uint8Array} reserved @param {number} size @param {number[]} codewords */
function placeData(matrix, reserved, size, codewords) {
  /** @type {number[]} */
  const bits = [];
  for (const b of codewords) {
    for (let i = 7; i >= 0; i--) bits.push((b >> i) & 1);
  }
  let bitIdx = 0;
  let upward = true;
  for (let col = size - 1; col > 0; col -= 2) {
    if (col === 6) col--; // skip vertical timing column
    for (let i = 0; i < size; i++) {
      const r = upward ? size - 1 - i : i;
      for (let c = 0; c < 2; c++) {
        const cc = col - c;
        if (reserved[r * size + cc]) continue;
        let bit = 0;
        if (bitIdx < bits.length) bit = bits[bitIdx++];
        matrix[r * size + cc] = bit;
      }
    }
    upward = !upward;
  }
}

/** @type {Array<(r: number, c: number) => boolean>} */
const MASKS = [
  (r, c) => (r + c) % 2 === 0,
  (r) => r % 2 === 0,
  (r, c) => c % 3 === 0,
  (r, c) => (r + c) % 3 === 0,
  (r, c) => (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0,
  (r, c) => ((r * c) % 2) + ((r * c) % 3) === 0,
  (r, c) => (((r * c) % 2) + ((r * c) % 3)) % 2 === 0,
  (r, c) => (((r + c) % 2) + ((r * c) % 3)) % 2 === 0,
];

/** @param {Uint8Array} matrix @param {Uint8Array} reserved @param {number} size @param {number} maskIdx */
function applyMask(matrix, reserved, size, maskIdx) {
  const fn = MASKS[maskIdx];
  const out = matrix.slice();
  for (let r = 0; r < size; r++) {
    for (let c = 0; c < size; c++) {
      if (reserved[r * size + c]) continue;
      if (fn(r, c)) out[r * size + c] ^= 1;
    }
  }
  return out;
}

/**
 * 15-bit format info: 5 data bits (2 EC + 3 mask) BCH(15,5), XOR mask 0x5412.
 * @param {number} ecBits
 * @param {number} maskIdx
 */
function formatBits(ecBits, maskIdx) {
  const data = (ecBits << 3) | maskIdx;
  let rem = data << 10;
  for (let i = 14; i >= 10; i--) {
    if ((rem >> i) & 1) rem ^= 0x537 << (i - 10);
  }
  return ((data << 10) | (rem & 0x3ff)) ^ 0x5412;
}

/**
 * 18-bit version info: BCH(18,6) for v7+.
 * @param {number} version
 */
function versionBits(version) {
  let rem = version << 12;
  for (let i = 17; i >= 12; i--) {
    if ((rem >> i) & 1) rem ^= 0x1f25 << (i - 12);
  }
  return (version << 12) | (rem & 0xfff);
}

/** @param {number} value @param {number} i */
function bitOf(value, i) {
  return (value >> i) & 1;
}

/** @param {Uint8Array} matrix @param {number} size @param {number} bits */
function placeFormat(matrix, size, bits) {
  // First copy (top-left). Coordinates follow the QR spec: bits 0..6 run down
  // column 8, bit 7 sits at the corner (8,8), bit 8 at (8,7), bits 9..14 back
  // along row 8 toward the finder.
  for (let i = 0; i <= 5; i++) matrix[i * size + 8] = bitOf(bits, i);
  matrix[7 * size + 8] = bitOf(bits, 6);
  matrix[8 * size + 8] = bitOf(bits, 7);
  matrix[8 * size + 7] = bitOf(bits, 8);
  for (let i = 9; i <= 14; i++) matrix[8 * size + (14 - i)] = bitOf(bits, i);
  // Second copy: bits 0..7 along row 8 (top-right), bits 8..14 down col 8 (bottom-left).
  for (let i = 0; i <= 7; i++) matrix[8 * size + (size - 1 - i)] = bitOf(bits, i);
  for (let i = 8; i <= 14; i++) matrix[(size - 15 + i) * size + 8] = bitOf(bits, i);
  // Dark module at (size-8, 8) — always dark.
  matrix[(size - 8) * size + 8] = 1;
}

/** @param {Uint8Array} matrix @param {number} size @param {number} version */
function placeVersion(matrix, size, version) {
  if (version < 7) return;
  const bits = versionBits(version);
  for (let i = 0; i < 18; i++) {
    const bit = bitOf(bits, i);
    matrix[(size - 11 + (i % 3)) * size + Math.floor(i / 3)] = bit; // bottom-left
    matrix[Math.floor(i / 3) * size + (size - 11 + (i % 3))] = bit; // top-right
  }
}

// --- Mask-selection penalties (N1-N4) -------------------------------------

/** @param {Uint8Array} matrix @param {number} size */
function totalPenalty(matrix, size) {
  let total = 0;
  // N1: runs of 5+ same-colour modules in rows then columns.
  for (let pass = 0; pass < 2; pass++) {
    for (let a = 0; a < size; a++) {
      let runColour = -1;
      let runLen = 0;
      for (let b = 0; b < size; b++) {
        const m = matrix[pass === 0 ? a * size + b : b * size + a];
        if (m === runColour) {
          if (++runLen >= 5) total += runLen === 5 ? 3 : 1;
        } else {
          runColour = m;
          runLen = 1;
        }
      }
    }
  }
  // N2: 2×2 blocks of the same colour.
  for (let r = 0; r < size - 1; r++) {
    for (let c = 0; c < size - 1; c++) {
      const m = matrix[r * size + c];
      if (
        m === matrix[r * size + c + 1] &&
        m === matrix[(r + 1) * size + c] &&
        m === matrix[(r + 1) * size + c + 1]
      ) {
        total += 3;
      }
    }
  }
  // N3: 1011101 pattern with a run of four light modules beside it.
  const pattern = [1, 0, 1, 1, 1, 0, 1];
  let n3 = 0;
  /** @param {number} len @param {(i: number) => number} get */
  const scan = (len, get) => {
    let found = 0;
    for (let i = 0; i <= len - 7; i++) {
      let match = true;
      for (let k = 0; k < 7; k++) if (get(i + k) !== pattern[k]) { match = false; break; }
      if (!match) continue;
      found++;
      let lightBefore = true;
      for (let k = i - 4; k < i; k++) { if (k < 0 || get(k) !== 0) { lightBefore = false; break; } }
      let lightAfter = true;
      for (let k = i + 7; k < i + 11; k++) { if (k >= len || get(k) !== 0) { lightAfter = false; break; } }
      if (lightBefore || lightAfter) found++;
    }
    return found;
  };
  for (let r = 0; r < size; r++) n3 += scan(size, (i) => matrix[r * size + i]);
  for (let c = 0; c < size; c++) n3 += scan(size, (i) => matrix[i * size + c]);
  total += n3 * 40;
  // N4: dark-module proportion deviating from 50%.
  let dark = 0;
  for (let i = 0; i < size * size; i++) dark += matrix[i];
  const percent = (dark * 100) / (size * size);
  total += Math.floor(Math.abs(percent - 50) / 5) * 10;
  return total;
}

/**
 * Encode `text` into a QR module matrix.
 * @param {string} text UTF-8 string to encode.
 * @param {object} [opts]
 * @param {"L"|"M"|"Q"|"H"} [opts.ec="M"] Error-correction level.
 * @returns {{ size: number, matrix: Uint8Array } | null} `size` modules per side;
 *   `matrix` is `size*size` with 1 = dark, 0 = light. Null if too large.
 */
export function encodeQrMatrix(text, opts = {}) {
  const ec = opts.ec || "M";
  const ecIndex = EC_LEVELS.indexOf(ec);
  if (ecIndex < 0) throw new Error(`unknown EC level: ${ec}`);
  const textBytes = Array.from(new TextEncoder().encode(text));
  const version = chooseVersion(textBytes.length, ecIndex);
  if (!version) return null;

  const size = 4 * version + 17;
  const matrix = new Uint8Array(size * size);
  const reserved = new Uint8Array(size * size);

  placeFinder(matrix, reserved, size, 0, 0);
  placeFinder(matrix, reserved, size, 0, size - 7);
  placeFinder(matrix, reserved, size, size - 7, 0);
  placeAlignment(matrix, reserved, size, ALIGNMENT[version - 1]);
  reserveFunctionModules(matrix, reserved, size, version);

  placeData(matrix, reserved, size, buildCodewords(textBytes, version, ecIndex));

  let bestMask = 0;
  let bestPenalty = Infinity;
  /** @type {Uint8Array} */
  let bestMatrix = matrix;
  for (let m = 0; m < 8; m++) {
    const masked = applyMask(matrix, reserved, size, m);
    const p = totalPenalty(masked, size);
    if (p < bestPenalty) {
      bestPenalty = p;
      bestMask = m;
      bestMatrix = masked;
    }
  }

  placeFormat(bestMatrix, size, formatBits(EC_BITS[ec], bestMask));
  placeVersion(bestMatrix, size, version);
  return { size, matrix: bestMatrix };
}

// --- Rendering -------------------------------------------------------------

/**
 * Render a QR matrix to an inline SVG string (no external assets, CSP-safe).
 * @param {{ size: number, matrix: Uint8Array }} qr
 * @param {object} [opts]
 * @param {number} [opts.module=8]   Pixels per module.
 * @param {number} [opts.margin=4]   Margin modules (quiet zone).
 * @param {string} [opts.dark="#0f1419"]
 * @param {string} [opts.light="#ffffff"]
 * @param {boolean} [opts.transparent=false] Omit the light background.
 */
export function qrMatrixToSvg(qr, opts = {}) {
  const module = opts.module ?? 8;
  const margin = opts.margin ?? 4;
  const dark = opts.dark ?? "#0f1419";
  const light = opts.light ?? "#ffffff";
  const transparent = opts.transparent ?? false;
  const total = (qr.size + margin * 2) * module;
  let body = "";
  if (!transparent) {
    body += `<rect width="${total}" height="${total}" fill="${light}"/>`;
  }
  for (let r = 0; r < qr.size; r++) {
    for (let c = 0; c < qr.size; c++) {
      if (qr.matrix[r * qr.size + c]) {
        body += `<rect x="${(c + margin) * module}" y="${(r + margin) * module}" width="${module}" height="${module}" fill="${dark}"/>`;
      }
    }
  }
  return `<svg xmlns="http://www.w3.org/2000/svg" width="${total}" height="${total}" viewBox="0 0 ${total} ${total}" shape-rendering="crispEdges">${body}</svg>`;
}

/**
 * One-shot: encode `text` and return inline SVG. Empty string if it won't fit.
 * @param {string} text
 * @param {{ ec?: "L"|"M"|"Q"|"H", module?: number, margin?: number, dark?: string, light?: string, transparent?: boolean }} [opts]
 */
export function renderQrSvg(text, opts = {}) {
  const qr = encodeQrMatrix(text, { ec: opts.ec });
  if (!qr) return "";
  return qrMatrixToSvg(qr, opts);
}
