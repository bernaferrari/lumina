//! One latest cursor snapshot shared by authenticated, negotiated viewers.
use lumina_core::remote_cursor::RemoteCursorUpdate;
use std::sync::{Arc, OnceLock};
use tokio::sync::watch;
static CURSOR: OnceLock<watch::Sender<Option<RemoteCursorUpdate>>> = OnceLock::new();
pub fn receiver() -> Option<watch::Receiver<Option<RemoteCursorUpdate>>> {
    // Offered whenever pointer streaming runs, not only if an image happens to be ready at
    // the moment a viewer connects: an idle mouse has no image yet, and the session would
    // otherwise never receive the pointer. Until one arrives, viewers get a reset.
    CURSOR.get().map(watch::Sender::subscribe)
}
pub fn start(display: Arc<crate::display_selection::DisplaySelection>) {
    #[cfg(target_os = "linux")]
    {
        let (sender, _) = watch::channel(None);
        if CURSOR.set(sender.clone()).is_err() {
            return;
        }
        std::thread::spawn(move || loop {
            let request = display.request();
            let Some(output) = display.current_output() else {
                sender.send_replace(None);
                std::thread::sleep(std::time::Duration::from_millis(250));
                continue;
            };
            match lumina_capture::cursor::CursorCapture::for_output(output.index, &output.name) {
                Ok(mut capture) => {
                    tracing::info!("cursor metadata capture uses CPU shared memory");
                    while display.request().generation == request.generation
                        && display.current_output().is_some_and(|current| {
                            current.index == output.index && current.name == output.name
                        })
                    {
                        match capture.poll() {
                            Ok(Some(update)) => {
                                if sender.borrow().is_none() {
                                    tracing::info!(
                                        width = update.shape.as_ref().map(|shape| shape.width),
                                        height = update.shape.as_ref().map(|shape| shape.height),
                                        "cursor metadata: first pointer image"
                                    );
                                }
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
                Err(error) => tracing::info!("cursor metadata unavailable: {error}"),
            }
            sender.send_replace(None);
            std::thread::sleep(std::time::Duration::from_secs(2));
        });
    }
    #[cfg(not(target_os = "linux"))]
    let _ = display;
}
