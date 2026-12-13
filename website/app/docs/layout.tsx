import type { ReactNode } from "react"
import { DocsLayout } from "fumadocs-ui/layouts/docs"
import { RootProvider } from "fumadocs-ui/provider/next"
import { Brand } from "@/components/site/brand"
import { ThemeSwitcher } from "@/components/site/theme-switcher"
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
          children: <ThemeSwitcher compact />,
        }}
        links={[
          { text: "Website", url: "/", active: "none" },
          { text: "GitHub", url: site.repo, external: true },
        ]}
        slots={{ themeSwitch: false }}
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
