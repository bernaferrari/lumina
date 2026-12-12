import assert from "node:assert/strict";
import test from "node:test";
import { createPublicKey, decapsulate, encapsulate, generateKeyPairSync } from "node:crypto";
import {
  ML_KEM_768_CT_LEN,
  ML_KEM_768_DK_LEN,
  ML_KEM_768_EK_LEN,
  ML_KEM_768_SS_LEN,
  mlKem768Decaps,
  mlKem768Encaps,
  mlKem768KeyGen,
  sha3_256,
  sha3_512,
  shake128,
  shake256,
} from "../src/ml-kem-768.js";

function toHex(bytes) {
  return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
}

test("FIPS 202 SHA3-256, SHA3-512, SHAKE128, SHAKE256 match NIST empty & abc vectors", () => {
  const empty = new Uint8Array(0);
  const abc = new TextEncoder().encode("abc");

  assert.equal(
    toHex(sha3_256(empty)),
    "a7ffc6f8bf1ed76651c14756a061d662f580ff4de43b49fa82d80a4b80f8434a",
  );
  assert.equal(
    toHex(sha3_256(abc)),
    "3a985da74fe225b2045c172d6bd390bd855f086e3e9d525b46bfe24511431532",
  );
  assert.equal(
    toHex(sha3_512(empty)),
    "a69f73cca23a9ac5c8b567dc185a756e97c982164fe25859e0d1dcc1475c80a615b2123af1f5f94c11e3e9402c3ac558f500199d95b6d3e301758586281dcd26",
  );
  assert.equal(
    toHex(shake128(empty, 32)),
    "7f9c2ba4e88f827d616045507605853ed73b8093f6efbc88eb1a6eacfa66ef26",
  );
  assert.equal(
    toHex(shake256(empty, 32)),
    "46b9dd2b0ba88d13233b3feb743eeb243fcd52ea62b81b82b50c27646ed5762f",
  );
});

test("ML-KEM-768 keygen, encapsulate, and decapsulate agree on shared secret", () => {
  const { encapsulationKey, decapsulationKey } = mlKem768KeyGen();
  assert.equal(encapsulationKey.length, ML_KEM_768_EK_LEN);
  assert.equal(decapsulationKey.length, ML_KEM_768_DK_LEN);

  const { ciphertext, sharedSecret } = mlKem768Encaps(encapsulationKey);
  assert.equal(ciphertext.length, ML_KEM_768_CT_LEN);
  assert.equal(sharedSecret.length, ML_KEM_768_SS_LEN);

  const decapsulated = mlKem768Decaps(decapsulationKey, ciphertext);
  assert.deepEqual(decapsulated, sharedSecret);
});

test("browser ML-KEM-768 interoperates with Node's native implementation in both directions", () => {
  const { publicKey, privateKey } = generateKeyPairSync("ml-kem-768");
  // SPKI ends with the raw public key. Reuse its algorithm identifier and
  // BIT STRING header to import an independently generated browser key.
  const spki = publicKey.export({ format: "der", type: "spki" });
  const host = mlKem768Encaps(spki.subarray(-ML_KEM_768_EK_LEN));
  assert.deepEqual(new Uint8Array(decapsulate(privateKey, host.ciphertext)), host.sharedSecret);

  const viewer = mlKem768KeyGen();
  const browserKey = createPublicKey({
    format: "der", type: "spki",
    key: Buffer.concat([spki.subarray(0, -ML_KEM_768_EK_LEN), viewer.encapsulationKey]),
  });
  const { ciphertext, sharedKey } = encapsulate(browserKey);
  assert.deepEqual(mlKem768Decaps(viewer.decapsulationKey, ciphertext), new Uint8Array(sharedKey));
});

test("ML-KEM-768 rejects non-canonical encapsulation keys and implicitly rejects tampered ciphertexts", () => {
  const { encapsulationKey, decapsulationKey } = mlKem768KeyGen();
  const { ciphertext, sharedSecret } = mlKem768Encaps(encapsulationKey);

  // Tampered ciphertext returns a different secret (implicit rejection), never throws.
  const tampered = new Uint8Array(ciphertext);
  tampered[0] ^= 0x01;
  const rejected = mlKem768Decaps(decapsulationKey, tampered);
  assert.equal(rejected.length, ML_KEM_768_SS_LEN);
  assert.notDeepEqual(rejected, sharedSecret);

  // Non-canonical 12-bit coefficient >= 3329 in encapsulation key is rejected per FIPS 203 §7.2.
  const badEk = new Uint8Array(ML_KEM_768_EK_LEN).fill(0xff);
  assert.throws(() => mlKem768Encaps(badEk));
  assert.throws(() => mlKem768Encaps(new Uint8Array(ML_KEM_768_EK_LEN - 1)));
});
