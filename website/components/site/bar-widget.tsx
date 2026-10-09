import { PixelWordmark } from "@/components/site/pixel-wordmark"

function Row({ glyph, title, subtitle, trailing }: { glyph: string; title: string; subtitle: string; trailing?: string }) {
  return (
    <div className="flex items-center gap-3 px-3 py-2">
      <span aria-hidden className="w-4 text-center text-primary">{glyph}</span>
      <span className="min-w-0 flex-1">
        <span className="block truncate text-foreground">{title}</span>
        <span className="block truncate text-[11px] text-muted-foreground">{subtitle}</span>
      </span>
      {trailing && <span className="text-[11px] text-muted-foreground">{trailing}</span>}
    </div>
  )
}

/**
 * Lumina's Omarchy bar widget, drawn from omarchy/plugin/Panel.qml: the bar along the
 * top, and the panel it opens with sharing, addresses and pairing.
 */
export function BarWidget() {
  return (
    <div aria-hidden className="relative min-w-0 select-none font-mono text-xs">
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
          <span className="relative flex items-center gap-1 border border-primary bg-primary/15 px-1.5 py-0.5 text-primary">
            <span className="size-1.5 bg-primary" />
            Lumina
          </span>
          <span className="hidden sm:inline">tailscale</span>
          <span className="hidden sm:inline">wifi</span>
          <span>92%</span>
        </div>
      </div>

      {/* The panel it opens */}
      <div className="mt-2 ml-auto w-full max-w-sm border-2 border-primary bg-card shadow-2xl shadow-black/40">
        <div className="flex items-center justify-between border-b border-border px-3 py-3">
          <PixelWordmark className="h-3 w-auto" />
          <span className="flex items-center gap-2 text-muted-foreground">
            1 watching
            <span className="flex h-4 w-7 items-center justify-end bg-primary p-0.5">
              <span className="size-3 bg-primary-foreground" />
            </span>
          </span>
        </div>
        <div className="px-3 pt-3 pb-1 text-[10px] tracking-widest text-muted-foreground">REACH THIS COMPUTER</div>
        <Row glyph="◆" title="100.101.7.12" subtitle="Tailscale · from anywhere" trailing="copy" />
        <Row glyph="◇" title="192.168.1.20" subtitle="This network" trailing="copy" />
        <Row glyph="◎" title="Visible nearby" subtitle="Lumina on this network lists this computer" />
        <div className="mx-3 my-1 border-t border-border" />
        <div className="px-3 pt-2 pb-1 text-[10px] tracking-widest text-muted-foreground">PAIR A DEVICE</div>
        <div className="flex items-center gap-3 px-3 py-2">
          <QrGlyph />
          <span className="min-w-0 flex-1">
            <span className="block text-foreground">Pairing code</span>
            <span className="block text-[11px] text-muted-foreground">Scan it with Lumina on your phone</span>
          </span>
        </div>
        <Row glyph="⧉" title="Copy pairing link" subtitle="Send it privately" />
        <div className="h-2" />
      </div>
    </div>
  )
}

// A stand-in QR: a fixed pattern, so the page renders the same everywhere.
const qr = [
  "1111111010111",
  "1000001001001",
  "1011101011101",
  "1011101000101",
  "1011101011101",
  "1000001010001",
  "1111111010111",
  "0000000011000",
  "1101011101101",
  "0110100010110",
  "1011011101011",
  "0100110010100",
  "1110101101111",
]

function QrGlyph() {
  return (
    <svg viewBox="0 0 13 13" shapeRendering="crispEdges" className="size-14 shrink-0 bg-white p-1">
      {qr.flatMap((row, y) =>
        [...row].map((bit, x) => (bit === "1" ? <rect key={`${x}-${y}`} x={x} y={y} width={1} height={1} fill="#111" /> : null)),
      )}
    </svg>
  )
}
