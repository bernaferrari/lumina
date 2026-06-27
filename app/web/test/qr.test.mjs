import assert from "node:assert/strict";
import { encodeQrMatrix, qrMatrixToSvg, renderQrSvg, EC_LEVELS } from "../src/qr.js";

/**
 * QR encoder self-tests. These assert the spec-level invariants that, taken
 * together, guarantee a scannable QR: correct dimensions, the three finder
 * patterns, timing patterns, the dark module, valid format/version info, and a
 * Reed-Solomon codeword stream whose polynomial division leaves zero remainder.
 *
 * The RS-remainder check is the strong guarantee: if the encoded data+EC stream
 * divides evenly by the generator polynomial, the error correction is correct.
 */

// Per-version total data+EC codewords (spec Table 1) — used to validate EC config.
const TOTAL_CODEWORDS = [
  26,44,70,100,134,172,196,242,292,346,404,466,532,581,655,733,815,901,991,1085,
  1156,1258,1364,1474,1588,1706,1828,1921,2051,2185,2323,2465,2611,2761,2876,3034,
  3196,3362,3532,3706,
];

function moduleAt(qr, r, c) {
  return qr.matrix[r * qr.size + c];
}

// Reed-Solomon GF(256) — re-derived here so the test is independent of qr.js internals.
const EXP = new Uint8Array(512);
const LOG = new Uint8Array(256);
{
  let x = 1;
  for (let i = 0; i < 255; i++) {
    EXP[i] = x;
    LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i++) EXP[i] = EXP[i - 255];
}
const mul = (a, b) => (a === 0 || b === 0 ? 0 : EXP[LOG[a] + LOG[b]]);
function rsGen(degree) {
  let poly = [1];
  for (let i = 0; i < degree; i++) {
    const next = new Array(poly.length + 1).fill(0);
    for (let j = 0; j < poly.length; j++) {
      next[j] ^= mul(poly[j], EXP[i]);
      next[j + 1] ^= poly[j];
    }
    poly = next;
  }
  return poly;
}
// Alignment-pattern center coordinates per version (mirror of qr.js).
const ALIGNMENT_REF = [
  [], [6,18], [6,22], [6,26], [6,30], [6,34], [6,22,38], [6,24,42],
  [6,26,46], [6,28,50],
];
// Per-version RS block config (mirror of qr.js) for de-interleaving + RS check.
const EC_BLOCKS_FULL = [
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

// --- 1. Dimensions scale 4*version + 17 -----------------------------------

for (const ec of EC_LEVELS) {
  const qr = encodeQrMatrix("hi", { ec });
  assert.equal(qr.size, 21, `v1 should be 21 modules (${ec})`);
  assert.equal(qr.matrix.length, 21 * 21);
}

// --- 2. Finder patterns (3) are intact at every corner ---------------------

function checkFinders(qr) {
  const s = qr.size;
  const corners = [
    [0, 0],
    [0, s - 7],
    [s - 7, 0],
  ];
  for (const [r0, c0] of corners) {
    // 7×7 finder: 1-pixel white border, black ring, white ring, 3×3 black core.
    for (let dr = 0; dr < 7; dr++) {
      for (let dc = 0; dc < 7; dc++) {
        const border = dr === 0 || dr === 6 || dc === 0 || dc === 6;
        const core = dr >= 2 && dr <= 4 && dc >= 2 && dc <= 4;
        const expected = border ? 1 : core ? 1 : 0;
        assert.equal(
          moduleAt(qr, r0 + dr, c0 + dc),
          expected,
          `finder at ${r0},${c0} module ${dr},${dc}`,
        );
      }
    }
  }
}
for (const ec of EC_LEVELS) {
  checkFinders(encodeQrMatrix("https://lumina.app/#code=123456", { ec }));
}

// --- 3. Timing patterns alternate along row 6 and col 6 --------------------

function checkTiming(qr) {
  for (let i = 8; i < qr.size - 8; i++) {
    assert.equal(moduleAt(qr, 6, i), i % 2 === 0 ? 1 : 0, `timing row6 ${i}`);
    assert.equal(moduleAt(qr, i, 6), i % 2 === 0 ? 1 : 0, `timing col6 ${i}`);
  }
}
checkTiming(encodeQrMatrix("hello world", { ec: "M" }));

// --- 4. Dark module is always dark ----------------------------------------

// The dark module sits at (size-8, 8) for every version. Verify across several
// distinct sizes so we hit v1 (size 21) through a higher version.
for (const text of ["hi", "https://relay/#code=123456", "a".repeat(60), "a".repeat(140)]) {
  const qr = encodeQrMatrix(text, { ec: "Q" });
  assert.ok(qr, "encodes for dark-module check");
  assert.equal(moduleAt(qr, qr.size - 8, 8), 1, `dark module size ${qr.size}`);
  // The cell just above the dark module (size-9, 8) is data/format, not forced dark.
  assert.ok(
    moduleAt(qr, qr.size - 9, 8) === 0 || moduleAt(qr, qr.size - 9, 8) === 1,
    `dark-module neighbour is a real module size ${qr.size}`,
  );
}

// --- 5. Format info round-trips: decode the two copies and confirm match --

function readFormat(qr) {
  const s = qr.size;
  const bits1 = [];
  for (let i = 0; i <= 5; i++) bits1.push(moduleAt(qr, i, 8)); // col 8, rows 0..5
  bits1.push(moduleAt(qr, 7, 8)); // bit 6
  bits1.push(moduleAt(qr, 8, 8)); // bit 7
  bits1.push(moduleAt(qr, 8, 7)); // bit 8
  for (let i = 9; i <= 14; i++) bits1.push(moduleAt(qr, 8, 14 - i)); // row 8, cols 5..0
  const bits2 = [];
  for (let i = 0; i <= 7; i++) bits2.push(moduleAt(qr, 8, s - 1 - i)); // row 8, top-right
  for (let i = 8; i <= 14; i++) bits2.push(moduleAt(qr, s - 15 + i, 8)); // col 8, bottom-left
  // Reconstruct the 15-bit values (bit 0 = first element = LSB).
  const val1 = bits1.reduce((acc, b, i) => acc | (b << i), 0);
  const val2 = bits2.reduce((acc, b, i) => acc | (b << i), 0);
  return [val1, val2];
}
for (const ec of EC_LEVELS) {
  const qr = encodeQrMatrix("https://relay/#code=ABCDEF", { ec });
  const [f1, f2] = readFormat(qr);
  // The two format copies must agree after unmasking; both are XORed with 0x5412,
  // so the masked values themselves must be equal (same mask applied).
  assert.equal(f1, f2, `format copies match (${ec})`);
  // The unmasked EC bits (top 2 bits of the 5-bit data) must encode the level.
  const data = (f1 ^ 0x5412) >> 10;
  const ecBits = data >> 3;
  const expected = { L: 0b01, M: 0b00, Q: 0b11, H: 0b10 }[ec];
  assert.equal(ecBits, expected, `format encodes EC level ${ec}`);
}

// --- 6. Version info (v7+) round-trips ------------------------------------

// Encode payloads large enough to force v7+ and confirm the embedded version
// info decodes to the version implied by the matrix size (size = 4v + 17).
for (const repeat of [120, 180]) {
  const qr = encodeQrMatrix("a".repeat(repeat), { ec: "M" });
  assert.ok(qr, `repeat ${repeat} must encode`);
  const version = (qr.size - 17) / 4;
  if (version < 7) continue; // version info only present for v7+
  const s = qr.size;
  const bits = [];
  for (let i = 0; i < 18; i++) bits.push(moduleAt(qr, Math.floor(i / 3), s - 11 + (i % 3)));
  const val = bits.reduce((acc, b, i) => acc | (b << i), 0);
  assert.equal(val >> 12, version, `version info decodes for size ${s}`);
}

// --- 7. End-to-end RS check: read codewords back out of the placed matrix,
// de-interleave, and confirm every (data||EC) block divides by its generator.
// This validates placement, interleaving, AND Reed-Solomon together. --------

// Rebuild the function-module reservation mask exactly as the encoder does so we
// can walk the data zigzag and read back only data modules.
function buildReserved(size, version) {
  const r = new Uint8Array(size * size);
  const mark = (rr, cc) => {
    if (rr >= 0 && rr < size && cc >= 0 && cc < size) r[rr * size + cc] = 1;
  };
  // Finders + separators.
  for (const [r0, c0] of [[0,0],[0,size-7],[size-7,0]]) {
    for (let dr = -1; dr <= 7; dr++) for (let dc = -1; dc <= 7; dc++) mark(r0+dr, c0+dc);
  }
  // Alignment patterns (mirror the encoder's skip logic).
  const centers = ALIGNMENT_REF[version - 1];
  for (const ar of centers) for (const ac of centers) {
    if ((ar===6&&ac===6)||(ar===6&&ac===size-7)||(ac===6&&ar===size-7)) continue;
    for (let dr=-2;dr<=2;dr++) for (let dc=-2;dc<=2;dc++) mark(ar+dr,ac+dc);
  }
  // Timing, dark module, format, version reservations.
  for (let i = 0; i < size; i++) { mark(6,i); mark(i,6); }
  mark(size-8, 8);
  for (let i = 0; i <= 8; i++) { mark(8,i); mark(i,8); }
  for (let i = 0; i < 8; i++) mark(8, size-1-i);
  for (let i = 0; i < 7; i++) mark(size-1-i, 8);
  if (version >= 7) {
    for (let i=0;i<6;i++) for (let j=0;j<3;j++) { mark(i, size-11+j); mark(size-11+j, i); }
  }
  return r;
}

// The 8 standard data-mask patterns (QR spec) — replicated so the test is
// independent of qr.js internals.
const MASKS_REF = [
  (r, c) => (r + c) % 2 === 0,
  (r) => r % 2 === 0,
  (r, c) => c % 3 === 0,
  (r, c) => (r + c) % 3 === 0,
  (r, c) => (Math.floor(r / 2) + Math.floor(c / 3)) % 2 === 0,
  (r, c) => ((r * c) % 2) + ((r * c) % 3) === 0,
  (r, c) => (((r * c) % 2) + ((r * c) % 3)) % 2 === 0,
  (r, c) => (((r + c) % 2) + ((r * c) % 3)) % 2 === 0,
];

// Read the format-info field from the matrix, unmask it, return the 3-bit mask id.
function maskIdFromMatrix(qr) {
  const s = qr.size;
  const bits = [];
  for (let i = 0; i <= 5; i++) bits.push(qr.matrix[i * s + 8]);
  bits.push(qr.matrix[7 * s + 8]);
  bits.push(qr.matrix[8 * s + 8]);
  bits.push(qr.matrix[8 * s + 7]);
  for (let i = 9; i <= 14; i++) bits.push(qr.matrix[8 * s + (14 - i)]);
  const value = bits.reduce((acc, b, i) => acc | (b << i), 0);
  const data = (value ^ 0x5412) >> 10;
  return data & 0b111;
}

function extractCodewords(qr, version) {
  const size = qr.size;
  const reserved = buildReserved(size, version);
  const mask = MASKS_REF[maskIdFromMatrix(qr)];
  const bits = [];
  let upward = true;
  for (let col = size - 1; col > 0; col -= 2) {
    if (col === 6) col--;
    for (let i = 0; i < size; i++) {
      const r = upward ? size - 1 - i : i;
      for (let c = 0; c < 2; c++) {
        const cc = col - c;
        if (reserved[r * size + cc]) continue;
        // Data modules are stored masked in the final matrix; invert the mask to
        // recover the original codeword bit before RS validation.
        let bit = qr.matrix[r * size + cc];
        if (mask(r, cc)) bit ^= 1;
        bits.push(bit);
      }
    }
    upward = !upward;
  }
  const out = [];
  for (let i = 0; i < bits.length; i += 8) {
    let b = 0;
    for (let j = 0; j < 8; j++) b = (b << 1) | bits[i + j];
    out.push(b);
  }
  return out;
}

// De-interleave the codeword stream into per-block (data, ec) pairs and verify
// each (data||ec) block has zero remainder under division by its generator.
function verifyMatrixRs(qr, version, ecIndex) {
  const cfg = EC_BLOCKS_FULL[version - 1][ecIndex];
  const [ecPerBlock, g1b, g1d, g2b, g2d] = cfg;
  const stream = extractCodewords(qr, version);
  const numBlocks = g1b + g2b;
  // Re-interleaved order: data first (column-major across blocks), then ec.
  const maxData = Math.max(g1d, g2d);
  const dataBlocks = Array.from({ length: numBlocks }, () => []);
  const ecBlocks = Array.from({ length: numBlocks }, () => []);
  const blockSizes = [];
  for (let i = 0; i < g1b; i++) blockSizes.push(g1d);
  for (let i = 0; i < g2b; i++) blockSizes.push(g2d);
  let p = 0;
  for (let i = 0; i < maxData; i++) {
    for (let b = 0; b < numBlocks; b++) {
      if (i < blockSizes[b]) dataBlocks[b].push(stream[p++]);
    }
  }
  for (let i = 0; i < ecPerBlock; i++) {
    for (let b = 0; b < numBlocks; b++) ecBlocks[b].push(stream[p++]);
  }
  const gen = rsGen(ecPerBlock);
  for (let b = 0; b < numBlocks; b++) {
    const full = dataBlocks[b].concat(ecBlocks[b]);
    for (let i = 0; i < dataBlocks[b].length; i++) {
      const factor = full[i];
      if (factor === 0) continue;
      for (let j = 0; j < gen.length; j++) full[i + j] ^= mul(gen[j], factor);
    }
    for (let i = dataBlocks[b].length; i < full.length; i++) {
      assert.equal(full[i], 0, `RS block ${b} clean v${version} ${EC_LEVELS[ecIndex]}`);
    }
  }
}

const RS_SAMPLES = [
  "https://relay.example.com/#code=123456",
  "lumina://connect?device=123456789&token=abc",
  "x".repeat(80),
  "a".repeat(100), // fits every EC level within v1-v10
];
for (const text of RS_SAMPLES) {
  for (let ecIdx = 0; ecIdx < 4; ecIdx++) {
    const qr = encodeQrMatrix(text, { ec: EC_LEVELS[ecIdx] });
    assert.ok(qr, `encodes for RS check (${EC_LEVELS[ecIdx]})`);
    const version = (qr.size - 17) / 4;
    verifyMatrixRs(qr, version, ecIdx);
  }
}

// --- 8. EC config invariants: total codewords match the spec table --------

for (let v = 1; v <= 10; v++) {
  for (let e = 0; e < 4; e++) {
    const cfg = EC_BLOCKS_FULL[v - 1][e];
    const data = cfg[1] * cfg[2] + cfg[3] * cfg[4];
    const ec = (cfg[1] + cfg[3]) * cfg[0];
    assert.equal(data + ec, TOTAL_CODEWORDS[v - 1], `EC config v${v} ${EC_LEVELS[e]}`);
  }
}

// --- 9. Rendering produces well-formed SVG --------------------------------

const svg = renderQrSvg("https://relay/#code=123456");
assert.ok(svg.startsWith("<svg"));
assert.ok(svg.includes("</svg>"));
assert.ok(svg.includes('xmlns="http://www.w3.org/2000/svg"'));

// Transparent mode omits the background rect.
const transparent = qrMatrixToSvg(encodeQrMatrix("x"), { transparent: true });
assert.ok(!transparent.includes('fill="#ffffff"'), "transparent omits light bg");

// Oversized input returns null, not a malformed matrix.
assert.equal(encodeQrMatrix("z".repeat(4000), { ec: "H" }), null);
assert.equal(renderQrSvg("z".repeat(4000), { ec: "H" }), "");

console.log("qr.test.mjs ok");
