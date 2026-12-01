/**
 * Viewer video pipeline: packet decryption, codec probing & validation,
 * latest-slot coalesced decoding, resolution tracking, and pipeline stats.
 */

import { incompatibleVideoCodec } from "./session-intent.js";
import { probeDecoderSupport } from "./decoder.js";
import { decryptVideoPayload } from "./crypto.js";

export const UNSUPPORTED_DECODER_MESSAGE =
  "This browser cannot display the remote screen. Try an up-to-date browser or the native Lumina app.";

const UPDATE_HOST_CODEC_MESSAGE =
  "Update Lumina on the computer to use this video connection.";

/**
 * Copy a Uint8Array view into a standalone ArrayBuffer (never SharedArrayBuffer).
 *
 * @param {Uint8Array} bytes
 * @returns {ArrayBuffer}
 */
function toArrayBuffer(bytes) {
  const copy = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(copy).set(bytes);
  return copy;
}

/**
 * Create the viewer video pipeline controller owning decryption, latest-slot
 * frame coalescing, decoder codec selection/recovery, and frame counters.
 *
 * @param {import("./viewer-types.js").ViewerVideoDeps} deps
 * @returns {import("./viewer-types.js").ViewerVideoController}
 */
export function createViewerVideo({
  state,
  view,
  decoder,
  latestVideoSlot,
  sessionCollab,
  runtime,
  onFirstFrame,
  probeDecoderSupportFn = probeDecoderSupport,
}) {
  /** @type {import("./viewer-types.js").ViewerVideoStats} */
  const stats = {
    framesIngested: 0,
    framesDecoded: 0,
    decryptErrors: 0,
    droppedUnencrypted: 0,
  };

  /**
   * Decrypt an incoming video packet when encrypted, or reject cleartext frames
   * on an already-authenticated WebRTC E2EE session.
   *
   * @param {import("./viewer-types.js").VideoPacket} packet
   * @param {() => boolean} [isCurrent]
   * @returns {Promise<import("./viewer-types.js").VideoPacket | null>}
   */
  async function decodePacket(packet, isCurrent = () => true) {
    if (!isCurrent()) return null;
    if (!packet.encrypted) {
      if (state.webrtc && state.e2eeReady) {
        stats.droppedUnencrypted += 1;
        return null;
      }
      return packet;
    }
    if (!state.sessionCryptoKey) {
      view.showOverlay("Encrypted stream — waiting for session keys…", true);
      return null;
    }
    try {
      const plain = await decryptVideoPayload(state.sessionCryptoKey, packet.payload, packet);
      return {
        ...packet,
        encrypted: false,
        payload: toArrayBuffer(plain),
      };
    } catch (error) {
      stats.decryptErrors += 1;
      console.warn("decrypt failed", error);
      if (isCurrent()) view.showOverlay("Could not decrypt video frame", true);
      return null;
    }
  }

  /**
   * Coalesce incoming video packets through the latest-frame slot and feed the
   * decoder while the originating connection attempt still owns the session.
   *
   * @param {import("./viewer-types.js").VideoPacket} packet
   * @param {() => boolean} [isCurrent]
   */
  async function ingestVideoPacket(packet, isCurrent = () => true) {
    stats.framesIngested += 1;
    const attempt = runtime.connectionAttempt;
    const current = () => attempt === runtime.connectionAttempt && isCurrent();
    latestVideoSlot.publish(packet, async (latest) => {
      if (!current()) return;
      const decoded = await decodePacket(latest, current);
      if (!decoded || !current()) return;
      if (await decoder.decode(decoded) && current()) {
        if (stats.framesDecoded === 0) onFirstFrame?.();
        stats.framesDecoded += 1;
        view.showOverlay("", false);
        const size = `${decoded.width}x${decoded.height}`;
        if (size !== runtime.cursorFrameSize) {
          runtime.cursorFrameSize = size;
          sessionCollab.renderCollabCursors();
        }
      }
    });
  }

  /** @returns {Promise<string[]>} */
  async function probeCodecs() {
    return probeDecoderSupportFn();
  }

  /**
   * Verify at least one video codec is decodable; report an error status if not.
   *
   * @param {() => boolean} [isCurrent]
   * @returns {Promise<boolean>}
   */
  async function ensureCodecs(isCurrent = () => true) {
    const codecs = await probeCodecs();
    if (!isCurrent()) return false;
    if (codecs.length === 0) {
      view.setStatus(UNSUPPORTED_DECODER_MESSAGE, "error");
      return false;
    }
    return true;
  }

  /**
   * Validate and configure the host-selected codec for a gateway session.
   *
   * @param {string | null | undefined} videoCodec
   * @param {string[] | null} [offeredCodecs]
   * @returns {{ ok: true } | { ok: false, errorMessage: string }}
   */
  function selectGatewayCodec(videoCodec, offeredCodecs = null) {
    if (videoCodec && offeredCodecs && !offeredCodecs.includes(videoCodec)) {
      return { ok: false, errorMessage: incompatibleVideoCodec(videoCodec).message };
    }
    try {
      if (!videoCodec) throw new Error("Missing video codec");
      decoder.setCodec(videoCodec);
      return { ok: true };
    } catch {
      return { ok: false, errorMessage: UPDATE_HOST_CODEC_MESSAGE };
    }
  }

  function closeDecoder() {
    decoder.close();
  }

  function reset() {
    runtime.cursorFrameSize = "";
    stats.framesIngested = 0;
    stats.framesDecoded = 0;
    stats.decryptErrors = 0;
    stats.droppedUnencrypted = 0;
    latestVideoSlot.clear();
    decoder.close();
  }

  return {
    stats,
    decodePacket,
    ingestVideoPacket,
    probeCodecs,
    ensureCodecs,
    selectGatewayCodec,
    closeDecoder,
    reset,
  };
}
