/**
 * Tab-scoped storage for bearer credentials.
 *
 * Relay, gateway and host tokens live in `sessionStorage` (cleared when the
 * tab closes and never shared with other tabs), falling back to memory when
 * storage is unavailable. They are never written to `localStorage`, which
 * persists indefinitely and is readable by every same-origin page. Non-secret
 * preferences (theme, recents, relay/gateway URLs) stay in `localStorage`.
 *
 * @module web/credentials
 */

export const SSO_RELAY_TOKEN_KEY = "lumina.ssoRelayToken";
export const SSO_IDENTITY_KEY = "lumina.ssoIdentity";
export const GATEWAY_TOKEN_KEY = "lumina.gatewayAccessToken";
/** The gateway WebSocket URL the stored gateway token was issued for. */
export const GATEWAY_TOKEN_URL_KEY = "lumina.gatewayAccessTokenUrl";
export const HOST_DEVICE_ID_KEY = "lumina.hostDeviceId";
export const HOST_DEVICE_TOKEN_KEY = "lumina.hostDeviceToken";

/** Credential keys older builds kept in `localStorage`. */
export const LEGACY_LOCAL_CREDENTIAL_KEYS = Object.freeze([
  SSO_RELAY_TOKEN_KEY,
  SSO_IDENTITY_KEY,
  GATEWAY_TOKEN_KEY,
  HOST_DEVICE_ID_KEY,
  HOST_DEVICE_TOKEN_KEY,
]);

/** @type {Map<string, string | null>} Failed writes and deletion tombstones override storage. */
const memory = new Map();

function sessionStore() {
  try {
    return globalThis.sessionStorage ?? null;
  } catch {
    return null; // Access can throw for opaque origins or blocked storage.
  }
}

/**
 * @param {string} key
 * @returns {string | null} The stored credential, or `null` when absent/empty.
 */
export function readSessionCredential(key) {
  if (memory.has(key)) return memory.get(key) || null;
  const store = sessionStore();
  if (store) {
    try {
      return store.getItem(key) || null;
    } catch { /* fall through to memory */ }
  }
  return memory.get(key) || null;
}

/**
 * @param {string} key
 * @param {string} value
 */
export function writeSessionCredential(key, value) {
  const store = sessionStore();
  if (store) {
    try {
      store.setItem(key, value);
      memory.delete(key);
      return;
    } catch { /* quota or blocked storage: keep it for this page only */ }
  }
  memory.set(key, value);
}

/** @param {string} key */
export function removeSessionCredential(key) {
  // If removal is blocked, never read the old bearer back during this page.
  memory.set(key, null);
  try {
    const store = sessionStore();
    if (store) { store.removeItem(key); memory.delete(key); }
  } catch { /* the tombstone keeps the credential signed out in memory */ }
}

/**
 * One-time migration: delete credentials that older builds persisted in
 * `localStorage`. They are deliberately not moved into `sessionStorage`; a
 * bearer token that already sat in persistent storage is discarded, and the
 * user signs in / follows a fresh gateway link again. All of these tokens are
 * short-lived or re-mintable, so nothing durable is lost.
 *
 * @param {Storage | null | undefined} [storage]
 */
export function purgeLegacyCredentials(storage) {
  let local = storage;
  if (local === undefined) {
    try { local = globalThis.localStorage; } catch { return; }
  }
  if (!local) return;
  for (const key of LEGACY_LOCAL_CREDENTIAL_KEYS) {
    try { local.removeItem(key); } catch { /* storage blocked */ }
  }
}
