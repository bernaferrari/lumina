import { source } from "@/lib/source"

export const dynamic = "force-static"

export function generateStaticParams() {
  return source.getPages().map((page) => ({
    markdown: [
      ...page.slugs.slice(0, -1),
      `${page.slugs.at(-1) ?? "index"}.md`,
    ],
  }))
}

export async function GET(
  _request: Request,
  { params }: { params: Promise<{ markdown: string[] }> }
) {
  const { markdown } = await params
  const last = markdown.at(-1)
  if (!last?.endsWith(".md")) return new Response("Not found", { status: 404 })
  const slugs = [...markdown.slice(0, -1), last.slice(0, -3)]
  const page = source.getPage(
    slugs.length === 1 && slugs[0] === "index" ? [] : slugs
  )
  if (!page) return new Response("Not found", { status: 404 })
  const markdownText = await page.data.getText("processed")
  const text = `# ${page.data.title}\n\n${page.data.description ?? ""}\n\n${markdownText}\n`
  return new Response(text, {
    headers: {
      "Content-Type": "text/markdown; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
    },
  })
}
