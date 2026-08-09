import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";

const root = new URL("../", import.meta.url);
const [html, css, serviceWorker] = await Promise.all([
  readFile(new URL("index.html", root), "utf8"),
  readFile(new URL("styles/main.css", root), "utf8"),
  readFile(new URL("sw.js", root), "utf8"),
]);

assert.match(html, /name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover"/);
assert.match(html, /<nav class="connect-links"[^>]*aria-label="Other connection options"/);
assert.match(html, /id="theme-toggle"[^>]*aria-label="Toggle dark and light theme"/);

assert.match(css, /\[hidden\]\s*\{\s*display:\s*none\s*!important/);
assert.match(css, /\.connect-card\s*\{[^}]*width:\s*100%;[^}]*max-width:\s*520px;[^}]*min-width:\s*0;/s);
assert.match(css, /@media \(max-width:\s*720px\)[\s\S]*?\.stage\s*\{[^}]*padding:\s*16px;/);
assert.match(css, /\.theme-toggle\s*\{[^}]*width:\s*48px;[^}]*height:\s*48px;/s);
assert.match(css, /\.tool-btn\s*\{[^}]*min-height:\s*48px;/s);
assert.match(css, /prefers-reduced-motion:\s*reduce/);

assert.match(serviceWorker, /const CACHE = "lumina-web-v3"/);
assert.match(serviceWorker, /pathname\.startsWith\("\/styles\/"\)/);

console.log("ui-contract.test.mjs ok");
