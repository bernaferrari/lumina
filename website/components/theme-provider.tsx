"use client"

import * as React from "react"
import { ThemeProvider as NextThemesProvider, useTheme } from "next-themes"

import {
  defaultThemeId,
  themeById,
  themesByName,
  type OmarchyTheme,
} from "@/lib/themes"

function ThemeProvider({
  children,
  ...props
}: React.ComponentProps<typeof NextThemesProvider>) {
  return (
    <NextThemesProvider {...props}>
      <ThemeHotkey />
      <ThemeColorMeta />
      <ThemeFromLink />
      {children}
    </NextThemesProvider>
  )
}

/** The active Omarchy theme and a way to step through them, like `omarchy-theme-next`. */
function useOmarchyTheme(): {
  theme: OmarchyTheme
  setTheme: (id: string) => void
  step: (delta: number) => void
} {
  const { theme: id, setTheme } = useTheme()
  const theme = themeById(id ?? defaultThemeId)
  const step = React.useCallback(
    (delta: number) => {
      const index = themesByName.findIndex(
        (candidate) => candidate.id === theme.id
      )
      setTheme(
        themesByName[
          (index + delta + themesByName.length) % themesByName.length
        ].id
      )
    },
    [setTheme, theme.id]
  )
  return { theme, setTheme, step }
}

function isTypingTarget(target: EventTarget | null) {
  if (!(target instanceof HTMLElement)) return false
  if (target instanceof HTMLInputElement) return target.type !== "radio"
  return (
    target.isContentEditable || ["TEXTAREA", "SELECT"].includes(target.tagName)
  )
}

/** `t` steps to the next theme, `Shift+t` to the previous one. */
function ThemeHotkey() {
  const { step } = useOmarchyTheme()
  React.useEffect(() => {
    function onKeyDown(event: KeyboardEvent) {
      if (
        event.defaultPrevented ||
        event.repeat ||
        event.metaKey ||
        event.ctrlKey ||
        event.altKey
      )
        return
      if (
        event.key.toLowerCase() !== "t" ||
        isTypingTarget(event.target) ||
        document.querySelector('[data-theme-picker][aria-expanded="true"]')
      )
        return
      // A closed theme select also has typeahead. Reserve T for cycling until the list opens.
      if (
        event.target instanceof Element &&
        event.target.closest("[data-theme-picker]")
      ) {
        event.stopPropagation()
        event.preventDefault()
      }
      step(event.shiftKey ? -1 : 1)
    }
    window.addEventListener("keydown", onKeyDown, true)
    return () => window.removeEventListener("keydown", onKeyDown, true)
  }, [step])
  return null
}

/** Keeps the browser chrome in the page's color as themes change. */
function ThemeColorMeta() {
  const { theme } = useOmarchyTheme()
  React.useEffect(() => {
    document
      .querySelector('meta[name="theme-color"]')
      ?.setAttribute("content", theme.background)
  }, [theme.background])
  return null
}

/** `?theme=gruvbox` opens the page in that theme, so a theme can be shared as a link. */
function ThemeFromLink() {
  const { setTheme } = useOmarchyTheme()
  React.useEffect(() => {
    const requested = new URLSearchParams(window.location.search).get("theme")
    if (requested && themesByName.some((theme) => theme.id === requested))
      setTheme(requested)
  }, [setTheme])
  return null
}

export { ThemeProvider, useOmarchyTheme }
