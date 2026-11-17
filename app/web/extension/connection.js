/** Keep configuration errors in the popup rather than opening a broken tab. */
export function buildConnectUrl(viewerUrl, host) {
  const url = parseViewerUrl(viewerUrl);
  if (!host.trim()) throw new Error("Enter a computer address or complete pairing invitation.");
  if (/^\d{9}$/.test(host.trim())) throw new Error("Paste the computer’s complete pairing invitation. A 9-digit ID alone cannot authenticate the viewer.");
  const invitation = invitationFragment(host);
  if (invitation) {
    url.searchParams.delete("host");
    url.hash = invitation;
  } else {
    url.hash = "";
    url.searchParams.set("host", host.trim());
  }
  url.searchParams.set("connect", "1");
  return url.toString();
}

function parseViewerUrl(value) {
  let url;
  try { url = new URL(value.trim()); } catch { throw new Error("Enter the viewer URL supplied by your administrator."); }
  if (!["https:", "http:"].includes(url.protocol) || url.username || url.password) {
    throw new Error("Use an http:// or https:// viewer URL without a username or password.");
  }
  if ([...url.searchParams.keys()].some(key => /key|token|password/i.test(key))) {
    throw new Error("Enter a viewer URL without credentials.");
  }
  url.hash = "";
  return url;
}

export function rememberableViewerUrl(value) {
  try { return parseViewerUrl(value).toString(); }
  catch { return ""; }
}

function invitationFragment(input, wrapped = false) {
  const value = input.trim();
  if (/^lumina:\/\//i.test(value)) {
    return new URLSearchParams({ pairing: value.replace(/^lumina:\/\//i, "lumina://") }).toString();
  }
  let source;
  try { source = new URL(value); } catch { return null; }
  const fragment = new URLSearchParams(source.hash.slice(1));
  if (fragment.has("pairing")) {
    const nested = !wrapped && invitationFragment(fragment.get("pairing"), true);
    if (nested) return nested;
    throw new Error("Use the complete invitation link from the computer.");
  }
  if (fragment.has("gateway") || fragment.has("gatewayToken")) {
    const gateways = fragment.getAll("gateway");
    const tokens = fragment.getAll("gatewayToken");
    const gateway = gateways[0]?.trim();
    const token = tokens[0];
    let endpoint;
    try { endpoint = new URL(gateway); } catch { /* invalid invitation */ }
    if (gateways.length === 1 && tokens.length === 1 && endpoint
        && ["ws:", "wss:"].includes(endpoint.protocol) && endpoint.hostname
        && !endpoint.username && !endpoint.password && !endpoint.hash
        && token.length <= 4096 && token.trim() && !/[\u0000-\u001f\u007f]/.test(token)) {
      return new URLSearchParams({ gateway, gatewayToken: token }).toString();
    }
    throw new Error("Use the complete gateway invitation link.");
  }
  if (["key", "token"].some(name => fragment.has(name))) {
    if (fragment.has("key") && fragment.has("code") && fragment.has("device")) {
      return fragment.toString();
    }
    throw new Error("Use the complete invitation link from the computer.");
  }
  if (source.username || source.password || [...source.searchParams.keys()].some(key => /key|token|password/i.test(key))) {
    throw new Error("Enter a computer address without credentials.");
  }
  return null;
}

export function rememberableHost(value) {
  const host = value.trim();
  try { return invitationFragment(host) ? "" : host; }
  catch { return ""; }
}
