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

An external command must perform a real measurement and identify what it
measures. A constant, an in-app RTT, and an input-to-frame measurement cannot
establish comparative input-to-photon performance.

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
with the same network, picture settings and workload. Compare the same measured
quantity; transport RTT is separate from input-to-frame and input-to-photon.

## Opt-in native stage trace

Set `LUMINA_STAGE_TRACE_PATH` to a new private file path before launching each
host or viewer process. The recorder uses `create_new` and Unix mode `0600`;
an existing file is never overwritten. The variable is absent in normal use.
It records numeric metadata and fixed stage names, without payloads, pixels,
credentials, input text, pointer coordinates or window names.

Each process has an independent monotonic clock and owner ordinals. The JSONL
header brackets a local wall-clock anchor; it does not synchronize the devices.
Header metadata is untrusted until the decrypt/admission stage succeeds.
Existing source PTS values join an access unit across stages. They do not identify
the first changed capture after input, or prove one-way delivery time.

Media threads use a preallocated buffer and a nonblocking `try_lock`. A separate
writer swaps buffers and flushes every 250 ms. Two buffers each hold at most
32,768 events; a file holds at most 262,144 events, and recording ends after ten
minutes. Checkpoints report written and dropped counts. A missing footer means
the recording ended early; the last checkpoint cannot prove no later drops.
The footer closes admission atomically: its drop count includes completed spans
that were admitted but not written, including pending buffer rows. In-flight
spans ending after closure are outside the recording. Sink failures also stop
collection. The media-side deadline closes admission even if the output writer
is blocked; its fixed buffers can remain pending until the writer resumes. Use
a new process and path for a subsequent trace.

| Stage | Measured work / four numeric detail fields |
|-------|--------------------------------------------|
| CapturePublish | Broadcast publication; keyframe, bytes, producer iteration capture duration µs, encode-call duration µs |
| CreditWait | Application receipt window; sent, acknowledged, allowance, partial receipt bytes |
| ReceiptRead | One receipt read, including cancellation; the same four window counters |
| BroadcastRead | Producer subscription wait; source PTS, keyframe, lagged count, zero |
| KeyframeSkip | Dependent access unit skipped during recovery |
| VideoWrite | Quinn buffer acceptance; bytes, keyframe, zero, zero; not remote delivery |
| Pacing | Local pacing wait; requested delay µs, zero, zero, zero |
| VideoHeaderRead | Header framing; source PTS if complete, requested header bytes, zero, zero |
| VideoBodyRead | Payload framing; source PTS, declared payload bytes, zero, zero |
| ReceiptWrite | Receipt buffer acceptance before decode; receipt sequence, bytes, zero, zero |
| Decrypt | Authenticated access-unit admission |
| RecoveryEnqueue | Recovery queued; zero for queued, one for rate limited, two for missing sender; not send completion |
| QueueAdmit | Decoder admission; depth, overflow, needs keyframe, closed |
| QueuePop | Remaining queue depth, zero, zero, zero |
| Decode | Backend call; output PTS, GPU surface path flag, zero, zero |
| FramePublish | CPU frame callback work; not compositor presentation |
| ConnectionStats | After long credit/write waits: RTT µs, congestion window bytes, cumulative lost packets, cumulative congestion events |
| FlowCredit | Cumulative transmitted connection/stream blocked frames, then received connection/stream blocked frames |

Cancellation records retain the start of a wait and its local duration. A header
cancelled before framing has no source PTS. Statistics are cumulative snapshots;
zero blocked-frame counts do not rule out congestion or local buffering limits.

Analyze saved traces with `python3 scripts/analyze-stage-trace.py host.jsonl viewer.jsonl`.
Each file and owner remains separate; wall anchors are never subtracted across
processes. The report groups successful local spans and lists cancellation/error
counts separately. Queue waiting joins exactly one successful admission and pop
with the same owner and nonzero source PTS; repeated, missing, or reordered joins
are excluded. A partial recording reports no final drop count. These summaries
do not turn buffer acceptance or CPU callbacks into delivery/presentation timing.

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
