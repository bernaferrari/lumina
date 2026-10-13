import type { MetadataRoute } from "next"

import { source } from "@/lib/source"

import { site } from "@/lib/site"

export default function sitemap(): MetadataRoute.Sitemap {
  return [
    { url: site.url, changeFrequency: "weekly", priority: 1 },
    ...source.getPages().map((page) => ({
      url: `${site.url}${page.url}`,
      changeFrequency: "monthly" as const,
      priority: page.slugs.length ? 0.7 : 0.9,
    })),
  ]
}
