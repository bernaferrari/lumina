# Optional connection servers

Omarchy sharing works on your LAN or Tailscale without Docker. This directory
is for running your own servers for connections across the internet.

| Component | Purpose |
|---|---|
| `relay/` | Lumina connection server and browser viewer |
| `coturn/` | STUN/TURN server for WebRTC connections through restrictive networks |
| `moq-relay/` | Optional experimental media relay; enabled with `--profile moq` |

The Compose files share one base: `compose.yml` for local development,
`compose.tls.yml` adds local TLS, and `compose.prod.yml` adds production
settings and persistent relay storage.

Run these commands from the repository root.

## Local development

```sh
docker compose -f deploy/compose.yml up --build
```

The development relay speaks plain HTTP, so it explicitly sets
`RELAY_INSECURE_HTTP=1` and publishes port 8080 on loopback only
(`RELAY_HTTP_PUBLISH=8080` exposes it on your LAN). Outside this file the relay
refuses plain HTTP on a non-loopback address: configure `RELAY_TLS_CERT` and
`RELAY_TLS_KEY`, or — only behind a TLS-terminating reverse proxy — pass
`--insecure-http` / `RELAY_INSECURE_HTTP=1` and list the proxy in
`RELAY_TRUSTED_PROXIES`.

Development TURN ports bind to loopback. Use the production Compose file with
your own credentials and addresses for a remote TURN deployment.

Device enrollment stays closed unless `RELAY_REGISTRATION_TOKEN` is exported
before starting the stack; scripts such as `scripts/wan-turn-smoke.sh` and
`scripts/crd-smoke-automated.sh` send the same variable as a bearer token. This
stack serves plain HTTP and is for a development machine only.

## Local TLS testing

```sh
./scripts/generate-dev-certs.sh
docker compose -f deploy/compose.yml -f deploy/compose.tls.yml up --build
```

## Production setup

```sh
cp -f deploy/relay/prod.env.example deploy/relay/prod.env
# Fill in the server address, secrets and TLS certificate paths.
./scripts/onboard-relay-prod.sh
```

See [distribution](../docs/DISTRIBUTION.md) for server setup and
[WAN acceptance](../docs/WAN_SOAK.md) for testing. These configurations do not
establish a deployed or verified public service.
