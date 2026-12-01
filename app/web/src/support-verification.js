// First contact over WebRTC DTLS. As in native Ask to connect, the viewer commits
// before seeing host randomness. Both people authenticate the resulting short
// string out of band before either endpoint starts the ordinary media handshake.
import { bytesToBase64, encodeHandshakeFrame, MSG_HANDSHAKE, parseControlEnvelope } from "./native-handshake.js";

const VERSION = "lumina-browser-support-v1";
const WAIT_MS = 90_000;
const STEP_MS = 8_000;
const encoder = new TextEncoder();
const randomNonce = () => bytesToBase64(crypto.getRandomValues(new Uint8Array(32)));

/** @param {unknown} value */
function validNonce(value) {
  return typeof value === "string" && /^[A-Za-z0-9+/]{43}=$/.test(value) && btoa(atob(value)) === value;
}

/** @param {string} label @param {string[]} values */
async function digest(label, ...values) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", encoder.encode(JSON.stringify([VERSION, label, ...values]))));
}

/** @param {ArrayBuffer | null} frame */
export function readSupportMessage(frame) {
  const envelope = frame && parseControlEnvelope(frame);
  if (envelope?.kind !== MSG_HANDSHAKE || envelope.payload.length > 1024) return null;
  try {
    const msg = JSON.parse(new TextDecoder().decode(envelope.payload));
    return msg?.protocol === VERSION ? msg : null;
  } catch { return null; }
}

/** @typedef {import("./native-handshake.js").NativeHandshakeControl} Channel */
/** @param {Channel} channel @param {string} step @param {string} [value] @param {string} [code] */
function send(channel, step, value, code) {
  if (channel.send(encodeHandshakeFrame({ protocol: VERSION, step, value, code })) === false) throw new Error("The verification connection closed.");
}

/** @param {Channel} channel @param {string} step @param {number} [timeout] */
async function receive(channel, step, timeout = STEP_MS) {
  const message = readSupportMessage(await channel.waitForBinary(timeout));
  if (message?.step !== step) throw new Error("Verification ended. Ask for a new code from the browser sharing its screen.");
  return message.value;
}

/** @param {RTCSessionDescription | null} description */
function fingerprint(description) {
  const values = new Map();
  for (const line of description?.sdp.split(/\r?\n/) ?? []) {
    if (!/^a=fingerprint:/i.test(line)) continue;
    const match = /^a=fingerprint:sha-(256|384|512)\s+([\da-f]{2}(?::[\da-f]{2})+)$/i.exec(line.trim());
    if (!match) throw new Error("Could not verify this browser’s secure connection.");
    const [, bits, value] = match;
    const hex = value.toLowerCase();
    if (hex.split(":").length !== Number(bits) / 8 || (values.has(bits) && values.get(bits) !== hex)) {
      throw new Error("Invalid connection fingerprint.");
    }
    values.set(bits, hex);
  }
  if (!values.size) throw new Error("Missing connection fingerprint.");
  return [...values].sort().map(([bits, hex]) => `a=fingerprint:sha-${bits} ${hex}`).join("\n");
}

/** @param {RTCPeerConnection} pc @param {boolean} host @param {string} code */
function binding(pc, host, code) {
  const local = fingerprint(pc.localDescription), remote = fingerprint(pc.remoteDescription);
  if (local === remote) throw new Error("Invalid connection fingerprints.");
  return JSON.stringify([code, ...(host ? [remote, local] : [local, remote])]);
}

/** @param {string} transcript @param {string} viewer @param {string} host */
async function result(transcript, viewer, host) {
  if (viewer === host) throw new Error("Invalid verification challenge.");
  const sas = await digest("compare", transcript, viewer, host);
  const number = new DataView(sas.buffer).getBigUint64(0) % 1_000_000n;
  return { digits: String(number).padStart(6, "0"), secret: bytesToBase64(await digest("media credential", transcript, viewer, host)) };
}

/** @typedef {(digits: string, host: boolean, signal: AbortSignal) => Promise<boolean>} Approval */
/** @param {Channel} channel @param {RTCPeerConnection} pc @param {string} code @param {AbortSignal} owner @param {Approval} approve */
export async function verifyViewer(channel, pc, code, owner, approve = confirmVerification) {
  const transcript = binding(pc, false, code);
  const viewer = randomNonce();
  send(channel, "request", bytesToBase64(await digest("commit", transcript, viewer)), code);
  const host = await receive(channel, "challenge");
  if (!validNonce(host)) throw new Error("Invalid verification challenge.");
  send(channel, "reveal", viewer);
  const { digits, secret } = await result(transcript, viewer, host);
  const deadline = performance.now() + WAIT_MS;
  const signal = AbortSignal.any([owner, AbortSignal.timeout(WAIT_MS)]);
  if (!await approve(digits, false, signal)) throw new Error("Screen sharing was not approved.");
  signal.throwIfAborted();
  send(channel, "confirmed");
  await receive(channel, "allowed", Math.max(1, deadline - performance.now()));
  signal.throwIfAborted();
  return secret;
}

/** @param {Channel} channel @param {RTCPeerConnection} pc @param {string} code @param {string} commitment @param {AbortSignal} owner @param {Approval} approve */
export async function verifyHost(channel, pc, code, commitment, owner, approve = confirmVerification) {
  const transcript = binding(pc, true, code);
  if (!validNonce(commitment)) throw new Error("Invalid verification request.");
  const host = randomNonce();
  send(channel, "challenge", host);
  const viewer = await receive(channel, "reveal");
  if (!validNonce(viewer) || commitment !== bytesToBase64(await digest("commit", transcript, viewer))) throw new Error("The verification numbers could not be authenticated.");
  const { digits, secret } = await result(transcript, viewer, host);
  const deadline = performance.now() + WAIT_MS;
  const signal = AbortSignal.any([owner, AbortSignal.timeout(WAIT_MS)]);
  if (!await approve(digits, true, signal)) throw new Error("Screen sharing was not approved.");
  signal.throwIfAborted();
  await receive(channel, "confirmed", Math.max(1, deadline - performance.now()));
  signal.throwIfAborted();
  send(channel, "allowed");
  return secret;
}

/** @type {Approval} */
export async function confirmVerification(digits, host, signal) {
  const dialog = /** @type {HTMLDialogElement} */ (document.getElementById("verify-viewer"));
  const output = dialog?.querySelector("output");
  const title = dialog?.querySelector("h2");
  const allow = dialog?.querySelector("button[value=allow]");
  if (!dialog || !output || !title || !allow || signal.aborted || dialog.open) return false;
  if (host) {
    const invitation = /** @type {HTMLDialogElement | null} */ (document.getElementById("share-dialog"));
    if (invitation?.open) invitation.close();
  }
  output.textContent = digits.slice(0, 3) + " " + digits.slice(3);
  title.textContent = host ? "Allow this viewer?" : "Verify the sharing computer";
  allow.textContent = host ? "Allow viewer" : "Numbers match";
  dialog.returnValue = "";
  dialog.showModal();
  return new Promise(resolve => {
    const abort = () => dialog.close("cancel");
    dialog.addEventListener("close", () => {
      signal.removeEventListener("abort", abort);
      resolve(!signal.aborted && dialog.returnValue === "allow");
    }, { once: true });
    signal.addEventListener("abort", abort, { once: true });
  });
}
