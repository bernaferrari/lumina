import { buildConnectUrl, rememberableHost, rememberableViewerUrl } from "./connection.js";
const hostInput = document.getElementById("host");
const viewerInput = document.getElementById("viewer-url");
const form = document.getElementById("connect-form");
const status = document.getElementById("status");
const settings = document.getElementById("settings");
const button = document.getElementById("connect");

async function loadSettings() {
  try {
    const stored = await chrome.storage.sync.get({ viewerUrl: "", host: "" });
    hostInput.value = rememberableHost(stored.host);
    viewerInput.value = rememberableViewerUrl(stored.viewerUrl);
    if (hostInput.value !== stored.host || viewerInput.value !== stored.viewerUrl) {
      await chrome.storage.sync.set({ host: hostInput.value, viewerUrl: viewerInput.value });
    }
    settings.open = !viewerInput.value;
  } catch {
    settings.open = true;
    status.textContent = "Couldn’t load saved settings. Enter your viewer URL to continue.";
  }
}
form.addEventListener("submit", async (event) => {
  event.preventDefault();
  let target;
  try { target = buildConnectUrl(viewerInput.value, hostInput.value); }
  catch (error) {
    status.textContent = error.message;
    const field = error.message.includes("computer") ? hostInput : viewerInput;
    if (field === viewerInput) settings.open = true;
    field.setAttribute("aria-invalid", "true");
    field.focus();
    return;
  }
  button.disabled = true;
  button.textContent = "Opening…";
  try {
    await chrome.storage.sync.set({ host: rememberableHost(hostInput.value), viewerUrl: rememberableViewerUrl(viewerInput.value) });
    await chrome.tabs.create({ url: target });
    window.close();
  } catch {
    status.textContent = "Couldn’t open the viewer. Check the URL and try again.";
  } finally {
    button.disabled = false;
    button.textContent = "Open viewer";
  }
});
for (const input of [hostInput, viewerInput]) input.addEventListener("input", () => {
  input.removeAttribute("aria-invalid");
  status.textContent = "";
});
loadSettings();
