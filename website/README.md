# lumina website

The marketing site for Lumina: Next.js 16, React 19, Tailwind 4, shadcn (base-ui,
preset `b0`), TypeScript 7. Fully static; every page is prerendered.

```sh
pnpm install
pnpm dev            # http://localhost:3000
pnpm build          # static production build (type-checks with TS 7's tsc)
pnpm lint && pnpm typecheck
```

## Configuration

| Variable | Purpose |
|---|---|
| `NEXT_PUBLIC_SITE_URL` | Canonical origin for metadata, sitemap and Open Graph. |
| `NEXT_PUBLIC_WEB_APP_URL` | The deployed browser viewer (`app/web`). Shows "Open in your browser" when set. |

## Themes and screenshots

The page ships all 22 Omarchy themes (`lib/themes.ts`, mirrored from the app's
`OmarchyWebsiteThemes.kt`). Press `t` / `Shift+t`, pick a card, or link to
`/?theme=gruvbox`. App screenshots are real Compose renders captured in every
theme, so they follow the visitor's choice.

After a UI change, re-record and sync them:

```sh
../docs/videos/lumina-launch/scripts/capture.sh
python3 scripts/sync-shots.py
```

## TypeScript 7

`@typescript/native` is TypeScript 7 and provides `tsc`. `typescript` is aliased
to `@typescript/typescript6` only so typescript-eslint, which has no TS 7
support yet, can load the TS 6 API, per Microsoft's side-by-side guidance.
