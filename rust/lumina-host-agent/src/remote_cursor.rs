//! One latest cursor snapshot shared by authenticated, negotiated viewers.
use lumina_core::remote_cursor::RemoteCursorUpdate;
use std::sync::{atomic::AtomicUsize, Arc, OnceLock};
use tokio::sync::watch;
static CURSOR: OnceLock<watch::Sender<Option<RemoteCursorUpdate>>> = OnceLock::new();
pub fn receiver() -> Option<watch::Receiver<Option<RemoteCursorUpdate>>> {
    CURSOR
        .get()
        .filter(|sender| sender.borrow().is_some())
        .map(watch::Sender::subscribe)
}
pub fn start(display: Arc<AtomicUsize>) {
    #[cfg(target_os = "linux")]
    {
        let (sender, _) = watch::channel(None);
        if CURSOR.set(sender.clone()).is_err() {
            return;
        }
        std::thread::spawn(move || loop {
            let index = display.load(std::sync::atomic::Ordering::Acquire);
            match lumina_capture::cursor::CursorCapture::new(index) {
                Ok(mut capture) => {
                    tracing::info!("cursor metadata capture uses CPU shared memory");
                    while display.load(std::sync::atomic::Ordering::Acquire) == index {
                        match capture.poll() {
                            Ok(Some(update)) => {
                                sender.send_replace(Some(update));
                            }
                            Ok(None) => (),
                            Err(error) => {
                                tracing::warn!("cursor metadata stopped: {error}");
                                break;
                            }
                        }
                        std::thread::sleep(std::time::Duration::from_millis(16));
                    }
                }
                Err(error) => tracing::debug!("cursor metadata unavailable: {error}"),
            }
            sender.send_replace(None);
            std::thread::sleep(std::time::Duration::from_secs(2));
        });
    }
    #[cfg(not(target_os = "linux"))]
    let _ = display;
}
