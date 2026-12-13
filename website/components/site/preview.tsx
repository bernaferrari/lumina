"use client"

import Image from "next/image"
import { useState } from "react"
import { Layers, Monitor, Palette, PanelsTopLeft } from "lucide-react"
import { useOmarchyTheme } from "@/components/theme-provider"
import { defaultThemeId, themes } from "@/lib/themes"
import { useMounted } from "./use-mounted"

const views = [
  {
    id: "live",
    title: "Desktop",
    icon: Monitor,
    alt: "A code editor and terminals tiled on a live Hyprland desktop",
  },
  {
    id: "windows",
    title: "Windows",
    icon: PanelsTopLeft,
    alt: "A list of open windows grouped by workspace",
  },
  {
    id: "palette-theme",
    title: "Menu",
    icon: Layers,
    alt: "The Omarchy theme menu inside Lumina",
  },
]

export function PalettePicker() {
  const { theme, setTheme } = useOmarchyTheme()
  const mounted = useMounted()
  return (
    <label className="palette">
      <Palette size={17} aria-hidden />
      <span>{mounted ? theme.name : themes[0].name}</span>
      <select
        aria-label="Website and desktop theme"
        value={mounted ? theme.id : defaultThemeId}
        onChange={(e) => setTheme(e.target.value)}
      >
        {themes.map((t) => (
          <option value={t.id} key={t.id}>
            {t.name}
          </option>
        ))}
      </select>
    </label>
  )
}

export function Preview() {
  const [view, choose] = useState(views[0])
  const { theme } = useOmarchyTheme()
  const id = useMounted() ? theme.id : defaultThemeId
  return (
    <figure className="preview">
      <div className="devices">
        <div className="display">
          <Image
            src={`/shots/deck-${view.id}-${id}.webp`}
            alt={view.alt}
            fill
            unoptimized
            preload
          />
        </div>
        <div className="phone">
          <Image
            src="/shots/phone-deck-windows.webp"
            alt="Lumina’s window picker on a phone"
            fill
            unoptimized
            preload
          />
        </div>
      </div>
      <figcaption aria-label="Desktop preview" role="group">
        {views.map((item) => (
          <button
            key={item.id}
            aria-pressed={view === item}
            onClick={() => choose(item)}
          >
            <item.icon size={15} aria-hidden />
            {item.title}
          </button>
        ))}
      </figcaption>
    </figure>
  )
}
