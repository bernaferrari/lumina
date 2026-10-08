import { ImageResponse } from "next/og"

import { site } from "@/lib/site"
import { defaultThemeId, themeById } from "@/lib/themes"

export const alt = site.title
export const size = { width: 1200, height: 630 }
export const contentType = "image/png"

// Same lettering as components/site/pixel-wordmark.tsx.
const letters = [
  [16, 16, 16, 16, 16, 16, 31],
  [17, 17, 17, 17, 17, 17, 14],
  [17, 27, 21, 21, 17, 17, 17],
  [31, 4, 4, 4, 4, 4, 31],
  [17, 25, 25, 21, 19, 19, 17],
  [14, 17, 17, 31, 17, 17, 17],
]

export default function OpengraphImage() {
  const theme = themeById(defaultThemeId)
  const cell = 18
  const cells = letters.flatMap((rows, letter) =>
    rows.flatMap((bits, row) =>
      [0, 1, 2, 3, 4].filter((col) => bits & (1 << (4 - col))).map((col) => [letter * 6 + col, row]),
    ),
  )
  return new ImageResponse(
    (
      <div
        style={{
          width: "100%",
          height: "100%",
          display: "flex",
          flexDirection: "column",
          justifyContent: "center",
          padding: 80,
          background: theme.background,
          color: theme.foreground,
          border: `8px solid ${theme.accent}`,
        }}
      >
        <div style={{ display: "flex", position: "relative", width: 35 * cell, height: 7 * cell }}>
          {cells.map(([x, y]) => (
            <div
              key={`${x}-${y}`}
              style={{ position: "absolute", left: x * cell, top: y * cell, width: cell, height: cell, background: theme.accent }}
            />
          ))}
        </div>
        <div style={{ marginTop: 56, fontSize: 64, fontWeight: 700, letterSpacing: -2 }}>Your Hyprland, from anywhere.</div>
        <div style={{ marginTop: 20, fontSize: 30, color: theme.muted }}>
          Remote access the Omarchy way · macOS · Windows · Android · iOS · web
        </div>
      </div>
    ),
    size,
  )
}
