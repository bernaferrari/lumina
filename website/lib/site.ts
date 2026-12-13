/** Public facts about Lumina used across pages, metadata and structured data. */
export const site = {
  name: "Lumina",
  title: "Lumina — Omarchy, anywhere",
  tagline: "Omarchy, anywhere.",
  description:
    "Open-source remote desktop for Omarchy and Hyprland. Reach your desktop from a phone, laptop, or browser and switch windows and workspaces with a tap.",
  /** Canonical origin. Set NEXT_PUBLIC_SITE_URL when deploying. */
  url: (process.env.NEXT_PUBLIC_SITE_URL ?? "http://localhost:3000").replace(/\/$/, ""),
  /** The deployed browser viewer (app/web). The site hides "Open in browser" until it is set. */
  webAppUrl: process.env.NEXT_PUBLIC_WEB_APP_URL?.replace(/\/$/, "") || null,
  repo: "https://github.com/bernaferrari/lumina",
  docs: "/docs",
  omarchyHostGuide: "/docs/install-host",
  installScript: "https://github.com/bernaferrari/lumina/blob/main/omarchy/install-source.sh",
  installCommand: "bash omarchy/install-source.sh --from-checkout",
  status: "Open source",
} as const
