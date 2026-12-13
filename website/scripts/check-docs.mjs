import { spawn } from "node:child_process"
import { readdir, readFile } from "node:fs/promises"
import { setTimeout as delay } from "node:timers/promises"

const files = (
  await readdir(new URL("../content/docs/", import.meta.url))
).filter((name) => name.endsWith(".mdx"))
const routes = new Map(
  files.map((file) => [
    file === "index.mdx" ? "/docs" : `/docs/${file.slice(0, -4)}`,
    file,
  ])
)
const origin = process.env.LUMINA_DOCS_TEST_URL ?? "http://127.0.0.1:3179"
let server
let serverOutput = ""

function expect(value, message) {
  if (!value) throw new Error(message)
}

async function get(path) {
  const response = await fetch(`${origin}${path}`)
  return { response, text: await response.text() }
}

try {
  if (!process.env.LUMINA_DOCS_TEST_URL) {
    server = spawn(
      process.execPath,
      [
        "node_modules/next/dist/bin/next",
        "start",
        "--hostname",
        "127.0.0.1",
        "--port",
        "3179",
      ],
      { stdio: ["ignore", "pipe", "pipe"] }
    )
    for (const pipe of [server.stdout, server.stderr])
      pipe.on("data", (data) => {
        serverOutput += data
      })
    let ready = false
    for (let attempt = 0; attempt < 40; attempt++) {
      try {
        ready = (await fetch(`${origin}/docs`)).ok
      } catch {
        /* server is still starting */
      }
      if (ready) break
      if (server.exitCode !== null)
        throw new Error(`Preview exited: ${serverOutput}`)
      await delay(250)
    }
    expect(ready, `Preview did not become ready: ${serverOutput}`)
  }

  const html = new Map()
  for (const [route, file] of routes) {
    const rendered = await get(route)
    expect(rendered.response.ok, `${route}: HTTP ${rendered.response.status}`)
    expect(
      rendered.text.includes("<h1") &&
        !rendered.text.includes("data-next-error"),
      `${route}: missing document`
    )
    html.set(route, rendered.text)
    const mdPath = `${route === "/docs" ? "/docs/index" : route}.md`
    const markdown = await get(mdPath)
    expect(
      markdown.response.ok &&
        markdown.response.headers
          .get("content-type")
          ?.includes("text/markdown"),
      `${mdPath}: invalid Markdown response`
    )
    expect(
      markdown.text.startsWith("# ") &&
        markdown.text.length > 300 &&
        !markdown.text.includes("[object Promise]"),
      `${mdPath}: invalid exported content`
    )
    expect(rendered.text.includes(mdPath), `${route}: missing page actions`)
    const raw = await readFile(
      new URL(`../content/docs/${file}`, import.meta.url),
      "utf8"
    )
    for (const [, href] of raw.matchAll(/\]\((\/docs[^)]*)\)/g)) {
      const [target, hash] = href.split("#")
      expect(routes.has(target), `${file}: unknown documentation link ${href}`)
      if (hash) {
        const targetHtml = html.get(target) ?? (await get(target)).text
        expect(
          targetHtml.includes(`id="${hash}"`),
          `${file}: missing anchor ${href}`
        )
      }
    }
    for (const [, image] of raw.matchAll(/!\[[^\]]*\]\(([^)]+)\)/g)) {
      expect(
        (await fetch(`${origin}${image}`)).ok,
        `${file}: missing image ${image}`
      )
    }
  }

  const homepage = await get("/")
  expect(homepage.response.ok, "Missing homepage")
  for (const tag of ["og:image", "twitter:image"]) {
    const meta = homepage.text.match(new RegExp(`<meta [^>]*"${tag}"[^>]*>`))
    expect(meta?.[0].includes("/lumina-social.png"), `Missing ${tag} preview`)
  }
  const preview = await fetch(`${origin}/lumina-social.png`)
  expect(preview.ok && preview.headers.get("content-type")?.includes("image/png"), "Missing social PNG")
  const png = new DataView(await preview.arrayBuffer())
  expect(png.getUint32(16) === 1200 && png.getUint32(20) === 630, "Expected a 1200 × 630 preview")
  for (const [name, page] of [
    ["homepage", homepage.text],
    ["platform guide", html.get("/docs/platforms")],
  ]) {
    const rows = [...page.matchAll(/<tr\b[^>]*>([\s\S]*?)<\/tr>/g)]
    const browser = rows
      .map(([, row]) => [...row.matchAll(/<t[hd]\b[^>]*>([\s\S]*?)<\/t[hd]>/g)]
        .map(([, cell]) => cell.replace(/<[^>]*>/g, "").trim()))
      .find(([label]) => label === "Browser")
    expect(browser?.[1] === "View only" && ["✓", "Yes"].includes(browser[2]),
      `${name} must show view-only browser sharing and viewer support`)
  }

  for (const query of [
    "keyboard",
    "pairing",
    "input permission",
    "file transfer",
  ]) {
    const result = await get(`/api/search?query=${encodeURIComponent(query)}`)
    expect(result.response.ok, `Search failed for ${query}`)
    const items = JSON.parse(result.text)
    expect(
      Array.isArray(items) && items.length > 0,
      `Search returned no results for ${query}`
    )
    expect(
      items.every((item) => routes.has(item.url.split("#")[0])),
      `Search returned an unknown document for ${query}`
    )
  }
  for (const path of [
    "/docs/not-a-page",
    "/docs/not-a-page.md",
    "/docs/../not-a-page.md",
  ]) {
    expect(
      (await fetch(`${origin}${path}`)).status === 404,
      `${path}: expected 404`
    )
  }
  const sitemap = await get("/sitemap.xml")
  for (const route of routes.keys())
    expect(
      sitemap.text.includes(`${route}</loc>`),
      `Sitemap is missing ${route}`
    )
  const home = await get("/")
  expect(
    home.text.includes('href="/docs"'),
    "Landing page has no documentation link"
  )
  console.log(
    `${files.length} docs pages, Markdown exports, internal links, images, search, 404s and sitemap passed.`
  )
} finally {
  server?.kill("SIGTERM")
}
