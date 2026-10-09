import Image from "next/image"
import Link from "next/link"
import { ArrowRightIcon, GlobeIcon } from "lucide-react"

import { Accordion, AccordionContent, AccordionItem, AccordionTrigger } from "@/components/ui/accordion"
import { Badge } from "@/components/ui/badge"
import { Button } from "@/components/ui/button"
import { Command } from "@/components/site/command"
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

const hyprland = [
  {
    kicker: "Workspaces",
    title: "Your workspaces, one key away.",
    body: "Lumina reads Hyprland directly, so workspaces sit in the session header. Ctrl+Alt+1–9 jumps, Ctrl+Alt+← and → step, and a three-finger swipe does it on a phone.",
    shot: "deck-live",
    crop: true,
    alt: "A Lumina session with Hyprland workspaces in its header",
  },
  {
    kicker: "Windows",
    title: "Every window, on every workspace.",
    body: "A live map of your tiling, workspace by workspace. Click a window to focus it, drag it to another workspace, or pin the panel to the side while you work.",
    shot: "deck-windows",
    crop: false,
    alt: "The Windows panel pinned beside the remote desktop, showing workspace maps",
  },
  {
    kicker: "Command palette",
    title: "One palette for the whole desktop.",
    body: "Ctrl+Alt+Space finds windows, workspaces, your keybinds and the full Omarchy menu. Type “theme” and every theme shows its own colors, with the current one marked.",
    shot: "deck-palette-theme",
    crop: false,
    alt: "The command palette filtered to Omarchy themes",
  },
]

const features = [
  ["Rust media engine", "Capture, codecs and encryption in Rust. The UI stays native on each platform."],
  ["Encrypted QUIC", "Direct connections first, with an identity check before you trust a computer."],
  ["AV1 · HEVC · H.264", "VideoToolbox, Media Foundation and MediaCodec where the hardware has them."],
  ["Files and clipboard", "Send files, browse the remote machine and paste across, in both directions."],
  ["Audio and displays", "Remote sound, and every monitor of the other computer to choose from."],
  ["RDP and VNC", "Reach machines that aren't running Lumina from the same list."],
  ["Find it nearby", "Computers on your network appear on their own. Tailscale works as-is."],
  ["A 9-digit Lumina ID", "Read it to someone, they type it in. It runs through a connection server you host. No vendor cloud, no account."],
] as const

const platforms = [
  ["Omarchy / Hyprland", "Host and viewer", "Direct screencopy, no portal prompts"],
  ["macOS", "Host and viewer", "ScreenCaptureKit · VideoToolbox"],
  ["Windows", "Host and viewer", "DXGI · Media Foundation"],
  ["Android", "Host and viewer", "MediaProjection · MediaCodec"],
  ["iOS", "Viewer", "VideoToolbox · dav1d"],
  ["Web", "Viewer", "WebCodecs, as an installable app"],
] as const

const faq = [
  {
    q: "What is Lumina?",
    a: "Lumina is remote desktop software built around Omarchy and Hyprland. It shows and controls another computer, and it understands Hyprland's workspaces, windows and keybinds instead of treating the desktop as a flat picture. The same app runs on macOS, Windows, Android, iOS and in the browser.",
  },
  {
    q: "Does it work with Omarchy and Hyprland on Wayland?",
    a: "Yes. On Hyprland, Lumina captures the screen with the compositor's own screencopy protocol, so it needs no XWayland, portal session or monitor chooser. Workspace and window control use Hyprland's IPC socket.",
  },
  {
    q: "Does Lumina follow my Omarchy theme?",
    a: "Yes. All 22 Omarchy themes are built in. On an Omarchy machine the default appearance follows your current theme and changes when you run omarchy-theme-set. During a session, Lumina takes on the remote computer's theme, so you always know which machine you are on.",
  },
  {
    q: "Is it private? Do I need an account?",
    a: "No account. Connections are direct and encrypted over QUIC whenever the network allows, and Lumina finds computers on your local network or over Tailscale. Away from home, a Lumina ID goes through a connection server you run yourself.",
  },
  {
    q: "Can I use it from my phone?",
    a: "Yes. Android and iOS get the same session controls: workspaces, the Windows panel, the command palette and a keyboard with Super, Ctrl, Alt and the special keys.",
  },
  {
    q: "Is it ready to use today?",
    a: "Lumina is an engineering beta. Everything described here is implemented in the open-source repository, but signed installers and app-store builds are not published yet. You can build it from source today.",
  },
] as const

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
            <a href="#hyprland" className="hover:text-foreground">Hyprland</a>
            <a href="#themes" className="hover:text-foreground">Themes</a>
            <a href="#features" className="hover:text-foreground">Features</a>
            <a href="#host" className="hover:text-foreground">Setup</a>
            <a href="#faq" className="hover:text-foreground">FAQ</a>
          </div>
          <div className="flex items-center gap-1">
            <ThemeSwitcher />
            <Button variant="ghost" size="icon-sm" nativeButton={false} render={<a href={site.repo} aria-label="Lumina on GitHub" />}>
              <GitHubIcon className="size-4" />
            </Button>
          </div>
        </nav>
      </header>

      <main>
        <section className="mx-auto max-w-6xl px-4 pt-16 sm:px-6 sm:pt-24">
          <div className="max-w-3xl">
            <Badge variant="outline" className="font-mono">
              {site.status} · open source
            </Badge>
            <h1 className="mt-6 font-heading text-4xl font-bold tracking-tight text-balance sm:text-6xl">
              Your Hyprland, <span className="text-primary">from anywhere.</span>
            </h1>
            <p className="mt-6 max-w-2xl text-lg text-pretty text-muted-foreground">
              Lumina is remote access built the Omarchy way. Workspaces, windows and keybinds are real controls,
              your theme comes along, and a Rust engine streams it all over encrypted QUIC to a Mac, a Windows box,
              your phone or a browser.
            </p>
            <div className="mt-8 flex flex-wrap items-center gap-3">
              <Button size="lg" nativeButton={false} render={<a href={site.repo} />}>
                <GitHubIcon className="size-4" />
                Get Lumina
              </Button>
              {site.webAppUrl ? (
                <Button size="lg" variant="outline" nativeButton={false} render={<a href={site.webAppUrl} />}>
                  <GlobeIcon />
                  Open in your browser
                </Button>
              ) : (
                <Button size="lg" variant="outline" nativeButton={false} render={<a href="#host" />}>
                  Set up an Omarchy host
                  <ArrowRightIcon />
                </Button>
              )}
            </div>
            <p className="mt-4 font-mono text-xs text-muted-foreground">
              Press <kbd className="border border-border px-1 text-foreground">t</kbd> to try another of the{" "}
              {themes.length} Omarchy themes. The screenshot changes with it.
            </p>
          </div>
          <Tile className="mt-12">
            <ThemedShot priority />
          </Tile>
        </section>

        <section id="hyprland" className="mx-auto max-w-6xl scroll-mt-16 px-4 py-24 sm:px-6">
          <p className="font-mono text-xs tracking-widest text-primary uppercase">Speaks Hyprland</p>
          <h2 className="mt-3 max-w-2xl font-heading text-3xl font-bold tracking-tight text-balance sm:text-4xl">
            Not a picture of your desktop. Your desktop.
          </h2>
          <div className="mt-16 flex flex-col gap-24">
            {hyprland.map((item, index) => (
              <article key={item.kicker} className="grid items-center gap-8 lg:grid-cols-5">
                <div className={index % 2 ? "lg:order-2 lg:col-span-2" : "lg:col-span-2"}>
                  <p className="font-mono text-xs text-muted-foreground">0{index + 1} / {item.kicker}</p>
                  <h3 className="mt-2 font-heading text-2xl font-bold tracking-tight">{item.title}</h3>
                  <p className="mt-3 text-pretty text-muted-foreground">{item.body}</p>
                </div>
                <Tile className={index % 2 ? "lg:order-1 lg:col-span-3" : "lg:col-span-3"} focused={false}>
                  {item.crop ? (
                    // Close in on the session header, where the workspaces live.
                    <div className="relative aspect-[16/7] overflow-hidden">
                      <ThemedShot
                        shot={item.shot}
                        alt={item.alt}
                        sizes="(min-width: 1024px) 1500px, 200vw"
                        className="absolute top-0 left-0 w-[210%] max-w-none"
                      />
                    </div>
                  ) : (
                    <ThemedShot shot={item.shot} alt={item.alt} sizes="(min-width: 1024px) 700px, 100vw" />
                  )}
                </Tile>
              </article>
            ))}
          </div>
        </section>

        <section id="themes" className="scroll-mt-16 border-y border-border bg-card/40">
          <div className="mx-auto grid max-w-6xl gap-12 px-4 py-24 sm:px-6 lg:grid-cols-5">
            <div className="lg:col-span-2">
              <p className="font-mono text-xs tracking-widest text-primary uppercase">Every theme</p>
              <h2 className="mt-3 font-heading text-3xl font-bold tracking-tight text-balance sm:text-4xl">
                Change your theme. Lumina follows.
              </h2>
              <p className="mt-4 text-pretty text-muted-foreground">
                All {themes.length} Omarchy themes ship in the app. On Omarchy, Lumina wears the theme you have
                and changes when you run <code className="font-mono text-foreground">omarchy-theme-set</code>.
                In a session it takes on the other computer&apos;s theme, so you always know where you are.
              </p>
              <p className="mt-4 text-pretty text-muted-foreground">
                Pick one here and this page changes too.
              </p>
            </div>
            <div className="lg:col-span-3">
              <ThemeWall />
            </div>
          </div>
        </section>

        <section className="mx-auto max-w-6xl px-4 py-24 sm:px-6">
          <div className="grid items-center gap-12 lg:grid-cols-5">
            <div className="lg:col-span-2">
              <p className="font-mono text-xs tracking-widest text-primary uppercase">In your pocket</p>
              <h2 className="mt-3 font-heading text-3xl font-bold tracking-tight text-balance sm:text-4xl">
                Super key, on your phone.
              </h2>
              <p className="mt-4 text-pretty text-muted-foreground">
                Android and iOS get the same session: the live desktop, the Windows panel, the palette and a
                keyboard with Super, Ctrl, Alt, Esc and the arrows. Swipe three fingers to change workspace.
              </p>
            </div>
            <div className="grid grid-cols-3 gap-3 sm:gap-5 lg:col-span-3">
              {[
                ["phone-deck", "The live desktop on a phone"],
                ["phone-deck-windows", "The Windows panel on a phone"],
                ["phone-deck-keyboard", "The remote keyboard with Super and Ctrl keys"],
              ].map(([shot, alt]) => (
                <div key={shot} className="overflow-hidden rounded-[1.75rem] border-2 border-border bg-black p-1.5">
                  <Image
                    src={`/shots/${shot}.webp`}
                    alt={alt}
                    width={780}
                    height={1688}
                    sizes="(min-width: 1024px) 220px, 33vw"
                    className="h-auto w-full rounded-[1.4rem]"
                  />
                </div>
              ))}
            </div>
          </div>
        </section>

        <section id="features" className="scroll-mt-16 border-t border-border">
          <div className="mx-auto max-w-6xl px-4 py-24 sm:px-6">
            <p className="font-mono text-xs tracking-widest text-primary uppercase">Everything else</p>
            <h2 className="mt-3 max-w-2xl font-heading text-3xl font-bold tracking-tight text-balance sm:text-4xl">
              The rest of remote access, done properly.
            </h2>
            <dl className="mt-12 grid gap-px border border-border bg-border sm:grid-cols-2 lg:grid-cols-4">
              {features.map(([title, body]) => (
                <div key={title} className="bg-background p-6">
                  <dt className="font-mono text-sm font-semibold">
                    <span className="text-primary">✓</span> {title}
                  </dt>
                  <dd className="mt-2 text-sm text-pretty text-muted-foreground">{body}</dd>
                </div>
              ))}
            </dl>

            <h3 className="mt-20 font-heading text-xl font-bold tracking-tight">One app, everywhere you are</h3>
            <div className="mt-6 overflow-x-auto border border-border">
              <table className="w-full min-w-xl text-left text-sm">
                <thead className="bg-card font-mono text-xs text-muted-foreground">
                  <tr>
                    <th scope="col" className="px-4 py-3 font-medium">Platform</th>
                    <th scope="col" className="px-4 py-3 font-medium">Role</th>
                    <th scope="col" className="px-4 py-3 font-medium">Media path</th>
                  </tr>
                </thead>
                <tbody>
                  {platforms.map(([name, role, path]) => (
                    <tr key={name} className="border-t border-border">
                      <th scope="row" className="px-4 py-3 font-mono font-semibold">{name}</th>
                      <td className="px-4 py-3 text-muted-foreground">{role}</td>
                      <td className="px-4 py-3 text-muted-foreground">{path}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </section>

        <section id="host" className="scroll-mt-16 border-t border-border bg-card/40">
          <div className="mx-auto grid max-w-6xl gap-12 px-4 py-24 sm:px-6 lg:grid-cols-5">
            <div className="lg:col-span-2">
              <p className="font-mono text-xs tracking-widest text-primary uppercase">Set up</p>
              <h2 className="mt-3 font-heading text-3xl font-bold tracking-tight text-balance sm:text-4xl">
                Share your Omarchy machine.
              </h2>
              <p className="mt-4 text-pretty text-muted-foreground">
                Lumina is an engineering beta, so the host builds from source for now. After that it is check,
                share, pair: <code className="font-mono text-foreground">doctor</code> tells you what is missing before
                anything listens on the network, and <code className="font-mono text-foreground">share pair</code> prints
                the link to paste into Lumina.
              </p>
              <Button variant="link" className="mt-2 px-0" nativeButton={false} render={<a href={site.omarchyHostGuide} />}>
                Read the Omarchy host guide
                <ArrowRightIcon />
              </Button>
            </div>
            <div className="flex flex-col gap-4 lg:col-span-3">
              <Command
                label="On the Omarchy machine, from the repository"
                lines={[
                  "# Build dependencies",
                  "sudo pacman -S --needed base-devel clang pkgconf nasm yasm wayland libxcb libxrandr dbus pipewire libvpx opus dav1d openssl mesa libglvnd alsa-lib",
                  "cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml",
                  "# Check prerequisites without starting anything",
                  "./rust/target/release/lumina-host-agent doctor",
                  "# Share, then print a link to paste into Lumina",
                  "./rust/target/release/lumina-host-agent share start",
                  "./rust/target/release/lumina-host-agent share pair",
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
      </main>

      <footer className="border-t border-border">
        <div className="mx-auto flex max-w-6xl flex-col gap-6 px-4 py-12 sm:flex-row sm:items-center sm:justify-between sm:px-6">
          <div className="flex flex-col gap-3">
            <PixelWordmark className="h-3.5 w-auto self-start" />
            <p className="max-w-md text-sm text-muted-foreground">
              Open source under MIT or Apache-2.0. Not affiliated with Omarchy or Hyprland; built for the people who
              love them.
            </p>
          </div>
          <div className="flex gap-6 font-mono text-xs text-muted-foreground">
            <a href={site.repo} className="hover:text-foreground">GitHub</a>
            {site.webAppUrl && <a href={site.webAppUrl} className="hover:text-foreground">Web app</a>}
            <a href={site.omarchyHostGuide} className="hover:text-foreground">Host guide</a>
          </div>
        </div>
      </footer>
    </>
  )
}
