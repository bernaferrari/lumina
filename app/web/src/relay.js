/**
 * Relay device API — 9-digit ID connect flow.
 *
 * @module web/relay
 */

import { ConnectionError, AuthenticationError } from "./errors.js";

/** Matches a 9-digit relay device identifier. */
const RELAY_DEVICE_RE = /^\d{9}$/;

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

export class RelayTotpChallenge extends AuthenticationError {
  /** @param {"totp_required" | "totp_invalid" | "totp_reused"} code */
  constructor(code) {
    /** @type {Record<string, string>} */
    const messages = {
      totp_required: "Enter the six-digit code from your authenticator app.",
      totp_invalid: "That code is invalid or has expired. Enter the current code.",
      totp_reused: "That code was already used. Wait for the next code.",
    };
    super(messages[code], { status: 401 });
    this.name = "RelayTotpChallenge";
    this.code = code;
  }
}

/**
 * Retry a challenged connection while it still belongs to the same attempt.
 * @template T
 * @param {(totpCode: string | undefined) => Promise<T>} request
 * @param {(instruction: string) => Promise<string | null>} prompt
 * @param {() => boolean} ownsAttempt
 * @returns {Promise<T | null>}
 */
export async function requestRelaySessionWithTotp(request, prompt, ownsAttempt) {
  /** @type {string | undefined} */
  let code;
  while (ownsAttempt()) {
    try {
      const session = await request(code);
      return ownsAttempt() ? session : null;
    } catch (error) {
      if (!ownsAttempt()) return null;
      if (!(error instanceof RelayTotpChallenge)) throw error;
      const entered = await prompt(error.message);
      if (!entered) return null;
      code = entered;
    }
  }
  return null;
}

/**
 * Test whether a string looks like a 9-digit relay device identifier.
 * Surrounding whitespace is tolerated.
 *
 * @param {string} input Candidate identifier.
 * @returns {boolean} `true` when `input` trims to exactly 9 digits.
 */
export function isRelayDeviceId(input) {
  return RELAY_DEVICE_RE.test((input || "").trim());
}

/**
 * Derive the relay base URL from the current page origin, with any trailing
 * slash removed so callers can safely append path segments.
 *
 * @returns {string} The page origin without a trailing slash.
 */
export function relayBaseUrl() {
  return configuredRelayUrl || location.origin.replace(/\/$/, "");
}

/** @type {string | null} */
let configuredRelayUrl = null;
/**
 * Routing may use an operator independent of the trusted viewer code origin.
 * @param {string | null | undefined} raw
 */
export function setRelayBaseUrl(raw) {
  if (!raw?.trim()) { configuredRelayUrl = null; return; }
  const url = new URL(raw.trim());
  const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
  if (url.username || url.password || url.search || url.hash || (url.protocol !== "https:" && !(url.protocol === "http:" && loopback))) {
    throw new Error("Use an HTTPS relay address without credentials, query parameters or a fragment.");
  }
  configuredRelayUrl = url.origin;
}

/**
 * Fetch the list of currently-online relay devices.
 *
 * @param {string} [baseUrl] Relay origin. Defaults to {@link relayBaseUrl}.
 * @param {{ deviceId?: string, token?: string, signal?: AbortSignal }} [auth]
 * @returns {Promise<Array<any>>} Resolves to the `devices` array (empty if absent).
 * @throws {ConnectionError} If the request fails or the server returns a non-OK status.
 */
export async function listRelayDevices(baseUrl = relayBaseUrl(), { deviceId, token, signal } = {}) {
  if (!deviceId || !token) return [];
  const url = `${baseUrl}/v1/devices?deviceId=${encodeURIComponent(deviceId)}`;
  let response;
  try {
    response = await fetch(url, { headers: { Authorization: `Bearer ${token}` }, redirect: "error", signal: requestSignal(signal) });
  } catch (e) {
    throw new ConnectionError(`Device list failed: cannot reach ${url}`, { url, cause: e });
  }
  if (!response.ok) {
    throw new ConnectionError(`Device list failed (${response.status})`, { url, status: response.status });
  }
  const data = await response.json();
  return Array.isArray(data.devices) ? data.devices : [];
}

/**
 * Connect to a relay device by its 9-digit ID and password.
 *
 * Validates both inputs before making any network call.
 *
 * @param {string} deviceId 9-digit relay device identifier.
 * @param {string} password Device password (non-empty).
 * @param {string} [baseUrl] Relay origin. Defaults to {@link relayBaseUrl}.
 * @param {{ oidcToken?: string | null, totpCode?: string | null, signal?: AbortSignal }} [opts]
 * @returns {Promise<Record<string, any>>} Resolves to the session descriptor returned by the relay.
 * @throws {Error} If `deviceId` is not a valid 9-digit ID or `password` is empty.
 * @throws {AuthenticationError} If the relay rejects the credentials (HTTP 401/403).
 * @throws {ConnectionError} If the request fails transport or returns another non-OK status.
 */
export async function connectToRelayDevice(deviceId, password, baseUrl = relayBaseUrl(), opts = {}) {
  const id = (deviceId || "").trim();
  if (!isRelayDeviceId(id)) {
    throw new Error(
      `Invalid device ID "${deviceId}": expected exactly 9 digits`,
    );
  }
  if (typeof password !== "string" || password.trim() === "") {
    throw new Error("Password is required to connect to a relay device");
  }

  // SSO: when the viewer is SSO-authenticated, attach the relay token so the
  // relay's group-based ACL can authorize the connection to an
  // enterprise-managed host.
  const { oidcToken, totpCode, signal } = opts;
  const payload = { deviceId: id, password, ...(oidcToken ? { oidcToken } : {}), ...(totpCode ? { totpCode } : {}) };
  const url = `${baseUrl}/v1/devices/connect`;
  let response;
  try {
    response = await fetch(url, {
      method: "POST",
      signal: requestSignal(signal),
      redirect: "error",
      headers: {
        "Content-Type": "application/json",
        ...(oidcToken ? { Authorization: `Bearer ${oidcToken}` } : {}),
      },
      body: JSON.stringify(payload),
    });
  } catch (e) {
    throw new ConnectionError(`Relay connect failed: cannot reach ${url}`, { url, cause: e });
  }

  if (response.status === 401 || response.status === 403) {
    const body = await response.json().catch(() => ({}));
    // Older relays only include a message for the missing and invalid code cases.
    const challenge = body.code ?? new Map([
      ["2FA code required", "totp_required"],
      ["invalid 2FA code", "totp_invalid"],
    ]).get(body.error);
    if (response.status === 401 && ["totp_required", "totp_invalid", "totp_reused"].includes(challenge)) {
      throw new RelayTotpChallenge(challenge);
    }
    throw new AuthenticationError(
      body.error || `Authentication failed (${response.status})`,
      { status: response.status },
    );
  }
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new ConnectionError(
      body.error || `Connect failed (${response.status})`,
      { url, status: response.status },
    );
  }
  return response.json();
}
