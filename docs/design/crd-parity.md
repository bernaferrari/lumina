# Chrome Remote Desktop parity

> **North star:** A non-developer can share a computer and connect from another device in minutes — no terminal, no repo scripts, no YAML.

Epic bead: `remote-88f` (Get everything working) · Track CRD UX under this checklist.

## How to use this doc

| Column | Meaning |
|--------|---------|
| **CRD** | What users expect from Chrome Remote Desktop |
| **Status** | `done` · `partial` · `todo` |
| **Phase** | P0 doc/UX · P1 identity · P2 host · P3 viewer · P4 WAN · P5 trust · P6 distribution |

---

## P0 — UX & copy (no backend required)

| # | CRD expectation | Lumina | Status | Notes |
|---|-----------------|------------|--------|-------|
| 0.1 | No CLI in user UI | Web hints referenced `demo-*.sh` | **done** | `app/web/index.html`, `install.html`, extension README |
| 0.2 | “Connect to your computer” | Home + web aligned | **done** | `HomeHeader` (`shared/ui/.../components/home/HomeHeader.kt`), web H1 |
| 0.3 | Pick up last session | Reconnect on open | **done** | `AppSettings.autoConnectEnabled` with `ViewerSettings.lastConnectedHostId`; the separate continue card went away with the Omarchy home |
| 0.5 | Empty state recipe | Home empty state | **done** | Centred empty state with its own Add in `OmarchyHome` (`components/home/OmarchyHome.kt`, `AddComputerSheet.kt`) |
| 0.6 | Code + password connect | Relay card | **done** | Promoted when `relayUrl` set; footer on home |
| 0.7 | Single parity checklist | This file | **done** | |

---

## P1 — Identity & “My computers”

| # | CRD expectation | Status | Work |
|---|-----------------|--------|------|
| 1.1 | Sign in once | **partial** | SSO/OIDC on relay (`/v1/auth/sso/*`) + web `sso.js`; magic-link still stub; account-centric device list incomplete |
| 1.2 | Device list tied to account | **partial** | Relay device list + pinned hosts in SQL; home saved/nearby |
| 1.3 | Unattended PIN | **partial** | `SecuritySettings.pinHash`; wizard UX |
| 1.4 | One-time support code | **partial** | Relay support-code API + `LuminaSupportCodeConnectCard` |
| 1.5 | Rename / remove device | **partial** | `HomeViewModel.removeSavedHost()` |

---

## P2 — Host onboarding

| # | CRD expectation | Status | Work |
|---|-----------------|--------|------|
| 2.1 | Install → permissions → online | **partial** | `HostOnboardingSheet`; desktop tray |
| 2.2 | Background sharing service | **partial** | Host agent CLI; login item |
| 2.3 | Auto cert + relay register | **partial** | In-app registration + `GET /v1/bootstrap` on discover |
| 2.4 | Android “Share this device” | **done** | |
| 2.5 | Visible “sharing on” indicator | **partial** | Android notification; desktop tray |

---

## P3 — Viewer session

| # | CRD expectation | Status | Work |
|---|-----------------|--------|------|
| 3.1 | Mouse / keyboard / touch | **done** | |
| 3.2 | Clipboard text | **done** | Images exceed CRD |
| 3.3 | Audio | **done** | Verify relay WebRTC E2E |
| 3.4 | Send files (discoverable) | **partial** | Drag-drop exists; toolbar prominence |
| 3.5 | Ctrl+Alt+Del / special keys | **partial** | Touch Bar sheet; unify menu |
| 3.6 | Fit / quality auto | **done** | `StreamQualityPreset.AUTO` |
| 3.7 | Web viewer without dev steps | **partial** | Extension store TBD |

---

## P4 — WAN reliability

| # | CRD expectation | Status | Work |
|---|-----------------|--------|------|
| 4.1 | Works on cellular → home NAT | **partial** | `GET /v1/bootstrap` + `syncRelayBootstrap` |
| 4.2 | Auto reconnect | **done** | Exponential backoff 5 tries (2s→30s) via `SessionLifecyclePolicy`; web already multi-delay |
| 4.3 | Codec fallback (web) | **partial** | `decoder.js` AV1→VP9→VP8; test matrix |
| 4.4 | FEC or remove flag | **partial** | Default off; wire not implemented |

---

## P5 — Trust & safety

| # | CRD expectation | Status | Work |
|---|-----------------|--------|------|
| 5.1 | Simple E2EE explanation | **done** | Settings → Privacy |
| 5.2 | Consent while viewed | **partial** | |
| 5.3 | Lock on disconnect | **partial** | `onDisconnectAction` |

---

## P6 — Distribution

| # | CRD expectation | Status |
|---|-----------------|--------|
| 6.1 | Play / App Store / signed desktop | **todo** |
| 6.2 | Chrome Web Store extension | **todo** |
| 6.3 | Hosted relay URL in app default | **partial** | `LUMINA_DEFAULT_RELAY_URL`, bundled `default.yaml`, Settings export YAML |

---

## Manual acceptance (smoke)

Run before claiming “P0 green”. Record results in [`docs/CRD_SMOKE.md`](../CRD_SMOKE.md) — do not claim green without evidence.

1. **Web:** Open viewer → connect with 9-digit ID (no script hints visible).
2. **Desktop app:** Home → Find my devices → open a card (or quick start).
3. **Relay:** Host shows ID/password; viewer connects from “Connect with a code”.
4. **Continue:** Last device card reconnects.
5. **Transport preference:** Change session transport (or per-computer override) → connect via relay and confirm expected transport (`docs/design/transport-preference.md`).

---

## Related plans

- `docs/design/README.md` — design notes index
- `docs/design/screens-parity.md` — Screens.app feature matrix (advanced)
