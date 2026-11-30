import { decryptVideoRecordJs, encryptVideoRecordJs } from "./chacha20-poly1305.js";

/** Non-cloneable directional sender, matching lumina_crypto::Encryptor. */
export class EncryptedRecordSender {
  /**
   * @param {Uint8Array} key
   * @param {number} [maxPlaintextBytes]
   */
  constructor(key, maxPlaintextBytes = 64 * 1024 - 28) {
    if (key?.length !== 32) throw new Error("Invalid record key");
    this.key = new Uint8Array(key);
    this.maxPlaintextBytes = maxPlaintextBytes;
    this.next = 0n;
  }

  /**
   * @param {ArrayBuffer | Uint8Array} buffer
   * @param {Uint8Array} [aad]
   */
  seal(buffer, aad = new Uint8Array(0)) {
    const bytes = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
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
  /**
   * @param {Uint8Array} sendKey
   * @param {Uint8Array} receiveKey
   */
  constructor(sendKey, receiveKey) {
    if (receiveKey?.length !== 32) throw new Error("Invalid control key");
    this.sender = new EncryptedRecordSender(sendKey);
    this.receiveKey = new Uint8Array(receiveKey);
    /** @type {bigint | null} */
    this.highest = null;
  }

  /** @param {ArrayBuffer | Uint8Array} buffer */
  seal(buffer) { return this.sender.seal(buffer); }

  /** @param {ArrayBuffer | Uint8Array} buffer */
  open(buffer) {
    const record = buffer instanceof Uint8Array ? buffer : new Uint8Array(buffer);
    if (record.length < 28 || record.length > 64 * 1024) throw new Error("Invalid control record");
    if ((record[0] | record[1] | record[2] | record[3]) !== 0) throw new Error("Invalid control nonce");
    const sequence = new DataView(record.buffer, record.byteOffset, record.byteLength).getBigUint64(4, true);
    if (this.highest !== null && sequence <= this.highest) throw new Error("Control replay rejected");
    const plaintext = decryptVideoRecordJs(this.receiveKey, record);
    this.highest = sequence; // A forged record must never advance the receive counter.
    return /** @type {ArrayBuffer} */ (plaintext.buffer.slice(plaintext.byteOffset, plaintext.byteOffset + plaintext.byteLength));
  }

  clear() {
    this.sender.clear();
    this.receiveKey.fill(0);
  }
}
