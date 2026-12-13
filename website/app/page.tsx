import Link from "next/link"
import {
  ArrowRight,
  ArrowUpRight,
  AppWindow,
  Check,
  ChevronDown,
  Eye,
  Fingerprint,
  Globe,
  Laptop,
  Minus,
  Monitor,
  Smartphone,
  TabletSmartphone,
  Keyboard,
  LayoutGrid,
  Paperclip,
} from "lucide-react"
import { Brand } from "@/components/site/brand"
import { Command } from "@/components/site/command"
import { ThemeSwitcher } from "@/components/site/theme-switcher"
import { Preview } from "@/components/site/preview"
import { DesktopControls, ThemeGallery } from "@/components/site/showcase"
import { site } from "@/lib/site"
import "./home.css"

const features = [
  [
    LayoutGrid,
    "Pick a window",
    "Jump straight to your editor or switch workspaces on Omarchy. The window list keeps working with video paused.",
    "controls",
  ],
  [
    Keyboard,
    "Type and touch",
    "Tap a field, type on your phone, then drag to select. Arrows and desktop modifiers sit above the keyboard.",
    "keyboard",
  ],
  [
    Paperclip,
    "Bring a file along",
    "Copy a link between devices or send a file directly. Choose what to share for each session.",
    "files",
  ],
] as const

const platforms = [
  [Monitor, "Omarchy / Hyprland", "Yes"],
  [Laptop, "macOS", "Yes"],
  [AppWindow, "Windows", "Yes"],
  [Smartphone, "Android", "Yes"],
  [TabletSmartphone, "iPhone / iPad", "No"],
  [Globe, "Browser", "View only"],
] as const

function Support({ value }: { value: (typeof platforms)[number][2] }) {
  if (value === "View only") {
    return (
      <span className="view-only">
        <Eye size={16} aria-hidden />
        {value}
      </span>
    )
  }
  const Icon = value === "Yes" ? Check : Minus
  return (
    <span className={value === "Yes" ? "supported" : "unavailable"}>
      <Icon size={16} strokeWidth={2.5} aria-hidden />
      <span className="sr-only">{value}</span>
    </span>
  )
}

const questions = [
  [
    "Do I need a Lumina account?",
    "No. For a direct connection, turn on sharing, choose Add computer on your other device, and scan the QR code. Compare the security codes before approving access.",
  ],
  [
    "Can I connect away from home?",
    "Yes. Connect both devices to your Tailscale network and use the computer’s Tailscale address. Leave the computer awake with sharing turned on.",
  ],
  [
    "Can someone watch without taking control?",
    "Yes. Choose View only when you accept a request. The other person can see your screen while you keep control of the keyboard and mouse.",
  ],
  [
    "What if the connection gets slow?",
    "Lower the video quality in Settings. On Omarchy you can even pause video and still switch workspaces, focus a window, or launch an app.",
  ],
] as const

function Signal() {
  return (
    <svg
      className="signal"
      aria-hidden
      viewBox="0 0 1440 800"
      preserveAspectRatio="none"
      fill="none"
      stroke="currentColor"
      strokeWidth=".85"
    >
      {Array.from({ length: 54 }, (_, i) => (
        <path
          key={i}
          d={`M-10 ${520 + i * 5} C 420 ${950 - i * 3}, 640 ${490 + i * 11}, 890 ${240 + i * 6} S 1290 ${-90 + i * 8}, 1470 ${180 + i * 7}`}
        />
      ))}
    </svg>
  )
}

export default function Home() {
  const structuredData = {
    "@context": "https://schema.org",
    "@type": "SoftwareApplication",
    name: site.name,
    description: site.description,
    applicationCategory: "UtilitiesApplication",
    operatingSystem:
      "Linux (Omarchy, Hyprland), macOS, Windows, Android, iOS, Web",
    offers: { "@type": "Offer", price: "0", priceCurrency: "USD" },
    url: site.url,
    codeRepository: site.repo,
    license: "https://opensource.org/license/mit",
  }
  return (
    <div className="home">
      <script
        type="application/ld+json"
        dangerouslySetInnerHTML={{
          __html: JSON.stringify(structuredData).replace(/</g, "\\u003c"),
        }}
      />
      <div className="stage">
        <Signal />
        <header>
          <Link href="/">
            <Brand />
          </Link>
          <nav aria-label="Main">
            <a href="#platforms">Platforms</a>
            <Link href="/docs">Docs</Link>
            <a href={site.repo}>
              GitHub <ArrowUpRight size={15} />
            </a>
            <ThemeSwitcher />
          </nav>
        </header>
        <main>
          <div className="pitch">
            <p className="eyebrow">
              <span /> Open source remote desktop
            </p>
            <h1>
              Your desktop,
              <br />
              <em>within reach.</em>
            </h1>
            <p>
              Pick up where you left off from your phone, laptop, or browser.
              Built for Omarchy, with your Hyprland windows and workspaces a tap
              away.
            </p>
            <div className="actions">
              <a href="#install" className="start">
                Get started <ArrowRight size={18} />
              </a>
              <Link href="/docs">Read the docs</Link>
            </div>
          </div>
          <Preview />
        </main>
      </div>
      <section aria-label="Remote controls" className="features">
        {features.map(([Icon, title, text, slug]) => (
          <Link href={`/docs/${slug}`} key={slug}>
            <Icon size={23} />
            <h2>
              {title} <ArrowUpRight size={17} />
            </h2>
            <p>{text}</p>
          </Link>
        ))}
      </section>
      <DesktopControls />
      <ThemeGallery />
      <section id="platforms" className="split">
        <div>
          <p className="eyebrow">Platforms</p>
          <h2>Which device goes where?</h2>
          <p>
            Share the screen of the computer you want to reach. Connect from the
            device in your hand. Window and workspace controls require a running
            Hyprland session on Omarchy.
          </p>
          <p className="browser-note">
            A browser can share its screen for viewing only. From a browser, you
            can control a computer that grants access.
          </p>
          <Link href="/docs/platforms">
            Compare platform support <ArrowRight size={16} />
          </Link>
        </div>
        <table aria-label="Screen sharing and connection support">
          <thead>
            <tr>
              <th>Device</th>
              <th>Share screen</th>
              <th>Connect</th>
            </tr>
          </thead>
          <tbody>
            {platforms.map(([Icon, device, share]) => (
              <tr key={device}>
                <th scope="row">
                  <span className="device">
                    <Icon size={19} aria-hidden />
                    {device}
                  </span>
                </th>
                <td>
                  <Support value={share} />
                </td>
                <td>
                  <Support value="Yes" />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </section>
      <section id="install" className="split">
        <div>
          <p className="eyebrow">Get started</p>
          <h2>Pair your first device.</h2>
          <p>
            Lumina builds from source while public installers are in progress.
            Start on the same Wi-Fi, then use a private network like Tailscale
            when you’re away.
          </p>
          <Link href="/docs/getting-started">
            Follow the setup guide <ArrowRight size={16} />
          </Link>
          {site.webAppUrl && (
            <a href={site.webAppUrl}>
              Open in browser <ArrowUpRight size={16} />
            </a>
          )}
        </div>
        <div className="steps">
          <Link href={site.omarchyHostGuide}>
            1. Check Omarchy prerequisites <ArrowUpRight size={16} />
          </Link>
          <Command
            label="Omarchy · Terminal"
            lines={[
              `git clone ${site.repo}.git`,
              "cd lumina",
              site.installCommand,
            ]}
          />
          <Link href="/docs/install-client">
            2. Set up the connecting device <ArrowUpRight size={16} />
          </Link>
          <Link href="/docs/pairing">
            3. Approve the connection <ArrowUpRight size={16} />
          </Link>
        </div>
      </section>
      <section className="split questions" aria-labelledby="faq">
        <div>
          <p className="eyebrow">FAQ</p>
          <h2 id="faq">Before you connect.</h2>
          <Link href="/docs">
            Explore the docs <ArrowRight size={16} />
          </Link>
        </div>
        <div>
          {questions.map(([question, answer]) => (
            <details key={question}>
              <summary>
                {question}
                <ChevronDown size={18} aria-hidden />
              </summary>
              <p>{answer}</p>
            </details>
          ))}
        </div>
      </section>
      <footer>
        <Link href="/">
          <Brand />
        </Link>
        <Link href="/docs/security">
          <Fingerprint size={16} /> Security
        </Link>
        <Link href="/docs/networks">Networks</Link>
        <a href={site.repo}>
          GitHub <ArrowUpRight size={14} />
        </a>
      </footer>
    </div>
  )
}
