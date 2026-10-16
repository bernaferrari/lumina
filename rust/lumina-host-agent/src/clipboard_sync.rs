//! Host clipboard sync, off the async control loop.
//!
//! Reading the system clipboard can block (Wayland/X11 round trips, large
//! image transfers), and encoding an image to PNG costs tens to hundreds of
//! milliseconds. Each session with the clipboard permission owns one
//! [`ClipboardWorker`]: a dedicated thread that polls the clipboard, applies
//! viewer updates, and reports changes to the control loop over a channel.
//!
//! Change detection never encodes: text is compared directly and an image
//! is compared by a hash of its raw RGBA bytes (plus dimensions). Only an
//! image whose raw hash differs from the last one seen — or the last one the
//! viewer set — is encoded to PNG. arboard exposes no change counter, so the
//! raw read itself remains, but it no longer happens on an async worker.

use std::borrow::Cow;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::io::Cursor;
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender};
use std::time::{Duration, Instant};

use arboard::{Clipboard, ImageData};
use image::{DynamicImage, ImageFormat};
use lumina_core::control::ClipboardPayload;
use tracing::warn;

/// How often the worker looks for host clipboard changes.
pub(crate) const POLL_INTERVAL: Duration = Duration::from_secs(1);

/// A host clipboard change to forward to the viewer.
#[derive(Debug, Clone, PartialEq)]
pub(crate) enum HostClipboardChange {
    Text(String),
    Image(ClipboardPayload),
}

/// System clipboard access. A seam so change detection is testable.
pub(crate) trait ClipboardBackend: Send + 'static {
    fn text(&mut self) -> Option<String>;
    fn image(&mut self) -> Option<ImageData<'static>>;
    fn set_text(&mut self, text: &str);
    fn set_image(&mut self, image: ImageData<'static>);
}

/// arboard, reusing one handle and recreating it after a failure.
#[derive(Default)]
struct SystemClipboard(Option<Clipboard>);

impl SystemClipboard {
    fn handle(&mut self) -> Option<&mut Clipboard> {
        if self.0.is_none() {
            match Clipboard::new() {
                Ok(clipboard) => self.0 = Some(clipboard),
                Err(error) => {
                    warn!("clipboard unavailable: {error}");
                    return None;
                }
            }
        }
        self.0.as_mut()
    }
}

impl ClipboardBackend for SystemClipboard {
    fn text(&mut self) -> Option<String> {
        self.handle()?
            .get_text()
            .ok()
            .filter(|text| !text.is_empty())
    }

    fn image(&mut self) -> Option<ImageData<'static>> {
        self.handle()?.get_image().ok()
    }

    fn set_text(&mut self, text: &str) {
        let Some(clipboard) = self.handle() else {
            return;
        };
        if let Err(error) = clipboard.set_text(text.to_owned()) {
            warn!("failed to set host clipboard text: {error}");
            self.0 = None;
        }
    }

    fn set_image(&mut self, image: ImageData<'static>) {
        let Some(clipboard) = self.handle() else {
            return;
        };
        if let Err(error) = clipboard.set_image(image) {
            warn!("failed to set host clipboard image: {error}");
            self.0 = None;
        }
    }
}

/// Hash of an image's raw pixels and shape — cheap compared to PNG encoding.
fn raw_image_hash(image: &ImageData) -> u64 {
    let mut hasher = DefaultHasher::new();
    image.width.hash(&mut hasher);
    image.height.hash(&mut hasher);
    image.bytes.as_ref().hash(&mut hasher);
    hasher.finish()
}

/// Change detection state for one session's host clipboard.
#[derive(Default)]
pub(crate) struct HostClipboardWatch {
    /// Last text seen on the host or set by the viewer.
    known_text: Option<String>,
    /// Raw hash of the last image seen on the host or set by the viewer.
    known_image: Option<u64>,
    /// PNG encodes performed (observability for tests).
    png_encodes: u64,
}

impl HostClipboardWatch {
    /// One poll. Text takes priority over an image, as before; an image is
    /// encoded only after its raw hash proves it changed.
    pub(crate) fn poll(
        &mut self,
        backend: &mut dyn ClipboardBackend,
    ) -> Option<HostClipboardChange> {
        if let Some(text) = backend.text().filter(|text| !text.is_empty()) {
            if self.known_text.as_deref() == Some(text.as_str()) {
                return None;
            }
            self.known_text = Some(text.clone());
            return Some(HostClipboardChange::Text(text));
        }
        let image = backend.image()?;
        let hash = raw_image_hash(&image);
        if self.known_image == Some(hash) {
            return None;
        }
        self.known_image = Some(hash);
        self.png_encodes += 1;
        let png = rgba_to_png(&image)?;
        match ClipboardPayload::image("image/png", &png) {
            Some(payload) => Some(HostClipboardChange::Image(payload)),
            None => {
                warn!(
                    size_bytes = png.len(),
                    max = ClipboardPayload::MAX_IMAGE_BYTES,
                    "host clipboard image too large for control channel; skipping"
                );
                None
            }
        }
    }

    /// Apply a viewer clipboard update and remember it, so the next poll
    /// does not echo it back to the viewer.
    pub(crate) fn apply_from_viewer(
        &mut self,
        backend: &mut dyn ClipboardBackend,
        payload: &ClipboardPayload,
    ) {
        if let (Some(bytes), Some(mime)) = (payload.image_bytes(), payload.mime_type.as_deref()) {
            match decode_image_for_clipboard(mime, &bytes) {
                Some(image) => {
                    self.known_image = Some(raw_image_hash(&image));
                    backend.set_image(image);
                }
                None => warn!("unsupported clipboard image mime type: {mime}"),
            }
        }
        if !payload.text.is_empty() {
            self.known_text = Some(payload.text.clone());
            backend.set_text(&payload.text);
        }
    }

    #[cfg(test)]
    pub(crate) fn png_encodes(&self) -> u64 {
        self.png_encodes
    }
}

/// One session's clipboard thread. Dropping the worker stops the thread.
pub(crate) struct ClipboardWorker {
    commands: Sender<ClipboardPayload>,
    changes: tokio::sync::mpsc::Receiver<HostClipboardChange>,
}

impl ClipboardWorker {
    pub(crate) fn spawn() -> Self {
        Self::spawn_with(SystemClipboard::default(), POLL_INTERVAL)
    }

    pub(crate) fn spawn_with(backend: impl ClipboardBackend, interval: Duration) -> Self {
        let (commands, command_rx) = std::sync::mpsc::channel();
        let (change_tx, changes) = tokio::sync::mpsc::channel(4);
        if let Err(error) = std::thread::Builder::new()
            .name("lumina-clipboard".to_owned())
            .spawn(move || run_worker(backend, interval, command_rx, change_tx))
        {
            // The closed channels make the loop treat sync as unavailable.
            warn!("clipboard worker could not start: {error}");
        }
        Self { commands, changes }
    }

    /// Hand a viewer update to the worker; never blocks the caller.
    pub(crate) fn apply_from_viewer(&self, payload: ClipboardPayload) {
        let _ = self.commands.send(payload);
    }

    /// Next host change; `None` once the worker stopped.
    pub(crate) async fn next_change(&mut self) -> Option<HostClipboardChange> {
        self.changes.recv().await
    }
}

fn run_worker(
    mut backend: impl ClipboardBackend,
    interval: Duration,
    commands: Receiver<ClipboardPayload>,
    changes: tokio::sync::mpsc::Sender<HostClipboardChange>,
) {
    let mut watch = HostClipboardWatch::default();
    let mut next_poll = Instant::now();
    loop {
        match commands.recv_timeout(next_poll.saturating_duration_since(Instant::now())) {
            Ok(payload) => {
                watch.apply_from_viewer(&mut backend, &payload);
                continue;
            }
            Err(RecvTimeoutError::Timeout) => {}
            // The session dropped its worker.
            Err(RecvTimeoutError::Disconnected) => return,
        }
        next_poll = Instant::now() + interval;
        if let Some(change) = watch.poll(&mut backend) {
            if changes.blocking_send(change).is_err() {
                return;
            }
        }
    }
}

fn rgba_to_png(image: &ImageData) -> Option<Vec<u8>> {
    let dynamic = DynamicImage::ImageRgba8(image::RgbaImage::from_raw(
        image.width as u32,
        image.height as u32,
        image.bytes.to_vec(),
    )?);
    let mut output = Vec::new();
    dynamic
        .write_to(&mut Cursor::new(&mut output), ImageFormat::Png)
        .ok()?;
    Some(output)
}

fn decode_image_for_clipboard(mime_type: &str, bytes: &[u8]) -> Option<ImageData<'static>> {
    let dynamic = match mime_type {
        "image/png" => image::load_from_memory_with_format(bytes, ImageFormat::Png).ok(),
        "image/jpeg" | "image/jpg" => {
            image::load_from_memory_with_format(bytes, ImageFormat::Jpeg).ok()
        }
        "image/gif" => image::load_from_memory_with_format(bytes, ImageFormat::Gif).ok(),
        "image/webp" => image::load_from_memory_with_format(bytes, ImageFormat::WebP).ok(),
        _ => image::load_from_memory(bytes).ok(),
    }?;
    let rgba = dynamic.to_rgba8();
    Some(ImageData {
        width: rgba.width() as usize,
        height: rgba.height() as usize,
        bytes: Cow::Owned(rgba.into_raw()),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    /// Deterministic RGBA fixture: distinct channels per pixel with alpha
    /// sweeping the full 0..=255 range, at odd (non-power-of-two) sizes.
    fn sample_image(width: usize, height: usize) -> ImageData<'static> {
        let mut bytes = Vec::with_capacity(width * height * 4);
        for y in 0..height {
            for x in 0..width {
                let index = (y * width + x) * 4;
                bytes.extend_from_slice(&[
                    (x * 37 + 1) as u8,
                    (y * 53 + 2) as u8,
                    ((x + y) * 11 + 3) as u8,
                    (index % 256) as u8,
                ]);
            }
        }
        ImageData {
            width,
            height,
            bytes: Cow::Owned(bytes),
        }
    }

    #[derive(Default)]
    struct FakeState {
        text: Option<String>,
        image: Option<ImageData<'static>>,
        image_reads: usize,
    }

    #[derive(Clone, Default)]
    struct FakeClipboard(Arc<parking_lot::Mutex<FakeState>>);

    impl ClipboardBackend for FakeClipboard {
        fn text(&mut self) -> Option<String> {
            self.0.lock().text.clone()
        }
        fn image(&mut self) -> Option<ImageData<'static>> {
            let mut state = self.0.lock();
            state.image_reads += 1;
            state.image.clone()
        }
        fn set_text(&mut self, text: &str) {
            self.0.lock().text = Some(text.to_owned());
        }
        fn set_image(&mut self, image: ImageData<'static>) {
            let mut state = self.0.lock();
            state.text = None;
            state.image = Some(image);
        }
    }

    #[test]
    fn unchanged_clipboard_image_is_never_re_encoded() {
        let mut backend = FakeClipboard::default();
        backend.0.lock().image = Some(sample_image(64, 48));
        let mut watch = HostClipboardWatch::default();
        assert!(matches!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Image(_))
        ));
        for _ in 0..10 {
            assert_eq!(watch.poll(&mut backend), None);
        }
        assert_eq!(watch.png_encodes(), 1, "change is detected before encoding");
        assert_eq!(backend.0.lock().image_reads, 11);

        // A real change is encoded and forwarded once.
        backend.0.lock().image = Some(sample_image(65, 48));
        assert!(matches!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Image(_))
        ));
        assert_eq!(watch.poll(&mut backend), None);
        assert_eq!(watch.png_encodes(), 2);
    }

    #[test]
    fn viewer_updates_are_not_echoed_back_and_text_keeps_priority() {
        let mut backend = FakeClipboard::default();
        let mut watch = HostClipboardWatch::default();
        let png = rgba_to_png(&sample_image(5, 5)).unwrap();
        watch.apply_from_viewer(
            &mut backend,
            &ClipboardPayload::image("image/png", &png).unwrap(),
        );
        assert_eq!(watch.poll(&mut backend), None, "viewer image not echoed");
        assert_eq!(watch.png_encodes(), 0);

        watch.apply_from_viewer(&mut backend, &ClipboardPayload::text_only("from viewer"));
        assert_eq!(watch.poll(&mut backend), None, "viewer text not echoed");

        backend.0.lock().text = Some("copied on host".into());
        assert_eq!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Text("copied on host".into()))
        );
        assert_eq!(watch.poll(&mut backend), None);
        // While text is present an image is not even read.
        let reads = backend.0.lock().image_reads;
        backend.0.lock().image = Some(sample_image(9, 9));
        assert_eq!(watch.poll(&mut backend), None);
        assert_eq!(backend.0.lock().image_reads, reads);
    }

    #[tokio::test]
    async fn worker_thread_reports_changes_and_stops_with_its_owner() {
        let backend = FakeClipboard::default();
        let shared = backend.0.clone();
        let mut worker = ClipboardWorker::spawn_with(backend, Duration::from_millis(10));
        shared.lock().text = Some("host text".into());
        let change = tokio::time::timeout(Duration::from_secs(2), worker.next_change())
            .await
            .expect("the worker polls on its own thread")
            .expect("worker alive");
        assert_eq!(change, HostClipboardChange::Text("host text".into()));

        worker.apply_from_viewer(ClipboardPayload::text_only("viewer text"));
        tokio::time::timeout(Duration::from_secs(2), async {
            while shared.lock().text.as_deref() != Some("viewer text") {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("viewer updates are applied by the worker");

        drop(worker);
        tokio::time::timeout(Duration::from_secs(2), async {
            while Arc::strong_count(&shared) > 1 {
                tokio::time::sleep(Duration::from_millis(5)).await;
            }
        })
        .await
        .expect("dropping the worker ends its thread");
    }

    #[test]
    fn rgba_to_png_round_trips_pixel_exact() {
        let image = sample_image(7, 5);
        let png = rgba_to_png(&image).expect("rgba encodes to png");

        // Real PNG bytes: magic header, then decodable back to identical RGBA.
        assert_eq!(&png[..8], &[0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A]);
        let decoded = image::load_from_memory(&png)
            .expect("png decodes")
            .to_rgba8();
        assert_eq!(decoded.width() as usize, image.width);
        assert_eq!(decoded.height() as usize, image.height);
        assert_eq!(decoded.into_raw().as_slice(), image.bytes.as_ref());
    }

    #[test]
    fn clipboard_decode_restores_the_host_png() {
        let image = sample_image(3, 4);
        let png = rgba_to_png(&image).expect("rgba encodes to png");

        // Viewer side: the worker decodes by mime type before setting.
        let restored = decode_image_for_clipboard("image/png", &png).expect("png decodes");
        assert_eq!(restored.width, image.width);
        assert_eq!(restored.height, image.height);
        assert_eq!(restored.bytes.as_ref(), image.bytes.as_ref());
        // The decoded image hashes like the host's raw pixels: no echo.
        assert_eq!(raw_image_hash(&restored), raw_image_hash(&image));

        // Unknown mimes fall back to format sniffing, which still finds the PNG.
        let sniffed =
            decode_image_for_clipboard("application/octet-stream", &png).expect("sniffed png");
        assert_eq!(sniffed.bytes.as_ref(), image.bytes.as_ref());
    }

    #[test]
    fn rgba_to_png_rejects_mismatched_buffers() {
        // Buffer shorter than width*height*4 cannot form an image.
        let image = ImageData {
            width: 2,
            height: 2,
            bytes: Cow::Owned(vec![0u8; 3]),
        };
        assert!(rgba_to_png(&image).is_none());
    }

    #[test]
    fn clipboard_decode_rejects_garbage_bytes() {
        assert!(decode_image_for_clipboard("image/png", b"definitely not a png").is_none());
    }
}
