import { docs } from "@/.source/server"
import { loader } from "fumadocs-core/source"

export const source = loader({
  baseUrl: "/docs",
  source: docs.toFumadocsSource(),
})

export function markdownUrl(slugs: string[]) {
  return `/docs/${slugs.length ? slugs.join("/") : "index"}.md`
}
