// Run pnpm social with the production site running locally (pnpm start).
import { chromium } from "playwright-core"
import { fileURLToPath } from "node:url"

const browser = await chromium.launch(
  process.env.CHROME_PATH
    ? { executablePath: process.env.CHROME_PATH }
    : { channel: "chrome" }
)
try {
  const page = await browser.newPage({ viewport: { width: 1200, height: 630 } })
  await page.goto(process.env.LUMINA_SITE_PREVIEW ?? "http://localhost:3000")
  await page.addStyleTag({
    content: `
    .home header { height: 145px; }
    .home header > a { transform: scale(1.65); transform-origin: left; }
    .home nav, .preview figcaption, .home .actions, .home .pitch p:not(.eyebrow), .home section, .home footer, nextjs-portal { display: none !important; }
    .home .stage { height: 630px; }
    .home main { padding: 0; height: 365px; grid-template-columns: 49% 51%; }
    .home .eyebrow { font-size: 16px; }
    .home h1 { font-size: 77px; }
    .home .signal { opacity: .75; }
  `,
  })
  await page.locator(".devices img").first().waitFor()
  await page.evaluate(async () => {
    await document.fonts.ready
    await Promise.all([...document.images].map((image) => image.decode()))
  })
  await page.screenshot({
    path: fileURLToPath(
      new URL("../public/lumina-social.png", import.meta.url)
    ),
  })
} finally {
  await browser.close()
}
