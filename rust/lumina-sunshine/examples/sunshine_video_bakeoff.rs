//! Measures a paired Sunshine session over the selected network route.
//! Decoded cadence and host processing time are reported; display latency is not.

use std::{
    path::PathBuf,
    time::{Duration, Instant},
};

use lumina_core::capabilities::VideoCodec;
use lumina_decode::VideoDecoder;
use lumina_sunshine::{Codec, Identity, Session, SessionConfig};

fn percentile(values: &mut [f64], quantile: f64) -> f64 {
    if values.is_empty() {
        return 0.0;
    }
    values.sort_by(f64::total_cmp);
    values[((values.len() - 1) as f64 * quantile).round() as usize]
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let host = std::env::var("SUNSHINE_HOST")?;
    let identity_file = PathBuf::from(std::env::var("SUNSHINE_IDENTITY_FILE")?);
    let identity: Identity = serde_json::from_slice(&std::fs::read(identity_file)?)?;
    let (codec, decoder_codec) = match std::env::var("SUNSHINE_CODEC").as_deref() {
        Ok("h264") => (Codec::H264, VideoCodec::H264),
        _ => (Codec::Hevc, VideoCodec::H265),
    };
    let encoded_only = std::env::var("SUNSHINE_ENCODED_ONLY").as_deref() == Ok("1");
    let zero_copy = std::env::var("SUNSHINE_ZERO_COPY").as_deref() == Ok("1");
    let setting = |name: &str, fallback| -> Result<u32, Box<dyn std::error::Error>> {
        Ok(std::env::var(name).map_or(Ok(fallback), |v| v.parse())?)
    };
    let mut decoder = if encoded_only {
        None
    } else {
        Some(VideoDecoder::try_new(decoder_codec)?)
    };
    let start = Instant::now();
    let mut session = Session::start(
        &host,
        &identity,
        SessionConfig {
            width: setting("SUNSHINE_WIDTH", 1280)?,
            height: setting("SUNSHINE_HEIGHT", 720)?,
            fps: setting("SUNSHINE_FPS", 60)?,
            bitrate_kbps: setting("SUNSHINE_BITRATE_KBPS", 8_000)?,
            codec,
        },
    )?;
    let duration = std::env::var("SUNSHINE_SECONDS")?.parse::<u64>()?;
    if !(1..=300).contains(&duration) {
        return Err("SUNSHINE_SECONDS must be between 1 and 300".into());
    }
    let deadline = start + Duration::from_secs(duration);
    let mut packets = 0u64;
    let mut decoded = 0u64;
    let mut bytes = 0u64;
    let mut dimensions = (0u32, 0u32);
    let mut first_frame_ms = None;
    let mut last_frame = None;
    let mut intervals_ms = Vec::new();
    let mut host_latency_ms = Vec::new();
    let mut last_report = Instant::now();
    while Instant::now() < deadline {
        let polled = session.poll_frame();
        if last_report.elapsed() >= Duration::from_secs(1) || polled.is_err() {
            let stats = session.video_transport_stats();
            println!(
                "SUNSHINE_PROBE elapsed_ms={} frames={packets} datagrams={} auth_failures={} losses={} assembled={}",
                start.elapsed().as_millis(),
                stats.datagrams_received,
                stats.authentication_failures,
                stats.reassembly_loss_events,
                stats.assembled_frames
            );
            last_report = Instant::now();
        }
        if let Some(frame) = polled? {
            packets += 1;
            bytes += frame.payload.len() as u64;
            host_latency_ms.push(frame.host_latency_tenths_ms as f64 / 10.0);
            let decoded_dimensions = if let Some(decoder) = decoder.as_mut() {
                if zero_copy {
                    decoder
                        .decode_zero_copy(
                            &frame.payload,
                            frame.local_timestamp_us,
                            frame.width,
                            frame.height,
                            frame.keyframe,
                        )?
                        .map(|image| (image.width, image.height))
                } else {
                    decoder
                        .decode(
                            &frame.payload,
                            frame.local_timestamp_us,
                            frame.width,
                            frame.height,
                            frame.keyframe,
                        )?
                        .map(|image| (image.width, image.height))
                }
            } else {
                None
            };
            if encoded_only || decoded_dimensions.is_some() {
                let now = Instant::now();
                if let Some(previous) = last_frame {
                    intervals_ms.push(now.duration_since(previous).as_secs_f64() * 1000.0);
                }
                last_frame = Some(now);
                first_frame_ms.get_or_insert_with(|| now.duration_since(start).as_millis());
                dimensions = decoded_dimensions.unwrap_or((frame.width, frame.height));
                if !encoded_only {
                    decoded += 1;
                }
            }
        }
    }
    let measured_frames = if encoded_only { packets } else { decoded };
    if measured_frames == 0 {
        return Err("no Sunshine frames measured".into());
    }
    let elapsed = start.elapsed().as_secs_f64();
    let stats = session.video_stats();
    let interval_p50 = percentile(&mut intervals_ms, 0.50);
    let interval_p95 = percentile(&mut intervals_ms, 0.95);
    let host_p50 = percentile(&mut host_latency_ms, 0.50);
    let host_p95 = percentile(&mut host_latency_ms, 0.95);
    println!(
        "sunshine codec={codec:?} encoded_only={encoded_only} zero_copy={zero_copy} decoded={decoded} packets={packets} width={} height={} elapsed_s={elapsed:.2} fps={:.2} first_frame_ms={} interval_p50_ms={interval_p50:.2} interval_p95_ms={interval_p95:.2} host_latency_p50_ms={host_p50:.2} host_latency_p95_ms={host_p95:.2} dropped={} stale={} expired={} payload_mbps={:.2}",
        dimensions.0,
        dimensions.1,
        measured_frames as f64 / elapsed,
        first_frame_ms.unwrap_or_default(),
        stats.dropped_frames,
        stats.stale_frames,
        stats.expired_frames,
        (bytes as f64 * 8.0) / elapsed / 1_000_000.0,
    );
    Ok(())
}
