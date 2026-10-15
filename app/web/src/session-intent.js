// The same authenticated SESSION_OPEN contract as lumina-transport::session_intent.
import { encodeControlMessage, VIDEO_CODEC_STRINGS } from "./protocol.js";
import { parseControlEnvelope } from "./native-handshake.js";

export const MSG_SESSION_OPEN = 48;
export const MSG_SESSION_OPEN_ACK = 49;
export const SESSION_INTENT_MAX_BYTES = 8192;
export const DEFAULT_VIDEO_PROFILE = Object.freeze({
  max_width: 1920, max_height: 1080, max_fps: 30, bitrate_kbps: 4000, color_space: "SRGB",
});
const FEATURES = ["video", "codec_report", "video_profile"];
const FILE_STATUS = "file_transfer_status_v1";
const UPDATE_MESSAGE = "Update Lumina on the other computer to use this video connection.";

export function validVideoProfile(profile) {
  return profile && Number.isInteger(profile.max_width) && profile.max_width >= 320 && profile.max_width <= 16384
    && Number.isInteger(profile.max_height) && profile.max_height >= 240 && profile.max_height <= 16384
    && Number.isInteger(profile.max_fps) && profile.max_fps >= 1 && profile.max_fps <= 240
    && Number.isInteger(profile.bitrate_kbps) && profile.bitrate_kbps >= 1000 && profile.bitrate_kbps <= 200000
    && typeof profile.color_space === "string" && profile.color_space.toUpperCase() === "SRGB";
}

function parseIntent(buffer, kind) {
  const frame = parseControlEnvelope(buffer);
  if (!frame || frame.kind !== kind || frame.payload.byteLength > SESSION_INTENT_MAX_BYTES) throw new Error(UPDATE_MESSAGE);
  let data;
  try { data = JSON.parse(new TextDecoder().decode(frame.payload)); } catch { throw new Error(UPDATE_MESSAGE); }
  if (data.protocol_version !== 1 || !Array.isArray(data.features) || data.features.length > 8
    || data.features.some(feature => typeof feature !== "string" || !feature.length || feature.length > 32)
    || !FEATURES.every(feature => data.features.includes(feature)) || data.features.includes("control_only")
    || data.video === false || !validVideoProfile(data.video_profile) || data.error) throw new Error(UPDATE_MESSAGE);
  return data;
}

export function videoSessionRequest(profile = DEFAULT_VIDEO_PROFILE) {
  if (!validVideoProfile(profile)) throw new Error("Choose supported video settings.");
  return encodeControlMessage(MSG_SESSION_OPEN, new TextEncoder().encode(JSON.stringify({
    protocol_version: 1, features: [...FEATURES, FILE_STATUS], video: true, video_profile: profile,
  })));
}

export function acceptVideoSession(buffer, codec, limits) {
  const request = parseIntent(buffer, MSG_SESSION_OPEN);
  if (!Object.hasOwn(VIDEO_CODEC_STRINGS, codec) || !validVideoProfile(limits)) throw new Error("Screen sharing isn't ready. Start sharing again.");
  const profile = { ...request.video_profile, color_space: "SRGB" };
  for (const field of ["max_width", "max_height", "max_fps", "bitrate_kbps"]) profile[field] = Math.min(profile[field], limits[field]);
  return { profile, response: encodeControlMessage(MSG_SESSION_OPEN_ACK, new TextEncoder().encode(JSON.stringify({
    protocol_version: 1, features: FEATURES, video: true, video_codec: codec, video_profile: profile,
  }))) };
}

export function acceptedVideoSession(buffer, requested) {
  const ack = parseIntent(buffer, MSG_SESSION_OPEN_ACK);
  if (!Object.hasOwn(VIDEO_CODEC_STRINGS, ack.video_codec)
    || ack.features.some(feature => !FEATURES.includes(feature) && feature !== "remote_cursor" && feature !== FILE_STATUS)
    || ["max_width", "max_height", "max_fps", "bitrate_kbps"].some(field => ack.video_profile[field] > requested[field])) throw new Error(UPDATE_MESSAGE);
  return { codec: ack.video_codec, profile: ack.video_profile };
}

/** One bounded authenticated negotiation record; retiring settles its deadline. */
export function createSessionInbox() {
  let queued = null;
  let waiter = null;
  let timer = null;
  let closed = false;
  return {
    receive(buffer) {
      if (closed || buffer.byteLength > SESSION_INTENT_MAX_BYTES + 9 || queued) return false;
      if (waiter) { const resolve = waiter; waiter = null; clearTimeout(timer); resolve(buffer); }
      else queued = buffer;
      return true;
    },
    wait() {
      if (queued) { const buffer = queued; queued = null; return Promise.resolve(buffer); }
      if (closed) return Promise.resolve(null);
      return new Promise(resolve => { waiter = resolve; timer = setTimeout(() => { waiter = null; resolve(null); }, 3000); });
    },
    close() { closed = true; queued = null; clearTimeout(timer); waiter?.(null); waiter = null; },
  };
}
