# Latency bakeoff

Automated loopback numbers from `./scripts/latency-bakeoff.sh`.

| Field | Value |
|-------|-------|
| **When (UTC)** | 2026-08-09T21:46:17Z |
| **Host** | Darwin 25.5.0 arm64 |
| **Path** | In-process QUIC loopback + X25519 E2EE handshake |
| **Samples** | 20 |

## LuminaFlex (this run)

| Metric | p50 (ms) | p95 (ms) |
|--------|----------|----------|
| Connect + E2EE handshake | 6.470 | 30.966 |
| QUIC transport RTT (`rtt_ms`) | 0.933 | 5.228 |

> Handshake includes QUIC setup + authenticated X25519 ECDHE (one-time session
> cost). Transport RTT is quinn's smoothed RTT after the handshake — the floor
> for input/video latency before encode/decode/display.

## Competitor

| Tool | Result |
|------|--------|
| external | not measured (set EXTERNAL_CMD to a command that prints latency ms) |

```bash
# Same LAN — inject a competitor's reported RTT/latency:
EXTERNAL_NAME=RustDesk EXTERNAL_CMD='echo 18.5' ./scripts/latency-bakeoff.sh
EXTERNAL_NAME=CRD EXTERNAL_CMD='echo 22' ./scripts/latency-bakeoff.sh
```

## Method

1. For each sample, bind an ephemeral `QuicServer`, connect a `QuicClient` with
   the pinned cert, run `client_handshake` / `server_handshake`.
2. Record wall-clock handshake time and `connection.rtt_ms()`.
3. Write percentile summary to this file.

## Interpreting results

- **RTT p50 ≪ 5 ms on loopback** is expected; WAN is path-dominated.
- **Handshake p50** is session-setup cost, not steady-state glass-to-glass.
- For a fair CRD/RustDesk comparison, run both tools on the **same two machines**
  on LAN and record their in-app latency if exposed.

## Raw probe output

```
sample=0 handshake_ms=5.837 quic_rtt_ms=0.657
sample=1 handshake_ms=3.366 quic_rtt_ms=0.260
sample=2 handshake_ms=30.966 quic_rtt_ms=4.744
sample=3 handshake_ms=9.506 quic_rtt_ms=1.904
sample=4 handshake_ms=4.718 quic_rtt_ms=0.648
sample=5 handshake_ms=6.196 quic_rtt_ms=1.012
sample=6 handshake_ms=39.105 quic_rtt_ms=9.556
sample=7 handshake_ms=24.317 quic_rtt_ms=2.005
sample=8 handshake_ms=28.914 quic_rtt_ms=5.228
sample=9 handshake_ms=14.475 quic_rtt_ms=3.581
sample=10 handshake_ms=6.470 quic_rtt_ms=0.739
sample=11 handshake_ms=3.991 quic_rtt_ms=0.510
sample=12 handshake_ms=6.118 quic_rtt_ms=0.933
sample=13 handshake_ms=12.195 quic_rtt_ms=4.300
sample=14 handshake_ms=3.271 quic_rtt_ms=0.589
sample=15 handshake_ms=4.163 quic_rtt_ms=0.778
sample=16 handshake_ms=2.987 quic_rtt_ms=0.332
sample=17 handshake_ms=2.649 quic_rtt_ms=0.304
sample=18 handshake_ms=9.542 quic_rtt_ms=1.340
sample=19 handshake_ms=14.184 quic_rtt_ms=0.379
SUMMARY handshake_p50=6.470 handshake_p95=30.966 rtt_p50=0.933 rtt_p95=5.228
```
