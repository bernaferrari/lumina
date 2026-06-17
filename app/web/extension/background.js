const DEFAULTS = {
  viewerUrl: "http://127.0.0.1:8080",
  host: "127.0.0.1",
};

async function getSettings() {
  const stored = await chrome.storage.sync.get(DEFAULTS);
  return { ...DEFAULTS, ...stored };
}

function buildConnectUrl(viewerUrl, host) {
  const base = viewerUrl.replace(/\/$/, "");
  const url = new URL(base);
  url.searchParams.set("host", host);
  url.searchParams.set("connect", "1");
  return url.toString();
}

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (message?.type !== "connect") return;
  getSettings().then((settings) => {
    const target = buildConnectUrl(settings.viewerUrl, message.host || settings.host);
    chrome.tabs.create({ url: target });
    sendResponse({ ok: true, url: target });
  });
  return true;
});