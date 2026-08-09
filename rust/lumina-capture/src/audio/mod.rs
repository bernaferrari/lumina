pub mod pcm;

#[cfg(all(feature = "sck-audio", target_os = "macos"))]
pub mod sck;

#[cfg(all(feature = "sck-audio", target_os = "macos"))]
pub use sck::spawn_system_audio_capture;
