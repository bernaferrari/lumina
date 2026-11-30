# MoQT loopback smoke

MoQ is experimental. The host publishes over MoQ only with an explicit `--moq-relay`, and the viewer offers the MoQ transport only in developer mode.

Media over QUIC uses [cloudflare/moq-rs](https://github.com/cloudflare/moq-rs) (`moq-transport` + `moq-native-ietf`). Lumina carries encoded video as `VideoPacket` on namespace `lumina` / track `video`.

## Architecture (loopback development)

| Path | Port | Role |
|------|------|------|
| **MoQT relay** | **4443** | Fanout between host publisher and viewer subscriber |
| **Lumina QUIC** | **4433** | Control (input, clipboard, audio, displays) when transport is MOQ |
| **MoQT media** | via relay URL | Video only |

Host with `--moq-relay` publishes video to a loopback relay and serves **control-only** QUIC (no video on 4433). Viewer with MOQ transport subscribes to MoQT and opens a QUIC side channel for control. This anonymous development mode publishes shared media unencrypted at the relay; it is not a LAN or remote-sharing mode. The MoQT client must trust TLS and the relay certificate must match the configured loopback target.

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
# Connect to 127.0.0.1:4433 (same cert trust as QUIC)
```

Record result:

```bash
SMOKE_RESULT=Pass SMOKE_NOTES="video+input OK" ./scripts/crd-smoke-record-moq.sh
```

## Lumina HTTP relay + MOQ metadata

`make smoke` / `docker compose -f deploy/compose.yml up -d lumina-relay` exercises the **9-digit WebRTC** relay API. `agreedTransport: MOQ` is negotiated in metadata only; **MoQT media does not traverse** the Lumina WebRTC relay. WAN MOQ is not supported by this loopback development mode.

## Relay scope

Only loopback HTTPS or `moqt` relay URLs are supported by the host CLI. Ordinary DNS names, non-loopback addresses, credentials in the URL, port zero, and non-QUIC schemes are rejected. Other transports keep their normal device-approval requirements.

## Related

- `rust/lumina-moq/README.md`
- `docs/CRD_SMOKE.md` row **7**
- `docs/design/transport-architecture.md`