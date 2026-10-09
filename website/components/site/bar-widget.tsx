import { PixelWordmark } from "@/components/site/pixel-wordmark"

// A stand-in QR: a fixed pattern, so the page renders the same everywhere.
const qr = [
  "111111101011101111111",
  "100000100110001000001",
  "101110101001101011101",
  "101110100111001011101",
  "101110101100101011101",
  "100000101011001000001",
  "111111101010101111111",
  "000000001101100000000",
  "110110111010011101101",
  "011001000111100110010",
  "101011101100111010111",
  "010100010011010001100",
  "111010111101101110101",
  "000000001010011001010",
  "111111101101010111011",
  "100000100110100100110",
  "101110101011111010101",
  "101110100100010110011",
  "101110101110101001101",
  "100000100011011010110",
  "111111101101100111011",
]

/**
 * Lumina's Omarchy bar widget, drawn from omarchy/plugin/Panel.qml: the bar along the
 * top, and the panel it opens. Sharing on, a code to scan, one address to copy.
 */
export function BarWidget() {
  return (
    <div aria-hidden className="relative min-w-0 font-mono text-xs select-none">
      {/* The bar */}
      <div className="flex h-8 items-center justify-between border-2 border-border bg-background px-2">
        <div className="flex items-center gap-1">
          <span className="px-1 text-primary">⣿</span>
          {[1, 2, 3, 4].map((n) => (
            <span key={n} className={n === 1 ? "px-1.5 text-foreground" : "px-1.5 text-muted-foreground"}>
              {n}
            </span>
          ))}
        </div>
        <span className="hidden text-muted-foreground sm:inline">Thursday 17:42</span>
        <div className="flex items-center gap-2.5 text-muted-foreground">
          <span className="flex items-center gap-1 border border-primary bg-primary/15 px-1.5 py-0.5 text-primary">
            <span className="size-1.5 bg-primary" />
            Lumina
          </span>
          <span className="hidden sm:inline">tailscale</span>
          <span>92%</span>
        </div>
      </div>

      {/* The panel it opens */}
      <div className="mt-2 ml-auto w-full max-w-xs border-2 border-primary bg-card p-4 shadow-2xl shadow-black/40">
        <div className="flex items-center justify-between">
          <div>
            <PixelWordmark className="h-3 w-auto" />
            <p className="mt-1.5 text-[11px] text-muted-foreground">Sharing · 1 watching</p>
          </div>
          <span className="flex h-5 w-9 items-center justify-end bg-primary p-0.5">
            <span className="size-4 bg-primary-foreground" />
          </span>
        </div>

        <svg viewBox="-2 -2 25 25" shapeRendering="crispEdges" className="mx-auto mt-5 block w-44 bg-white">
          {qr.flatMap((row, y) =>
            [...row].map((bit, x) => (bit === "1" ? <rect key={`${x}-${y}`} x={x} y={y} width={1} height={1} fill="#111" /> : null)),
          )}
        </svg>
        <p className="mt-3 text-center text-sm text-foreground">Scan with Lumina on your phone</p>

        <div className="mt-4 flex items-center gap-3 border-t border-border pt-4">
          <span className="min-w-0 flex-1">
            <span className="block truncate text-foreground">100.101.7.12</span>
            <span className="block truncate text-[11px] text-muted-foreground">Or type this address · Tailscale</span>
          </span>
          <span className="border border-primary px-2.5 py-1 font-semibold text-primary">Copy</span>
        </div>
      </div>
    </div>
  )
}
