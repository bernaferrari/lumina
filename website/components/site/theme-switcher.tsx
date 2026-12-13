"use client"

import { Select } from "@base-ui/react/select"
import { Check, ChevronDown, Palette } from "lucide-react"
import { useOmarchyTheme } from "@/components/theme-provider"
import { themesByName, themeById, type OmarchyTheme } from "@/lib/themes"
import { useMounted } from "./use-mounted"
import styles from "./theme-switcher.module.css"

function Sample({ theme }: { theme: OmarchyTheme }) {
  return (
    <svg
      width="38"
      height="26"
      viewBox="0 0 38 26"
      aria-hidden
      className={styles.sample}
    >
      <rect width="38" height="26" fill={theme.background} />
      <rect width="10" height="26" fill={theme.selection} />
      <path d="M14 7h18M14 19h11" stroke={theme.foreground} strokeWidth="2.4" />
      <path d="M14 13h13" stroke={theme.accent} strokeWidth="3" />
      <circle cx="5" cy="7" r="2" fill={theme.accent} />
    </svg>
  )
}

export function ThemeSwitcher({ compact = false }: { compact?: boolean }) {
  const { theme, setTheme } = useOmarchyTheme()
  const active = useMounted() ? theme : themeById(undefined)
  return (
    <Select.Root
      value={active.id}
      onValueChange={(id) => {
        if (id) setTheme(id)
      }}
    >
      <Select.Trigger
        className={styles.trigger}
        data-theme-picker=""
        data-compact={compact}
        aria-label={`Choose theme, current theme ${active.name}`}
      >
        <Palette size={19} className={styles.icon} aria-hidden />
        <Sample theme={active} />
        <span>{active.name}</span>
        <ChevronDown size={15} aria-hidden />
      </Select.Trigger>
      <Select.Portal>
        <Select.Positioner
          className={styles.position}
          sideOffset={8}
          align="end"
          alignItemWithTrigger={false}
          collisionPadding={10}
        >
          <Select.Popup className={styles.popup}>
            <div className={styles.heading}>
              Omarchy themes{" "}
              <span>
                <kbd>T</kbd> Next theme
              </span>
            </div>
            <Select.List className={styles.list} aria-label="Omarchy themes">
              {themesByName.map((option) => (
                <Select.Item
                  key={option.id}
                  value={option.id}
                  label={option.name}
                  className={styles.option}
                >
                  <Sample theme={option} />
                  <Select.ItemText>{option.name}</Select.ItemText>
                  <Select.ItemIndicator className={styles.check}>
                    <Check size={17} aria-hidden />
                  </Select.ItemIndicator>
                </Select.Item>
              ))}
            </Select.List>
          </Select.Popup>
        </Select.Positioner>
      </Select.Portal>
    </Select.Root>
  )
}
