/** Public facts about Lumina used across pages, metadata and structured data. */
export const site = {
  name: "Lumina",
  title: "Lumina — Omarchy, anywhere",
  tagline: "Omarchy, anywhere.",
  description:
    "Your Omarchy desktop from your phone, another laptop or a browser. Lumina is open-source remote desktop made for Hyprland: workspaces, windows and the Omarchy menu as real controls, private by default, in all 22 Omarchy themes.",
  /** Canonical origin. Set NEXT_PUBLIC_SITE_URL when deploying. */
  url: (process.env.NEXT_PUBLIC_SITE_URL ?? "http://localhost:3000").replace(/\/$/, ""),
  /** The deployed browser viewer (app/web). The site hides "Open in browser" until it is set. */
  webAppUrl: process.env.NEXT_PUBLIC_WEB_APP_URL?.replace(/\/$/, "") || null,
  repo: "https://github.com/bernaferrari/luminaflex",
  omarchyHostGuide: "https://github.com/bernaferrari/luminaflex/blob/main/docs/omarchy-host.md",
  competitorResearch: "https://github.com/bernaferrari/luminaflex/blob/main/docs/research/remote-desktop-competitors.md",
  installScript: "https://github.com/bernaferrari/luminaflex/blob/main/omarchy/install.sh",
  installCommand: "curl -fsSL https://raw.githubusercontent.com/bernaferrari/luminaflex/main/omarchy/install.sh | bash",
  status: "Engineering beta",
} as const
