import { cn } from "@/lib/utils"

/**
 * A Hyprland window: square corners and a two-pixel border, the focused one in the
 * accent. Screenshots sit inside these so the page reads like an Omarchy desktop.
 */
export function Tile({
  children,
  focused = true,
  className,
}: {
  children: React.ReactNode
  focused?: boolean
  className?: string
}) {
  return (
    <div
      className={cn(
        "overflow-hidden border-2 bg-background transition-colors duration-300",
        focused ? "border-primary" : "border-border",
        className,
      )}
    >
      {children}
    </div>
  )
}
