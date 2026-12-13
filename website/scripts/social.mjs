import { chromium } from "playwright-core"
import { fileURLToPath } from "node:url"

const browser = await chromium.launch(
  process.env.CHROME_PATH
    ? { executablePath: process.env.CHROME_PATH }
    : { channel: "chrome" }
)
try {
  const page = await browser.newPage({ viewport: { width: 1200, height: 630 } })
  await page.goto(
    new URL("../../assets/lumina-social.html", import.meta.url).href
  )
  await page.evaluate(async () => {
    const faces = await document.fonts.load("650 182px Geist")
    if (!faces.length) throw new Error("Missing Geist font")
    await document.querySelector("img").decode()
    await document.fonts.ready
  })
  await page.screenshot({
    path: fileURLToPath(
      new URL("../public/lumina-social.png", import.meta.url)
    ),
  })
} finally {
  await browser.close()
}
