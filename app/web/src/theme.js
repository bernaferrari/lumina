export const THEME_STORAGE_KEY = "lumina.theme";

export function storedTheme() {
  try {
    const value = localStorage.getItem(THEME_STORAGE_KEY);
    if (value === "dark" || value === "light") return value;
  } catch { /* System colors work without storage. */ }
  return null;
}

const pinned = storedTheme();
if (pinned && typeof document !== "undefined") document.documentElement.dataset.theme = pinned;
