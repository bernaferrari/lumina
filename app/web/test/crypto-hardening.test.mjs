import assert from "node:assert/strict";
import { chacha20Poly1305Decrypt, chacha20Poly1305Encrypt } from "../src/chacha20-poly1305.js";
import { ControlRecords } from "../src/control-records.js";

{
  const key = new Uint8Array(32);
  const nonce = new Uint8Array(12);
  assert.throws(() => chacha20Poly1305Encrypt(new Uint8Array(31), nonce, new Uint8Array(1)), RangeError);
  assert.throws(() => chacha20Poly1305Encrypt(key, new Uint8Array(11), new Uint8Array(1)), RangeError);
  assert.throws(() => chacha20Poly1305Decrypt(new Uint8Array(31), nonce, new Uint8Array(16)), RangeError);
  assert.throws(() => chacha20Poly1305Decrypt(key, new Uint8Array(11), new Uint8Array(16)), RangeError);
}

{
  const key = new Uint8Array(32).fill(7);
  const records = new ControlRecords(key, key);
  const sealed = new Uint8Array(records.seal(new Uint8Array([1, 2, 3])));
  assert.equal(sealed[0] | sealed[1] | sealed[2] | sealed[3], 0);
  sealed[0] = 1;
  assert.throws(() => records.open(sealed), /Invalid control nonce/);
}

console.log("crypto-hardening.test.mjs ok");
