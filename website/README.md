# Lumina website and documentation

The landing page and user documentation share Lumina's Omarchy palettes. Fumadocs
provides the responsive docs layout, search, headings, code copying, and navigation.

```bash
pnpm install --frozen-lockfile
pnpm dev
```

Open `/` for the landing page or `/docs` for documentation. Pages live in
`content/docs/*.mdx`; `meta.json` sets navigation order. Use absolute `/docs/...`
links. The generated `.source` index is ignored and rebuilt on install/build.

```bash
pnpm lint
pnpm typecheck
pnpm build
pnpm test:docs
```

`test:docs` starts a temporary production preview and checks rendered pages,
Markdown exports, internal links and anchors, screenshots, search, 404s, and the
sitemap. Set `LUMINA_DOCS_TEST_URL` to check an existing preview instead.

Every document is available as `/docs/PAGE.md`; the overview uses
`/docs/index.md`. The copy action uses the same statically generated Markdown.

Set `NEXT_PUBLIC_SITE_URL` to the deployed canonical origin. The optional
`NEXT_PUBLIC_WEB_APP_URL` points to a separately deployed browser viewer and
controls whether the landing page shows its browser CTA.

Before public downloads are published, keep the installation/availability copy
accurate. The stable host installer requires a published signed package, and
macOS publishing requires Developer ID signing and notarization. Publishing the
website does not publish the app or change repository visibility.

## Themes and screenshots

All 22 Omarchy palettes mirror the app's `OmarchyWebsiteThemes.kt`. Press `t` or
`Shift+t`, use the theme controls, or share a link such as `/?theme=gruvbox`.
The docs use the same palette, including matching syntax highlighting in light
and dark themes. Screenshots are real Compose captures.

After an app UI change, refresh the landing assets:

```bash
../docs/videos/lumina-launch/scripts/capture.sh
python3 scripts/sync-shots.py
```

## Social preview

Run `pnpm build` and `pnpm start`, then run `pnpm social` in another terminal.
It renders the homepage artwork at 1200 × 630 in Chrome and writes
`public/lumina-social.png`. Set `CHROME_PATH` for a custom Chromium executable
or `LUMINA_SITE_PREVIEW` for another local server URL.

## TypeScript tooling

`@typescript/native` provides TypeScript 7's `tsc`. The `typescript` package is
aliased to `@typescript/typescript6` so typescript-eslint can use its supported
API. This keeps type checking and linting working together.
