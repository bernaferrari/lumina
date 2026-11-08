import { buildConnectUrl } from "./connection.js";
const hostInput = document.getElementById("host");
const viewerInput = document.getElementById("viewer-url");
const form = document.getElementById("connect-form");
const status = document.getElementById("status");
const settings = document.getElementById("settings");
const button = document.getElementById("connect");

async function loadSettings() {
  try {
    const stored = await chrome.storage.sync.get({ viewerUrl: "", host: "" });
    hostInput.value = stored.host;
    viewerInput.value = stored.viewerUrl;
    settings.open = !stored.viewerUrl;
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
    await chrome.storage.sync.set({ host: hostInput.value.trim().startsWith("lumina://") ? "" : hostInput.value.trim(), viewerUrl: viewerInput.value.trim() });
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
