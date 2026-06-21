FROM rust:1.84-bookworm AS builder
WORKDIR /app
COPY rust/ ./rust/
RUN cargo build --release -p lumina-host-agent -p lumina-relay --manifest-path rust/Cargo.toml

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
    curl \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY --from=builder /app/rust/target/release/lumina-host-agent /usr/local/bin/
COPY --from=builder /app/rust/target/release/lumina-relay /usr/local/bin/
COPY relay/relay-server.py /usr/local/bin/relay-server.py

EXPOSE 4433 8080

ENV RELAY_PORT=8080
ENV QUIC_PORT=4433
ENV RELAY_DEVICES_FILE=/data/devices.json
ENV USE_RUST_RELAY=1

VOLUME ["/data"]

CMD ["sh", "-c", "if [ \"${USE_RUST_RELAY}\" = \"1\" ]; then lumina-relay; else python3 /usr/local/bin/relay-server.py; fi & lumina-host-agent --bind 0.0.0.0:${QUIC_PORT} --relay http://localhost:${RELAY_PORT} --host-id relay-node"]