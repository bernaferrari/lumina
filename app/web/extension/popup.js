import { buildConnectUrl, rememberableHost, rememberableViewerUrl, ViewerUrlError } from "./connection.js";

const hostInput = document.getElementById("host");
const viewerInput = document.getElementById("viewer-url");
const form = document.getElementById("connect-form");
const status = document.getElementById("status");
const settings = document.getElementById("settings");
const button = document.getElementById("connect");
const hostError = document.getElementById("host-error");
const viewerError = document.getElementById("viewer-error");

async function loadSettings() {
  try {
    const stored = await chrome.storage.sync.get({ viewerUrl: "", host: "" });
    const host = rememberableHost(stored.host);
    const viewerUrl = rememberableViewerUrl(stored.viewerUrl);
    if (!hostInput.value) hostInput.value = host;
    if (!viewerInput.value) viewerInput.value = viewerUrl;
    if (document.activeElement !== viewerInput) settings.open = !viewerInput.value;
    if (host !== stored.host || viewerUrl !== stored.viewerUrl) {
      await chrome.storage.sync.set({ host, viewerUrl }).catch(() => {});
    }
  } catch {
    settings.open = true;
  }
}

function clearError(input, output) {
  input.removeAttribute("aria-invalid");
  input.removeAttribute("aria-errormessage");
  output.textContent = "";
}

form.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (button.disabled) return;
  clearError(hostInput, hostError);
  clearError(viewerInput, viewerError);
  status.textContent = "";
  let target;
  try {
    target = buildConnectUrl(viewerInput.value, hostInput.value);
  } catch (error) {
    const invalidViewer = error instanceof ViewerUrlError;
    const field = invalidViewer ? viewerInput : hostInput;
    const output = invalidViewer ? viewerError : hostError;
    if (invalidViewer) settings.open = true;
    field.setAttribute("aria-invalid", "true");
    field.setAttribute("aria-errormessage", output.id);
    output.textContent = error.message;
    field.focus();
    return;
  }
  button.disabled = true;
  button.textContent = "Opening…";
  try {
    await chrome.storage.sync.set({ host: rememberableHost(hostInput.value), viewerUrl: rememberableViewerUrl(viewerInput.value) })
      .catch(() => {});
    await chrome.tabs.create({ url: target });
    window.close();
  } catch {
    status.textContent = "Couldn’t open the viewer. Try again.";
  } finally {
    button.disabled = false;
    button.textContent = "Open viewer";
  }
});

for (const [field, output] of [[hostInput, hostError], [viewerInput, viewerError]]) {
  field.addEventListener("input", () => {
    clearError(field, output);
    status.textContent = "";
  });
}
loadSettings();
