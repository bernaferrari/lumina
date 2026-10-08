"use client"

import * as React from "react"

const subscribe = () => () => {}

/** False during server rendering and hydration; the stored theme is only known after. */
export function useMounted(): boolean {
  return React.useSyncExternalStore(
    subscribe,
    () => true,
    () => false,
  )
}
