"use client"

import { CheckIcon } from "lucide-react"

import { useOmarchyTheme } from "@/components/theme-provider"
import { useMounted } from "@/components/site/use-mounted"
import { themes } from "@/lib/themes"
import { cn } from "@/lib/utils"

/** The app's theme picker, on the web: each card wears its own palette. */
export function ThemeWall() {
  const { theme, setTheme } = useOmarchyTheme()
  const mounted = useMounted()
  return (
    <div role="radiogroup" aria-label="Omarchy themes" className="grid grid-cols-2 gap-2.5 sm:grid-cols-3 lg:grid-cols-4">
      {themes.map((t) => {
        const selected = mounted && t.id === theme.id
        return (
          <button
            key={t.id}
            type="button"
            role="radio"
            aria-checked={selected}
            onClick={() => setTheme(t.id)}
            style={{ background: t.background, color: t.foreground, borderColor: selected ? t.accent : `${t.foreground}38` }}
            className={cn(
              "group flex flex-col gap-3 border p-3 text-left transition-transform duration-150 ease-out",
              "hover:-translate-y-0.5 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring",
            )}
          >
            <span className="flex h-10 gap-1.5" aria-hidden>
              <span className="w-6" style={{ background: `${t.accent}2e` }} />
              <span className="flex flex-1 flex-col gap-1.5 pt-0.5">
                <span className="h-1.5 w-3/4" style={{ background: t.accent }} />
                <span className="h-1 w-full" style={{ background: `${t.foreground}59` }} />
                <span className="h-1 w-4/5" style={{ background: `${t.foreground}33` }} />
              </span>
              <span className="w-4">{selected && <CheckIcon className="size-4" style={{ color: t.accent }} />}</span>
            </span>
            <span className="font-mono text-xs font-semibold">{t.name}</span>
          </button>
        )
      })}
    </div>
  )
}
