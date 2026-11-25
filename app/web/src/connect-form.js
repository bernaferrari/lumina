import { parseHostInput } from "./connect.js";
import { parseEndpointPairing } from "./pairing.js";

/**
 * Validate user entry before starting transports; field names drive accessible feedback.
 * @param {{ host: string, password?: string, gateway?: string, advanced?: boolean }} params
 */
export function connectionRequest({ host, password = "", gateway = "", advanced = false }) {
  let target;
  try {
    target = host.trim().startsWith("lumina://") ? parseEndpointPairing(host.trim()) : parseHostInput(host);
  } catch {
    return { field: "host-input", error: host.trim().startsWith("lumina://")
      ? "This pairing link is invalid. Ask the computer owner for a fresh link."
      : "Enter a computer address, such as office.local, or paste its pairing link." };
  }
  if (!target) return { field: "host-input", error: "Enter the address or connection code from the computer you want to use." };
  if (target.mode === "relay" || target.mode === "paired-relay") {
    if (target.mode === "relay") return { field: "host-input", error: "Paste this computer's pairing link to connect securely." };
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
