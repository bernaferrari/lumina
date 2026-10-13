import Image from "next/image"
import Link from "next/link"
import { ArrowLeftRightIcon, ArrowRightIcon, BookOpenIcon, GlobeIcon, GripIcon, KeyboardIcon } from "lucide-react"

import { Accordion, AccordionContent, AccordionItem, AccordionTrigger } from "@/components/ui/accordion"
import { Badge } from "@/components/ui/badge"
import { Button } from "@/components/ui/button"
import { BarWidget } from "@/components/site/bar-widget"
import { Command } from "@/components/site/command"
import { ConnectedFilm, DeskFilm } from "@/components/site/film"
import { PixelWordmark } from "@/components/site/pixel-wordmark"
import { ThemeSwitcher } from "@/components/site/theme-switcher"
import { ThemeWall } from "@/components/site/theme-wall"
import { ThemedShot } from "@/components/site/themed-shot"
import { Tile } from "@/components/site/tile"
import { site } from "@/lib/site"
import { themes } from "@/lib/themes"

function GitHubIcon(props: React.SVGProps<SVGSVGElement>) {
  return (
    <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden {...props}>
      <path d="M12 .5a11.5 11.5 0 0 0-3.64 22.41c.58.1.79-.25.79-.56v-2c-3.2.7-3.88-1.37-3.88-1.37-.53-1.33-1.28-1.69-1.28-1.69-1.05-.71.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.77 2.7 1.26 3.36.96.1-.75.4-1.26.73-1.55-2.55-.29-5.24-1.28-5.24-5.69 0-1.26.45-2.29 1.19-3.1-.12-.29-.52-1.46.11-3.05 0 0 .97-.31 3.17 1.18a11 11 0 0 1 5.77 0c2.2-1.49 3.17-1.18 3.17-1.18.63 1.59.23 2.76.11 3.05.74.81 1.19 1.84 1.19 3.1 0 4.42-2.7 5.39-5.26 5.68.41.36.78 1.06.78 2.14v3.17c0 .31.21.67.8.56A11.5 11.5 0 0 0 12 .5Z" />
    </svg>
  )
}

const connectedBeats = [
  { at: 0, text: "One Omarchy desktop. Your phone is driving it." },
  { at: 3.0, text: "Swipe the workspace on your phone. Hyprland follows." },
  { at: 6.1, text: "Swipe the window title. The next window takes focus." },
  { at: 8.2, text: "Tap to spread every workspace, then pick one." },
  { at: 11.8, text: "The Omarchy menu, in your pocket." },
  { at: 16.0, text: "Pick a theme. Both screens follow." },
] as const

const deskBeats = [
  { at: 0, text: "At a desk, Lumina is just a window." },
  { at: 1.6, text: "Workspaces are real buttons. Click 2, you're on 2." },
  { at: 4.5, text: "Ctrl+Alt+Space searches every window and action." },
  { at: 7.5, text: "Pick one. Hyprland takes you there." },
  { at: 12.4, text: "Every window, grouped by workspace." },
] as const

const liftBeats = [
  { at: 0, text: "Rest a finger on a window, right in the picture." },
  { at: 2.2, text: "It lifts. Everywhere it can go lights up." },
  { at: 4.2, text: "Drop it on another window: they swap." },
  { at: 6.4, text: "Carry it to the edge: it moves to the next workspace." },
  { at: 11.4, text: "Or drop it on Close." },
] as const

const competitors = [
  ["AnyDesk", "Incoming sessions require Xorg. Wayland is outgoing only."],
  ["RustDesk", "Wayland is experimental, and needs a portal Hyprland doesn't provide."],
  ["TeamViewer", "Experimental, compositor by compositor."],
  ["wayvnc", "Works, but unencrypted by default."],
  ["Sunshine", "Works. A game streamer: browser admin, PIN pairing, no desktop controls."],
] as const

const understands = [
  ["On a phone, usable", "Tap a workspace, tap a window, swipe to the next. No pinching to find a two-pixel target."],
  ["Works without the picture", "Desktop control runs on its own small, authenticated channel. Video off or a weak signal, it still works."],
  ["Actions, never commands", "The phone asks to \u201cfocus this window\u201d. The host checks it against the live desktop before anything happens."],
] as const

const thumbs = [
  { icon: GripIcon, text: "The Omarchy menu sits top left, like it does on your desktop." },
  { icon: null, text: "Swipe the workspace button to step; its ticks show where you'll land. Tap it to spread them all." },
  { icon: ArrowLeftRightIcon, text: "Swipe the window title to cycle focus. Tap it for every window." },
  { icon: KeyboardIcon, text: "A trackpad and a keyboard float under your thumb. On the trackpad, Move and Resize are Hyprland's Super+drag." },
]

const privacy = [
  ["No account", "Nothing to sign up for. No vendor cloud in the middle."],
  ["Encrypted end to end", "QUIC, with each computer's identity pinned the first time you pair."],
  ["Tailscale just works", "Away from it, a 9-digit Lumina ID goes through a connection server you run."],
  ["Open source", "Rust and Kotlin, MIT licensed. Read every line."],
] as const

const features = [
  ["Files and clipboard", "Send files, browse the remote machine and paste across, both ways."],
  ["Audio and displays", "Remote sound, and every monitor of the other computer."],
  ["AV1 \u00b7 HEVC \u00b7 H.264", "VideoToolbox, Media Foundation and MediaCodec where the hardware has them."],
  ["Find it nearby", "Computers on your network appear on their own."],
  ["RDP and VNC", "Reach machines that aren't running Lumina from the same list."],
  ["Keyboard-first", "Ctrl+Alt+Space to search, Ctrl+Alt+1\u20139 for workspaces."],
] as const

const platforms = [
  ["Omarchy / Hyprland", true, true, "Hyprland screencopy \u00b7 software AV1"],
  ["macOS", true, true, "ScreenCaptureKit \u00b7 VideoToolbox"],
  ["Windows", true, true, "DXGI \u00b7 Media Foundation"],
  ["Android", true, true, "MediaProjection \u00b7 MediaCodec"],
  ["iOS", false, true, "VideoToolbox \u00b7 dav1d"],
  ["Web", false, true, "WebCodecs, as an installable app"],
] as const

const faq = [
  {
    q: "What is Lumina?",
    a: "Remote desktop built for Omarchy and Hyprland. It shows and controls another computer, and it understands Hyprland's workspaces, windows, keybinds and the Omarchy menu instead of treating your desktop as a flat picture. The same app runs on macOS, Windows, Android, iOS and in the browser.",
  },
  {
    q: "Why not AnyDesk, RustDesk or TeamViewer?",
    a: "On Hyprland, their own documentation says incoming sessions need Xorg (AnyDesk) or that Wayland support is experimental (RustDesk, TeamViewer). Lumina captures through Hyprland's own screencopy protocol, with no portal prompt, no XWayland and no monitor chooser.",
  },
  {
    q: "How does it get into my Omarchy bar?",
    a: "The Omarchy installer adds a widget beside Tailscale and entries in the Omarchy menu. It requires a published stable package; developers with repository access can explicitly choose a source build. The setup guide explains both routes and input permissions.",
  },
  {
    q: "Is it private? Do I need an account?",
    a: "No account and no vendor cloud. Connections are encrypted end to end over QUIC, and each computer's identity is pinned the first time you pair. Away from your network, a Lumina ID goes through a connection server you run yourself.",
  },
  {
    q: "Is it faster than the others?",
    a: "We don't claim that yet. Our numbers so far are loopback, not glass-to-glass, and we won't say faster until a matched test shows it. The measurements and what they cover are in the repository.",
  },
  {
    q: "Is it ready to use today?",
    a: "Public downloads are being prepared. The Linux release candidate is a draft, and signed macOS publishing is pending. If you have repository access, you can build and use Lumina today. The docs explain setup, supported platforms and what is available.",
  },
] as const

function Kicker({ children }: { children: React.ReactNode }) {
  return <p className="font-mono text-xs tracking-widest text-primary uppercase">{children}</p>
}

function Heading({ children, className }: { children: React.ReactNode; className?: string }) {
  return (
    <h2 className={`mt-3 font-heading text-3xl font-bold tracking-tight text-balance sm:text-5xl ${className ?? ""}`}>
      {children}
    </h2>
  )
}

export default function Home() {
  const structuredData = [
    {
      "@context": "https://schema.org",
      "@type": "SoftwareApplication",
      name: site.name,
      description: site.description,
      applicationCategory: "UtilitiesApplication",
      operatingSystem: "Linux (Omarchy, Hyprland), macOS, Windows, Android, iOS, Web",
      offers: { "@type": "Offer", price: "0", priceCurrency: "USD" },
      url: site.url,
      codeRepository: site.repo,
      license: "https://opensource.org/license/mit",
    },
    {
      "@context": "https://schema.org",
      "@type": "FAQPage",
      mainEntity: faq.map(({ q, a }) => ({ "@type": "Question", name: q, acceptedAnswer: { "@type": "Answer", text: a } })),
    },
  ]

  return (
    <>
      <script type="application/ld+json" dangerouslySetInnerHTML={{ __html: JSON.stringify(structuredData) }} />

      {/* A Waybar for the page: wordmark left, sections in the middle, theme on the right. */}
      <header className="sticky top-0 z-40 border-b border-border bg-background/90 backdrop-blur">
        <nav aria-label="Main" className="mx-auto flex h-12 max-w-6xl items-center justify-between gap-4 px-4 sm:px-6">
          <Link href="/" aria-label="Lumina home" className="py-2">
            <PixelWordmark className="h-4 w-auto" />
          </Link>
          <div className="hidden items-center gap-6 font-mono text-xs text-muted-foreground md:flex">
            <a href="#why" className="hover:text-foreground">Why</a>
            <a href="#desktop" className="hover:text-foreground">Desktop</a>
            <a href="#touch" className="hover:text-foreground">Touch</a>
            <a href="#phone" className="hover:text-foreground">Phone</a>
            <a href="#install" className="hover:text-foreground">Install</a>
            <a href="#themes" className="hover:text-foreground">Themes</a>
            <Link href={site.docs} className="hover:text-foreground">Docs</Link>
          </div>
          <div className="flex items-center gap-1">
            <Button variant="ghost" size="icon-sm" className="md:hidden" nativeButton={false} render={<Link href={site.docs} aria-label="Documentation" />}>
              <BookOpenIcon className="size-4" />
            </Button>
            <ThemeSwitcher />
            <Button variant="ghost" size="icon-sm" nativeButton={false} render={<a href={site.repo} aria-label="Lumina on GitHub" />}>
              <GitHubIcon className="size-4" />
            </Button>
          </div>
        </nav>
      </header>

      <main>
        {/* Hero: the promise, then the proof, a real recording of the app. */}
        <section className="mx-auto max-w-6xl px-4 pt-14 pb-20 sm:px-6 sm:pt-20">
          <div className="grid items-end gap-8 lg:grid-cols-12">
            <div className="lg:col-span-7">
              <Badge variant="outline" className="font-mono">
                {site.status}
              </Badge>
              <h1 className="mt-6 font-heading text-5xl font-bold tracking-tight text-balance sm:text-7xl">
                Omarchy, <span className="text-primary">anywhere.</span>
              </h1>
            </div>
            <div className="lg:col-span-5">
              <p className="text-lg text-pretty text-muted-foreground">
                Your Omarchy desktop from your phone, another laptop or a browser. Made for Hyprland, private by
                default, and dressed in your theme.
              </p>
              <div className="mt-6 flex flex-wrap items-center gap-3">
                <Button size="lg" nativeButton={false} render={<a href="#install" />}>
                  Install on Omarchy
                  <ArrowRightIcon />
                </Button>
                <Button size="lg" variant="outline" nativeButton={false} render={<a href={site.repo} />}>
                  <GitHubIcon className="size-4" />
                  GitHub
                </Button>
                {site.webAppUrl && (
                  <Button size="lg" variant="ghost" nativeButton={false} render={<a href={site.webAppUrl} />}>
                    <GlobeIcon />
                    Open in your browser
                  </Button>
                )}
              </div>
            </div>
          </div>
          <div className="mt-14">
            <ConnectedFilm beats={connectedBeats} />
          </div>
        </section>

        {/* 1. It works on Hyprland. */}
        <section id="why" className="scroll-mt-16 border-t border-border bg-card/40">
          <div className="mx-auto grid max-w-6xl gap-12 px-4 py-24 sm:px-6 lg:grid-cols-12">
            <div className="lg:col-span-5">
              <Kicker>Made for Hyprland</Kicker>
              <Heading>It works on Hyprland. Most remote desktops don&apos;t.</Heading>
              <p className="mt-5 text-pretty text-muted-foreground">
                Lumina captures through Hyprland&apos;s own screencopy protocol. No portal prompt, no XWayland, no
                monitor chooser. It just shares the desktop you&apos;re looking at.
              </p>
            </div>
            <div className="min-w-0 lg:col-span-7">
              <table className="w-full text-left text-sm">
                <caption className="pb-3 text-left font-mono text-xs text-muted-foreground">
                  Hosting a Hyprland desktop, per each tool&apos;s own documentation
                </caption>
                <tbody>
                  {competitors.map(([name, note]) => (
                    <tr key={name} className="border-t border-border">
                      <th scope="row" className="w-32 py-3.5 pr-4 align-top font-mono font-semibold text-muted-foreground">
                        {name}
                      </th>
                      <td className="py-3.5 text-muted-foreground">{note}</td>
                    </tr>
                  ))}
                  <tr className="border-2 border-primary bg-primary/10">
                    <th scope="row" className="py-4 pr-4 pl-3 align-top font-mono font-bold text-primary">
                      Lumina
                    </th>
                    <td className="py-4 pr-3 text-foreground">
                      Native Hyprland screencopy, with your workspaces, windows and menu as real controls.
                    </td>
                  </tr>
                </tbody>
              </table>
              <a href={site.competitorResearch} className="mt-4 inline-block font-mono text-xs text-muted-foreground underline-offset-4 hover:text-foreground hover:underline">
                Sources for every row →
              </a>
            </div>
          </div>
        </section>

        {/* 2. It understands the desktop. */}
        <section id="desktop" className="mx-auto max-w-6xl scroll-mt-16 px-4 py-24 sm:px-6">
          <Kicker>Speaks Hyprland</Kicker>
          <Heading className="max-w-3xl">Not a picture of your desktop. Your desktop.</Heading>
          <p className="mt-5 max-w-2xl text-pretty text-muted-foreground">
            Other tools send pixels and a mouse. Lumina also talks to Hyprland, so it knows your workspaces, windows,
            keybinds, the Omarchy menu, your theme and your notifications.
          </p>
          <div className="mt-12">
            <DeskFilm
              beats={deskBeats}
              src="/film/desk.mp4"
              poster="/film/desk.webp"
              label="Lumina on a desktop: switching workspace, searching windows and focusing Spotify"
            />
          </div>
          <dl className="mt-14 grid gap-px border border-border bg-border md:grid-cols-3">
            {understands.map(([title, body]) => (
              <div key={title} className="bg-background p-6">
                <dt className="font-mono text-sm font-semibold">{title}</dt>
                <dd className="mt-2 text-sm text-pretty text-muted-foreground">{body}</dd>
              </div>
            ))}
          </dl>
        </section>

        {/* 2b. Windows you can touch. */}
        <section id="touch" className="scroll-mt-16 border-t border-border">
          <div className="mx-auto max-w-6xl px-4 py-24 sm:px-6">
            <div className="grid items-end gap-8 lg:grid-cols-12">
              <div className="lg:col-span-7">
                <Kicker>Windows you can touch</Kicker>
                <Heading>Pick up a window. Put it anywhere.</Heading>
              </div>
              <p className="text-pretty text-muted-foreground lg:col-span-5">
                Remote desktops send you pixels. Lumina knows where every window is, so the windows in the picture are
                real things: lift one, drop it on another to swap, carry it to the edge to change workspace, pinch it to
                resize. You see where it lands before you let go.
              </p>
            </div>
            <div className="mt-12">
              <ConnectedFilm
                beats={liftBeats}
                name="lift"
                label="Windows lifted and rearranged from the phone, and the computer following"
              />
            </div>
          </div>
        </section>

        {/* 3. Built for thumbs. */}
        <section id="phone" className="scroll-mt-16 border-y border-border bg-card/40">
          <div className="mx-auto grid max-w-6xl items-center gap-12 px-4 py-24 sm:px-6 lg:grid-cols-12">
            <div className="lg:col-span-5">
              <Kicker>Built for thumbs</Kicker>
              <Heading>A Waybar, made for your thumb.</Heading>
              <p className="mt-5 text-pretty text-muted-foreground">
                Phones get their own controls, not a shrunken desktop. The top of the screen is your bar; the rest is
                your desktop and a trackpad.
              </p>
              <ul className="mt-8 flex flex-col gap-4">
                {thumbs.map(({ icon: Icon, text }) => (
                  <li key={text} className="flex items-center gap-4">
                    <span aria-hidden className="flex size-11 shrink-0 items-center justify-center border border-border text-primary">
                      {Icon ? (
                        <Icon className="size-5" />
                      ) : (
                        // The workspace button itself: a number over its ticks.
                        <span className="flex flex-col items-center gap-1">
                          <span className="font-mono text-base leading-none font-bold">1</span>
                          <span className="flex gap-0.5">
                            <span className="h-0.5 w-2 bg-primary" />
                            <span className="h-0.5 w-1 bg-primary/40" />
                            <span className="h-0.5 w-1 bg-primary/40" />
                          </span>
                        </span>
                      )}
                    </span>
                    <span className="text-pretty">{text}</span>
                  </li>
                ))}
              </ul>
            </div>
            {/* On a phone, a row to swipe through at a size you can read; side by side on wider screens. */}
            <div className="-mx-4 flex snap-x snap-mandatory gap-4 overflow-x-auto px-4 pb-2 sm:mx-0 sm:grid sm:grid-cols-3 sm:gap-5 sm:overflow-visible sm:px-0 lg:col-span-7">
              {[
                ["phone-deck-spread", "Lumina on a phone: the Omarchy menu, every workspace and the focused window along the top"],
                ["phone-deck-windows", "Every window on the remote computer, grouped by workspace"],
                ["phone-deck-trackpad", "The trackpad, with Pointer, Move and Resize modes"],
              ].map(([shot, alt], index) => (
                <div
                  key={shot}
                  className={`w-[68%] shrink-0 snap-center overflow-hidden rounded-[1.75rem] border-2 border-border bg-black p-1.5 sm:w-auto ${index === 1 ? "lg:-translate-y-6" : ""}`}
                >
                  <Image
                    src={`/shots/${shot}.webp`}
                    alt={alt}
                    width={780}
                    height={1688}
                    sizes="(min-width: 640px) 240px, 70vw"
                    className="h-auto w-full rounded-[1.4rem]"
                  />
                </div>
              ))}
            </div>
          </div>
        </section>

        {/* 4. One command, then it's in your bar. */}
        <section id="install" className="mx-auto max-w-6xl scroll-mt-16 px-4 py-24 sm:px-6">
          <div className="grid items-start gap-12 lg:grid-cols-12">
            <div className="min-w-0 lg:col-span-6">
              <Kicker>Lives in your bar</Kicker>
              <Heading>One command. Then it&apos;s in your bar.</Heading>
              <p className="mt-5 text-pretty text-muted-foreground">
                Like Tailscale, Lumina becomes part of Omarchy. The signed installer is ready for published Linux packages. Public downloads are being prepared; use the setup guide for the source route.
              </p>
              <div className="mt-6">
                <Command label="Once a stable Linux release is published" lines={[site.installCommand]} />
              </div>
              <ol className="mt-8 grid gap-3 sm:grid-cols-3">
                {[
                  ["Install it", "It verifies the package, checks your machine and sets up the bar."],
                  ["Click Lumina", "In the bar, beside Tailscale. Turn sharing on."],
                  ["Scan the code", "With Lumina on your phone. Confirm once; done."],
                ].map(([title, body], index) => (
                  <li key={title} className="border border-border p-4">
                    <p className="font-mono text-xs text-primary">0{index + 1}</p>
                    <p className="mt-1 font-mono text-sm font-semibold">{title}</p>
                    <p className="mt-1 text-sm text-pretty text-muted-foreground">{body}</p>
                  </li>
                ))}
              </ol>
              <p className="mt-6 text-xs text-pretty text-muted-foreground">
                No browser admin page, no certificate warning, no PIN to retype. It adds Omarchy menu entries and,
                when UFW is installed, firewall rules for your own networks and Tailscale only.{" "}
                <a href={site.installScript} className="underline underline-offset-4 hover:text-foreground">
                  Read the script
                </a>
                .
              </p>
            </div>
            <div className="min-w-0 lg:col-span-6 lg:pt-10">
              <BarWidget />
            </div>
          </div>
        </section>

        {/* 5. Private by default. */}
        <section id="private" className="scroll-mt-16 border-t border-border bg-card/40">
          <div className="mx-auto max-w-6xl px-4 py-24 sm:px-6">
            <Kicker>Private by default</Kicker>
            <Heading>No account. No cloud. Yours.</Heading>
            <dl className="mt-12 grid gap-px border border-border bg-border sm:grid-cols-2 lg:grid-cols-4">
              {privacy.map(([title, body]) => (
                <div key={title} className="bg-background p-6">
                  <dt className="font-mono text-sm font-semibold">{title}</dt>
                  <dd className="mt-2 text-sm text-pretty text-muted-foreground">{body}</dd>
                </div>
              ))}
            </dl>
          </div>
        </section>

        {/* 6. It wears your theme. */}
        <section id="themes" className="mx-auto max-w-6xl scroll-mt-16 px-4 py-24 sm:px-6">
          <div className="grid items-center gap-12 lg:grid-cols-12">
            <div className="lg:col-span-5">
              <Kicker>Wears your theme</Kicker>
              <Heading>It looks like Omarchy, because it is.</Heading>
              <p className="mt-5 text-pretty text-muted-foreground">
                All {themes.length} Omarchy themes ship in the app. On Omarchy, Lumina follows{" "}
                <code className="font-mono text-foreground">omarchy-theme-set</code> live. In a session it wears the other
                computer&apos;s theme, so you always know where you are.
              </p>
              <p className="mt-4 font-mono text-xs text-muted-foreground">
                Pick one, or press <kbd className="border border-border px-1 text-foreground">t</kbd>. This page and
                the screenshot change with it.
              </p>
            </div>
            <div className="lg:col-span-7">
              <Tile>
                <ThemedShot sizes="(min-width: 1024px) 680px, 100vw" />
              </Tile>
            </div>
          </div>
          <div className="mt-10">
            <ThemeWall />
          </div>
        </section>

        {/* Everything else. */}
        <section id="features" className="scroll-mt-16 border-t border-border">
          <div className="mx-auto grid max-w-6xl gap-12 px-4 py-24 sm:px-6 lg:grid-cols-12">
            <div className="lg:col-span-5">
              <Kicker>Everywhere else, too</Kicker>
              <Heading>One app, on everything you own.</Heading>
              <dl className="mt-10 grid gap-x-8 gap-y-6 sm:grid-cols-2">
                {features.map(([title, body]) => (
                  <div key={title}>
                    <dt className="font-mono text-sm font-semibold">{title}</dt>
                    <dd className="mt-1 text-sm text-pretty text-muted-foreground">{body}</dd>
                  </div>
                ))}
              </dl>
            </div>
            <div className="min-w-0 lg:col-span-7">
              <div className="overflow-x-auto border border-border">
                <table className="w-full min-w-lg text-left text-sm">
                  <thead className="bg-card font-mono text-xs text-muted-foreground">
                    <tr>
                      <th scope="col" className="px-4 py-3 font-medium">Platform</th>
                      <th scope="col" className="px-4 py-3 text-center font-medium">Share it</th>
                      <th scope="col" className="px-4 py-3 text-center font-medium">Connect from it</th>
                      <th scope="col" className="px-4 py-3 font-medium">Media path</th>
                    </tr>
                  </thead>
                  <tbody>
                    {platforms.map(([name, share, connect, path]) => (
                      <tr key={name} className="border-t border-border">
                        <th scope="row" className="px-4 py-3 font-mono font-semibold">{name}</th>
                        <td className="px-4 py-3 text-center text-primary">{share ? "✓" : <span className="text-muted-foreground">—</span>}</td>
                        <td className="px-4 py-3 text-center text-primary">{connect ? "✓" : <span className="text-muted-foreground">—</span>}</td>
                        <td className="px-4 py-3 text-muted-foreground">{path}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              <p className="mt-3 font-mono text-xs text-muted-foreground">
                What&apos;s implemented in the repository, not store availability.
              </p>
            </div>
          </div>
        </section>

        {/* Get started. */}
        <section id="start" className="scroll-mt-16 border-t border-border bg-card/40">
          <div className="mx-auto grid max-w-6xl gap-12 px-4 py-24 sm:px-6 lg:grid-cols-12">
            <div className="lg:col-span-5">
              <Kicker>Get started</Kicker>
              <Heading>Then connect from everything else.</Heading>
              <p className="mt-5 text-pretty text-muted-foreground">
                Public packages are being prepared. With repository access, build the apps from source.
                Follow the docs for prerequisites, pairing, and your first connection.
              </p>
              <Button variant="link" className="mt-2 px-0" nativeButton={false} render={<a href={site.omarchyHostGuide} />}>
                Open the setup guide
                <ArrowRightIcon />
              </Button>
            </div>
            <div className="min-w-0 lg:col-span-7">
              <Command
                label="On your Mac, PC or Linux laptop"
                lines={[
                  `git clone ${site.repo}.git && cd lumina`,
                  "# The desktop app (needs JDK 17)",
                  "SKIP_MOBILE=1 ./scripts/build-rust.sh debug",
                  "./gradlew :app:desktop:run -Plumina.nativeProfile=debug --max-workers=2",
                  "# Or the Android app, or the browser app",
                  "make android",
                  "./scripts/demo-web.sh",
                ]}
              />
            </div>
          </div>
        </section>

        <section id="faq" className="mx-auto max-w-3xl scroll-mt-16 px-4 py-24 sm:px-6">
          <h2 className="font-heading text-3xl font-bold tracking-tight">Questions</h2>
          <Accordion className="mt-8">
            {faq.map(({ q, a }) => (
              <AccordionItem key={q} value={q}>
                <AccordionTrigger className="font-mono text-base">{q}</AccordionTrigger>
                <AccordionContent className="text-pretty text-muted-foreground">{a}</AccordionContent>
              </AccordionItem>
            ))}
          </Accordion>
        </section>

        <section className="border-t border-border">
          <div className="mx-auto flex max-w-6xl flex-col items-start gap-8 px-4 py-24 sm:px-6 md:flex-row md:items-end md:justify-between">
            <p className="font-heading text-5xl font-bold tracking-tight sm:text-7xl">
              Omarchy, <span className="text-primary">anywhere.</span>
            </p>
            <div className="flex flex-wrap gap-3">
              <Button size="lg" nativeButton={false} render={<Link href="/docs/getting-started" />}>
                Get started
                <ArrowRightIcon />
              </Button>
              <Button size="lg" variant="outline" nativeButton={false} render={<a href={site.repo} />}>
                <GitHubIcon className="size-4" />
                Star on GitHub
              </Button>
            </div>
          </div>
        </section>
      </main>

      <footer className="border-t border-border">
        <div className="mx-auto flex max-w-6xl flex-col gap-6 px-4 py-12 sm:flex-row sm:items-center sm:justify-between sm:px-6">
          <div className="flex flex-col gap-3">
            <PixelWordmark className="h-3.5 w-auto self-start" />
            <p className="max-w-md text-sm text-muted-foreground">
              Open source under MIT. Not affiliated with Omarchy or Hyprland; built for the people who
              love them.
            </p>
          </div>
          <div className="flex gap-6 font-mono text-xs text-muted-foreground">
            <a href={site.repo} className="hover:text-foreground">GitHub</a>
            {site.webAppUrl && <a href={site.webAppUrl} className="hover:text-foreground">Web app</a>}
            <Link href={site.docs} className="hover:text-foreground">Docs</Link>
            <a href={site.competitorResearch} className="hover:text-foreground">Research</a>
          </div>
        </div>
      </footer>
    </>
  )
}
