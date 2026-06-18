/** Relay device API — 9-digit ID connect flow. */

const RELAY_DEVICE_RE = /^\d{9}$/;

export function isRelayDeviceId(input) {
  return RELAY_DEVICE_RE.test((input || "").trim());
}

export function relayBaseUrl() {
  return location.origin.replace(/\/$/, "");
}

export async function listRelayDevices(baseUrl = relayBaseUrl()) {
  const response = await fetch(`${baseUrl}/v1/devices`);
  if (!response.ok) {
    throw new Error(`Device list failed (${response.status})`);
  }
  const data = await response.json();
  return Array.isArray(data.devices) ? data.devices : [];
}

export async function connectToRelayDevice(deviceId, password, baseUrl = relayBaseUrl()) {
  const response = await fetch(`${baseUrl}/v1/devices/connect`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ deviceId, password }),
  });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    throw new Error(body.error || `Connect failed (${response.status})`);
  }
  return response.json();
}