//! Repeated authenticated QUIC reconnect and bidirectional-flow soak.
//!
//! Each cycle creates fresh endpoints, performs the X25519 handshake, then
//! concurrently exchanges encrypted control messages and video packets. Every
//! spawned task is joined before the next cycle, making stuck reads, nonce
//! ownership regressions, and teardown leaks fail deterministically.

use std::env;
use std::net::SocketAddr;
use std::path::Path;
use std::time::{Duration, Instant};

use lumina_core::control::ControlMessage;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Decryptor, Encryptor, LABEL_VIDEO_S2C};
use lumina_transport::{client_handshake, server_handshake, QuicClient, QuicConfig, QuicServer};

const CREDENTIAL: &[u8] = b"reconnect-soak";
const PAYLOAD_BYTES: usize = 64 * 1024;

fn loopback_config() -> QuicConfig {
    QuicConfig {
        bind_addr: "127.0.0.1:0"
            .parse::<SocketAddr>()
            .expect("valid loopback address"),
        max_idle_timeout_ms: 5_000,
        ..QuicConfig::default()
    }
}

fn percentile(sorted: &[f64], percentile: f64) -> f64 {
    let index = ((sorted.len() as f64 - 1.0) * percentile).round() as usize;
    sorted[index.min(sorted.len() - 1)]
}

async fn run_cycle(messages: usize, started: Instant) -> Result<f64, String> {
    let server = QuicServer::new(loopback_config()).map_err(|error| error.to_string())?;
    let address = server.local_addr().map_err(|error| error.to_string())?;
    let certificate = server.identity().cert().clone();

    let host = tokio::spawn(async move {
        let connection = server.accept().await.map_err(|error| error.to_string())?;
        let mut control = connection
            .accept_control_stream()
            .await
            .map_err(|error| error.to_string())?;
        let secret = server_handshake(&mut control, CREDENTIAL)
            .await
            .map_err(|error| error.to_string())?;
        let (mut control_tx, mut control_rx) = control.into_split();
        let mut video = connection
            .open_video_stream()
            .await
            .map_err(|error| error.to_string())?;
        let mut encryptor = Encryptor::new(&secret.key(LABEL_VIDEO_S2C));

        let send_control = async {
            for sequence in 0..messages {
                control_tx
                    .send_message(&ControlMessage::input(format!("ack:{sequence}")))
                    .await
                    .map_err(|error| error.to_string())?;
            }
            Ok::<(), String>(())
        };
        let receive_control = async {
            for sequence in 0..messages {
                let message = control_rx
                    .recv_message()
                    .await
                    .map_err(|error| error.to_string())?;
                if message != ControlMessage::input(format!("input:{sequence}")) {
                    return Err("host received an out-of-order control message".to_string());
                }
            }
            let drained = control_rx
                .recv_message()
                .await
                .map_err(|error| error.to_string())?;
            if drained != ControlMessage::input("drained") {
                return Err("host did not receive the viewer drain acknowledgement".to_string());
            }
            Ok::<(), String>(())
        };
        let send_video = async {
            let plaintext = vec![0xA5; PAYLOAD_BYTES];
            for sequence in 0..messages {
                if sequence % 7 == 6 {
                    tokio::time::sleep(Duration::from_millis(2)).await;
                }
                let payload = encryptor
                    .encrypt(&plaintext)
                    .map_err(|error| error.to_string())?;
                video
                    .send_packet(&VideoPacket {
                        timestamp_us: u64::try_from(sequence + 1).unwrap_or(u64::MAX) * 16_667,
                        width: 1_280,
                        height: 720,
                        keyframe: sequence == 0,
                        encrypted: true,
                        payload,
                    })
                    .await
                    .map_err(|error| error.to_string())?;
            }
            Ok::<(), String>(())
        };

        let (sent_control, received_control, sent_video) =
            tokio::join!(send_control, receive_control, send_video);
        sent_control?;
        received_control?;
        sent_video?;
        Ok::<(), String>(())
    });

    let client = QuicClient::with_trusted_cert(loopback_config(), &certificate)
        .map_err(|error| error.to_string())?;
    let connection = client
        .connect(address)
        .await
        .map_err(|error| error.to_string())?;
    let mut control = connection
        .open_control_stream()
        .await
        .map_err(|error| error.to_string())?;
    let secret = client_handshake(&mut control, CREDENTIAL)
        .await
        .map_err(|error| error.to_string())?;
    let (mut control_tx, mut control_rx) = control.into_split();
    let mut video = connection
        .accept_video_stream()
        .await
        .map_err(|error| error.to_string())?;
    let mut decryptor = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));

    let (drain_tx, drain_rx) = tokio::sync::oneshot::channel();
    let send_control = async {
        for sequence in 0..messages {
            control_tx
                .send_message(&ControlMessage::input(format!("input:{sequence}")))
                .await
                .map_err(|error| error.to_string())?;
        }
        drain_rx
            .await
            .map_err(|_| "video receiver stopped before drain acknowledgement".to_string())?;
        control_tx
            .send_message(&ControlMessage::input("drained"))
            .await
            .map_err(|error| error.to_string())?;
        Ok::<(), String>(())
    };
    let receive_control = async {
        for sequence in 0..messages {
            let message = control_rx
                .recv_message()
                .await
                .map_err(|error| error.to_string())?;
            if message != ControlMessage::input(format!("ack:{sequence}")) {
                return Err("viewer received an out-of-order control message".to_string());
            }
        }
        Ok::<(), String>(())
    };
    let receive_video = async {
        let mut first_frame_ms = None;
        for sequence in 0..messages {
            let packet = video
                .recv_packet()
                .await
                .map_err(|error| error.to_string())?;
            let plaintext = decryptor
                .decrypt_packet(&packet.payload)
                .map_err(|error| error.to_string())?;
            if plaintext.len() != PAYLOAD_BYTES || plaintext.iter().any(|byte| *byte != 0xA5) {
                return Err(format!("video payload {sequence} was corrupted"));
            }
            if first_frame_ms.is_none() {
                first_frame_ms = Some(started.elapsed().as_secs_f64() * 1_000.0);
            }
        }
        drain_tx
            .send(())
            .map_err(|_| "control sender stopped before drain acknowledgement".to_string())?;
        first_frame_ms.ok_or_else(|| "no video frame was received".to_string())
    };

    let viewer = async {
        let (sent_control, received_control, received_video) =
            tokio::join!(send_control, receive_control, receive_video);
        sent_control?;
        received_control?;
        let first_frame_ms = received_video?;
        Ok::<f64, String>(first_frame_ms)
    };
    let first_frame_ms = tokio::time::timeout(Duration::from_secs(10), viewer)
        .await
        .map_err(|_| "viewer cycle exceeded 10 seconds".to_string())??;
    tokio::time::timeout(Duration::from_secs(10), host)
        .await
        .map_err(|_| "host cycle exceeded 10 seconds".to_string())?
        .map_err(|error| error.to_string())??;
    Ok(first_frame_ms)
}

#[tokio::main(flavor = "multi_thread", worker_threads = 4)]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let cycles: usize = env::args().nth(1).unwrap_or_else(|| "30".into()).parse()?;
    let messages: usize = env::args().nth(2).unwrap_or_else(|| "20".into()).parse()?;
    let first_frame_budget_ms: f64 = env::var("FIRST_FRAME_P95_BUDGET_MS")
        .unwrap_or_else(|_| "150".into())
        .parse()?;
    let flow_budget_ms: f64 = env::var("RECONNECT_P95_BUDGET_MS")
        .unwrap_or_else(|_| "350".into())
        .parse()?;
    let output = env::var("OUT_JSON").unwrap_or_else(|_| "build/quality/reconnect.json".into());

    let mut durations_ms = Vec::with_capacity(cycles);
    let mut first_frame_durations_ms = Vec::with_capacity(cycles);
    for cycle in 0..cycles {
        let started = Instant::now();
        let first_frame_ms = run_cycle(messages, started).await?;
        let elapsed_ms = started.elapsed().as_secs_f64() * 1_000.0;
        println!(
            "cycle={cycle} first_frame_ms={first_frame_ms:.3} reconnect_and_flow_ms={elapsed_ms:.3}"
        );
        first_frame_durations_ms.push(first_frame_ms);
        durations_ms.push(elapsed_ms);
    }
    first_frame_durations_ms.sort_by(|a, b| a.total_cmp(b));
    durations_ms.sort_by(|a, b| a.total_cmp(b));
    let first_p50 = percentile(&first_frame_durations_ms, 0.50);
    let first_p95 = percentile(&first_frame_durations_ms, 0.95);
    let first_p99 = percentile(&first_frame_durations_ms, 0.99);
    let p50 = percentile(&durations_ms, 0.50);
    let p95 = percentile(&durations_ms, 0.95);
    let p99 = percentile(&durations_ms, 0.99);
    println!(
        "SUMMARY cycles={cycles} messages_per_direction={messages} first_frame_p50_ms={first_p50:.3} first_frame_p95_ms={first_p95:.3} first_frame_p99_ms={first_p99:.3} full_flow_p50_ms={p50:.3} full_flow_p95_ms={p95:.3} full_flow_p99_ms={p99:.3}"
    );

    let output_path = Path::new(&output);
    if let Some(parent) = output_path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    std::fs::write(
        output_path,
        format!(
            concat!(
                "{{\n",
                "  \"schema\": 1,\n",
                "  \"cycles\": {},\n",
                "  \"messages_per_direction\": {},\n",
                "  \"first_decrypted_frame_ms\": {{\"p50\": {:.3}, \"p95\": {:.3}, \"p99\": {:.3}}},\n",
                "  \"reconnect_and_flow_ms\": {{\"p50\": {:.3}, \"p95\": {:.3}, \"p99\": {:.3}}},\n",
                "  \"budgets_p95_ms\": {{\"first_frame\": {}, \"full_flow\": {}}}\n",
                "}}\n"
            ),
            cycles,
            messages,
            first_p50,
            first_p95,
            first_p99,
            p50,
            p95,
            p99,
            first_frame_budget_ms,
            flow_budget_ms
        ),
    )?;
    if first_p95 > first_frame_budget_ms {
        return Err(format!(
            "first decrypted frame p95 {first_p95:.3}ms exceeds {first_frame_budget_ms:.3}ms budget"
        )
        .into());
    }
    if p95 > flow_budget_ms {
        return Err(format!(
            "full reconnect flow p95 {p95:.3}ms exceeds {flow_budget_ms:.3}ms budget"
        )
        .into());
    }
    Ok(())
}
