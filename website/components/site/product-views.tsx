"use client"

import Image from "next/image"
import { Tabs } from "@base-ui/react/tabs"
import { MonitorIcon, GripIcon, KeyboardIcon, Maximize2Icon } from "lucide-react"

const views = [
  { id: "desktop", label: "Desktop", icon: MonitorIcon, description: "A real Omarchy session, viewed from Lumina on macOS." },
  { id: "menu", label: "Omarchy menu", icon: GripIcon, description: "The computer’s menu opens as native Lumina controls, over the video." },
  { id: "keyboard", label: "Keyboard", icon: KeyboardIcon, description: "Type directly, use modifiers, or send a longer piece of text." },
] as const

/** Screenshots retain the actual app chrome, proportions and host theme. */
export function ProductViews() {
  return (
    <Tabs.Root defaultValue="menu">
      <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
        <Tabs.List activateOnFocus aria-label="Explore Lumina screenshots" className="flex w-full gap-1 rounded-lg border border-border bg-card p-1 sm:w-auto">
          {views.map(({ id, label, icon: Icon }) => (
            <Tabs.Tab key={id} value={id} aria-label={label} className="flex min-h-11 min-w-0 flex-1 items-center justify-center gap-2 rounded-md px-2 text-xs text-muted-foreground hover:text-foreground focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring data-active:bg-primary/10 data-active:text-primary sm:flex-none sm:px-4 sm:text-sm">
              <Icon className="size-4" aria-hidden />
              <span className="sm:hidden">{id === "menu" ? "Menu" : label}</span>
              <span className="hidden sm:inline">{label}</span>
            </Tabs.Tab>
          ))}
        </Tabs.List>
        <span className="font-mono text-xs text-muted-foreground">Captured in Lumina · macOS → Omarchy</span>
      </div>
      {views.map(({ id, description }) => (
        <Tabs.Panel key={id} value={id}>
          <figure>
            <a href={`/screenshots/session-${id}.webp`} target="_blank" rel="noreferrer" aria-label={`Open full-size ${id} screenshot`} className="block overflow-hidden rounded-xl border border-border bg-card shadow-xl shadow-black/15 focus-visible:outline-2 focus-visible:outline-offset-4 focus-visible:outline-ring">
              <Image quality={90} src={`/screenshots/session-${id}.webp`} alt={description} width={2560} height={1608} priority={id === "menu"} loading={id === "menu" ? "eager" : "lazy"} sizes="(min-width: 1152px) 1104px, calc(100vw - 32px)" className="h-auto w-full" />
            </a>
            <figcaption className="mt-4 grid min-h-20 items-start gap-2 text-sm text-muted-foreground sm:flex sm:min-h-12 sm:justify-between sm:gap-4">
              <span>{description}</span>
              <span className="flex shrink-0 items-center gap-1.5 text-xs"><Maximize2Icon className="size-3" aria-hidden /> Click to enlarge</span>
            </figcaption>
          </figure>
        </Tabs.Panel>
      ))}
    </Tabs.Root>
  )
}
