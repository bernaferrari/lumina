import { decryptVideoRecordJs, encryptVideoRecordJs } from "./chacha20-poly1305.js";

/** Non-cloneable directional sender, matching lumina_crypto::Encryptor. */
export class EncryptedRecordSender {
  constructor(key, maxPlaintextBytes = 64 * 1024 - 28) {
    if (key?.length !== 32) throw new Error("Invalid record key");
    this.key = new Uint8Array(key);
    this.maxPlaintextBytes = maxPlaintextBytes;
    this.next = 0n;
  }

  seal(buffer, aad = new Uint8Array(0)) {
    const bytes = new Uint8Array(buffer);
    if (bytes.length > this.maxPlaintextBytes) throw new RangeError("Encrypted record exceeds its size limit");
    if (this.next >= 0xffffffffffffffffn) throw new Error("Control session needs a new key");
    const nonce = new Uint8Array(12);
    new DataView(nonce.buffer).setBigUint64(4, this.next++, true);
    return encryptVideoRecordJs(this.key, bytes, nonce, aad).buffer;
  }

  clear() { this.key.fill(0); }
}

/** Ordered control records, wire-compatible with lumina_crypto::{Encryptor,Decryptor}. */
export class ControlRecords {
  constructor(sendKey, receiveKey) {
    if (receiveKey?.length !== 32) throw new Error("Invalid control key");
    this.sender = new EncryptedRecordSender(sendKey);
    this.receiveKey = new Uint8Array(receiveKey);
    this.highest = null;
  }

  seal(buffer) { return this.sender.seal(buffer); }

  open(buffer) {
    const record = new Uint8Array(buffer);
    if (record.length < 28 || record.length > 64 * 1024) throw new Error("Invalid control record");
    const sequence = new DataView(record.buffer, record.byteOffset, record.byteLength).getBigUint64(4, true);
    if (this.highest !== null && sequence <= this.highest) throw new Error("Control replay rejected");
    const plaintext = decryptVideoRecordJs(this.receiveKey, record);
    this.highest = sequence; // A forged record must never advance the receive counter.
    return plaintext.buffer.slice(plaintext.byteOffset, plaintext.byteOffset + plaintext.byteLength);
  }

  clear() {
    this.sender.clear();
    this.receiveKey.fill(0);
  }
}
