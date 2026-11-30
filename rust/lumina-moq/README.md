# lumina-moq

Lumina **Media over QUIC** integration.

## Two Rust stacks (pick one)

### Fetched from upstream (2026-06-21)

`read` (GitHub API + raw) and `curl` both work for [cloudflare/moq-rs](https://github.com/cloudflare/moq-rs). MCP `zread` still misses this repo.

**Workspace crates:** `moq-transport`, `moq-native-ietf`, `moq-relay-ietf`, `moq-pub`, `moq-sub`, `moq-clock-ietf`, …

**Published versions (crates.io):** `moq-transport` 0.14.2, `moq-native-ietf` 0.9.0

**Minimal pub/sub pattern** (`moq-clock-ietf/src/main.rs`):

```text
quic::Endpoint::new(quic::Config::new(bind, None, tls)?)
quic.client.connect(&url, None) -> (session, cid, transport)

Publisher path:
  Publisher::connect(session, transport)
  serve::Tracks { namespace: TrackNamespace::from_utf8_path("lumina") }.produce()
  tracks_writer.create("video") -> track_writer.subgroups()?
  clock::Publisher::new(subgroups).run()  // per-frame: subgroup_writer.write(bytes)
  publisher.announce(tracks_reader) + session.run()

Subscriber path:
  Subscriber::connect(session, transport)
  serve::Track::new(namespace, "video").produce()
  subscriber.subscribe(track_writer) + TrackReader -> read_next() payloads
```

**Lumina mapping:** one **subgroup per video frame** (or one object per frame in a rolling subgroup); payload = `VideoPacket::encode()`.

**Connect URL examples:**
- Local relay: `https://localhost:4443` (`make moq-relay` → `scripts/start-moq-relay.sh`)
- Supported host development mode: loopback relay only, for example `https://127.0.0.1:4443/`


| | **[cloudflare/moq-rs](https://github.com/cloudflare/moq-rs)** | **moq-dev / `moq-net`** (crates.io) |
|---|----------------------------------------------------------------|-------------------------------------|
| **Crates** | `moq-transport`, `moq-native-ietf`, `moq-relay-ietf`, `moq-pub` | `moq-net` (was `moq-lite`) |
| **Protocol** | IETF **MoQT** (main = draft-14; prod branch = draft-07) | **moq-lite** + optional full MoQT ALPNs |
| **Interop** | Upstream experimentation only; not a supported Lumina publisher target | moq-dev ecosystem / `moq-native` examples |
| **Lumina fit** | **Recommended** for “real MOQ”, relay fanout, Cloudflare alignment | Simpler pub/sub API; not the same as Cloudflare prod |

**Yes — `cloudflare/moq-rs` should drive our implementation.** Use published crates (`moq-transport`, `moq-native-ietf`) and copy patterns from:

- [`moq-clock-ietf`](https://github.com/cloudflare/moq-rs/tree/main/moq-clock-ietf) — small publish/subscribe (closest to Lumina `VideoPacket` per frame)
- [`moq-native-ietf/src/quic.rs`](https://github.com/cloudflare/moq-rs/blob/main/moq-native-ietf/src/quic.rs) — Quinn + TLS
- [`dev/relay`](https://github.com/cloudflare/moq-rs/blob/main/dev/README.md) + [`moq-pub`](https://github.com/cloudflare/moq-rs/tree/main/moq-pub) — end-to-end with relay

Lumina still carries **encoded video in our `VideoPacket` framing** on a MoQT track (or catalog object); we do not need fMP4/`moq-pub` unless we want browser `moq-js` playback without a native decoder.

## Ports (product)

| Path | Port | ALPN / wire |
|------|------|-------------|
| Lumina QUIC (legacy) | **4433** | `lumina/1` |
| MOQ (development) | **4443** on loopback | MoQT / WebTransport per `moq-native-ietf` |

## Current repo state

- **`lumina-moq`:** `moq-transport` + `moq-native-ietf` publisher/subscriber; namespace `lumina`, track `video`, `VideoPacket` payloads.
- **Host:** `lumina-host-agent --moq-relay https://127.0.0.1:4443/` bridges capture → MoQT publisher in anonymous loopback development; shared media is plaintext at the relay.
- **Viewer:** `lumina-ffi` MoQT subscriber → encoded/frame pumps when `TransportType.MOQ`.
- **Smoke:** `./scripts/moq-smoke.sh` (relay must be running separately).

## WAN / 9-digit ID

Relay today only negotiates **metadata** (`agreedTransport`). MOQ **media** uses a loopback **MoQT relay** (`make moq-relay`) in development. **Control** uses Lumina **QUIC** on 4433 alongside MOQ video (`docs/MOQ_SMOKE.md`). LAN or remote MoQ publication is not currently supported.

## Related

- `docs/design/transport-preference.md`
- `rust/lumina-ffi/src/moq_transport.rs`