/** Keep configuration errors in the popup rather than opening a broken tab. */
export function buildConnectUrl(viewerUrl, host) {
  let url;
  try { url = new URL(viewerUrl.trim()); } catch { throw new Error("Enter the viewer URL supplied by your administrator."); }
  if (!["https:", "http:"].includes(url.protocol) || url.username || url.password) {
    throw new Error("Use an http:// or https:// viewer URL without a username or password.");
  }
  if (!host.trim()) throw new Error("Enter a computer address or complete pairing invitation.");
  if (/^\d{9}$/.test(host.trim())) throw new Error("Paste the computer’s complete pairing invitation. A 9-digit ID alone cannot authenticate the viewer.");
  if (host.trim().startsWith("lumina://")) {
    url.searchParams.delete("host");
    url.hash = new URLSearchParams({ pairing: host.trim() }).toString();
  } else {
    url.searchParams.set("host", host.trim());
  }
  url.searchParams.set("connect", "1");
  return url.toString();
}
