/**
 * Wormhole ephemeral sharing — zero-install, browser-first.
 *
 * Built on the relay's existing support-code endpoints:
 *   POST /v1/devices/support-code    (host side; needs deviceId + device token)
 *   POST /v1/devices/support-connect (recipient side; needs only the 6-digit code)
 *
 * A support code authorizes relay routing only. An invitation additionally
 * carries a locally generated endpoint credential in the URL fragment.
 * The credential is never sent to these HTTP endpoints.
 *
 * These helpers are pure (no DOM) so they unit-test cleanly and mirror the
 * Kotlin `SessionInvitation` deep-link format produced by InviteWoL.
 *
 * @module web/wormhole
 */

import { relayBaseUrl } from "./relay.js";
import { ConnectionError, AuthenticationError } from "./errors.js";
import {
  HOST_DEVICE_ID_KEY,
  HOST_DEVICE_TOKEN_KEY,
  readSessionCredential,
  writeSessionCredential,
} from "./credentials.js";

/** Matches a 6-digit support code. @type {RegExp} */
export const SUPPORT_CODE_RE = /^\d{6}$/;

const RELAY_REQUEST_TIMEOUT_MS = 10_000;

/**
 * Bound every relay request even when the caller does not provide cancellation.
 * @param {AbortSignal | null | undefined} callerSignal
 * @returns {AbortSignal}
 */
function requestSignal(callerSignal) {
  return callerSignal
    ? AbortSignal.any([callerSignal, AbortSignal.timeout(RELAY_REQUEST_TIMEOUT_MS)])
    : AbortSignal.timeout(RELAY_REQUEST_TIMEOUT_MS);
}

/**
 * Test whether a string looks like a 6-digit support code.
 * Surrounding whitespace is tolerated.
 *
 * @param {string} input Candidate code.
 * @returns {boolean} `true` when `input` trims to exactly 6 digits.
 */
export function isSupportCode(input) {
  return SUPPORT_CODE_RE.test((input || "").trim());
}

/**
 * Build the short share URL a host hands out: `<relayUrl>/#code=XXXXXX`.
 * The code lives in the URL fragment so it never reaches a server log or the
 * relay's access logs — only the recipient's browser parses it.
 *
 * @param {string} relayUrl Relay origin (e.g. "https://relay.example.com").
 * @param {string} code     6-digit support code.
 * @returns {string} The absolute share URL.
 * @throws {Error} If `relayUrl` is empty or `code` is not a valid 6-digit code.
 */
export function generateShareUrl(relayUrl, code) {
  const base = (relayUrl || "").trim().replace(/\/+$/, "");
  const clean = (code || "").trim();
  if (!base) throw new Error("relayUrl is required");
  if (!isSupportCode(clean)) throw new Error(`invalid support code: ${code}`);
  return `${base}/#code=${clean}`;
}

/**
 * The viewer application origin must itself be trusted, independently of relay signaling.
 * @param {string} applicationUrl
 * @param {string} code
 * @param {string} deviceId
 * @param {string} credential
 * @param {string} [relayUrl]
 */
export function generateEndpointShareUrl(applicationUrl, code, deviceId, credential, relayUrl) {
  const url = new URL(applicationUrl);
  const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
  if (url.protocol !== "https:" && !(url.protocol === "http:" && loopback)) throw new Error("Use a secure viewer application URL");
  if (!isSupportCode(code) || !/^\d{9}$/.test(deviceId) || !validEndpointCredential(credential)) throw new Error("Invalid screen invitation");
  url.search = "";
  /** @type {Record<string, string>} */
  const fragment = { code, device: deviceId, key: credential };
  if (relayUrl) {
    const relay = new URL(relayUrl);
    const local = ["localhost", "127.0.0.1", "[::1]"].includes(relay.hostname);
    if (relay.username || relay.password || relay.search || relay.hash || (relay.protocol !== "https:" && !(relay.protocol === "http:" && local))) throw new Error("Invalid invitation relay URL");
    fragment.relay = relay.origin;
  }
  url.hash = new URLSearchParams(fragment).toString();
  return url.href;
}

/** @param {unknown} value */
function validEndpointCredential(value) {
  if (typeof value !== "string" || !/^[A-Za-z0-9+/]{43}=$/.test(value)) return false;
  try { return atob(value).length === 32; } catch { return false; }
}

/**
 * Parse once, then remove the fragment before network activity or navigation.
 * @param {string} hash
 * @returns {Readonly<{ code: string, deviceId: string, credential: string, relayUrl?: string }> | null}
 */
export function parseEndpointShare(hash) {
  const raw = String(hash || "");
  const params = new URLSearchParams(raw.replace(/^#?\/?/, ""));
  const code = params.get("code");
  const deviceId = params.get("device");
  const credential = params.get("key");
  if (["code", "device", "key"].some(key => params.getAll(key).length !== 1)
      || !code || !isSupportCode(code) || !deviceId || !/^\d{9}$/.test(deviceId) || !credential || !validEndpointCredential(credential)) return null;
  const relayUrl = params.get("relay");
  if ([...params.keys()].some(key => !["code", "device", "key", "relay"].includes(key))
      || params.getAll("relay").length > 1 || relayUrl === "") return null;
  /** @type {{ code: string, deviceId: string, credential: string, relayUrl?: string }} */
  const result = { code, deviceId, credential };
  if (relayUrl) {
    try {
      const relay = new URL(relayUrl);
      const local = ["localhost", "127.0.0.1", "[::1]"].includes(relay.hostname);
      if (relay.username || relay.password || relay.search || relay.hash || (relay.protocol !== "https:" && !(relay.protocol === "http:" && local))) return null;
      result.relayUrl = relay.origin;
    } catch { return null; }
  }
  return Object.freeze(result);
}

/**
 * Parse a 6-digit support code out of a URL hash (`#code=XXXXXX`).
 * Accepts the exact wormhole format and tolerates a leading `#`/`#/` and
 * surrounding whitespace. Returns the code string or `null` when absent/invalid.
 *
 * @param {string} [hash] Defaults to `location.hash`.
 * @returns {string | null} The 6-digit code, or `null` when absent or malformed.
 */
export function parseShareCode(hash) {
  const raw = (hash == null ? "" : String(hash)).trim();
  if (!raw) return null;
  // Accept either a full share URL or a bare fragment: take everything after
  // the last '#', then normalise "code=NNNNNN" into a query string.
  const frag = raw.includes("#") ? raw.slice(raw.lastIndexOf("#") + 1) : raw;
  const stripped = frag.replace(/^\/?/, "");
  const params = new URLSearchParams(stripped);
  if ([...params.keys()].some(key => key !== "code")) return parseEndpointShare(stripped)?.code ?? null;
  const codes = params.getAll("code");
  return codes.length === 1 && isSupportCode(codes[0]) ? codes[0].trim() : null;
}

/**
 * Ask the relay to mint a one-time support code for a registered device.
 * The caller must hold the device's registration token (the host-agent or a
 * web host flow supplies it; a viewer never has it).
 *
 * @param {string} baseUrl  Relay origin.
 * @param {string} deviceId 9-digit relay device ID.
 * @param {string} token    Device registration token.
 * @param {{ signal?: AbortSignal }} [opts]
 * @returns {Promise<{ code: string, expiresAt: number, expiresInSec: number }>} The minted code and its expiry.
 * @throws {AuthenticationError} If the relay rejects the device token (HTTP 401/403).
 * @throws {ConnectionError} If the request fails transport or returns another non-OK status.
 */
export async function createSupportCode(baseUrl, deviceId, token, { signal } = {}) {
  const origin = (baseUrl || relayBaseUrl()).replace(/\/+$/, "");
  const url = `${origin}/v1/devices/support-code`;
  let response;
  try {
    response = await fetch(url, {
      method: "POST",
      signal: requestSignal(signal),
      redirect: "error",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId, token }),
    });
  } catch (e) {
    throw new ConnectionError(`support-code failed: cannot reach ${url}`, { url, cause: e });
  }
  if (response.status === 401 || response.status === 403) {
    const body = await response.json().catch(() => ({}));
    throw new AuthenticationError(body.error || `Authentication failed (${response.status})`, { status: response.status });
  }
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new ConnectionError(body.error || `support-code failed (${response.status})`, { url, status: response.status });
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
 * @param {{ signal?: AbortSignal }} [opts]
 * @returns {Promise<{ deviceId: string, sessionId: string, token: string,
 *                     relayEndpoint: string, hostCertB64?: string,
 *                     iceServers: unknown[], agreedTransport: string }>} The session descriptor.
 * @throws {AuthenticationError} If the code is invalid or expired (HTTP 401/403/410).
 * @throws {ConnectionError} If the request fails transport or returns another non-OK status.
 */
export async function connectSupportCode(baseUrl, code, { signal } = {}) {
  const origin = (baseUrl || relayBaseUrl()).replace(/\/+$/, "");
  const clean = (code || "").trim();
  if (!isSupportCode(clean)) {
    throw new Error(`Invalid support code "${code}": expected exactly 6 digits`);
  }
  const url = `${origin}/v1/devices/support-connect`;
  let response;
  try {
    response = await fetch(url, {
      method: "POST",
      signal: requestSignal(signal),
      redirect: "error",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ code: clean }),
    });
  } catch (e) {
    throw new ConnectionError(`support-connect failed: cannot reach ${url}`, { url, cause: e });
  }
  if (response.status === 401 || response.status === 403 || response.status === 410) {
    const body = await response.json().catch(() => ({}));
    throw new AuthenticationError(body.error || `Code rejected (${response.status})`, { status: response.status });
  }
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new ConnectionError(body.error || `support-connect failed (${response.status})`, { url, status: response.status });
  }
  return response.json();
}

// The device token is the owner credential of a browser-hosted registration.
// Nothing needs it across browser restarts: "Share this screen" (WebHost
// .registerDevice) mints a fresh registration every time and keeps the token
// in memory. So it is tab-scoped (sessionStorage, see credentials.js) rather
// than persisted; older localStorage copies are deleted at startup.

/**
 * Read a host registration (`deviceId` + `token`) the web host stored for
 * this tab. Returns `null` when either value is absent.
 *
 * @returns {{ deviceId: string, token: string } | null}
 */
export function getStoredHostRegistration() {
  const deviceId = readSessionCredential(HOST_DEVICE_ID_KEY);
  const token = readSessionCredential(HOST_DEVICE_TOKEN_KEY);
  if (!deviceId || !token) return null;
  return { deviceId, token };
}

/**
 * Remember a host registration for this tab so "Share this screen" works
 * without re-entry until the tab closes.
 * Only writes truthy values; passing `null`/empty leaves the previous value.
 *
 * @param {string} deviceId 9-digit relay device identifier.
 * @param {string} token   Device registration token.
 * @returns {void}
 */
export function rememberHostRegistration(deviceId, token) {
  if (deviceId) writeSessionCredential(HOST_DEVICE_ID_KEY, deviceId);
  if (token) writeSessionCredential(HOST_DEVICE_TOKEN_KEY, token);
}
