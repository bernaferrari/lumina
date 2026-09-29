//! Run on a Linux host with a VAAPI render node:
//! cargo run --release -p lumina-encode --features vaapi-encode --example vaapi_smoke -- h264 /tmp/lumina-h264.h264

#[cfg(all(target_os = "linux", feature = "vaapi-encode"))]
fn main() -> Result<(), Box<dyn std::error::Error>> {
    use std::io::Write;
    use std::time::Instant;

    use lumina_core::capabilities::VideoCodec;
    use lumina_encode::vaapi::VaapiEncoder;
    use lumina_encode::yuv::{ColorMatrix, Nv12Frame};

    let mut args = std::env::args().skip(1);
    let codec = match args.next().as_deref() {
        Some("h264") => VideoCodec::H264,
        Some("hevc") => VideoCodec::H265,
        _ => return Err("usage: vaapi_smoke h264|hevc OUTPUT_FILE".into()),
    };
    let output = args
        .next()
        .ok_or("usage: vaapi_smoke h264|hevc OUTPUT_FILE")?;
    let resize = matches!(args.next().as_deref(), Some("--resize"));
    let mut file = std::fs::File::create(output)?;
    let (width, height, fps, frames) = (1280u32, 720u32, 60u32, 120u32);
    let mut encoder = VaapiEncoder::new(width, height, codec, 8000, fps, ColorMatrix::Bt709)?;
    let mut frame = Nv12Frame {
        y_plane: vec![16; (width * height) as usize],
        uv_plane: vec![128; (width * height / 2) as usize],
        y_stride: width as usize,
        uv_stride: width as usize,
        width,
        height,
    };
    let started = Instant::now();
    let mut packets = 0;
    let mut keyframes = 0;
    let mut first_output_after = None;
    let mut bytes = 0;
    for index in 0..frames {
        if resize && index == fps {
            let (new_width, new_height) = (960u32, 540u32);
            frame = Nv12Frame {
                y_plane: vec![16; (new_width * new_height) as usize],
                uv_plane: vec![128; (new_width * new_height / 2) as usize],
                y_stride: new_width as usize,
                uv_stride: new_width as usize,
                width: new_width,
                height: new_height,
            };
        }
        // A moving stripe makes every frame visibly different without a
        // compositor or capture permission dependency.
        for row in 0..frame.height as usize {
            let start = row * frame.width as usize;
            frame.y_plane[start..start + frame.width as usize].fill(32);
            let stripe = (index as usize * 7) % (frame.width as usize - 64);
            frame.y_plane[start + stripe..start + stripe + 64].fill(215);
        }
        let encoded = encoder.encode(
            &frame,
            index == 0 || index == fps,
            u64::from(index) * 16_667,
        )?;
        for packet in encoded.into_iter().chain(encoder.drain()?) {
            first_output_after.get_or_insert(index);
            packets += 1;
            keyframes += usize::from(packet.is_keyframe);
            bytes += packet.data.len();
            file.write_all(&packet.data)?;
        }
    }
    file.flush()?;
    println!(
        "codec={codec:?} input_frames={frames} packets={packets} keyframes={keyframes} bytes={bytes} first_output_after={first_output_after:?} elapsed_ms={}",
        started.elapsed().as_millis()
    );
    if packets < frames - 1 || keyframes < 2 {
        return Err("VAAPI did not emit the expected low-delay frames and keyframes".into());
    }
    Ok(())
}

#[cfg(not(all(target_os = "linux", feature = "vaapi-encode")))]
fn main() {
    eprintln!("vaapi_smoke requires Linux and --features vaapi-encode");
    std::process::exit(2);
}
