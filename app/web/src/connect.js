/**
 * Host input parsing and recents management for the connect screen.
 *
 * @module web/connect
 */

import { isRelayDeviceId } from "./relay.js";

const RECENTS_KEY = "lumina.recentHosts";
const RELAY_RECENTS_KEY = "lumina.recentRelayDevices";
const MAX_RECENTS = 6;

export { isRelayDeviceId };

/** IPv4 dotted-quad with 0–255 per octet. */
const IPV4_RE = /^(?:(?:25[0-5]|2[0-4]\d|1?\d?\d)\.){3}(?:25[0-5]|2[0-4]\d|1?\d?\d)$/;
/**
 * RFC 1123 hostname: labels of letters/digits/hyphens (1–63 chars, not starting
 * or ending with a hyphen), single-label names allowed, total ≤ 253 characters.
 */
const HOSTNAME_RE =
  /^(?=.{1,253}$)[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$/;

/**
 * Test whether a string is a valid IPv4 address.
 *
 * @param {string} value Candidate string.
 * @returns {boolean}
 */
function isIpv4(value) {
  return IPV4_RE.test(value);
}

/**
 * Test whether a string is a valid RFC 1123 hostname (single or multi-label).
 *
 * @param {string} value Candidate string.
 * @returns {boolean}
 */
function isHostname(value) {
  return HOSTNAME_RE.test(value);
}

/**
 * Validate a bare host (IPv4 or hostname), throwing a clear message otherwise.
 *
 * @param {string} host Host candidate (already trimmed, no scheme/port).
 * @returns {string} The validated host.
 * @throws {Error} If `host` is neither a valid IPv4 address nor hostname.
 */
function validateHost(host) {
  if (isIpv4(host) || isHostname(host)) return host;
  throw new Error(
    `"${host}" is not a valid IP address or hostname (letters, digits, hyphens and dots only)`,
  );
}

/**
 * Resolve the default host target. Precedence: `?host=` query param, the saved
 * `lumina.host` localStorage value, an empty first-visit field.
 *
 * @returns {string} The previously used or requested host, if available.
 */
export function defaultHost() {
  const params = new URLSearchParams(location.search);
  const host = params.get("host");
  if (host) return host.trim();
  try { return localStorage.getItem("lumina.host") || ""; } catch { return ""; }
}

/**
 * Parse the viewer link a browser gateway prints:
 * `<viewer>/#gateway=<encodeURIComponent(ws url)>&gatewayToken=<token>`.
 *
 * Returns `null` when the fragment carries neither key, so other fragment
 * formats (share codes, endpoint invitations, `#sso_token=`) pass through.
 * Otherwise returns the validated gateway URL (a `ws://`/`wss://` URL without
 * userinfo or fragment) and its access token; either is `null` when missing
 * or malformed, and the token is only returned with a valid gateway URL. The
 * caller must strip the fragment either way so a token never lingers in the
 * address bar or history.
 *
 * @param {string} hash `location.hash` (with or without the leading `#`).
 * @returns {{ wsUrl: string | null, token: string | null } | null}
 */
export function parseGatewayFragment(hash) {
  const raw = String(hash || "");
  const params = new URLSearchParams(raw.startsWith("#") ? raw.slice(1) : raw);
  const gateways = params.getAll("gateway");
  const tokens = params.getAll("gatewayToken");
  if (!gateways.length && !tokens.length) return null;
  let wsUrl = null;
  if (gateways.length === 1) {
    const candidate = gateways[0].trim();
    try {
      const url = new URL(candidate);
      if ((url.protocol === "ws:" || url.protocol === "wss:") && url.hostname
          && !url.username && !url.password && !url.hash) {
        wsUrl = candidate;
      }
    } catch { /* not a URL */ }
  }
  const token = wsUrl && tokens.length === 1 && tokens[0].length <= 4096
    && !/[\u0000-\u001f\u007f]/.test(tokens[0]) && tokens[0].trim() ? tokens[0] : null;
  return { wsUrl, token };
}

/**
 * The gateway access token to send to `wsUrl`, or `null`. A token issued for
 * one gateway (`boundUrl`, recorded from its viewer link) is never sent to a
 * different gateway origin. A token with no recorded gateway is sent as before.
 *
 * @param {string} wsUrl Gateway the viewer is connecting to.
 * @param {string | null} token Stored gateway access token.
 * @param {string | null} boundUrl Gateway URL the token was issued for.
 * @returns {string | null}
 */
export function gatewayTokenFor(wsUrl, token, boundUrl) {
  if (!token) return null;
  if (!boundUrl) return token;
  try {
    return new URL(wsUrl).origin === new URL(boundUrl).origin ? token : null;
  } catch {
    return null;
  }
}

/**
 * Whether the page should auto-connect on load (`?connect=1` or `?autoconnect=1`).
 *
 * @returns {boolean}
 */
export function shouldAutoConnect() {
  const params = new URLSearchParams(location.search);
  return params.get("connect") === "1" || params.get("autoconnect") === "1";
}

/**
 * Parse free-form connect-bar input into a typed target descriptor.
 *
 * Recognises, in order:
 *   1. A 9-digit relay device ID → `{ mode: "relay", deviceId, label }`.
 *   2. A `ws://`/`wss://` URL → `{ mode: "gateway", wsUrl, host, label }`.
 *   3. A `host:port` pair → `{ mode: "gateway", wsUrl, host, label }`.
 *   4. A bare IP/hostname → `{ mode: "gateway", wsUrl: <scheme>//<host>:8090, host, label }`.
 *
 * Whitespace-only input resolves to `null` (no-op for callers). Any non-empty
 * input that is not a relay ID, a WebSocket URL, or a valid IP/hostname throws
 * a descriptive {@link Error}.
 *
 * @param {string} input Raw connect-bar text.
 * @returns {{ mode: "relay", deviceId: string, label: string } |
 *           { mode: "gateway", wsUrl: string, host: string, label: string } | null}
 * @throws {Error} If `input` is non-empty but does not match any supported format.
 */
export function parseHostInput(input) {
  const entry = (input || "").trim();
  const digits = entry.replace(/[ -]/g, "");
  const raw = /^\d{9}$/.test(digits) ? digits : entry;
  if (!raw) return null;

  if (isRelayDeviceId(raw)) {
    return { mode: "relay", deviceId: raw, label: raw };
  }

  if (/^\d+$/.test(digits)) throw new Error("A connection code needs its complete pairing invitation");
  const explicit = /^wss?:\/\//i.test(raw);
  const secure = location.protocol === "https:";
  if (!explicit && !/^(?:\[[0-9a-f:.]+\]|[a-z0-9.-]+)(?::\d+)?$/i.test(raw)) throw new Error("Invalid gateway address");
  const hasPort = /:\d+$/.test(raw);
  const url = new URL(explicit ? raw : `${secure ? "wss" : "ws"}://${raw}${hasPort ? "" : ":8090"}`);
  if (url.username || url.password || url.hash || url.port === "0") throw new Error("Invalid gateway address");
  if (!url.hostname.startsWith("[")) validateHost(url.hostname);
  // Keep custom ports and paths for reconnects. URL validates bracketed IPv6.
  const wsUrl = explicit ? raw : `${url.protocol}//${url.host}`;
  return { mode: "gateway", wsUrl, host: url.hostname, label: raw };
}

/**
 * Extract the hostname from a WebSocket URL, falling back to the raw input.
 *
 * @param {string} wsUrl A `ws://`/`wss://` URL.
 * @returns {string} The hostname, or `wsUrl` when parsing fails.
 */
export function hostFromWsUrl(wsUrl) {
  try {
    const url = new URL(wsUrl);
    return url.hostname || wsUrl;
  } catch {
    return wsUrl;
  }
}

/**
 * Resolve a WebSocket gateway URL for a host string, or `null` when unparseable.
 *
 * @param {string} host Host input (passed through {@link parseHostInput}).
 * @returns {string | null}
 */
export function gatewayUrlForHost(host) {
  const parsed = parseHostInput(host);
  return parsed?.mode === "gateway" ? parsed.wsUrl : null;
}

/**
 * Read the saved recent-hosts list from localStorage, capped at {@link MAX_RECENTS}.
 * Corrupt or non-array storage degrades gracefully to an empty list.
 *
 * @returns {string[]} Saved host strings (most-recent first).
 */
export function getRecentHosts() {
  try {
    const parsed = JSON.parse(localStorage.getItem(RECENTS_KEY) || "[]");
    return Array.isArray(parsed) ? parsed.filter((h) => typeof h === "string").slice(0, MAX_RECENTS) : [];
  } catch {
    return [];
  }
}

/**
 * Persist a host to the recents list (deduplicated, most-recent first) and as
 * the default `lumina.host`. No-op for empty input.
 *
 * @param {string} host Host string to remember.
 * @returns {void}
 */
export function rememberHost(host) {
  const trimmed = (host || "").trim();
  if (!trimmed) return;
  if (/[?#@]/.test(trimmed)) return;
  const recents = getRecentHosts().filter((h) => h !== trimmed);
  recents.unshift(trimmed);
  try {
    localStorage.setItem(RECENTS_KEY, JSON.stringify(recents.slice(0, MAX_RECENTS)));
    localStorage.setItem("lumina.host", trimmed);
  } catch { /* History is optional when storage is blocked. */ }
}

/**
 * Read the saved recent relay-device list from localStorage, capped at
 * {@link MAX_RECENTS}. Corrupt storage degrades gracefully to an empty list.
 *
 * @returns {{ deviceId: string }[]} Saved relay devices (most-recent first).
 */
export function getRecentRelayDevices() {
  try {
    const parsed = JSON.parse(localStorage.getItem(RELAY_RECENTS_KEY) || "[]");
    return Array.isArray(parsed) ? parsed.filter((entry) => entry?.deviceId).slice(0, MAX_RECENTS) : [];
  } catch {
    return [];
  }
}

/**
 * Persist a relay device ID to the recents list (deduplicated, most-recent
 * first). No-op for empty or non-9-digit input.
 *
 * @param {string} deviceId 9-digit relay device identifier.
 * @returns {void}
 */
export function rememberRelayDevice(deviceId) {
  const trimmed = (deviceId || "").trim();
  if (!isRelayDeviceId(trimmed)) return;
  const recents = getRecentRelayDevices().filter((entry) => entry.deviceId !== trimmed);
  recents.unshift({ deviceId: trimmed });
  localStorage.setItem(RELAY_RECENTS_KEY, JSON.stringify(recents.slice(0, MAX_RECENTS)));
}

/**
 * Build a shareable viewer URL with optional `?host=` and `?connect=1` params.
 *
 * @param {object} opts
 * @param {string} [opts.viewerBase] Viewer origin. Defaults to the page origin.
 * @param {string} [opts.host]       Host string to prefill (optional).
 * @param {boolean} [opts.autoConnect=true] Whether to append `?connect=1`.
 * @returns {string} The absolute viewer URL.
 */
export function buildViewerUrl({ viewerBase, host, autoConnect = true }) {
  const base = (viewerBase || location.origin).replace(/\/$/, "");
  const url = new URL(base);
  if (host) url.searchParams.set("host", host);
  if (autoConnect) url.searchParams.set("connect", "1");
  return url.toString();
}
