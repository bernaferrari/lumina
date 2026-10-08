"use client"

import Image from "next/image"

import { useOmarchyTheme } from "@/components/theme-provider"
import { useMounted } from "@/components/site/use-mounted"
import { defaultThemeId, themeById } from "@/lib/themes"
import { cn } from "@/lib/utils"

/**
 * A real Lumina session rendered in every Omarchy theme; the page shows the one
 * matching the visitor's theme, which is what the app itself does.
 */
export function ThemedShot({
  shot = "deck-live",
  alt = "Lumina controlling an Omarchy desktop",
  priority = false,
  sizes = "(min-width: 1280px) 1200px, 100vw",
  className,
}: {
  /** A render family captured in every theme: deck-live, deck-windows, deck-palette-theme. */
  shot?: string
  alt?: string
  priority?: boolean
  sizes?: string
  className?: string
}) {
  const { theme: stored } = useOmarchyTheme()
  // The server can't know the stored theme, so the first paint is always the default.
  const theme = useMounted() ? stored : themeById(defaultThemeId)
  const id = theme.id
  return (
    <Image
      src={`/shots/${shot}-${id}.webp`}
      alt={`${alt}, in the ${theme.name} theme`}
      width={2880}
      height={1800}
      priority={priority}
      sizes={sizes}
      className={cn("h-auto w-full", className)}
    />
  )
}
