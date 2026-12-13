import { parseGatewayFragment, parseHostInput } from "./connect.js";
import { parseEndpointShare, parseShareCode } from "./wormhole.js";
import { ExpiredInvitationError, parseEndpointPairing } from "./pairing.js";

/**
 * Validate user entry before starting transports; field names drive accessible feedback.
 * @param {{ host: string, password?: string, gateway?: string, advanced?: boolean }} params
 */
export function connectionRequest({ host, password = "", gateway = "", advanced = false }) {
  let entry = host.trim();
  let target;
  if (/^https?:\/\//i.test(entry)) {
    try {
      const viewer = new URL(entry);
      const link = parseGatewayFragment(viewer.hash);
      const share = parseEndpointShare(viewer.hash);
      const shortCode = parseShareCode(viewer.hash);
      const fragment = new URLSearchParams(viewer.hash.replace(/^#\/?/, ""));
      if ((fragment.has("code") || fragment.has("key")) && !shortCode) throw new Error();
      const wrappers = fragment.getAll("pairing");
      const wrapped = wrappers.length === 1 && /^lumina:\/\//i.test(wrappers[0]) ? wrappers[0] : null;
      const local = ["127.0.0.1", "localhost", "[::1]"].includes(viewer.hostname);
      if (viewer.username || viewer.password || (viewer.protocol !== "https:" && !local)) throw new Error();
      if (wrappers.length) {
        if (!wrapped || link || shortCode) throw new Error();
        target = parseEndpointPairing(wrapped);
        entry = wrapped;
      } else if (link ? !link.wsUrl || !link.token : !shortCode) {
        throw new Error();
      }
      if (viewer.origin !== location.origin) {
        return { handoff: { url: viewer.href, label: "Open browser viewer", message: `This invitation opens at ${viewer.host}.`, native: false } };
      }
      if (link?.wsUrl && link.token) {
        return { target: { mode: /** @type {const} */ ("gateway"), host: new URL(link.wsUrl).hostname }, wsUrl: link.wsUrl, token: link.token };
      }
      if (share) return { share };
      if (shortCode) return { supportCode: shortCode };
    } catch (error) {
      if (error instanceof ExpiredInvitationError) return { field: "host-input", error: error.message };
      return { field: "host-input", error: "Paste the complete viewer link, including everything after #." };
    }
  }
  const ungrouped = entry.replace(/[ -]/g, "");
  if (/^\d{6}$/.test(ungrouped)) return { supportCode: ungrouped };
  if (/^[\d -]+$/.test(entry) && ungrouped.length !== 9) {
    return { field: "host-input", error: "Enter all six digits of the support code." };
  }
  try {
    target ??= /^lumina:\/\//i.test(entry) ? parseEndpointPairing(entry) : parseHostInput(entry);
  } catch (error) {
    if (error instanceof ExpiredInvitationError) return { field: "host-input", error: error.message };
    return { field: "host-input", error: /^lumina:\/\//i.test(entry)
      ? "This pairing link is invalid. Ask the computer owner for a fresh link."
      : "Enter a computer address, such as office.local, or paste its pairing link." };
  }
  if (!target) return { field: "host-input", error: "Enter a support code, invitation link, or gateway address." };
  if (target.mode === "direct-invitation") {
    return { handoff: { url: entry, label: "Open in Lumina", message: "This computer shared a direct invitation.", native: true } };
  }
  if (target.mode === "relay" || target.mode === "paired-relay") {
    if (target.mode === "relay") return { field: "host-input", error: "A computer ID alone won’t work here. Paste the complete pairing invitation." };
    const routingPassword = target.routingPassword ?? password.trim();
    if (!routingPassword) return { field: "relay-password", error: "Enter this computer’s relay routing password, or ask its owner for a complete invitation." };
    if (routingPassword === target.credential) return { field: "relay-password", error: "Use the relay routing password, which must differ from the private pairing key." };
    return { target, password: routingPassword };
  }
  const wsUrl = advanced && gateway.trim() ? gateway.trim() : target.wsUrl;
  try {
    const url = new URL(wsUrl);
    if (!["ws:", "wss:"].includes(url.protocol) || !url.hostname || url.username || url.password) throw new Error();
  } catch {
    return { field: advanced ? "ws-url" : "host-input", error: advanced
      ? "Enter a gateway address starting with ws:// or wss://, without a username or password."
      : "Check the computer address and port, then try again." };
  }
  return { target, wsUrl };
}

/**
 * @param {HTMLElement | null} input
 * @param {HTMLElement | null} output
 * @param {string} message
 */
export function showFieldError(input, output, message) {
  if (!input || !output) return;
  input.setAttribute("aria-invalid", "true");
  const descriptions = new Set((input.getAttribute("aria-describedby") || "").split(/\s+/).filter(Boolean));
  descriptions.add(output.id);
  input.setAttribute("aria-describedby", [...descriptions].join(" "));
  output.textContent = message;
  output.hidden = false;
}

/**
 * @param {HTMLElement | null} input
 * @param {HTMLElement | null} output
 */
export function clearFieldError(input, output) {
  if (!input || !output) return;
  input.removeAttribute("aria-invalid");
  const descriptions = (input.getAttribute("aria-describedby") || "").split(/\s+/).filter(id => id && id !== output.id);
  if (descriptions.length) input.setAttribute("aria-describedby", descriptions.join(" "));
  else input.removeAttribute("aria-describedby");
  output.hidden = true;
  output.textContent = "";
}
