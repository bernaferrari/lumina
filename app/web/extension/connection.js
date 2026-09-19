/** Keep configuration errors in the popup rather than opening a broken tab. */
export function buildConnectUrl(viewerUrl, host) {
  let url;
  try { url = new URL(viewerUrl.trim()); } catch { throw new Error("Enter the viewer URL supplied by your administrator."); }
  if (!["https:", "http:"].includes(url.protocol) || url.username || url.password) {
    throw new Error("Use an http:// or https:// viewer URL without a username or password.");
  }
  if (!host.trim()) throw new Error("Enter a computer address or 9-digit connection code.");
  url.searchParams.set("host", host.trim());
  url.searchParams.set("connect", "1");
  return url.toString();
}
