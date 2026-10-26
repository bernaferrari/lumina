//! Explicit, stdin-driven selected-output movement probe. Never sends keys/buttons.
#[cfg(target_os = "linux")]
#[path = "../src/input_injection/wayland_pointer.rs"]
mod wayland_pointer;
#[cfg(target_os = "linux")]
fn main() -> Result<(), Box<dyn std::error::Error>> {
    use std::io::BufRead;
    let args: Vec<_> = std::env::args().collect();
    let output = &args[1];
    let width = args[2].parse()?;
    let height = args[3].parse()?;
    let mut pointer = wayland_pointer::WaylandPointer::new()?;
    for line in std::io::stdin().lock().lines().take(64) {
        let line = line?;
        let words: Vec<_> = line.split_whitespace().collect();
        if words.len() != 2 {
            return Err("expected output-local x y".into());
        }
        pointer.move_on_output(output, words[0].parse()?, words[1].parse()?, width, height)?;
        println!("pointer movement acknowledged");
    }
    Ok(())
}
#[cfg(not(target_os = "linux"))]
fn main() {
    eprintln!("Wayland pointer probe requires Linux");
}
