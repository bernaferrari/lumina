# Latency bakeoff

Automated loopback numbers from `./scripts/latency-bakeoff.sh`.

| Field | Value |
|-------|-------|
| **When (UTC)** | 2026-08-09T22:09:26Z |
| **Host** | Darwin 25.5.0 arm64 |
| **Path** | In-process QUIC loopback + X25519 E2EE handshake |
| **Samples** | 10 |

## Lumina (this run)

| Metric | p50 (ms) | p95 (ms) | p99 (ms) | Budget p95 (ms) |
|--------|----------|----------|----------|-----------------|
| Connect + E2EE handshake | 10.877 | 25.465 | 25.465 | 75 |
| QUIC transport RTT (`rtt_ms`) | 1.581 | 3.438 | 3.438 | 10 |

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
EXTERNAL_NAME=AnyDesk EXTERNAL_CMD='echo 22' ./scripts/latency-bakeoff.sh
```

## Method

1. For each sample, bind an ephemeral `QuicServer`, connect a `QuicClient` with
   the pinned cert, run `client_handshake` / `server_handshake`.
2. Record wall-clock handshake time and `connection.rtt_ms()`.
3. Write percentile summary to this file.

## Interpreting results

- **RTT p50 ≪ 5 ms on loopback** is expected; WAN is path-dominated.
- **Handshake p50** is session-setup cost, not steady-state glass-to-glass.
- These numbers are **not glass-to-glass** and must **not** be compared to
  AnyDesk or RustDesk in-app latency.
- Pipeline stages (`./scripts/pipeline-latency.sh` → `build/quality/pipeline-latency.json`)
  split capture / encode / send-queue / transport RTT / decode / present. Transport
  RTT is still QUIC loopback; encode/decode are in-process. Neither is a competitor
  bakeoff.

## Pipeline stages (honest contract)

`scripts/pipeline-latency.sh` writes `build/quality/pipeline-latency.json` with
`schema: 2`, `not_glass_to_glass: true`, and `not_competitor_bakeoff: true`.
Missing stage measurements are `null`; a measured zero remains a zero. Local
stage durations and transport RTT are separate measurements. Capture-to-present
is only a sum of local in-process probe durations; live sessions leave it
unmeasured because host and viewer clocks are not synchronized. Present measures
local enqueue/cache or probe work, without compositor presentation or scan-out.
A two-device camera comparison requires separate input-to-photon measurements.

For a fair RustDesk/AnyDesk comparison, run every tool on the **same two machines**
on LAN and record their in-app latency if exposed.

## Raw probe output

```
sample=0 handshake_ms=10.877 quic_rtt_ms=0.675
sample=1 handshake_ms=7.981 quic_rtt_ms=2.119
sample=2 handshake_ms=5.795 quic_rtt_ms=1.914
sample=3 handshake_ms=25.465 quic_rtt_ms=3.438
sample=4 handshake_ms=10.943 quic_rtt_ms=1.219
sample=5 handshake_ms=15.045 quic_rtt_ms=1.581
sample=6 handshake_ms=2.688 quic_rtt_ms=0.398
sample=7 handshake_ms=2.490 quic_rtt_ms=0.317
sample=8 handshake_ms=6.733 quic_rtt_ms=1.127
sample=9 handshake_ms=23.632 quic_rtt_ms=1.971
SUMMARY handshake_p50=10.877 handshake_p95=25.465 handshake_p99=25.465 rtt_p50=1.581 rtt_p95=3.438 rtt_p99=3.438
```
