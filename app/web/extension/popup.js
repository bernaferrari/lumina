const DEFAULTS = {
  viewerUrl: "http://127.0.0.1:8080",
  host: "127.0.0.1",
};

const hostInput = document.getElementById("host");
const viewerInput = document.getElementById("viewer-url");
const form = document.getElementById("connect-form");
const status = document.getElementById("status");

function buildConnectUrl(viewerUrl, host) {
  const base = viewerUrl.replace(/\/$/, "");
  const url = new URL(base);
  url.searchParams.set("host", host);
  url.searchParams.set("connect", "1");
  return url.toString();
}

async function loadSettings() {
  const stored = await chrome.storage.sync.get(DEFAULTS);
  hostInput.value = stored.host || DEFAULTS.host;
  viewerInput.value = stored.viewerUrl || DEFAULTS.viewerUrl;
}

async function saveSettings() {
  await chrome.storage.sync.set({
    host: hostInput.value.trim() || DEFAULTS.host,
    viewerUrl: viewerInput.value.trim() || DEFAULTS.viewerUrl,
  });
}

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  const host = hostInput.value.trim() || DEFAULTS.host;
  const viewerUrl = viewerInput.value.trim() || DEFAULTS.viewerUrl;
  await saveSettings();
  const target = buildConnectUrl(viewerUrl, host);
  status.textContent = "Opening viewer…";
  await chrome.tabs.create({ url: target });
  window.close();
});

viewerInput.addEventListener("change", saveSettings);
hostInput.addEventListener("change", saveSettings);

loadSettings();