import type { Metadata } from "next"
import { notFound } from "next/navigation"
import {
  DocsBody,
  DocsDescription,
  DocsPage,
  DocsTitle,
  MarkdownCopyButton,
} from "fumadocs-ui/layouts/docs/page"
import { ArrowUpRightIcon } from "lucide-react"
import { getMDXComponents } from "@/mdx-components"
import { markdownUrl, source } from "@/lib/source"

export default async function Page({
  params,
}: {
  params: Promise<{ slug?: string[] }>
}) {
  const { slug } = await params
  const page = source.getPage(slug)
  if (!page) notFound()
  const Content = page.data.body
  const rawUrl = markdownUrl(page.slugs)

  return (
    <DocsPage toc={page.data.toc} tableOfContent={{ style: "clerk" }}>
      <DocsTitle>{page.data.title}</DocsTitle>
      <DocsDescription>{page.data.description}</DocsDescription>
      <div className="mb-7 flex flex-wrap items-center gap-2">
        <MarkdownCopyButton markdownUrl={rawUrl} className="min-h-10" />
        <a
          href={rawUrl}
          className="inline-flex min-h-10 items-center gap-1.5 rounded-md px-3 text-xs text-fd-muted-foreground transition-colors hover:bg-fd-accent hover:text-fd-foreground"
        >
          View Markdown <ArrowUpRightIcon className="size-3.5" aria-hidden />
        </a>
      </div>
      <DocsBody>
        <Content components={getMDXComponents()} />
      </DocsBody>
    </DocsPage>
  )
}

export function generateStaticParams() {
  return source.generateParams()
}

export async function generateMetadata({
  params,
}: {
  params: Promise<{ slug?: string[] }>
}): Promise<Metadata> {
  const { slug } = await params
  const page = source.getPage(slug)
  if (!page) notFound()
  return {
    title: page.data.title,
    description: page.data.description,
    alternates: { canonical: page.url },
    openGraph: {
      title: `${page.data.title} · Lumina docs`,
      description: page.data.description,
      url: page.url,
      images: ["/lumina-social.png"],
    },
  }
}
