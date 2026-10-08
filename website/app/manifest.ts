import type { MetadataRoute } from "next"

import { site } from "@/lib/site"
import { defaultThemeId, themeById } from "@/lib/themes"

export default function manifest(): MetadataRoute.Manifest {
  const theme = themeById(defaultThemeId)
  return {
    name: site.title,
    short_name: site.name,
    description: site.description,
    start_url: "/",
    display: "standalone",
    background_color: theme.background,
    theme_color: theme.background,
    icons: [{ src: "/icon.png", sizes: "512x512", type: "image/png" }],
  }
}
