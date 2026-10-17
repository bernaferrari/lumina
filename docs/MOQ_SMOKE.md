# MoQT LAN smoke

MoQ is experimental. The host publishes over MoQ only with an explicit `--moq-relay`, and the viewer offers the MoQ transport only in developer mode.

Media over QUIC uses [cloudflare/moq-rs](https://github.com/cloudflare/moq-rs) (`moq-transport` + `moq-native-ietf`). Lumina carries encoded video as `VideoPacket` on namespace `lumina` / track `video`.

## Architecture (LAN)

| Path | Port | Role |
|------|------|------|
| **MoQT relay** | **4443** | Fanout between host publisher and viewer subscriber |
| **Lumina QUIC** | **4433** | Control (input, clipboard, audio, displays) when transport is MOQ |
| **MoQT media** | via relay URL | Video only |

Host with `--moq-relay` publishes video to the relay and serves **control-only** QUIC (no video on 4433). Viewer with MOQ transport subscribes to MoQT and opens a QUIC side channel for control.

## Quick start

```bash
# Terminal 1 — relay (Docker)
make moq-relay
# or: docker compose -f deploy/compose.yml --profile moq up -d moq-relay

# Terminal 2 — host + publisher
make moq-smoke
# or: WITH_RELAY=0 ./scripts/moq-smoke.sh   # if relay already running

# Terminal 3 — desktop viewer
# Enable developer mode, then Settings → Network → MoQ
# Connect to host LAN IP:4433 (same cert trust as QUIC)
```

Record result:

```bash
SMOKE_RESULT=Pass SMOKE_NOTES="video+input OK" ./scripts/crd-smoke-record-moq.sh
```

## Lumina HTTP relay + MOQ metadata

`make smoke` / `docker compose -f deploy/compose.yml up -d lumina-relay` exercises the **9-digit WebRTC** relay API. `agreedTransport: MOQ` is negotiated in metadata only; **MoQT media does not traverse** the Lumina WebRTC relay. WAN MOQ needs a **MoQT relay** or direct host reachability.

## Interop relay (optional)

`https://interop-relay.cloudflare.mediaoverquic.com:443` — for protocol experiments; Lumina host must publish there and viewers must trust that TLS chain (not the Lumina host cert).

## Related

- `rust/lumina-moq/README.md`
- `docs/CRD_SMOKE.md` row **7**
- `docs/design/transport-architecture.md`