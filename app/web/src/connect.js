import { isRelayDeviceId } from "./relay.js";

const RECENTS_KEY = "lumina.recentHosts";
const RELAY_RECENTS_KEY = "lumina.recentRelayDevices";
const MAX_RECENTS = 6;

export { isRelayDeviceId };

export function defaultHost() {
  const params = new URLSearchParams(location.search);
  if (params.get("host")) return params.get("host").trim();
  return localStorage.getItem("lumina.host") || location.hostname || "127.0.0.1";
}

export function shouldAutoConnect() {
  const params = new URLSearchParams(location.search);
  return params.get("connect") === "1" || params.get("autoconnect") === "1";
}

export function parseHostInput(input) {
  const raw = (input || "").trim();
  if (!raw) return null;

  if (isRelayDeviceId(raw)) {
    return { mode: "relay", deviceId: raw, label: raw };
  }

  if (raw.startsWith("ws://") || raw.startsWith("wss://")) {
    return { mode: "gateway", wsUrl: raw, host: hostFromWsUrl(raw), label: raw };
  }

  const secure = location.protocol === "https:";
  const protocol = secure ? "wss:" : "ws:";

  if (raw.includes(":") && !raw.includes("://")) {
    return { mode: "gateway", wsUrl: `${protocol}//${raw}`, host: raw.split(":")[0], label: raw };
  }

  return { mode: "gateway", wsUrl: `${protocol}//${raw}:8090`, host: raw, label: raw };
}

export function hostFromWsUrl(wsUrl) {
  try {
    const url = new URL(wsUrl);
    return url.hostname || wsUrl;
  } catch {
    return wsUrl;
  }
}

export function gatewayUrlForHost(host) {
  return parseHostInput(host)?.wsUrl ?? null;
}

export function getRecentHosts() {
  try {
    const parsed = JSON.parse(localStorage.getItem(RECENTS_KEY) || "[]");
    return Array.isArray(parsed) ? parsed.filter((h) => typeof h === "string").slice(0, MAX_RECENTS) : [];
  } catch {
    return [];
  }
}

export function rememberHost(host) {
  const trimmed = (host || "").trim();
  if (!trimmed) return;
  const recents = getRecentHosts().filter((h) => h !== trimmed);
  recents.unshift(trimmed);
  localStorage.setItem(RECENTS_KEY, JSON.stringify(recents.slice(0, MAX_RECENTS)));
  localStorage.setItem("lumina.host", trimmed);
}

export function getRecentRelayDevices() {
  try {
    const parsed = JSON.parse(localStorage.getItem(RELAY_RECENTS_KEY) || "[]");
    return Array.isArray(parsed) ? parsed.filter((entry) => entry?.deviceId).slice(0, MAX_RECENTS) : [];
  } catch {
    return [];
  }
}

export function rememberRelayDevice(deviceId) {
  const trimmed = (deviceId || "").trim();
  if (!isRelayDeviceId(trimmed)) return;
  const recents = getRecentRelayDevices().filter((entry) => entry.deviceId !== trimmed);
  recents.unshift({ deviceId: trimmed });
  localStorage.setItem(RELAY_RECENTS_KEY, JSON.stringify(recents.slice(0, MAX_RECENTS)));
}

export function buildViewerUrl({ viewerBase, host, autoConnect = true }) {
  const base = (viewerBase || location.origin).replace(/\/$/, "");
  const url = new URL(base);
  if (host) url.searchParams.set("host", host);
  if (autoConnect) url.searchParams.set("connect", "1");
  return url.toString();
}