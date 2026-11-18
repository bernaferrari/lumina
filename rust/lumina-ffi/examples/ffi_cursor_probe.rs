//! Viewer-side pointer probe: connect through the exported session API, exactly as the
//! apps do, and print every host pointer update the control pump delivers.
//! Usage: ffi_cursor_probe <host:port> <cert.der> <credential or -> [seconds]
use lumina_ffi::*;
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

struct Cursor(Arc<AtomicU64>);
impl CursorCallback for Cursor {
    fn on_remote_cursor(&self, c: LuminaRemoteCursor) {
        let n = self.0.fetch_add(1, Ordering::Relaxed);
        if !c.rgba.is_empty() {
            let transparent = c
                .rgba
                .as_chunks::<4>()
                .0
                .iter()
                .filter(|p| p[3] == 0)
                .count();
            let opaque = c
                .rgba
                .as_chunks::<4>()
                .0
                .iter()
                .filter(|p| p[3] == 255)
                .count();
            println!(
                "image alpha: {transparent} transparent, {opaque} opaque of {}",
                c.rgba.len() / 4
            );
        }
        if n < 40 || n.is_multiple_of(50) {
            println!(
                "cursor #{n} x={:.1} y={:.1} visible={} reset={} image={}x{} hot={},{} bytes={}",
                c.x,
                c.y,
                c.visible,
                c.reset,
                c.width,
                c.height,
                c.hotspot_x,
                c.hotspot_y,
                c.rgba.len()
            );
        }
    }
}
struct Packets(Arc<AtomicU64>);
impl EncodedPacketCallback for Packets {
    fn on_packet(&self, _: LuminaEncodedPacket) {
        self.0.fetch_add(1, Ordering::Relaxed);
    }
}
struct Quiet;
impl ClipboardCallback for Quiet {
    fn on_clipboard(&self, text: String) {
        println!("clipboard {} chars", text.len());
    }
    fn on_clipboard_image(&self, _: String, _: Vec<u8>) {}
}
impl FileTransferCallback for Quiet {
    fn on_transfers_changed(&self, _: Vec<LuminaFileTransfer>) {}
}
impl CollabCallback for Quiet {
    fn on_cursor(&self, _: String, _: String, _: f32, _: f32, _: bool) {}
    fn on_participant(&self, _: String, _: String, _: bool) {}
}
static AUDIO: AtomicU64 = AtomicU64::new(0);
impl AudioCallback for Quiet {
    fn on_audio_frame(&self, _: u64, rate: u32, channels: u8, samples: Vec<u8>) {
        if AUDIO.fetch_add(1, Ordering::Relaxed) == 0 {
            println!(
                "first audio frame: {rate} Hz, {channels} ch, {} bytes",
                samples.len()
            );
        }
    }
}
impl ChatCallback for Quiet {
    fn on_chat(&self, _: String, _: bool, _: u64) {}
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let (host, cert) = (&args[1], &args[2]);
    let credential = if args[3] == "-" {
        let mut value = String::new();
        std::io::stdin()
            .read_line(&mut value)
            .expect("read credential");
        value.trim_end_matches(['\r', '\n']).to_owned()
    } else {
        args[3].clone()
    };
    let seconds: u64 = args.get(4).and_then(|s| s.parse().ok()).unwrap_or(15);
    let caps = serde_json::json!({
        "transport": "QUIC", "video_codec": "H264", "host_addr": host, "cert_path": cert,
    });
    let session = NativeViewerSession::open("probe".into(), None, caps.to_string()).expect("open");
    session
        .set_credential(Some(credential))
        .expect("credential");
    session.connect().expect("connect");
    session.start_audio().expect("audio");
    println!("connected codec={:?}", session.negotiated_video_codec());
    let cursors = Arc::new(AtomicU64::new(0));
    let packets = Arc::new(AtomicU64::new(0));
    session.start_metrics_pump(Box::new(NoMetrics)).ok();
    session
        .start_cursor_pump(Box::new(Cursor(cursors.clone())))
        .expect("cursor pump");
    session
        .start_encoded_frame_pump(Box::new(Packets(packets.clone())))
        .expect("frames");
    session
        .start_control_pump(
            Box::new(Quiet),
            Box::new(Quiet),
            Box::new(Quiet),
            Box::new(Quiet),
            Box::new(Quiet),
        )
        .expect("control pump");
    if let Ok(name) = std::env::var("PROBE_VIEWER_NAME") {
        let reply = session.desktop_companion_request(
            serde_json::json!({"type": "viewer_name", "target": name}).to_string(),
        );
        println!("viewer_name reply: {reply}");
    }
    for second in 0..seconds {
        std::thread::sleep(std::time::Duration::from_secs(1));
        println!(
            "t={second}s packets={} cursor_updates={} audio_frames={}",
            packets.load(Ordering::Relaxed),
            cursors.load(Ordering::Relaxed),
            AUDIO.load(Ordering::Relaxed)
        );
    }
    session.disconnect().ok();
}
struct NoMetrics;
impl MetricsCallback for NoMetrics {
    fn on_metrics(&self, _: LuminaStreamMetrics) {}
}
