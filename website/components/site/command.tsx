"use client"

import * as React from "react"
import { CheckIcon, CopyIcon } from "lucide-react"

import { Button } from "@/components/ui/button"

/** A terminal block with one copy action for the whole command. */
export function Command({ lines, label }: { lines: string[]; label: string }) {
  const [copied, setCopied] = React.useState(false)
  const text = lines.join("\n")
  return (
    <figure className="relative border border-border bg-card font-mono text-sm">
      <figcaption className="flex items-center justify-between border-b border-border px-4 py-2 text-xs text-muted-foreground">
        <span>{label}</span>
        <Button
          variant="ghost"
          size="sm"
          aria-label={copied ? "Copied" : `Copy: ${label}`}
          onClick={async () => {
            await navigator.clipboard.writeText(text)
            setCopied(true)
            window.setTimeout(() => setCopied(false), 1600)
          }}
        >
          {copied ? <CheckIcon /> : <CopyIcon />}
          {copied ? "Copied" : "Copy"}
        </Button>
      </figcaption>
      <pre className="px-4 py-4 leading-relaxed break-all whitespace-pre-wrap">
        {lines.map((line, index) => (
          <div key={index}>
            {line.startsWith("#") ? (
              <span className="text-muted-foreground">{line}</span>
            ) : (
              <>
                <span className="text-primary select-none">❯ </span>
                {line}
              </>
            )}
          </div>
        ))}
      </pre>
    </figure>
  )
}
