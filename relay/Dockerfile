# syntax=docker/dockerfile:1
# ── Builder ──────────────────────────────────────────────────────────────────
FROM rust:1.96-bookworm AS builder
WORKDIR /app

# Build only the deployable binaries (host agent + relay).
COPY rust/ ./rust/
RUN cargo build --release -p lumina-host-agent -p lumina-relay --manifest-path rust/Cargo.toml

# ── Runtime ──────────────────────────────────────────────────────────────────
FROM debian:bookworm-slim

# OCI image labels — consumed by registries and tooling.
ARG LUMINA_VERSION=0.1.0
ARG LUMINA_SOURCE="https://github.com/bernaferrari/luminaflex"
LABEL org.opencontainers.image.title="LuminaFlex Relay" \
      org.opencontainers.image.description="Production LuminaFlex relay (HTTP signaling + device registry)" \
      org.opencontainers.image.source="${LUMINA_SOURCE}" \
      org.opencontainers.image.version="${LUMINA_VERSION}" \
      org.opencontainers.image.licenses="MIT OR Apache-2.0" \
      org.opencontainers.image.authors="LuminaFlex Contributors" \
      org.opencontainers.image.documentation="https://github.com/bernaferrari/luminaflex/blob/main/README.md"

RUN apt-get update && apt-get install -y --no-install-recommends \
    curl \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 lumina \
    && useradd  --system --uid 10001 --gid lumina --home-dir /data lumina

COPY --from=builder /app/rust/target/release/lumina-host-agent /usr/local/bin/
COPY --from=builder /app/rust/target/release/lumina-relay /usr/local/bin/
COPY app/web /srv/web

# Persistent state: SQLite registry, its owner-only development key sidecar,
# and the legacy JSON device file all live under /data. Production deployments
# should inject RELAY_STATE_KEY from an external secret manager.
RUN mkdir -p /data && chown -R lumina:lumina /data /srv/web

EXPOSE 4433 8080

ENV RELAY_PORT=8080 \
    QUIC_PORT=4433 \
    RELAY_DEVICES_FILE=/data/devices.json \
    RELAY_DB_FILE=/data/relay.db \
    LUMINA_WEB_ROOT=/srv/web

VOLUME ["/data"]

USER lumina

CMD ["sh", "-c", "lumina-relay & lumina-host-agent --bind 0.0.0.0:${QUIC_PORT} --relay http://localhost:${RELAY_PORT} --host-id relay-node"]
