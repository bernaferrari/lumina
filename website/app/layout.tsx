import type { Metadata, Viewport } from "next"
import { Geist, JetBrains_Mono } from "next/font/google"

import "./globals.css"
import { ThemeProvider } from "@/components/theme-provider"
import { TooltipProvider } from "@/components/ui/tooltip"
import { cn } from "@/lib/utils"
import { site } from "@/lib/site"
import { defaultThemeId, themeById, themes, themeStylesheet } from "@/lib/themes"

const sans = Geist({ subsets: ["latin"], variable: "--font-sans" })
const mono = JetBrains_Mono({ subsets: ["latin"], variable: "--font-mono" })

export const metadata: Metadata = {
  metadataBase: new URL(site.url),
  title: { default: site.title, template: "%s · Lumina" },
  description: site.description,
  applicationName: site.name,
  keywords: [
    "Omarchy",
    "Hyprland",
    "remote desktop",
    "remote access",
    "Linux remote desktop",
    "Wayland remote desktop",
    "screen sharing",
    "RDP",
    "VNC",
    "QUIC",
    "self-hosted",
    "Arch Linux",
  ],
  alternates: { canonical: "/" },
  openGraph: {
    type: "website",
    images: [{ url: "/lumina-social.png", width: 1200, height: 630, alt: "Lumina — Remote desktop for Omarchy" }],
    url: "/",
    siteName: site.name,
    title: site.title,
    description: site.description,
  },
  twitter: { card: "summary_large_image", images: ["/lumina-social.png"], title: site.title, description: site.description },
  robots: { index: true, follow: true },
}

export const viewport: Viewport = {
  themeColor: themeById(defaultThemeId).background,
}

export default function RootLayout({ children }: Readonly<{ children: React.ReactNode }>) {
  return (
    <html
      lang="en"
      suppressHydrationWarning
      data-theme={defaultThemeId}
      className={cn("antialiased", sans.variable, mono.variable)}
    >
      <head>
        {/* Every Omarchy palette, statically: switching themes never waits on JavaScript. */}
        <style dangerouslySetInnerHTML={{ __html: themeStylesheet() }} />
      </head>
      <body>
        <ThemeProvider
          attribute="data-theme"
          themes={themes.map((theme) => theme.id)}
          defaultTheme={defaultThemeId}
          enableSystem={false}
          disableTransitionOnChange
        >
          <TooltipProvider>{children}</TooltipProvider>
        </ThemeProvider>
      </body>
    </html>
  )
}
