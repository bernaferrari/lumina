// The same authenticated SESSION_OPEN contract as lumina-transport::session_intent.
import { encodeControlMessage, VIDEO_CODEC_STRINGS } from "./protocol.js";
import { CodecError } from "./errors.js";
import { parseControlEnvelope } from "./native-handshake.js";

export const MSG_SESSION_OPEN = 48;
export const MSG_SESSION_OPEN_ACK = 49;
export const SESSION_INTENT_MAX_BYTES = 8192;
export const DEFAULT_VIDEO_PROFILE = Object.freeze({
  max_width: 1920, max_height: 1080, max_fps: 30, bitrate_kbps: 8000, color_space: "SRGB",
});
const FEATURES = ["video", "codec_report", "video_profile"];
const DECODER_OFFER = "decode:";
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
  if (data?.protocol_version !== 1) throw new Error(UPDATE_MESSAGE);
  if (kind === MSG_SESSION_OPEN_ACK && data.error?.code === "no_common_video_codec") throw incompatibleVideoCodec();
  if (!Array.isArray(data.features) || data.features.length > 8
    || data.features.some(feature => typeof feature !== "string" || !feature.length || feature.length > 32)
    || !FEATURES.every(feature => data.features.includes(feature)) || data.features.includes("control_only")
    || data.video === false || !validVideoProfile(data.video_profile) || data.error) throw new Error(UPDATE_MESSAGE);
  return data;
}

function validCodecs(codecs) {
  return Array.isArray(codecs) && codecs.length > 0 && codecs.length <= Object.keys(VIDEO_CODEC_STRINGS).length
    && new Set(codecs).size === codecs.length
    && codecs.every(codec => Object.hasOwn(VIDEO_CODEC_STRINGS, codec));
}

function intentMessage(kind, payload) {
  return encodeControlMessage(kind, new TextEncoder().encode(JSON.stringify({ protocol_version: 1, ...payload })));
}

export function incompatibleVideoCodec(codec) {
  const detail = codec && Object.hasOwn(VIDEO_CODEC_STRINGS, codec) ? `The computer is sharing ${codec} video.` : "These browsers do not have a compatible video codec.";
  return new CodecError(`${detail} Try another browser or use the native Lumina app.`);
}

export function videoSessionRequest(profile = DEFAULT_VIDEO_PROFILE, codecs = null) {
  if (!validVideoProfile(profile)) throw new Error("Choose supported video settings.");
  if (codecs !== null && !validCodecs(codecs)) throw incompatibleVideoCodec();
  return intentMessage(MSG_SESSION_OPEN, {
    // Strict version-1 native peers reject unfamiliar fields but accept optional features.
    features: [...FEATURES, FILE_STATUS, ...(codecs === null ? [] : [DECODER_OFFER + codecs.join("+")])],
    video: true, video_profile: profile,
  });
}

export function readVideoSessionRequest(buffer, limits) {
  const request = parseIntent(buffer, MSG_SESSION_OPEN);
  if (!validVideoProfile(limits)) throw new Error("Screen sharing isn't ready. Start sharing again.");
  const offers = request.features.filter(feature => feature.startsWith(DECODER_OFFER));
  const codecs = offers[0]?.slice(DECODER_OFFER.length).split("+") ?? null;
  if (offers.length > 1 || (codecs !== null && !validCodecs(codecs))) throw new Error(UPDATE_MESSAGE);
  const profile = { ...request.video_profile, color_space: "SRGB" };
  for (const field of ["max_width", "max_height", "max_fps", "bitrate_kbps"]) profile[field] = Math.min(profile[field], limits[field]);
  return { codecs, profile };
}

export function acknowledgeVideoSession(profile, codec) {
  return intentMessage(MSG_SESSION_OPEN_ACK, { features: FEATURES, video: true, video_codec: codec, video_profile: profile });
}

export function rejectIncompatibleVideoSession() {
  return intentMessage(MSG_SESSION_OPEN_ACK, { error: { code: "no_common_video_codec" } });
}

export function acceptedVideoSession(buffer, requested, supportedCodecs = null) {
  const ack = parseIntent(buffer, MSG_SESSION_OPEN_ACK);
  if (!Object.hasOwn(VIDEO_CODEC_STRINGS, ack.video_codec)
    || ack.features.some(feature => !FEATURES.includes(feature) && feature !== "remote_cursor" && feature !== FILE_STATUS)
    || ["max_width", "max_height", "max_fps", "bitrate_kbps"].some(field => ack.video_profile[field] > requested[field])) throw new Error(UPDATE_MESSAGE);
  if (supportedCodecs !== null && !supportedCodecs.includes(ack.video_codec)) throw incompatibleVideoCodec(ack.video_codec);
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
