import type { ReactNode } from "react"
import { DocsLayout } from "fumadocs-ui/layouts/docs"
import { RootProvider } from "fumadocs-ui/provider/next"
import { Brand } from "@/components/site/brand"
import { DocsThemeSwitcher } from "@/components/site/docs-theme-switcher"
import { source } from "@/lib/source"
import { site } from "@/lib/site"

export default function Layout({ children }: { children: ReactNode }) {
  return (
    <RootProvider theme={{ enabled: false }}>
      <DocsLayout
        tree={source.getPageTree()}
        nav={{
          title: (
            <>
              <Brand />
              <span className="text-xs text-fd-muted-foreground">/ docs</span>
            </>
          ),
          url: "/",
        }}
        links={[{ text: "Website", url: "/", active: "none" }]}
        githubUrl={site.repo}
        slots={{ themeSwitch: DocsThemeSwitcher }}
        sidebar={{
          footer: (
            <p className="px-2 py-2 text-xs leading-relaxed text-fd-muted-foreground">
              Omarchy, anywhere.
              <br />
              Start with one computer and one trusted device.
            </p>
          ),
        }}
        containerProps={{ className: "lumina-docs" }}
      >
        {children}
      </DocsLayout>
    </RootProvider>
  )
}
