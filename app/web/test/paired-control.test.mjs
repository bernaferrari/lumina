import { test } from "node:test";
import assert from "node:assert/strict";
import { LuminaWebRtcViewer } from "../src/webrtc.js";
import { encodeControlMessage } from "../src/protocol.js";
import { MSG_CLIPBOARD } from "../src/control.js";
import {
  HANDSHAKE_VERSION,
  LABEL_AUTH, LABEL_CTRL_C2S, LABEL_CTRL_S2C, ROLE_CLIENT, ROLE_SERVER,
  base64ToBytes, buildTranscript, bytesToBase64, combineHybridSalt, computeAuthProof,
  deriveSessionChannelKey, encodeHandshakeFrame, parseControlEnvelope,
} from "../src/native-handshake.js";
import { mlKem768Encaps } from "../src/ml-kem-768.js";
import { decryptVideoRecordJs, encryptVideoRecordJs } from "../src/chacha20-poly1305.js";
import { ControlRecords } from "../src/control-records.js";
import { acknowledgeVideoSession, readVideoSessionRequest, DEFAULT_VIDEO_PROFILE } from "../src/session-intent.js";

test("real browser handshake seals control and rejects a relay's plaintext, tamper and replay", async () => {
  globalThis.window = { setTimeout, clearTimeout, clearInterval };
  const credential = "independent-endpoint-pairing-fixture";
  const updates = [];
  const modes = [];
  const viewer = new LuminaWebRtcViewer({
    relayEndpoint: "https://relay.example.test", password: credential,
    onVideoPacket() {}, onClipboard: (text) => updates.push(text),
    onE2ee: (result) => modes.push(result.mode),
  });
  viewer.pc = { close() {} };
  const wire = [];
  let authKey, serverSendKey, serverReceiveKey;
  let serverRecords;
  const serverKeyPair = await crypto.subtle.generateKey({ name: "X25519" }, true, ["deriveBits"]);
  const serverPubB64 = bytesToBase64(await crypto.subtle.exportKey("raw", serverKeyPair.publicKey));
  let transcript;
  let step = 0;
  let serverWork = Promise.resolve();
  viewer.controlChannel = {
    readyState: "open", bufferedAmount: 0, close() { this.readyState = "closed"; },
    send(buffer) {
      wire.push(new Uint8Array(buffer).slice());
      if (step >= 2) {
        serverRecords ??= new ControlRecords(serverSendKey, serverReceiveKey);
        const { profile } = readVideoSessionRequest(serverRecords.open(buffer), DEFAULT_VIDEO_PROFILE);
        const response = acknowledgeVideoSession(profile, "H264");
        viewer.handleControlBinary(serverRecords.seal(response));
        return;
      }
      const message = JSON.parse(new TextDecoder().decode(parseControlEnvelope(buffer).payload));
      const thisStep = step++;
      serverWork = serverWork.then(async () => {
        if (thisStep === 0) {
          const clientPublic = await crypto.subtle.importKey("raw", base64ToBytes(message.pubkey), { name: "X25519" }, false, []);
          const shared = new Uint8Array(await crypto.subtle.deriveBits({ name: "X25519", public: clientPublic }, serverKeyPair.privateKey, 256));
          const { ciphertext, sharedSecret: pqShared } = mlKem768Encaps(base64ToBytes(message.kem_pubkey));
          const serverHello = {
            version: HANDSHAKE_VERSION,
            pubkey: serverPubB64,
            random: bytesToBase64(new Uint8Array(32).fill(0x73)),
            kem_ciphertext: bytesToBase64(ciphertext),
          };
          const hybridSalt = combineHybridSalt(shared, pqShared);
          transcript = buildTranscript(message, serverHello);
          const secret = new TextEncoder().encode(credential);
          [authKey, serverSendKey, serverReceiveKey] = await Promise.all([
            deriveSessionChannelKey(hybridSalt, secret, LABEL_AUTH, transcript),
            deriveSessionChannelKey(hybridSalt, secret, LABEL_CTRL_S2C, transcript),
            deriveSessionChannelKey(hybridSalt, secret, LABEL_CTRL_C2S, transcript),
          ]);
          viewer.handleControlBinary(encodeHandshakeFrame(serverHello));
        } else {
          assert.deepEqual(base64ToBytes(message.proof), await computeAuthProof(authKey, transcript, ROLE_CLIENT));
          viewer.handleControlBinary(encodeHandshakeFrame({ proof: bytesToBase64(await computeAuthProof(authKey, transcript, ROLE_SERVER)) }));
        }
      });
    },
  };
  await viewer.runNativeHandshakeIfPossible();
  await serverWork;
  assert.deepEqual(modes, ["webrtc-native-fs"]);
  // The session intent consumed sequence zero in each authenticated direction.
  viewer.controlChannel.send = buffer => wire.push(new Uint8Array(buffer).slice());
  const command = encodeControlMessage(1, new TextEncoder().encode("paired-command"));
  assert.equal(viewer.sendControl(command), true);
  assert.notDeepEqual(wire.at(-1), new Uint8Array(command), "authenticated controls must never cross a relay as plaintext");
  assert.deepEqual(decryptVideoRecordJs(serverReceiveKey, wire.at(-1)), new Uint8Array(command));
  const clipboard = encodeControlMessage(MSG_CLIPBOARD, new TextEncoder().encode(JSON.stringify({ text: "authenticated" })));
  const record = serverRecords.seal(clipboard);
  await viewer.handleControlMessage(record);
  assert.deepEqual(updates, ["authenticated"]);
  await viewer.handleControlMessage(record);
  await viewer.handleControlMessage(clipboard);
  const tampered = new Uint8Array(record.slice(0));
  tampered[tampered.length - 1] ^= 1;
  await viewer.handleControlMessage(tampered.buffer);
  assert.deepEqual(updates, ["authenticated"], "replay, plaintext and tamper must not dispatch another command");
  viewer.disconnect();
});
