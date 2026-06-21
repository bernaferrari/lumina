# MoQT relay for LAN smoke (cloudflare/moq-rs moq-relay-ietf).
FROM rust:1.84-bookworm AS builder
RUN cargo install moq-relay-ietf --locked --version 0.7.19

FROM debian:bookworm-slim
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/*
COPY --from=builder /usr/local/cargo/bin/moq-relay-ietf /usr/local/bin/moq-relay-ietf
EXPOSE 4443
# Dev TLS: moq-native generates / uses certs per moq-relay-ietf defaults (see upstream dev/README).
CMD ["moq-relay-ietf", "--listen", "https://0.0.0.0:4443/"]