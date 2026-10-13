"use client"

import { ChevronLeftIcon, ChevronRightIcon } from "lucide-react"

import { Button } from "@/components/ui/button"
import {
  Tooltip,
  TooltipContent,
  TooltipTrigger,
} from "@/components/ui/tooltip"
import { useOmarchyTheme } from "@/components/theme-provider"
import { useMounted } from "@/components/site/use-mounted"

/** Steps through the Omarchy themes, the way `omarchy-theme-next` does on the desktop. */
export function ThemeSwitcher({ compact = false }: { compact?: boolean }) {
  const { theme, step } = useOmarchyTheme()
  const mounted = useMounted()
  return (
    <div className="flex items-center gap-1 font-mono text-xs">
      <Button
        variant="ghost"
        size="icon-sm"
        className={compact ? "hidden" : "hidden sm:inline-flex"}
        aria-label="Previous theme"
        onClick={() => step(-1)}
      >
        <ChevronLeftIcon />
      </Button>
      <Tooltip>
        <TooltipTrigger
          render={
            <button
              type="button"
              onClick={() => step(1)}
              className={`flex min-h-10 items-center justify-center gap-2 px-2 py-1 text-foreground ${compact ? "min-w-28" : "w-10 sm:w-auto sm:min-w-36"}`}
              aria-label="Next theme"
            />
          }
        >
          <span aria-hidden className="size-2.5 bg-primary" />
          <span
            className={compact ? "" : "hidden sm:inline"}
            suppressHydrationWarning
          >
            {mounted ? theme.name : "Tokyo Night"}
          </span>
        </TooltipTrigger>
        <TooltipContent>Press t for the next theme</TooltipContent>
      </Tooltip>
      <Button
        variant="ghost"
        size="icon-sm"
        aria-label="Next theme"
        onClick={() => step(1)}
      >
        <ChevronRightIcon />
      </Button>
    </div>
  )
}
