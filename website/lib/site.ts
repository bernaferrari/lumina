/** Public facts about Lumina used across pages, metadata and structured data. */
export const site = {
  name: "Lumina",
  title: "Lumina — remote access, the Omarchy way",
  tagline: "Remote access, the Omarchy way.",
  description:
    "Lumina is fast, private remote desktop for Omarchy and Hyprland that also runs on macOS, Windows, Android, iOS and the web. Workspaces, windows, keybinds and all 22 Omarchy themes, over encrypted QUIC with a Rust media engine.",
  /** Canonical origin. Set NEXT_PUBLIC_SITE_URL when deploying. */
  url: (process.env.NEXT_PUBLIC_SITE_URL ?? "http://localhost:3000").replace(/\/$/, ""),
  /** The deployed browser viewer (app/web). The site hides "Open in browser" until it is set. */
  webAppUrl: process.env.NEXT_PUBLIC_WEB_APP_URL?.replace(/\/$/, "") || null,
  repo: "https://github.com/bernaferrari/luminaflex",
  omarchyHostGuide: "https://github.com/bernaferrari/luminaflex/blob/main/docs/omarchy-host.md",
  status: "Engineering beta",
} as const
