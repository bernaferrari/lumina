# syntax=docker/dockerfile:1
# ── Builder ──────────────────────────────────────────────────────────────────
FROM rust:1.99-trixie AS builder
WORKDIR /app

# Build only the deployable binaries (host agent + relay).
COPY rust/ ./rust/
RUN cargo build --release -p lumina-host-agent -p lumina-relay --manifest-path rust/Cargo.toml

# ── Runtime ──────────────────────────────────────────────────────────────────
FROM debian:trixie-slim

# OCI image labels — consumed by registries and tooling.
ARG LUMINA_VERSION=0.1.0
ARG LUMINA_SOURCE="https://github.com/bernaferrari/lumina"
LABEL org.opencontainers.image.title="Lumina Relay" \
      org.opencontainers.image.description="Production Lumina relay (HTTP signaling + device registry)" \
      org.opencontainers.image.source="${LUMINA_SOURCE}" \
      org.opencontainers.image.version="${LUMINA_VERSION}" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.authors="Lumina Contributors" \
      org.opencontainers.image.documentation="https://github.com/bernaferrari/lumina/blob/main/README.md"

RUN apt-get update && apt-get install -y --no-install-recommends \
    curl \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 lumina \
    && useradd  --system --uid 10001 --gid lumina --home-dir /data lumina

COPY --from=builder /app/rust/target/release/lumina-host-agent /usr/local/bin/
COPY --from=builder /app/rust/target/release/lumina-relay /usr/local/bin/
COPY app/web /srv/web
# Build the release manifest from the same allow-list used by the worker.
RUN cd /srv/web \
    && sed -n "s/^  '\(\/[^']*\)',$/\1/p" sw.js | sort > /tmp/lumina-web-paths \
    && (while IFS= read -r path; do \
          [ "$path" = "/" ] || sha256sum ".${path}" || exit 1; \
        done < /tmp/lumina-web-paths) > /tmp/lumina-web-hashes \
    && version="$(cat sw.js /tmp/lumina-web-hashes | sha256sum | cut -d ' ' -f 1)" \
    && files="$(awk '{ printf "%s\"%s\":\"%s\"", sep, substr($2, 2), $1; sep="," }' /tmp/lumina-web-hashes)" \
    && sed -i "s|const ASSET_HASHES = null;|const ASSET_HASHES = {\"version\":\"${version}\",\"files\":{${files}}};|" sw.js \
    && rm /tmp/lumina-web-paths /tmp/lumina-web-hashes

# Persistent state: SQLite registry, its owner-only development key sidecar,
# and the legacy JSON device file all live under /data. Production deployments
# should inject RELAY_STATE_KEY from an external secret manager.
RUN mkdir -p /data && chown -R lumina:lumina /data /srv/web

EXPOSE 4433 8080

# The container listens on every interface. Without RELAY_TLS_CERT/KEY the
# relay refuses to start on a non-loopback bind unless RELAY_INSECURE_HTTP=1
# (only for a TLS-terminating reverse proxy or the development compose file).
ENV RELAY_PORT=8080 \
    RELAY_BIND_IP=0.0.0.0 \
    QUIC_PORT=4433 \
    RELAY_DEVICES_FILE=/data/devices.json \
    RELAY_DB_FILE=/data/relay.db \
    LUMINA_WEB_ROOT=/srv/web

VOLUME ["/data"]

USER lumina

CMD ["lumina-relay"]
