//! Opt-in LAN probe. It prints only frame counters/FPS; credentials are read
//! from environment variables and are never logged or persisted.
use lumina_sunshine::{pair, Codec, Identity, Session, SessionConfig};
use std::time::{Duration, Instant};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let host = std::env::var("SUNSHINE_HOST")?;
    let pin = std::env::var("SUNSHINE_PIN")?;
    let identity = Identity::generate("LuminaFlex probe")?;
    let identity = pair(&host, &pin, identity)?;
    let codec = match std::env::var("SUNSHINE_CODEC").as_deref() {
        Ok("hevc") => Codec::Hevc,
        Ok("h264") => Codec::H264,
        _ => Codec::Av1,
    };
    let mut session = Session::start(
        &host,
        &identity,
        SessionConfig {
            width: 1280,
            height: 720,
            fps: 60,
            bitrate_kbps: 8_000,
            codec,
        },
    )?;
    let started = Instant::now();
    let mut frames = 0u64;
    while started.elapsed() < Duration::from_secs(10) {
        if session.poll_frame()?.is_some() {
            frames += 1;
        }
    }
    println!(
        "frames={frames} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    Ok(())
}
