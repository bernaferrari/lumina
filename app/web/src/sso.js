/**
 * SSO / OpenID Connect login for the web viewer.
 *
 * @module web/sso
 */

import { relayBaseUrl } from "./relay.js";
import {
  SSO_IDENTITY_KEY,
  SSO_RELAY_TOKEN_KEY as RELAY_TOKEN_KEY,
  readSessionCredential,
  removeSessionCredential,
  writeSessionCredential,
} from "./credentials.js";

const RELAY_URL_KEY = "lumina.ssoRelayUrl";
const LOGIN_RELAY_URL_KEY = "lumina.ssoLoginRelayUrl";

/** @param {string | null | undefined} value */
function relayOrigin(value) {
  if (!value) return null;
  try {
    const url = new URL(value);
    const local = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
    return !url.username && !url.password && (url.protocol === "https:" || (url.protocol === "http:" && local)) ? url.origin : null;
  } catch { return null; }
}

// The relay token minted on SSO login is a short-lived bearer credential, and
// the identity blob describes that session; both are tab-scoped
// (sessionStorage, see credentials.js). Copies older builds left in
// localStorage are deleted at startup by purgeLegacyCredentials(), not
// migrated: signing in again mints a fresh token.

/**
 * The relay token for the currently SSO-authenticated viewer, or `null`.
 *
 * @returns {string | null}
 */
export function getRelayToken(baseUrl = relayBaseUrl()) {
  const bound = readSessionCredential(RELAY_URL_KEY);
  return bound && relayOrigin(baseUrl) === bound ? readSessionCredential(RELAY_TOKEN_KEY) : null;
}

/**
 * Verified SSO identity saved at login, or `null`.
 *
 * @returns {{ email?: string, subject?: string, [key: string]: any } | null}
 */
export function getSsoIdentity() {
  try {
    const raw = readSessionCredential(SSO_IDENTITY_KEY);
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

/**
 * HTTP headers carrying the relay bearer token, for API calls that should be
 * attributed to the SSO-authenticated viewer. Returns `{}` when not signed in.
 *
 * @returns {Record<string, string>}
 */
export function ssoAuthHeaders() {
  const tok = getRelayToken();
  return tok ? { Authorization: `Bearer ${tok}` } : {};
}

/** Is the viewer currently SSO-authenticated? */
export function isSsoAuthenticated() {
  return getRelayToken() !== null;
}

/** Forget the SSO session (sign out). */
export function clearSsoSession() {
  removeSessionCredential(RELAY_TOKEN_KEY);
  removeSessionCredential(SSO_IDENTITY_KEY);
  removeSessionCredential(RELAY_URL_KEY);
  removeSessionCredential(LOGIN_RELAY_URL_KEY);
}

/**
 * Fetch the relay's SSO config (`GET /v1/auth/sso/config`). Tells the UI whether
 * to show a "Sign in with SSO" button and where it redirects.
 *
 * @returns {Promise<{enabled: boolean, authorizeUrl?: string, issuer?: string, clientId?: string}>}
 */
export async function fetchSsoConfig(baseUrl = relayBaseUrl()) {
  const origin = relayOrigin(baseUrl);
  if (!origin || origin !== window.location.origin) return { enabled: false };
  try {
    const res = await fetch(`${origin}/v1/auth/sso/config`, { redirect: "error", signal: AbortSignal.timeout(10_000) });
    if (!res.ok) return { enabled: false };
    return await res.json();
  } catch {
    return { enabled: false };
  }
}

/**
 * Begin the OIDC authorization-code flow by redirecting the browser to the
 * relay's `/v1/auth/sso/authorize`, which in turn 302-redirects to the IdP.
 */
export function startSsoLogin(baseUrl = relayBaseUrl()) {
  const origin = relayOrigin(baseUrl);
  if (!origin || origin !== window.location.origin) {
    throw new Error("Open the viewer hosted by your relay to sign in.");
  }
  writeSessionCredential(LOGIN_RELAY_URL_KEY, origin);
  window.location.href = `${origin}/v1/auth/sso/authorize`;
}

/**
 * On page load, look for an SSO relay token delivered via the URL fragment
 * (`#sso_token=…`, set by the relay's `/v1/auth/sso/callback` redirect). When
 * found, keep it for this tab (sessionStorage) and strip the fragment so the token never lingers in the
 * address bar or `Referer` header. Also surfaces an error toast on `?sso_error`.
 *
 * @returns {{ token: string | null, error: string | null }}
 */
export function consumeSsoFragment() {
  const params = new URLSearchParams(window.location.search);
  const errCode = params.get("sso_error");
  if (errCode) {
    removeSessionCredential(LOGIN_RELAY_URL_KEY);
    // Clean the query so the error doesn't persist on refresh.
    params.delete("sso_error");
    const q = params.toString();
    window.history.replaceState(
      null,
      "",
      window.location.pathname + (q ? `?${q}` : "") + window.location.hash,
    );
    return {
      token: null,
      error:
        errCode === "provider"
          ? "The identity provider reported an error during sign-in."
          : "Sign-in failed during the SSO callback. Please try again.",
    };
  }

  const hash = window.location.hash || "";
  const m = hash.match(/[#&]sso_token=([^&]+)/);
  if (!m) return { token: null, error: null };

  // Strip even malformed callbacks before surfacing an error. Bind the bearer
  // to the relay selected before navigating away, never an invitation's relay.
  window.history.replaceState(null, "", window.location.pathname + window.location.search);
  const origin = relayOrigin(readSessionCredential(LOGIN_RELAY_URL_KEY));
  removeSessionCredential(LOGIN_RELAY_URL_KEY);
  let token;
  try { token = decodeURIComponent(m[1]); } catch { token = null; }
  if (!origin || origin !== window.location.origin || !token || token.length > 16_384 || /[\u0000-\u001f\u007f]/.test(token)) {
    return { token: null, error: "Sign-in could not be confirmed. Start sign-in again from this tab." };
  }
  writeSessionCredential(RELAY_TOKEN_KEY, token);
  writeSessionCredential(RELAY_URL_KEY, origin);
  return { token, error: null };
}
