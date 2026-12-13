export class ExpiredInvitationError extends Error {
  constructor() {
    super("This invitation has expired. Ask the computer owner for a new one.");
  }
}

/**
 * Parse an owner-provided pairing link locally. Never send its credential to signaling.
 * @param {string} raw
 */
export function parseEndpointPairing(raw) {
  if (typeof raw === "string" && raw.length <= 16_384 && /^lumina:\/\/pair\?/i.test(raw)) {
    const invite = new URL(raw);
    const fields = invite.searchParams;
    if (invite.hash || !["n", "a", "c", "f", "d", "p"].every(key => fields.getAll(key).length === 1 && fields.get(key))
        || !/^[A-Za-z0-9_-]{43}$/.test(fields.get("f") || "") || (fields.get("c") || "").length < 32) {
      throw new Error("Incomplete direct invitation.");
    }
    return Object.freeze({ mode: "direct-invitation" });
  }
  if (typeof raw !== "string" || raw.length > 16_384 || !raw.startsWith("lumina://host?data=")) {
    throw new Error("Use the pairing link from this computer.");
  }
  try {
    const encoded = raw.slice("lumina://host?data=".length);
    if (!/^[A-Za-z0-9_-]+={0,2}$/.test(encoded) || encoded.length > 12_000) throw new Error();
    const bytes = Uint8Array.from(atob(encoded.replaceAll("-", "+").replaceAll("_", "/")), c => c.charCodeAt(0));
    const payload = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(bytes));
    if (payload.version !== 1 || typeof payload.name !== "string" || payload.name.length < 1 || payload.name.length > 128
        || /[\u0000-\u001f\u007f]/.test(payload.name)
        || typeof payload.deviceId !== "string" || !payload.deviceId || payload.deviceId === "legacy" || payload.deviceId === "anonymous"
        || typeof payload.credential !== "string" || payload.credential.length < 32 || payload.credential.length > 512
        || /[\u0000-\u0020\u007f]/.test(payload.credential)
        || typeof payload.certificate !== "string") throw new Error();
    const certificate = Uint8Array.from(atob(payload.certificate), c => c.charCodeAt(0));
    if (certificate.length < 64 || certificate.length > 16_384 || certificate[0] !== 0x30) throw new Error();
    if (payload.expiresAtEpochMs !== undefined) {
      if (!Number.isSafeInteger(payload.expiresAtEpochMs)) throw new Error();
      if (payload.expiresAtEpochMs <= Date.now()) throw new ExpiredInvitationError();
    }
    if (payload.relayDeviceId == null && typeof payload.address === "string" && payload.address.trim()) {
      return Object.freeze({ mode: "direct-invitation" });
    }
    if (typeof payload.relayDeviceId !== "string" || !/^\d{9}$/.test(payload.relayDeviceId)) throw new Error();
    let relayUrl;
    if (payload.relayUrl !== undefined) {
      const url = new URL(payload.relayUrl);
      const loopback = ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname);
      if ((url.protocol !== "https:" && !(url.protocol === "http:" && loopback)) || url.username || url.password || url.search || url.hash) throw new Error();
      relayUrl = url.href.replace(/\/+$/, "");
    }
    const routingPassword = payload.relayRoutingPassword;
    if (routingPassword !== undefined && (typeof routingPassword !== "string" || routingPassword.length < 1 || routingPassword.length > 512
        || /[\u0000-\u001f\u007f]/.test(routingPassword) || routingPassword === payload.credential)) throw new Error();
    return Object.freeze({ mode: "paired-relay", deviceId: payload.relayDeviceId, name: payload.name, credential: payload.credential, certificate,
      relayUrl, routingPassword, expiresAtEpochMs: payload.expiresAtEpochMs });
  } catch (error) {
    if (error instanceof ExpiredInvitationError) throw error;
    throw new Error("Use a new device pairing link that includes this computer's relay code.");
  }
}
