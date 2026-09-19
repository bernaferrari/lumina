import { buildConnectUrl } from "./connection.js";

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  if (message?.type !== "connect") return;
  (async () => {
    try {
      const { viewerUrl, host } = await chrome.storage.sync.get({ viewerUrl: "", host: "" });
      const target = buildConnectUrl(viewerUrl, message.host || host);
      await chrome.tabs.create({ url: target });
      sendResponse({ ok: true, url: target });
    } catch (error) {
      sendResponse({ ok: false, error: error.message || "Open extension settings to configure your viewer." });
    }
  })();
  return true;
});
