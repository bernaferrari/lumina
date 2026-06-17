FROM rust:1.84-bookworm AS builder
WORKDIR /app
COPY rust/ ./rust/
RUN cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends \
    ca-certificates \
    && rm -rf /var/lib/apt/lists/*

COPY --from=builder /app/rust/target/release/lumina-host-agent /usr/local/bin/
COPY relay/relay-server.py /usr/local/bin/relay-server.py

EXPOSE 4433 8080

ENV RELAY_PORT=8080
ENV QUIC_PORT=4433

CMD ["sh", "-c", "python3 /usr/local/bin/relay-server.py & lumina-host-agent --bind 0.0.0.0:${QUIC_PORT} --relay http://localhost:${RELAY_PORT} --host-id relay-node"]