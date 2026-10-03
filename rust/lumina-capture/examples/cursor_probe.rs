//! Explicit opt-in, bounded cursor-only acceptance probe. Does not inject input.
#[cfg(target_os = "linux")]
fn main() {
    let seconds: u64 = std::env::args()
        .nth(1)
        .unwrap_or_else(|| "8".into())
        .parse()
        .expect("seconds");
    assert!((1..=60).contains(&seconds));
    let mut cursor = lumina_capture::cursor::CursorCapture::new(0).expect("CPU cursor capture");
    let start = std::time::Instant::now();
    let mut count = 0;
    while start.elapsed().as_secs() < seconds {
        if let Some(update) = cursor.poll().expect("cursor metadata") {
            let shape = update.shape.unwrap();
            let hash = shape
                .rgba
                .iter()
                .fold(0u64, |h, b| h.wrapping_mul(31).wrapping_add(*b as u64));
            println!(
                "cursor {}x{} hotspot={},{} visible={} position={:.4},{:.4} image={hash:x}",
                shape.width,
                shape.height,
                shape.hotspot_x,
                shape.hotspot_y,
                update.visible,
                update.x,
                update.y
            );
            count += 1;
        }
        std::thread::sleep(std::time::Duration::from_millis(16));
    }
    assert!(
        count > 0,
        "compositor never delivered an actual cursor image"
    );
}
#[cfg(not(target_os = "linux"))]
fn main() {
    eprintln!("cursor probe requires a Wayland Linux host");
}
