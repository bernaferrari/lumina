import { parseHostInput } from "./connect.js";

/** Validate user entry before starting transports; field names drive accessible feedback. */
export function connectionRequest({ host, password = "", gateway = "", advanced = false }) {
  let target;
  try {
    target = parseHostInput(host);
  } catch {
    return { field: "host-input", error: "Enter a computer address, such as office.local, or a 9-digit connection code." };
  }
  if (!target) return { field: "host-input", error: "Enter the address or connection code from the computer you want to use." };
  if (target.mode === "relay") {
    if (!password.trim()) return { field: "relay-password", error: "Enter the password shown beside the connection code on that computer." };
    return { target, password: password.trim() };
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

export function showFieldError(input, output, message) {
  input.setAttribute("aria-invalid", "true");
  const descriptions = new Set((input.getAttribute("aria-describedby") || "").split(/\s+/).filter(Boolean));
  descriptions.add(output.id);
  input.setAttribute("aria-describedby", [...descriptions].join(" "));
  output.textContent = message;
  output.hidden = false;
}

export function clearFieldError(input, output) {
  input.removeAttribute("aria-invalid");
  const descriptions = (input.getAttribute("aria-describedby") || "").split(/\s+/).filter(id => id && id !== output.id);
  if (descriptions.length) input.setAttribute("aria-describedby", descriptions.join(" "));
  else input.removeAttribute("aria-describedby");
  output.hidden = true;
  output.textContent = "";
}
