# LuminaFlex Competitive Roadmap

> Goal: beat Chrome Remote Desktop and RustDesk on LAN latency, WAN connectivity, and polish.



**Transport architecture (extensibility):** [`transport-architecture.md`](transport-architecture.md) · [`transport-preference.md`](transport-preference.md)
**Chrome Remote Desktop parity (UX & product):** see [`crd-parity.md`](crd-parity.md).
## Status (2026-06-21)

| Phase | Focus | Status |
|-------|-------|--------|
| P0 | Build green, BBR QUIC, ICE/TURN plumbing, web codec fallback | **In progress** (see [`crd-parity.md`](crd-parity.md) — many rows still **partial** / **todo**) |
| P1 | macOS SCK capture + AV1 encode (VT HW → rav1e; VP9 web decode only) | **Done** (VT AV1 bridge) |
| P2 | GPU decode/present (Metal/D3D11), zero-copy NV12 pipeline | **Done** (Metal Skia present, Android Surface UI, SCK→VT zero-copy) |
| P3 | Production relay (Rust, WSS, clustering), desktop onboarding | **Partial** — Rust relay only (Python archived); hosted default + one-click onboarding still open ([`crd-parity.md`](crd-parity.md) P2/P6) |
| P4 | WebRTC parity on relay, SessionViewModel split, integration tests | **Partial** — VM split + relay tests; WebRTC/file/audio/display on relay not full parity ([`crd-parity.md`](crd-parity.md) P3/P4) |

## Execution order

```
P0 (this session) → P1 macOS HW → P2 GPU present → P3 relay → P4 polish
```

## Beads tracking

- `remote-1hi` — Epic: Beat Chrome RD / RustDesk
- `remote-giu` — Fix host-agent compile break
- `remote-3c1` — Wire QUIC BBR
- `remote-6r7` — TURN/STUN ICE plumbing
- `remote-0vl` — Web codec fallback
- `remote-ala` — macOS HW encode path

## Competitive gaps (prioritized)

1. **Desktop HW capture/encode** — scrap+rav1e vs OS GPU paths
2. **GPU texture presentation** — CPU RGBA upload today
3. **TURN + NAT traversal** — STUN-only WebRTC fails on symmetric NAT
4. **Zero-copy NV12 pipeline** — per-pixel YUV conversion bottleneck
5. **Codec negotiation** — AV1-only web; need H264/VP9 fallback
6. **Production relay** — **Rust** `lumina-relay` (self-host via compose); hosted default URL still open
7. **QUIC tuning** — BBR now wired; FEC still config-only
8. **WebRTC feature parity** — **partial** on relay path (file/audio/displays incomplete vs LAN)
9. **One-click host onboarding** — engineer-oriented setup today
10. **Session polish** — collaboration toggle, metrics honesty