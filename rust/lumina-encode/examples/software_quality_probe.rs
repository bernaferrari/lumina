//! Local-only screen-image H264 quality comparison. No host connection or input.
#[cfg(feature = "software-h264")]
fn main() -> Result<(), Box<dyn std::error::Error>> {
    use lumina_capture::{CapturedFrame, PixelFormat};
    use lumina_encode::yuv::{rgba_to_yuv420_into, ColorMatrix, Yuv420Frame};
    use openh264::{
        encoder::{
            BitRate, Complexity, Encoder, EncoderConfig, FrameRate, QpRange, RateControlMode,
            UsageType, VuiConfig,
        },
        formats::YUVSlices,
        OpenH264API, Timestamp,
    };
    use std::{fs, path::PathBuf, time::Instant};
    let args: Vec<_> = std::env::args().collect();
    let width: u32 = args[2].parse()?;
    let height: u32 = args[3].parse()?;
    let output = PathBuf::from(&args[4]);
    fs::create_dir_all(&output)?;
    let rgba = fs::read(&args[1])?;
    let frame =
        CapturedFrame::from_cpu_pixels(width, height, width * 4, 0, rgba, PixelFormat::Rgba);
    for (name, qp) in [("default", None), ("qp16-35", Some(QpRange::new(16, 35)))] {
        let settings = EncoderConfig::new()
            .bitrate(BitRate::from_bps(12_000_000))
            .max_frame_rate(FrameRate::from_hz(60.0))
            .usage_type(UsageType::ScreenContentRealTime)
            .rate_control_mode(RateControlMode::Bitrate)
            .skip_frames(false)
            .complexity(Complexity::Low)
            .num_threads(8)
            .vui(VuiConfig::bt709());
        let settings = if let Some(qp) = qp {
            settings.qp(qp)
        } else {
            settings
        };
        let mut encoder = Encoder::with_api_config(OpenH264API::from_source(), settings)?;
        let mut decoder = openh264::decoder::Decoder::new()?;
        let mut yuv = Yuv420Frame::default();
        let mut total_bytes = 0;
        let mut warm_us = 0;
        for index in 0..31 {
            let started = Instant::now();
            rgba_to_yuv420_into(&frame, ColorMatrix::Bt709, &mut yuv)?;
            let source = YUVSlices::new(
                (&yuv.y_plane, &yuv.u_plane, &yuv.v_plane),
                (width as usize, height as usize),
                (yuv.y_stride, yuv.uv_stride, yuv.uv_stride),
            );
            let data = encoder
                .encode_at(&source, Timestamp::from_millis(index * 17))?
                .to_vec();
            let elapsed_us = started.elapsed().as_micros();
            total_bytes += data.len();
            if index > 0 {
                warm_us += elapsed_us;
            }
            if let Some(image) = decoder.decode(&data)? {
                if matches!(index, 0 | 1 | 3 | 8 | 15 | 30) {
                    let mut rgb = vec![0; width as usize * height as usize * 3];
                    image.write_rgb8(&mut rgb);
                    fs::write(output.join(format!("{name}-{index}.rgb")), rgb)?;
                    println!(
                        "profile={name} frame={index} bytes={} cumulative_bytes={total_bytes} encode_convert_ms={:.3}",
                        data.len(),
                        elapsed_us as f64 / 1000.0
                    );
                }
            }
        }
        println!(
            "profile={name} frames=31 total_bytes={total_bytes} warm_mean_encode_convert_ms={:.3}",
            warm_us as f64 / 30.0 / 1000.0
        );
    }
    Ok(())
}
#[cfg(not(feature = "software-h264"))]
fn main() {
    panic!("enable --features software-h264");
}
