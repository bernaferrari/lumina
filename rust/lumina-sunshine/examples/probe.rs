//! Opt-in LAN probe. It prints only frame counters/FPS; credentials are read
//! from environment variables and are never logged or persisted.
use lumina_sunshine::{pair, Codec, Identity, InputEvent, Session, SessionConfig};
use std::time::{Duration, Instant};

fn main() {
    if run().is_err() {
        eprintln!("Sunshine probe failed; check pairing, codec support, and host availability.");
        std::process::exit(1);
    }
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let host = std::env::var("SUNSHINE_HOST")?;
    let pin = std::env::var("SUNSHINE_PIN")?;
    let identity = Identity::generate("LuminaFlex probe")?;
    eprintln!("Waiting for Sunshine PIN confirmation");
    let identity = pair(&host, &pin, identity)?;
    eprintln!("Pairing verified; starting stream");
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
    eprintln!("Stream negotiated; waiting for frames");
    let started = Instant::now();
    let mut frames = 0u64;
    let mut input_sent = false;
    while started.elapsed() < Duration::from_secs(30) {
        if session.poll_frame()?.is_some() {
            frames += 1;
        }
        // Opt in only against an isolated test window: these events control the host.
        if !input_sent
            && frames >= 30
            && std::env::var("SUNSHINE_INPUT_PROBE").as_deref() == Ok("1")
        {
            input_sent = true;
            session.send_input(InputEvent::MoveAbsolute { x: 0.5, y: 0.5 })?;
            session.send_input(InputEvent::MoveRelative { dx: 40.0, dy: 20.0 })?;
            session.send_input(InputEvent::Button {
                button: 0,
                pressed: true,
            })?;
            session.send_input(InputEvent::Button {
                button: 0,
                pressed: false,
            })?;
            session.send_input(InputEvent::Scroll { dx: 0.0, dy: -1.0 })?;
            session.send_input(InputEvent::Text("Lumina input check: café".into()))?;
            session.send_input(InputEvent::Key {
                key_code: 0x27,
                pressed: true,
            })?;
            session.send_input(InputEvent::Key {
                key_code: 0x27,
                pressed: false,
            })?;
            eprintln!("Input probe sent; verify the isolated host event log");
        }
    }
    println!(
        "frames={frames} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    Ok(())
}
