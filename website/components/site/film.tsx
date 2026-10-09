"use client"

import * as React from "react"
import { PauseIcon, PlayIcon } from "lucide-react"

import { cn } from "@/lib/utils"

/** Bump when the recordings are re-encoded, so no browser keeps a stale range cache. */
const FILM_VERSION = 6

/** A line of narration that starts at `at` seconds into the recording. */
export type Beat = { at: number; text: string }

/**
 * Real Lumina recordings (FilmRecorderTest): loop while on screen, stay still for
 * people who asked for less motion, and narrate each action as it happens.
 */
function useFilm(beats: readonly Beat[]) {
  const lead = React.useRef<HTMLVideoElement>(null)
  const [current, setCurrent] = React.useState(0)
  const [playing, setPlaying] = React.useState(false)

  React.useEffect(() => {
    const video = lead.current
    if (!video) return
    const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches
    let onScreen = false
    // Browsers refuse or pause muted video in background tabs, so every chance to play is retried.
    const sync = () => {
      if (onScreen && !reduced && !video.dataset.userPaused && document.visibilityState === "visible") {
        if (video.paused) void video.play().catch(() => {})
      } else if (!video.paused) {
        video.pause()
      }
    }
    const observer = new IntersectionObserver(
      ([entry]) => {
        onScreen = entry.isIntersecting
        sync()
      },
      { threshold: 0.35 },
    )
    observer.observe(video)
    document.addEventListener("visibilitychange", sync)
    video.addEventListener("canplay", sync)
    let frame = 0
    const tick = () => {
      let index = 0
      beats.forEach((beat, i) => {
        if (video.currentTime >= beat.at) index = i
      })
      setCurrent(index)
      frame = requestAnimationFrame(tick)
    }
    frame = requestAnimationFrame(tick)
    const onPlay = () => setPlaying(true)
    const onPause = () => setPlaying(false)
    video.addEventListener("playing", onPlay)
    video.addEventListener("pause", onPause)
    return () => {
      observer.disconnect()
      document.removeEventListener("visibilitychange", sync)
      video.removeEventListener("canplay", sync)
      cancelAnimationFrame(frame)
      video.removeEventListener("playing", onPlay)
      video.removeEventListener("pause", onPause)
    }
  }, [beats])

  const toggle = React.useCallback(() => {
    const video = lead.current
    if (!video) return
    if (video.paused) {
      delete video.dataset.userPaused
      void video.play().catch(() => {})
    } else {
      video.dataset.userPaused = "1"
      video.pause()
    }
  }, [])

  const seek = React.useCallback((at: number) => {
    const video = lead.current
    if (!video) return
    video.currentTime = at
    if (video.paused && !video.dataset.userPaused) void video.play().catch(() => {})
  }, [])

  return { lead, playing, toggle, seek, current }
}

/** The narration under a film: one line at a time, with a step per beat you can jump to. */
function Narration({
  beats,
  current,
  playing,
  onToggle,
  onSeek,
}: {
  beats: readonly Beat[]
  current: number
  playing: boolean
  onToggle: () => void
  onSeek: (at: number) => void
}) {
  return (
    <div className="mt-5 flex items-start gap-4">
      <button
        type="button"
        onClick={onToggle}
        aria-label={playing ? "Pause the recording" : "Play the recording"}
        className="mt-0.5 flex size-8 shrink-0 items-center justify-center border border-border text-muted-foreground hover:border-primary hover:text-foreground"
      >
        {playing ? <PauseIcon className="size-3.5" /> : <PlayIcon className="size-3.5" />}
      </button>
      <div className="min-w-0 flex-1">
        <p aria-live="polite" className="min-h-7 font-mono text-base text-foreground sm:text-lg">
          <span key={current} className="inline-block animate-in fade-in slide-in-from-bottom-1 duration-500">
            {beats[current].text}
          </span>
        </p>
        <div className="mt-3 flex gap-1.5" role="group" aria-label="Jump to a moment">
          {beats.map((beat, index) => (
            <button
              key={beat.at}
              type="button"
              onClick={() => onSeek(beat.at + 0.01)}
              aria-label={beat.text}
              aria-current={index === current}
              className={cn(
                "h-1 flex-1 transition-colors duration-300",
                index === current ? "bg-primary" : index < current ? "bg-primary/40" : "bg-border hover:bg-muted-foreground",
              )}
            />
          ))}
        </div>
      </div>
    </div>
  )
}

/**
 * One session, two screens: the computer and the phone driving it, recorded from the
 * same desktop state, so every swipe on the phone lands on the computer.
 */
export function ConnectedFilm({
  beats,
  name = "connected",
  label = "The Omarchy computer, following every action from the phone",
}: {
  beats: readonly Beat[]
  /** The take: `/film/<name>-computer.mp4` and `/film/<name>-phone.mp4`. */
  name?: string
  label?: string
}) {
  const { lead, playing, toggle, seek, current } = useFilm(beats)
  const phone = React.useRef<HTMLVideoElement>(null)

  // The phone follows the computer, so a loop or a jump never splits them.
  React.useEffect(() => {
    const computer = lead.current
    const follower = phone.current
    if (!computer || !follower) return
    const sync = () => {
      if (Math.abs(follower.currentTime - computer.currentTime) > 0.08) follower.currentTime = computer.currentTime
    }
    const play = () => void follower.play().catch(() => {})
    const pause = () => follower.pause()
    computer.addEventListener("timeupdate", sync)
    computer.addEventListener("seeked", sync)
    computer.addEventListener("play", play)
    computer.addEventListener("pause", pause)
    return () => {
      computer.removeEventListener("timeupdate", sync)
      computer.removeEventListener("seeked", sync)
      computer.removeEventListener("play", play)
      computer.removeEventListener("pause", pause)
    }
  }, [lead])

  return (
    <figure>
      <div className="relative pr-[13%] pb-[6%] sm:pr-[16%]">
        <div className="overflow-hidden border-2 border-primary bg-black transition-colors duration-300">
          <video
            ref={lead}
            src={`/film/${name}-computer.mp4?v=${FILM_VERSION}`}
            poster={`/film/${name}-computer.webp`}
            muted
            loop
            playsInline
            preload="auto"
            aria-label={label}
            className="block aspect-video w-full"
          />
        </div>
        <div className="absolute right-0 bottom-0 w-[24%] max-w-72 overflow-hidden rounded-[1.4rem] border-2 border-border bg-black p-1 shadow-2xl shadow-black/60 sm:rounded-[2rem] sm:p-1.5">
          <video
            ref={phone}
            src={`/film/${name}-phone.mp4?v=${FILM_VERSION}`}
            poster={`/film/${name}-phone.webp`}
            muted
            playsInline
            preload="auto"
            aria-label="Lumina on a phone, driving the same Omarchy session"
            className="block aspect-[390/844] w-full rounded-[1.1rem] sm:rounded-[1.6rem]"
          />
        </div>
      </div>
      <figcaption>
        <Narration beats={beats} current={current} playing={playing} onToggle={toggle} onSeek={seek} />
      </figcaption>
    </figure>
  )
}

/** A single recording in a focused Hyprland tile, narrated like the hero. */
export function DeskFilm({ beats, src, poster, label }: { beats: readonly Beat[]; src: string; poster: string; label: string }) {
  const { lead, playing, toggle, seek, current } = useFilm(beats)
  return (
    <figure>
      <div className="overflow-hidden border-2 border-primary bg-black">
        <video
          ref={lead}
          src={`${src}?v=${FILM_VERSION}`}
          poster={poster}
          muted
          loop
          playsInline
          preload="metadata"
          aria-label={label}
          className="block aspect-[16/10] w-full"
        />
      </div>
      <figcaption>
        <Narration beats={beats} current={current} playing={playing} onToggle={toggle} onSeek={seek} />
      </figcaption>
    </figure>
  )
}
