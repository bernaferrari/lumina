# Latency bakeoff

Automated loopback numbers from `./scripts/latency-bakeoff.sh`.

| Field | Value |
|-------|-------|
| **When (UTC)** | 2026-07-18T15:30:08Z |
| **Host** | Darwin 25.5.0 arm64 |
| **Path** | In-process QUIC loopback + X25519 E2EE handshake |
| **Samples** | 20 |

## LuminaFlex (this run)

| Metric | p50 (ms) | p95 (ms) |
|--------|----------|----------|
| Connect + E2EE handshake | 3.778 | 10.861 |
| QUIC transport RTT (`rtt_ms`) | 0.522 | 1.379 |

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
sample=0 handshake_ms=9.691 quic_rtt_ms=1.324
sample=1 handshake_ms=7.502 quic_rtt_ms=0.484
sample=2 handshake_ms=7.225 quic_rtt_ms=1.255
sample=3 handshake_ms=7.031 quic_rtt_ms=0.629
sample=4 handshake_ms=3.103 quic_rtt_ms=0.431
sample=5 handshake_ms=3.778 quic_rtt_ms=0.404
sample=6 handshake_ms=3.776 quic_rtt_ms=0.398
sample=7 handshake_ms=3.665 quic_rtt_ms=0.633
sample=8 handshake_ms=1.643 quic_rtt_ms=0.246
sample=9 handshake_ms=4.592 quic_rtt_ms=0.518
sample=10 handshake_ms=1.876 quic_rtt_ms=0.391
sample=11 handshake_ms=6.267 quic_rtt_ms=0.660
sample=12 handshake_ms=2.738 quic_rtt_ms=0.522
sample=13 handshake_ms=10.861 quic_rtt_ms=1.815
sample=14 handshake_ms=3.108 quic_rtt_ms=0.738
sample=15 handshake_ms=2.012 quic_rtt_ms=0.345
sample=16 handshake_ms=1.700 quic_rtt_ms=0.304
sample=17 handshake_ms=3.993 quic_rtt_ms=1.156
sample=18 handshake_ms=2.169 quic_rtt_ms=0.320
sample=19 handshake_ms=26.145 quic_rtt_ms=1.379
SUMMARY handshake_p50=3.778 handshake_p95=10.861 rtt_p50=0.522 rtt_p95=1.379
```
