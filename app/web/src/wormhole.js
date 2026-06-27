/**
 * Wormhole ephemeral sharing — zero-install, browser-first.
 *
 * Built on the relay's existing support-code endpoints:
 *   POST /v1/devices/support-code    (host side; needs deviceId + device token)
 *   POST /v1/devices/support-connect (recipient side; needs only the 6-digit code)
 *
 * The host generates a 6-digit code, shares `https://relay/#code=XXXXXX` (+ a QR),
 * and a recipient who opens that URL auto-connects — no device ID or password
 * required, because the code already maps to the device on the relay.
 *
 * These helpers are pure (no DOM) so they unit-test cleanly and mirror the
 * Kotlin `SessionInvitation` deep-link format produced by InviteWoL.
 */

import { relayBaseUrl } from "./relay.js";

/** 6-digit support codes. */
export const SUPPORT_CODE_RE = /^\d{6}$/;

export function isSupportCode(input) {
  return SUPPORT_CODE_RE.test((input || "").trim());
}

/**
 * Build the short share URL a host hands out: `<relayUrl>#code=XXXXXX`.
 * The code lives in the URL fragment so it never reaches a server log or the
 * relay's access logs — only the recipient's browser parses it.
 *
 * @param {string} relayUrl Relay origin (e.g. "https://relay.example.com").
 * @param {string} code     6-digit support code.
 * @returns {string}
 */
export function generateShareUrl(relayUrl, code) {
  const base = (relayUrl || "").trim().replace(/\/+$/, "");
  const clean = (code || "").trim();
  if (!base) throw new Error("relayUrl is required");
  if (!isSupportCode(clean)) throw new Error(`invalid support code: ${code}`);
  return `${base}/#code=${clean}`;
}

/**
 * Parse a 6-digit support code out of a URL hash (`#code=XXXXXX`).
 * Accepts the exact wormhole format and tolerates a leading `#`/`#/` and
 * surrounding whitespace. Returns the code string or `null` when absent/invalid.
 *
 * @param {string} [hash] Defaults to `location.hash`.
 * @returns {string | null}
 */
export function parseShareCode(hash) {
  const raw = (hash == null ? "" : String(hash)).trim();
  if (!raw) return null;
  // Accept either a full share URL or a bare fragment: take everything after
  // the last '#', then normalise "code=NNNNNN" into a query string.
  const frag = raw.includes("#") ? raw.slice(raw.lastIndexOf("#") + 1) : raw;
  const stripped = frag.replace(/^\/?/, "");
  const params = new URLSearchParams(
    stripped.startsWith("?") ? stripped : stripped.replace(/^code=?/, "code="),
  );
  const code = (params.get("code") || "").trim();
  return isSupportCode(code) ? code : null;
}

/**
 * Ask the relay to mint a one-time support code for a registered device.
 * The caller must hold the device's registration token (the host-agent or a
 * web host flow supplies it; a viewer never has it).
 *
 * @param {string} baseUrl  Relay origin.
 * @param {string} deviceId 9-digit relay device ID.
 * @param {string} token    Device registration token.
 * @returns {Promise<{ code: string, expiresAt: number, expiresInSec: number }>}
 */
export async function createSupportCode(baseUrl, deviceId, token) {
  const origin = (baseUrl || relayBaseUrl()).replace(/\/+$/, "");
  const response = await fetch(`${origin}/v1/devices/support-code`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId, token }),
  });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || `support-code failed (${response.status})`);
  }
  return response.json();
}

/**
 * Redeem a support code for a relay session. The response shape matches the
 * regular `/v1/devices/connect` flow, so the viewer can feed it straight into
 * the same WebRTC connect path — only without a user-supplied password.
 *
 * @param {string} baseUrl Relay origin.
 * @param {string} code    6-digit support code.
 * @returns {Promise<{ deviceId: string, sessionId: string, token: string,
 *                     relayEndpoint: string, hostCertB64?: string,
 *                     iceServers: unknown[], agreedTransport: string }>}
 */
export async function connectSupportCode(baseUrl, code) {
  const origin = (baseUrl || relayBaseUrl()).replace(/\/+$/, "");
  const response = await fetch(`${origin}/v1/devices/support-connect`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code }),
  });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || `support-connect failed (${response.status})`);
  }
  return response.json();
}

/** Read a stored host registration (deviceId + token) if the web host set one. */
export function getStoredHostRegistration() {
  const deviceId = localStorage.getItem("lumina.hostDeviceId");
  const token = localStorage.getItem("lumina.hostDeviceToken");
  if (!deviceId || !token) return null;
  return { deviceId, token };
}

/** Persist a host registration so "Share this screen" works without re-entry. */
export function rememberHostRegistration(deviceId, token) {
  if (deviceId) localStorage.setItem("lumina.hostDeviceId", deviceId);
  if (token) localStorage.setItem("lumina.hostDeviceToken", token);
}
