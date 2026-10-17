import assert from "node:assert/strict";
import { access, readdir, readFile } from "node:fs/promises";
import test from "node:test";

// The relay sends this policy plus `; frame-ancestors 'none'` as a response
// header. `frame-ancestors` is ignored in <meta>, and header + meta policies are
// both enforced, so each page carries the header policy minus that directive.
// The meta keeps a CSP in force under header-less static servers
// (scripts/demo-web.sh). The relay tests assert the same string.
const PAGE_CSP = "default-src 'self'; script-src 'self'; style-src 'self'; font-src 'self'; "
  + "img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self' https: wss: ws:; "
  + "worker-src 'self'; manifest-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'";

const root = new URL("../", import.meta.url);
const pageNames = (await readdir(root)).filter(name => name.endsWith(".html")).sort();
const pages = await Promise.all(pageNames.map(async name => ({
  name, html: await readFile(new URL(name, root), "utf8"),
})));
const sourceNames = (await readdir(new URL("src/", root))).filter(name => name.endsWith(".js"));
const sources = await Promise.all(sourceNames.map(async name => ({
  name: `src/${name}`, text: await readFile(new URL(`src/${name}`, root), "utf8"),
})));
const serviceWorker = await readFile(new URL("sw.js", root), "utf8");

/** @param {string} tag */
function attr(tag, name) {
  return tag.match(new RegExp(`\\s${name}="([^"]*)"`, "i"))?.[1] ?? null;
}

test("the viewer pages are all covered", () => {
  assert.deepEqual(pageNames, ["index.html", "install.html", "vnc.html"]);
});

for (const { name, html } of pages) {
  test(`${name} carries exactly the relay policy minus frame-ancestors`, () => {
    const metas = html.match(/<meta\s[^>]*http-equiv="Content-Security-Policy"[^>]*>/gi) ?? [];
    assert.equal(metas.length, 1);
    assert.equal(attr(metas[0], "content"), PAGE_CSP);
    assert.ok(!/frame-ancestors/.test(metas[0]), "frame-ancestors is ignored in meta");
    // A meta CSP only governs content parsed after it; keep it first in <head>.
    const head = html.slice(html.indexOf("<head>"), html.indexOf(metas[0]));
    assert.doesNotMatch(head, /<(?:link|script|style)\b/i);
  });

  test(`${name} needs no third-party origins`, () => {
    assert.doesNotMatch(html, /fonts\.googleapis\.com|fonts\.gstatic\.com/);
    for (const tag of html.match(/<link\b[^>]*>/gi) ?? []) {
      assert.doesNotMatch(attr(tag, "href") ?? "", /^(?:https?:)?\/\//i, tag);
    }
    for (const tag of html.match(/<script\b[^>]*>/gi) ?? []) {
      assert.doesNotMatch(attr(tag, "src") ?? "", /^(?:https?:)?\/\//i, tag);
    }
  });

  test(`${name} has no inline styles or scripts`, () => {
    assert.doesNotMatch(html, /<style\b/i);
    assert.doesNotMatch(html, /\sstyle\s*=/i);
    assert.doesNotMatch(html, /\son[a-z]+\s*=/i, "inline event handlers need 'unsafe-inline'");
    assert.doesNotMatch(html, /javascript:/i);
    for (const [, attrs, body] of html.matchAll(/<script\b([^>]*)>([\s\S]*?)<\/script>/gi)) {
      assert.ok(attr(attrs, "src"), "every script is an external 'self' file");
      assert.equal(body.trim(), "");
    }
  });
}

test("application scripts generate no CSP-blocked markup or code", () => {
  for (const { name, text } of sources) {
    assert.doesNotMatch(text, /fonts\.googleapis\.com|fonts\.gstatic\.com|esm\.sh/, name);
    assert.doesNotMatch(text, /\bimport\(\s*["'`]https?:/, name);
    assert.doesNotMatch(text, /\beval\(|new Function\(/, name);
    // Inline style attributes/elements in generated HTML or SVG are blocked by
    // `style-src 'self'`; element.style (CSSOM) is allowed and not matched.
    assert.doesNotMatch(text, /\sstyle=\\?["']|<style\b|setAttribute\(\s*["']style["']/, name);
  }
  assert.doesNotMatch(serviceWorker, /fonts\.googleapis\.com|fonts\.gstatic\.com/);
});

test("self-hosted DM Sans faces exist and are publicly cacheable", async () => {
  const css = await readFile(new URL("fonts/dm-sans.css", root), "utf8");
  const faces = css.match(/@font-face\s*\{[^}]*\}/g) ?? [];
  assert.equal(faces.length, 4);
  const files = [];
  for (const face of faces) {
    assert.match(face, /font-family:\s*"DM Sans"/);
    assert.match(face, /font-weight:\s*100 1000/, "variable faces cover 400/500/600/700");
    assert.match(face, /font-display:\s*swap/);
    assert.match(face, /unicode-range:/);
    const src = face.match(/url\("([^")]+)"\)/)?.[1];
    assert.ok(src && !src.includes("?") && !/^(?:[a-z]+:|\/)/i.test(src), `relative url: ${src}`);
    await access(new URL(`fonts/${src}`, root));
    files.push(src);
    assert.ok(serviceWorker.includes(`'/fonts/${src}'`), `${src} in the service worker allow-list`);
  }
  assert.ok(faces.some(face => /font-style:\s*italic/.test(face)), "italic 400 is available");
  await access(new URL("fonts/dm-sans-OFL.txt", root));
  assert.equal(new Set(files).size, 4);
});

test("every local stylesheet a page links is in the service worker allow-list", () => {
  for (const { name, html } of pages) {
    for (const tag of html.match(/<link\b[^>]*rel="stylesheet"[^>]*>/gi) ?? []) {
      const path = `/${attr(tag, "href").replace(/\?.*$/, "")}`;
      assert.ok(serviceWorker.includes(`'${path}'`), `${name}: ${path}`);
    }
  }
});
