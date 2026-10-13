// First render MarketingShotsTest.landingPhonePreviews with LUMINA_MARKETING_SHOTS
// set to an output directory and LUMINA_LANDING_SCREEN pointing to
// website/public/screenshots/remote-desktop.webp. Then pass that directory here.
import { createRequire } from "node:module"
import { access, realpath } from "node:fs/promises"
import path from "node:path"
import { fileURLToPath } from "node:url"

const website = fileURLToPath(new URL("../", import.meta.url))
const require = createRequire(await realpath(path.join(website, "node_modules/next/package.json")))
const sharp = require("sharp")
const directory = process.argv[2]
if (!directory) throw new Error("Usage: node scripts/sync-landing-previews.mjs <Compose capture directory>")
const names = ["phone-session", "phone-windows", "phone-keyboard"]
for (const name of names) await access(path.join(directory, `${name}.png`))
for (const name of names) {
  const source = path.join(directory, `${name}.png`)
  const { width, height } = await sharp(source).metadata()
  if (width !== 780 || height !== 1688) throw new Error(`${name}: unexpected capture dimensions`)
}
for (const name of names) {
  await sharp(path.join(directory, `${name}.png`))
    .webp({ quality: 92 })
    .toFile(path.join(website, "public/screenshots", `${name}.webp`))
}
console.log("Updated three Compose phone previews; actual desktop screenshots were preserved.")
