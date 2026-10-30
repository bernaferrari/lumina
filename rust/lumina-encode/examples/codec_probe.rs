//! Runtime encoder readiness probe.
//!
//! Compile-time backend preference is not treated as proof of hardware
//! acceleration. Each codec is opened and the concrete active backend is
//! recorded so release evidence cannot mislabel a software fallback as HW.

use std::env;
use std::path::Path;

use lumina_core::capabilities::VideoCodec;
use lumina_encode::video::{VideoEncoderBackend, VideoEncoderConfig, select_backend};
use serde::Serialize;

#[derive(Serialize)]
struct CodecResult {
    codec: &'static str,
    preferred_backend: String,
    status: &'static str,
    active_backend: Option<&'static str>,
    hardware_accelerated: bool,
    error: Option<String>,
}

#[derive(Serialize)]
struct Report {
    schema: u8,
    os: &'static str,
    architecture: &'static str,
    results: Vec<CodecResult>,
    ready_codecs: usize,
    hardware_codecs: usize,
}

fn codec_name(codec: VideoCodec) -> &'static str {
    match codec {
        VideoCodec::Av1 => "av1",
        VideoCodec::H264 => "h264",
        VideoCodec::H265 => "h265",
        VideoCodec::Vp8 => "vp8",
        VideoCodec::Vp9 => "vp9",
    }
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let output = env::var("OUT_JSON").unwrap_or_else(|_| "build/quality/codecs.json".into());
    let codecs = [
        VideoCodec::H265,
        VideoCodec::H264,
        VideoCodec::Av1,
        VideoCodec::Vp9,
        VideoCodec::Vp8,
    ];
    let mut results = Vec::with_capacity(codecs.len());

    for codec in codecs {
        let preferred_backend = format!("{:?}", select_backend(codec));
        let config = VideoEncoderConfig {
            codec,
            encode_width: 1280,
            encode_height: 720,
            target_bitrate_kbps: 4_000,
            max_fps: 60,
            ..VideoEncoderConfig::default()
        };
        let result = match VideoEncoderBackend::open(config) {
            Ok(backend) => CodecResult {
                codec: codec_name(codec),
                preferred_backend,
                status: "ready",
                active_backend: Some(backend.runtime_name()),
                hardware_accelerated: backend.hardware_accelerated(),
                error: None,
            },
            Err(error) => CodecResult {
                codec: codec_name(codec),
                preferred_backend,
                status: "unavailable",
                active_backend: None,
                hardware_accelerated: false,
                error: Some(error.to_string()),
            },
        };
        println!(
            "codec={} status={} active={} hardware={}",
            result.codec,
            result.status,
            result.active_backend.unwrap_or("none"),
            result.hardware_accelerated
        );
        results.push(result);
    }

    let report = Report {
        schema: 1,
        os: env::consts::OS,
        architecture: env::consts::ARCH,
        ready_codecs: results
            .iter()
            .filter(|result| result.status == "ready")
            .count(),
        hardware_codecs: results
            .iter()
            .filter(|result| result.hardware_accelerated)
            .count(),
        results,
    };
    let output_path = Path::new(&output);
    if let Some(parent) = output_path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    std::fs::write(output_path, serde_json::to_vec_pretty(&report)?)?;
    println!(
        "SUMMARY ready_codecs={} hardware_codecs={} output={output}",
        report.ready_codecs, report.hardware_codecs
    );
    Ok(())
}
