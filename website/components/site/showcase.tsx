"use client"

import Image from "next/image"
import { useState } from "react"
import { Check, Command, Layers, PanelsTopLeft } from "lucide-react"
import { useOmarchyTheme } from "@/components/theme-provider"
import { defaultThemeId, themeById } from "@/lib/themes"
import { useMounted } from "./use-mounted"

const controls = [
  {
    name: "Workspaces",
    icon: Layers,
    shot: "live",
    description: "Tap a number to switch workspaces on the computer.",
    alt: "Lumina’s workspace strip with workspace one selected above the editor",
  },
  {
    name: "Windows",
    icon: PanelsTopLeft,
    shot: "windows",
    description: "Find a window by name and bring it to the front.",
    alt: "Window search and the tiled layout of the first workspace",
  },
  {
    name: "Commands",
    icon: Command,
    shot: "palette-theme",
    description:
      "Open the Omarchy menu to launch an app or change the desktop theme.",
    alt: "The Omarchy command palette showing results for theme",
  },
] as const

export function DesktopControls() {
  const [selected, select] = useState<(typeof controls)[number]>(controls[0])
  const { theme } = useOmarchyTheme()
  const id = useMounted() ? theme.id : defaultThemeId
  return (
    <section className="split controls-demo" aria-labelledby="controls-heading">
      <div>
        <p className="eyebrow">Hyprland controls</p>
        <h2 id="controls-heading">Your desktop, even with video off.</h2>
        <p>
          Pause the stream to save bandwidth. Lumina keeps the controls
          connected.
        </p>
        <div
          role="group"
          aria-label="Preview desktop controls"
          className="control-choices"
        >
          {controls.map((control) => (
            <button
              key={control.name}
              aria-pressed={control === selected}
              onClick={() => select(control)}
            >
              <control.icon size={17} aria-hidden />
              {control.name}
            </button>
          ))}
        </div>
        <p className="control-description" aria-live="polite">
          {selected.description}
        </p>
      </div>
      <div className="control-stage">
        <div className="control-crop" data-shot={selected.shot}>
          <Image
            src={`/shots/deck-${selected.shot}-${id}.webp`}
            alt={selected.alt}
            width={2880}
            height={1800}
            unoptimized
          />
        </div>
      </div>
    </section>
  )
}

const featured = [
  "tokyo-night",
  "gruvbox",
  "rose-pine",
  "osaka-jade",
  "retro-82",
  "catppuccin",
].map(themeById)

export function ThemeGallery() {
  const { theme, setTheme } = useOmarchyTheme()
  const active = useMounted() ? theme.id : defaultThemeId
  return (
    <section className="theme-gallery" aria-labelledby="themes-heading">
      <div>
        <h2 id="themes-heading">Built for Omarchy.</h2>
        <p>Try a theme here or pick from all 22 in the header.</p>
      </div>
      <div className="theme-strip" role="group" aria-label="Try a theme">
        {featured.map((t) => (
          <button
            key={t.id}
            aria-pressed={active === t.id}
            onClick={() => setTheme(t.id)}
          >
            <svg viewBox="0 0 164 91" aria-hidden>
              <rect width="164" height="91" fill={t.background} />
              <path d="M0 7H164" stroke={t.surface} strokeWidth="14" />
              <path d="M7 7h9" stroke={t.accent} strokeWidth="5" />
              <path
                d="M21 7h4m4 0h4m4 0h4m95 0h5m4 0h12"
                stroke={t.muted}
                strokeWidth="3"
              />
              <rect
                x="6"
                y="18"
                width="86"
                height="67"
                rx="3"
                stroke={t.accent}
                fill={t.surface}
              />
              <rect
                x="97"
                y="18"
                width="61"
                height="67"
                rx="3"
                stroke={t.border}
                fill={t.raised}
              />
              <g strokeWidth="3">
                <path
                  d="M14 28h15m-9 8h9m-3 16h21m-33 23h6"
                  stroke={t.accent}
                />
                <path
                  d="M33 28h18m-18 8h34m-16 16h18m-49 8h28"
                  stroke={t.foreground}
                />
                <path
                  d="M26 44h28m4 0h16m-54 23h16m69-11h34m-34 7h26"
                  stroke={t.muted}
                />
                <path d="M105 74h5" stroke={t.accent} />
                <path d="M113 74h13" stroke={t.foreground} />
              </g>
              <path
                d="M105 48V39h4v9h2V33h4v15h2V29h4v19h2V36h4v12h2V41h4v7h2V37h4v11h2V32h4v16h2V39h4v9Z"
                fill={t.accent}
              />
            </svg>
            <span>
              {t.name}
              {active === t.id && <Check size={15} aria-hidden />}
            </span>
          </button>
        ))}
      </div>
    </section>
  )
}
