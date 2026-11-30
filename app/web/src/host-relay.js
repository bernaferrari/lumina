/**
 * Relay device registration, presence heartbeats, pending-viewer polling, and
 * retired room cleanup for WebHost.
 */

import { ConnectionError, AuthenticationError } from "./errors.js";

export const SESSION_POLL_MS = 1000;
export const PRESENCE_REFRESH_MS = 30_000;
export const OWNER_REQUEST_TIMEOUT_MS = 10_000;

/**
 * Validate `relayBaseUrl` is an absolute http(s) URL before any network call.
 *
 * @param {string} relayBaseUrl
 * @returns {string}
 * @throws {ConnectionError}
 */
export function assertValidRelayBaseUrl(relayBaseUrl) {
  const base = relayBaseUrl;
  if (!base) {
    throw new ConnectionError("relayBaseUrl is required");
  }
  let parsed;
  try {
    parsed = new URL(base);
  } catch (e) {
    throw new ConnectionError(
      `Invalid relayBaseUrl "${base}": must be a valid http(s) URL`,
      { url: base, cause: e },
    );
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new ConnectionError(
      `Invalid relayBaseUrl "${base}": must use http or https (got "${parsed.protocol}")`,
      { url: base },
    );
  }
  return base;
}

/**
 * Register the browser as a host device on the relay.
 *
 * @param {any} host
 * @param {{ ssoToken?: string | null, enrollmentToken?: string | null }} [opts]
 * @returns {Promise<{ deviceId: string, token: string }>}
 */
export async function registerHostDevice(host, { ssoToken = null, enrollmentToken = null } = {}) {
  const base = host.assertValidRelayBaseUrl();
  if (enrollmentToken || ssoToken) {
    const relay = new URL(base);
    const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(relay.hostname);
    if (relay.username || relay.password || (relay.protocol !== "https:" && !loopback)) {
      throw new AuthenticationError("Use an HTTPS relay to enroll this browser.");
    }
  }
  const generation = ++host.registrationGeneration;
  if (host.registrationDeadline) clearTimeout(host.registrationDeadline);
  host.registrationAbort?.abort();
  host.stopPresence();
  if (host.capturing) host.revokeInvitation();
  host.cancelViewerWait?.();
  if (host.sessionPollTimer) clearInterval(host.sessionPollTimer);
  host.sessionPollTimer = null;
  host.deviceId = null;
  host.token = null;
  const controller = new AbortController();
  host.registrationAbort = controller;
  const deadline = setTimeout(() => controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
  host.registrationDeadline = deadline;
  const url = `${base}/v1/devices/register`;
  const name = `Web (${navigator.platform || "browser"})`;
  try {
    let response;
    try {
      response = await fetch(url, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          ...(enrollmentToken ? { Authorization: `Bearer ${enrollmentToken}` } : {}),
        },
        signal: controller.signal,
        redirect: "error",
        body: JSON.stringify({
          ...(ssoToken && !enrollmentToken ? { oidcToken: ssoToken } : {}),
          name,
          platform: "web",
          capabilities: ["screen-share"],
        }),
      });
    } catch (e) {
      if (generation !== host.registrationGeneration) throw new Error("Screen sharing stopped or registration replaced");
      throw new ConnectionError(`Device registration failed: cannot reach ${url}`, { url, cause: e });
    }
    if (generation !== host.registrationGeneration) throw new Error("Screen sharing stopped or registration replaced");
    if (response.status === 401 || response.status === 403) {
      const refusal = await response.json().catch(() => ({}));
      const error = /** @type {AuthenticationError & { code?: string }} */ (new AuthenticationError(
        refusal.code === "enrollment_required"
          ? "Sign in with SSO or enter an enrollment token supplied by the relay administrator."
          : (refusal.error || `Registration denied (${response.status})`),
        { status: response.status },
      ));
      error.code = refusal.code;
      throw error;
    }
    if (!response.ok) {
      throw new ConnectionError(`Device registration failed (${response.status})`, { url, status: response.status });
    }
    const data = await response.json();
    if (generation !== host.registrationGeneration) throw new Error("Screen sharing stopped or registration replaced");
    const deviceId = data.deviceId || data.device_id;
    const token = data.token;
    if (!deviceId || !token) throw new ConnectionError("Registration returned invalid device credentials", { url });
    host.deviceId = deviceId;
    host.token = token;
    if (host.capturing) host.startPresence();
    return { deviceId, token };
  } finally {
    clearTimeout(deadline);
    if (host.registrationAbort === controller) {
      host.registrationAbort = null;
      host.registrationDeadline = null;
    }
  }
}

/**
 * Presence belongs to capture and its registration, never to a viewer grant.
 * @param {any} host
 */
export function startHostPresence(host) {
  host.stopPresence();
  if (!host.capturing || !host.deviceId || !host.token) return;
  const generation = host.registrationGeneration;
  host.presenceResumeHandler = () => {
    if (!globalThis.document?.hidden) host.refreshPresence(generation);
  };
  globalThis.document?.addEventListener?.("visibilitychange", host.presenceResumeHandler);
  globalThis.window?.addEventListener?.("pageshow", host.presenceResumeHandler);
  host.refreshPresence(generation);
}

/** @param {any} host */
export function stopHostPresence(host) {
  if (host.presenceTimer) clearTimeout(host.presenceTimer);
  host.presenceTimer = null;
  host.presenceRequest?.controller.abort();
  if (host.presenceRequest?.deadline) clearTimeout(host.presenceRequest.deadline);
  host.presenceRequest = null;
  host.presenceFailed = false;
  if (host.presenceResumeHandler) {
    globalThis.document?.removeEventListener?.("visibilitychange", host.presenceResumeHandler);
    globalThis.window?.removeEventListener?.("pageshow", host.presenceResumeHandler);
  }
  host.presenceResumeHandler = null;
}

/**
 * Send a single bounded presence heartbeat and schedule the next refresh.
 * @param {any} host
 * @param {number} generation
 */
export async function refreshHostPresence(host, generation) {
  if (generation !== host.registrationGeneration || !host.capturing || !host.deviceId || !host.token || host.presenceRequest) return;
  if (host.presenceTimer) clearTimeout(host.presenceTimer);
  host.presenceTimer = null;
  const deviceId = host.deviceId;
  const token = host.token;
  const current = () => generation === host.registrationGeneration && host.capturing && host.deviceId === deviceId && host.token === token;
  /** @type {{ controller: AbortController, deadline: ReturnType<typeof setTimeout> | null }} */
  const request = { controller: new AbortController(), deadline: null };
  host.presenceRequest = request;
  const owned = () => current() && host.presenceRequest === request;
  const deadline = setTimeout(() => request.controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
  request.deadline = deadline;
  try {
    const response = await fetch(`${host.relayBaseUrl}/v1/devices/heartbeat`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ deviceId, token }),
      signal: request.controller.signal,
      redirect: "error",
    });
    if (!owned()) return;
    if (response.status === 401 || response.status === 403) {
      host.stop();
      host.onStatus("Screen sharing registration expired. Start sharing again to reconnect.", true);
      return;
    }
    if (!response.ok) throw new Error("Relay unavailable");
    if (host.presenceFailed) host.onStatus("Screen sharing relay connection restored");
    host.presenceFailed = false;
  } catch {
    if (!owned()) return;
    if (!host.presenceFailed) host.onStatus("Screen sharing relay unavailable. Reconnecting…", true);
    host.presenceFailed = true;
  } finally {
    clearTimeout(deadline);
    const retry = owned();
    if (host.presenceRequest === request) host.presenceRequest = null;
    if (retry) host.presenceTimer = setTimeout(() => host.refreshPresence(generation), PRESENCE_REFRESH_MS);
  }
}

/**
 * Wait for a viewer to connect by polling the relay for pending sessions.
 *
 * @param {any} host
 * @returns {Promise<Record<string, any>>}
 */
export async function waitForHostViewer(host) {
  if (!host.deviceId || !host.token) throw new Error("Not registered");
  if (host.viewerWaitPromise) return host.viewerWaitPromise;
  host.onState("waiting");
  host.onStatus(`Device ID: ${host.deviceId} — waiting for viewer…`);
  const owner = {
    generation: host.registrationGeneration,
    deviceId: host.deviceId,
    token: host.token,
    relayBaseUrl: host.relayBaseUrl,
    credential: host.endpointCredential,
  };
  /** @type {{ owner: typeof owner, timer: ReturnType<typeof setTimeout> | null, request: { controller: AbortController, deadline: ReturnType<typeof setTimeout> | null } | null, settled: boolean }} */
  const wait = { owner, timer: null, request: null, settled: false };
  const current = () => host.viewerWait === wait && host.viewerOwnerIsCurrent(owner);
  /** @type {(value: any) => void} */
  let resolveWait;
  /** @type {(error: any) => void} */
  let rejectWait;
  const promise = new Promise((resolve, reject) => { resolveWait = resolve; rejectWait = reject; });
  /**
   * @param {any} value
   * @param {Error | null} [error]
   */
  const finish = (value, error) => {
    if (wait.settled) return;
    wait.settled = true;
    if (wait.timer !== null) clearTimeout(wait.timer);
    if (wait.request) {
      if (wait.request.deadline !== null) clearTimeout(wait.request.deadline);
      wait.request.controller.abort();
    }
    if (host.viewerWait === wait) {
      host.viewerWait = null;
      host.viewerWaitPromise = null;
      host.cancelViewerWait = null;
      host.sessionPollTimer = null;
    }
    if (error) rejectWait(error);
    else resolveWait(value);
  };
  const schedule = () => {
    if (!current() || wait.settled) return;
    wait.timer = setTimeout(poll, SESSION_POLL_MS);
    host.sessionPollTimer = wait.timer;
  };
  const poll = async () => {
    if (!current() || wait.settled) return;
    wait.timer = null;
    host.sessionPollTimer = null;
    /** @type {{ controller: AbortController, deadline: ReturnType<typeof setTimeout> | null }} */
    const request = { controller: new AbortController(), deadline: null };
    wait.request = request;
    request.deadline = setTimeout(() => request.controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
    try {
      const response = await fetch(
        `${owner.relayBaseUrl}/v1/devices/pending?deviceId=${encodeURIComponent(owner.deviceId)}&all=true`,
        { headers: { Authorization: `Bearer ${owner.token}` }, signal: request.controller.signal, redirect: "error" },
      );
      if (!current()) return;
      if (response.status === 401 || response.status === 403) {
        host.stop();
        host.onStatus("Screen sharing registration expired. Start sharing again to reconnect.", true);
        return;
      }
      if (!response.ok) return;
      const data = await response.json();
      if (!current() || !Array.isArray(data.sessions)) return;
      const session = data.sessions.find((/** @type {any} */ candidate) => {
        const id = candidate?.sessionId || candidate?.session_id;
        const token = candidate?.sessionToken || candidate?.session_token;
        return typeof id === "string" && id.length > 0 && id.length <= 256
          && typeof token === "string" && token.length > 0 && token.length <= 4096
          && !host.retiredSessions.has(id);
      });
      if (!session) return;
      host.pendingViewerSession = {
        sessionId: session.sessionId || session.session_id,
        sessionToken: session.sessionToken || session.session_token,
        relayBaseUrl: owner.relayBaseUrl,
        descriptor: session,
        owner,
      };
      host.viewerSessionOwners.set(session, owner);
      finish(session);
    } catch {
      // A bounded, single in-flight poll retries transient relay failures.
    } finally {
      if (request.deadline !== null) clearTimeout(request.deadline);
      if (wait.request === request) wait.request = null;
      schedule();
    }
  };
  host.viewerWait = wait;
  host.viewerWaitPromise = promise;
  host.cancelViewerWait = () => finish(null, new Error("Screen sharing stopped or invitation replaced"));
  schedule();
  return promise;
}

/**
 * Release only a room whose exact credential was captured by this owner.
 *
 * @param {any} host
 * @param {{ relayBaseUrl: string, sessionId: string, sessionToken: string }} room
 */
export function closeHostRelayRoom(host, room) {
  const key = `${room.relayBaseUrl}\n${room.sessionId}`;
  if (host.relayCloseRequests.has(key)) return;
  // Bound cleanup ownership even under repeated failed viewer handshakes.
  if (host.relayCloseRequests.size >= 64) {
    const [oldKey, oldRequest] = host.relayCloseRequests.entries().next().value;
    clearTimeout(oldRequest.deadline);
    host.relayCloseRequests.delete(oldKey);
    oldRequest.controller.abort();
    console.warn("Retired viewer cleanup capacity reached");
  }
  /** @type {{ controller: AbortController, deadline: ReturnType<typeof setTimeout> | null }} */
  const request = { controller: new AbortController(), deadline: null };
  host.relayCloseRequests.set(key, request);
  request.deadline = setTimeout(() => request.controller.abort(), OWNER_REQUEST_TIMEOUT_MS);
  fetch(`${room.relayBaseUrl}/v1/sessions/${encodeURIComponent(room.sessionId)}/close`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ token: room.sessionToken }),
    signal: request.controller.signal,
    redirect: "error",
    keepalive: true,
  }).then((response) => {
    if (!response.ok) console.warn("Retired viewer cleanup was rejected", response.status);
  }).catch(() => {
    console.warn("Retired viewer cleanup could not reach the relay");
  }).finally(() => {
    if (request.deadline !== null) clearTimeout(request.deadline);
    if (host.relayCloseRequests.get(key) === request) host.relayCloseRequests.delete(key);
  });
}
