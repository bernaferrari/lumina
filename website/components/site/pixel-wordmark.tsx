import { cn } from "@/lib/utils"

// The app's 5×7 lettering (LuminaPixelWordmark.kt), so the site and app share one mark.
const letters = [
  [16, 16, 16, 16, 16, 16, 31],
  [17, 17, 17, 17, 17, 17, 14],
  [17, 27, 21, 21, 17, 17, 17],
  [31, 4, 4, 4, 4, 4, 31],
  [17, 25, 25, 21, 19, 19, 17],
  [14, 17, 17, 31, 17, 17, 17],
]

const cells = letters.flatMap((rows, letter) =>
  rows.flatMap((bits, row) =>
    [0, 1, 2, 3, 4].filter((col) => bits & (1 << (4 - col))).map((col) => [letter * 6 + col, row] as const),
  ),
)

export function PixelWordmark({ className, title = "Lumina" }: { className?: string; title?: string }) {
  return (
    <svg
      viewBox="0 0 35 7"
      shapeRendering="crispEdges"
      role="img"
      aria-label={title}
      className={cn("fill-primary", className)}
    >
      {cells.map(([x, y]) => (
        <rect key={`${x}-${y}`} x={x} y={y} width={1} height={1} />
      ))}
    </svg>
  )
}
