//! Self-contained QUIC + E2EE handshake latency probe (loopback).
//!
//! Spawns an ephemeral host and viewer in-process so numbers do not depend on
//! lumina-host-agent stream ordering. Reports handshake wall time and quinn RTT.
//!
//! Usage:
//!   rtt_probe [samples]

use std::env;
use std::net::SocketAddr;
use std::time::Instant;

use lumina_transport::{client_handshake, server_handshake, QuicClient, QuicConfig, QuicServer};

const CREDENTIAL: &[u8] = b"latency-bakeoff";

fn install_ring() {
    let _ = rustls::crypto::ring::default_provider().install_default();
}

fn loopback_config() -> QuicConfig {
    QuicConfig {
        bind_addr: "127.0.0.1:0".parse::<SocketAddr>().expect("loopback"),
        ..QuicConfig::default()
    }
}

fn percentile(sorted: &[f64], p: f64) -> f64 {
    if sorted.is_empty() {
        return f64::NAN;
    }
    let idx = ((sorted.len() as f64 - 1.0) * p).round() as usize;
    sorted[idx.min(sorted.len() - 1)]
}

#[tokio::main(flavor = "multi_thread", worker_threads = 4)]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    install_ring();
    let samples: usize = env::args().nth(1).unwrap_or_else(|| "20".into()).parse()?;

    let mut handshake_ms = Vec::with_capacity(samples);
    let mut rtt_ms = Vec::with_capacity(samples);

    for i in 0..samples {
        let server = QuicServer::new(loopback_config())?;
        let addr = server.local_addr()?;
        let cert = server.identity().cert().clone();

        let host = tokio::spawn(async move {
            let conn = server.accept().await.expect("accept");
            // Viewer opens control (writes ClientHello first).
            let mut control = conn.accept_control_stream().await.expect("accept control");
            let secret = server_handshake(&mut control, CREDENTIAL)
                .await
                .expect("host handshake");
            tokio::time::sleep(std::time::Duration::from_millis(50)).await;
            secret
        });

        let t0 = Instant::now();
        let client = QuicClient::with_trusted_cert(loopback_config(), &cert)?;
        let conn = client.connect(addr).await?;
        let mut control = conn.open_control_stream().await?;
        let _secret = client_handshake(&mut control, CREDENTIAL).await?;
        let hs = t0.elapsed().as_secs_f64() * 1000.0;
        let qr = conn.rtt_ms();
        println!("sample={i} handshake_ms={hs:.3} quic_rtt_ms={qr:.3}");
        handshake_ms.push(hs);
        rtt_ms.push(qr);

        let _ = host.await;
        drop(control);
        drop(conn);
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
    }

    handshake_ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
    rtt_ms.sort_by(|a, b| a.partial_cmp(b).unwrap());
    println!(
        "SUMMARY handshake_p50={:.3} handshake_p95={:.3} handshake_p99={:.3} rtt_p50={:.3} rtt_p95={:.3} rtt_p99={:.3}",
        percentile(&handshake_ms, 0.50),
        percentile(&handshake_ms, 0.95),
        percentile(&handshake_ms, 0.99),
        percentile(&rtt_ms, 0.50),
        percentile(&rtt_ms, 0.95),
        percentile(&rtt_ms, 0.99)
    );
    Ok(())
}
