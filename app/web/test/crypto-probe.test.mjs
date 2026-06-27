import assert from "node:assert/strict";
import { probeChaCha20Poly1305 } from "../src/crypto-probe.js";

const realCrypto = globalThis.crypto;

// 1) Node's webcrypto does NOT implement ChaCha20-Poly1305 (importKey throws
//    NotSupportedError). The probe MUST report false here — proving it does not
//    suffer the false positive of the old presence-only check, which is exactly
//    the Firefox/Safari bug the helper exists to fix.
const nodeSupported = await probeChaCha20Poly1305();
assert.equal(typeof nodeSupported, "boolean");
assert.equal(nodeSupported, false, "Node lacks ChaCha20-Poly1305; probe must not false-positive");

function withCrypto(fake, fn) {
  Object.defineProperty(globalThis, "crypto", { configurable: true, value: fake });
}

// 2) Simulate a supporting browser (Chrome): importKey succeeds and the bogus
//    decrypt fails with OperationError (bad tag) -> classified as "supported".
try {
  withCrypto({
    subtle: {
      async importKey() {
        return {};
      },
      async decrypt() {
        const e = new Error("bad tag");
        e.name = "OperationError";
        throw e;
      },
    },
  });
  assert.equal(await probeChaCha20Poly1305(), true, "OperationError => supported");
} finally {
  withCrypto(realCrypto);
}

// 3) Simulate Firefox/Safari: algorithm unknown -> NotSupportedError -> false.
try {
  withCrypto({
    subtle: {
      async importKey() {
        const e = new Error("unsupported");
        e.name = "NotSupportedError";
        throw e;
      },
    },
  });
  assert.equal(await probeChaCha20Poly1305(), false, "NotSupportedError => unsupported");
} finally {
  withCrypto(realCrypto);
}

// 4) No SubtleCrypto at all -> false (no throw).
try {
  withCrypto({ subtle: {} });
  assert.equal(await probeChaCha20Poly1305(), false, "missing importKey/decrypt => false");
} finally {
  withCrypto(realCrypto);
}

console.log("crypto-probe.test.mjs ok");
