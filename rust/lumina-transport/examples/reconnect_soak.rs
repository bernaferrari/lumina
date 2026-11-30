//! Repeated authenticated QUIC reconnect and bidirectional-flow soak.
//!
//! Each cycle creates fresh endpoints, performs the X25519 handshake, then
//! concurrently exchanges encrypted control messages and video packets. Every
//! spawned task is joined before the next cycle, making stuck reads, nonce
//! ownership regressions, and teardown leaks fail deterministically.

use std::env;
use std::net::SocketAddr;
use std::path::Path;
use std::process::Command;
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::{Duration, Instant};

use lumina_core::control::ControlMessage;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::{Decryptor, Encryptor, LABEL_VIDEO_S2C};
use lumina_transport::{QuicClient, QuicConfig, QuicServer, client_handshake, server_handshake};

const CREDENTIAL: &[u8] = b"reconnect-soak";
const PAYLOAD_BYTES: usize = 64 * 1024;

#[derive(Default)]
struct ImpairmentCounters {
    dropped: AtomicUsize,
    delayed: AtomicUsize,
    forwarded: AtomicUsize,
}

struct DatagramImpairment {
    address: SocketAddr,
    shutdown: tokio::sync::oneshot::Sender<()>,
    task: tokio::task::JoinHandle<Result<(), String>>,
    counters: Arc<ImpairmentCounters>,
}

#[derive(Clone, Copy)]
struct ResourceSnapshot {
    rss_bytes: u64,
    threads: usize,
}

#[cfg(target_os = "linux")]
fn resource_snapshot() -> Result<ResourceSnapshot, String> {
    let pid = std::process::id().to_string();
    let output = Command::new("ps")
        .args(["-o", "rss=", "-o", "nlwp=", "-p", &pid])
        .output()
        .map_err(|error| format!("could not sample process resources with ps: {error}"))?;
    if !output.status.success() {
        return Err(format!("ps resource sample failed with {}", output.status));
    }
    let text = String::from_utf8(output.stdout)
        .map_err(|error| format!("ps returned non-UTF-8 output: {error}"))?;
    let values: Vec<&str> = text.split_whitespace().collect();
    if values.len() != 2 {
        return Err(format!("unexpected ps resource sample: {text:?}"));
    }
    Ok(ResourceSnapshot {
        rss_bytes: values[0]
            .parse::<u64>()
            .map_err(|error| format!("invalid RSS from ps: {error}"))?
            * 1_024,
        threads: values[1]
            .parse::<usize>()
            .map_err(|error| format!("invalid thread count from ps: {error}"))?,
    })
}

#[cfg(target_os = "macos")]
fn resource_snapshot() -> Result<ResourceSnapshot, String> {
    let pid = std::process::id().to_string();
    let rss_output = Command::new("ps")
        .args(["-o", "rss=", "-p", &pid])
        .output()
        .map_err(|error| format!("could not sample process RSS with ps: {error}"))?;
    let thread_output = Command::new("ps")
        .args(["-M", "-p", &pid])
        .output()
        .map_err(|error| format!("could not sample process threads with ps: {error}"))?;
    if !rss_output.status.success() || !thread_output.status.success() {
        return Err("ps resource sample failed".to_string());
    }
    let rss_text = String::from_utf8(rss_output.stdout)
        .map_err(|error| format!("ps returned non-UTF-8 RSS output: {error}"))?;
    let thread_text = String::from_utf8(thread_output.stdout)
        .map_err(|error| format!("ps returned non-UTF-8 thread output: {error}"))?;
    Ok(ResourceSnapshot {
        rss_bytes: rss_text
            .trim()
            .parse::<u64>()
            .map_err(|error| format!("invalid RSS from ps: {error}"))?
            * 1_024,
        threads: thread_text.lines().count().saturating_sub(1),
    })
}

#[cfg(all(unix, not(any(target_os = "linux", target_os = "macos"))))]
fn resource_snapshot() -> Result<ResourceSnapshot, String> {
    let pid = std::process::id().to_string();
    let output = Command::new("ps")
        .args(["-o", "rss=", "-p", &pid])
        .output()
        .map_err(|error| format!("could not sample process resources with ps: {error}"))?;
    let text = String::from_utf8(output.stdout)
        .map_err(|error| format!("ps returned non-UTF-8 output: {error}"))?;
    Ok(ResourceSnapshot {
        rss_bytes: text
            .trim()
            .parse::<u64>()
            .map_err(|error| format!("invalid RSS from ps: {error}"))?
            * 1_024,
        threads: 0,
    })
}

#[cfg(windows)]
fn resource_snapshot() -> Result<ResourceSnapshot, String> {
    let script = format!(
        "$p=Get-Process -Id {}; Write-Output \"$($p.WorkingSet64) $($p.Threads.Count)\"",
        std::process::id()
    );
    let output = Command::new("powershell")
        .args(["-NoProfile", "-NonInteractive", "-Command", &script])
        .output()
        .map_err(|error| format!("could not sample process resources with PowerShell: {error}"))?;
    if !output.status.success() {
        return Err(format!(
            "PowerShell resource sample failed with {}",
            output.status
        ));
    }
    let text = String::from_utf8(output.stdout)
        .map_err(|error| format!("PowerShell returned non-UTF-8 output: {error}"))?;
    let values: Vec<&str> = text.split_whitespace().collect();
    if values.len() != 2 {
        return Err(format!("unexpected PowerShell resource sample: {text:?}"));
    }
    Ok(ResourceSnapshot {
        rss_bytes: values[0]
            .parse::<u64>()
            .map_err(|error| format!("invalid working set from PowerShell: {error}"))?,
        threads: values[1]
            .parse::<usize>()
            .map_err(|error| format!("invalid thread count from PowerShell: {error}"))?,
    })
}

async fn start_datagram_impairment(
    server_address: SocketAddr,
    drop_every: usize,
    delay_every: usize,
) -> Result<DatagramImpairment, String> {
    let socket = Arc::new(
        tokio::net::UdpSocket::bind("127.0.0.1:0")
            .await
            .map_err(|error| error.to_string())?,
    );
    let address = socket.local_addr().map_err(|error| error.to_string())?;
    let counters = Arc::new(ImpairmentCounters::default());
    let task_socket = Arc::clone(&socket);
    let task_counters = Arc::clone(&counters);
    let (shutdown, mut shutdown_rx) = tokio::sync::oneshot::channel();
    let task = tokio::spawn(async move {
        let mut client_address = None;
        let mut sequence = 0usize;
        let mut buffer = vec![0u8; 65_535];
        loop {
            tokio::select! {
                _ = &mut shutdown_rx => return Ok(()),
                received = task_socket.recv_from(&mut buffer) => {
                    let (length, source) = received.map_err(|error| error.to_string())?;
                    let destination = if source == server_address {
                        let Some(client) = client_address else { continue };
                        client
                    } else {
                        client_address = Some(source);
                        server_address
                    };
                    sequence += 1;
                    // Preserve the first handshake flight, then deterministically
                    // impair both directions so the test is repeatable in CI.
                    if sequence > 8 && drop_every > 0 && sequence.is_multiple_of(drop_every) {
                        task_counters.dropped.fetch_add(1, Ordering::Relaxed);
                        continue;
                    }
                    let packet = buffer[..length].to_vec();
                    if sequence > 8 && delay_every > 0 && sequence.is_multiple_of(delay_every) {
                        task_counters.delayed.fetch_add(1, Ordering::Relaxed);
                        let delayed_socket = Arc::clone(&task_socket);
                        tokio::spawn(async move {
                            tokio::time::sleep(Duration::from_millis(4)).await;
                            let _ = delayed_socket.send_to(&packet, destination).await;
                        });
                    } else {
                        task_socket
                            .send_to(&packet, destination)
                            .await
                            .map_err(|error| error.to_string())?;
                    }
                    task_counters.forwarded.fetch_add(1, Ordering::Relaxed);
                }
            }
        }
    });
    Ok(DatagramImpairment {
        address,
        shutdown,
        task,
        counters,
    })
}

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

async fn run_cycle(
    messages: usize,
    started: Instant,
    drop_every: usize,
    delay_every: usize,
) -> Result<(f64, usize, usize, usize), String> {
    let server = QuicServer::new(loopback_config()).map_err(|error| error.to_string())?;
    let address = server.local_addr().map_err(|error| error.to_string())?;
    let certificate = server.identity().cert().clone();
    let impairment = start_datagram_impairment(address, drop_every, delay_every).await?;

    let host = tokio::spawn(async move {
        let connection = server.accept().await.map_err(|error| error.to_string())?;
        let mut control = connection
            .accept_control_stream()
            .await
            .map_err(|error| error.to_string())?;
        let secret = server_handshake(&mut control, CREDENTIAL)
            .await
            .map_err(|error| error.to_string())?;
        let (mut control_tx, mut control_rx) =
            control.into_split().map_err(|error| error.to_string())?;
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
                let mut packet = VideoPacket {
                    timestamp_us: u64::try_from(sequence + 1).unwrap_or(u64::MAX) * 16_667,
                    width: 1_280,
                    height: 720,
                    keyframe: sequence == 0,
                    encrypted: true,
                    payload: plaintext.clone(),
                };
                lumina_crypto::encrypt_video_packet(&mut encryptor, &mut packet, &[])
                    .map_err(|error| error.to_string())?;
                video
                    .send_packet(&packet)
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
        .connect(impairment.address)
        .await
        .map_err(|error| error.to_string())?;
    let mut control = connection
        .open_control_stream()
        .await
        .map_err(|error| error.to_string())?;
    let secret = client_handshake(&mut control, CREDENTIAL)
        .await
        .map_err(|error| error.to_string())?;
    let (mut control_tx, mut control_rx) =
        control.into_split().map_err(|error| error.to_string())?;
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
            let plaintext = lumina_crypto::decrypt_video_packet(&mut decryptor, &packet)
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
    let _ = impairment.shutdown.send(());
    impairment.task.await.map_err(|error| error.to_string())??;
    Ok((
        first_frame_ms,
        impairment.counters.dropped.load(Ordering::Relaxed),
        impairment.counters.delayed.load(Ordering::Relaxed),
        impairment.counters.forwarded.load(Ordering::Relaxed),
    ))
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
    let rss_growth_budget_bytes: u64 = env::var("RSS_GROWTH_BUDGET_BYTES")
        .unwrap_or_else(|_| (64 * 1024 * 1024).to_string())
        .parse()?;
    let thread_growth_budget: usize = env::var("THREAD_GROWTH_BUDGET")
        .unwrap_or_else(|_| "2".into())
        .parse()?;
    let drop_every: usize = env::var("DROP_EVERY_N_DATAGRAMS")
        .unwrap_or_else(|_| "29".into())
        .parse()?;
    let delay_every: usize = env::var("DELAY_EVERY_N_DATAGRAMS")
        .unwrap_or_else(|_| "13".into())
        .parse()?;
    let output = env::var("OUT_JSON").unwrap_or_else(|_| "build/quality/reconnect.json".into());
    if cycles == 0 || messages == 0 {
        return Err("cycles and messages per direction must both be greater than zero".into());
    }
    if drop_every == 0 || delay_every == 0 {
        return Err("datagram loss and delay intervals must both be greater than zero".into());
    }

    let mut durations_ms = Vec::with_capacity(cycles);
    let mut first_frame_durations_ms = Vec::with_capacity(cycles);
    tokio::time::sleep(Duration::from_millis(50)).await;
    let baseline_resources = resource_snapshot()?;
    let mut peak_rss_bytes = baseline_resources.rss_bytes;
    let mut total_dropped = 0usize;
    let mut total_delayed = 0usize;
    let mut total_forwarded = 0usize;
    for cycle in 0..cycles {
        let started = Instant::now();
        let (first_frame_ms, dropped, delayed, forwarded) =
            run_cycle(messages, started, drop_every, delay_every).await?;
        let elapsed_ms = started.elapsed().as_secs_f64() * 1_000.0;
        println!(
            "cycle={cycle} first_frame_ms={first_frame_ms:.3} reconnect_and_flow_ms={elapsed_ms:.3}"
        );
        first_frame_durations_ms.push(first_frame_ms);
        durations_ms.push(elapsed_ms);
        total_dropped += dropped;
        total_delayed += delayed;
        total_forwarded += forwarded;
        tokio::time::sleep(Duration::from_millis(20)).await;
        peak_rss_bytes = peak_rss_bytes.max(resource_snapshot()?.rss_bytes);
    }
    tokio::time::sleep(Duration::from_millis(100)).await;
    let final_resources = resource_snapshot()?;
    let rss_growth_bytes = final_resources
        .rss_bytes
        .saturating_sub(baseline_resources.rss_bytes);
    let thread_growth = final_resources
        .threads
        .saturating_sub(baseline_resources.threads);
    first_frame_durations_ms.sort_by(|a, b| a.total_cmp(b));
    durations_ms.sort_by(|a, b| a.total_cmp(b));
    let first_p50 = percentile(&first_frame_durations_ms, 0.50);
    let first_p95 = percentile(&first_frame_durations_ms, 0.95);
    let first_p99 = percentile(&first_frame_durations_ms, 0.99);
    let p50 = percentile(&durations_ms, 0.50);
    let p95 = percentile(&durations_ms, 0.95);
    let p99 = percentile(&durations_ms, 0.99);
    println!(
        "SUMMARY cycles={cycles} messages_per_direction={messages} dropped={total_dropped} delayed={total_delayed} forwarded={total_forwarded} rss_growth_bytes={rss_growth_bytes} thread_growth={thread_growth} first_frame_p50_ms={first_p50:.3} first_frame_p95_ms={first_p95:.3} first_frame_p99_ms={first_p99:.3} full_flow_p50_ms={p50:.3} full_flow_p95_ms={p95:.3} full_flow_p99_ms={p99:.3}"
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
                "  \"schema\": 2,\n",
                "  \"cycles\": {},\n",
                "  \"messages_per_direction\": {},\n",
                "  \"network_impairment\": {{\"drop_every_n\": {}, \"delay_every_n\": {}, \"dropped\": {}, \"delayed\": {}, \"forwarded\": {}}},\n",
                "  \"resources\": {{\"baseline_rss_bytes\": {}, \"final_rss_bytes\": {}, \"peak_rss_bytes\": {}, \"rss_growth_bytes\": {}, \"baseline_threads\": {}, \"final_threads\": {}, \"thread_growth\": {}}},\n",
                "  \"first_decrypted_frame_ms\": {{\"p50\": {:.3}, \"p95\": {:.3}, \"p99\": {:.3}}},\n",
                "  \"reconnect_and_flow_ms\": {{\"p50\": {:.3}, \"p95\": {:.3}, \"p99\": {:.3}}},\n",
                "  \"budgets_p95_ms\": {{\"first_frame\": {}, \"full_flow\": {}}},\n",
                "  \"resource_budgets\": {{\"rss_growth_bytes\": {}, \"thread_growth\": {}}}\n",
                "}}\n"
            ),
            cycles,
            messages,
            drop_every,
            delay_every,
            total_dropped,
            total_delayed,
            total_forwarded,
            baseline_resources.rss_bytes,
            final_resources.rss_bytes,
            peak_rss_bytes,
            rss_growth_bytes,
            baseline_resources.threads,
            final_resources.threads,
            thread_growth,
            first_p50,
            first_p95,
            first_p99,
            p50,
            p95,
            p99,
            first_frame_budget_ms,
            flow_budget_ms,
            rss_growth_budget_bytes,
            thread_growth_budget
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
    if total_dropped == 0 || total_delayed == 0 {
        return Err("network impairment did not exercise both packet loss and reordering".into());
    }
    if rss_growth_bytes > rss_growth_budget_bytes {
        return Err(format!(
            "RSS grew by {rss_growth_bytes} bytes, exceeding {rss_growth_budget_bytes} byte budget"
        )
        .into());
    }
    if thread_growth > thread_growth_budget {
        return Err(format!(
            "thread count grew by {thread_growth}, exceeding {thread_growth_budget} thread budget"
        )
        .into());
    }
    Ok(())
}
