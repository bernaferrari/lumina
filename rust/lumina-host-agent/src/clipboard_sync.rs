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
use std::sync::Arc;
use std::time::{Duration, Instant};

use arboard::{Clipboard, ImageData};
use image::{DynamicImage, ImageFormat};
use lumina_core::control::{ClipboardPayload, ControlMessage};
use tracing::{info, warn};

/// One in-flight clipboard write plus one newest pending value. A slow image
/// write must not discard the screenshot (or text) copied immediately after it.
pub(crate) struct HostClipboardRelay {
    latest: tokio::sync::watch::Sender<Option<HostClipboardChange>>,
    _task: crate::session_media::SessionTask,
}

impl HostClipboardRelay {
    pub(crate) fn new(
        sink: crate::control_transport::ControlSink,
        close: crate::session_limits::SessionCloser,
        session_id: String,
    ) -> Self {
        let (latest, receiver) = tokio::sync::watch::channel(None);
        let task = tokio::spawn(async move {
            let result = relay_host_clipboard(receiver, move |change| {
                let sink = sink.clone();
                let session_id = session_id.clone();
                async move { deliver_host_clipboard(&sink, &session_id, change).await }
            })
            .await;
            if let Err(error) = result {
                warn!("host clipboard relay failed: {error}");
                close();
            }
        });
        Self {
            latest,
            _task: crate::session_media::SessionTask(task),
        }
    }

    pub(crate) fn publish(&self, change: HostClipboardChange) {
        self.latest.send_replace(Some(change));
    }
}

async fn deliver_host_clipboard(
    sink: &crate::control_transport::ControlSink,
    session_id: &str,
    change: HostClipboardChange,
) -> lumina_core::error::Result<()> {
    let payload = match change {
        HostClipboardChange::Text(text) => ClipboardPayload::text_only(text),
        HostClipboardChange::Image(payload) => payload,
    };
    let message = lumina_core::control::ControlMessage::clipboard_payload(&payload);
    if !sink.accepts_message(&message) {
        warn!("host clipboard update exceeds this transport's record limit; skipping");
        return Ok(());
    }
    sink.send_message(&message).await?;
    crate::audit::record_clipboard_sync(session_id, "to_viewer");
    Ok(())
}

async fn relay_host_clipboard<F, Write>(
    mut latest: tokio::sync::watch::Receiver<Option<HostClipboardChange>>,
    mut send: F,
) -> lumina_core::error::Result<()>
where
    F: FnMut(HostClipboardChange) -> Write,
    Write: std::future::Future<Output = lumina_core::error::Result<()>>,
{
    while latest.changed().await.is_ok() {
        // Release the watch read guard before awaiting the transport. Producers
        // may then replace stale pending content while this write is blocked.
        let change = latest.borrow_and_update().clone();
        if let Some(change) = change {
            send(change).await?;
        }
    }
    Ok(())
}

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
    /// Establish the existing clipboard as this worker's baseline. Connecting
    /// does not replace the viewer's local clipboard with an old host snapshot.
    /// This runs on the clipboard thread before any queued viewer updates.
    #[cfg(test)]
    pub(crate) fn prime(&mut self, backend: &mut dyn ClipboardBackend) {
        self.prime_if_active(backend, || true);
    }

    pub(crate) fn prime_if_active(
        &mut self,
        backend: &mut dyn ClipboardBackend,
        is_active: impl Fn() -> bool,
    ) {
        if !is_active() {
            return;
        }
        self.known_text = backend.text().filter(|text| !text.is_empty());
        if !is_active() {
            return;
        }
        self.known_image = if self.known_text.is_none() {
            backend.image().as_ref().map(raw_image_hash)
        } else {
            None
        };
    }

    /// One poll. Text takes priority over an image, as before; an image is
    /// encoded only after its raw hash proves it changed.
    #[cfg(test)]
    pub(crate) fn poll(
        &mut self,
        backend: &mut dyn ClipboardBackend,
    ) -> Option<HostClipboardChange> {
        self.poll_if_active(backend, || true)
    }

    pub(crate) fn poll_if_active(
        &mut self,
        backend: &mut dyn ClipboardBackend,
        is_active: impl Fn() -> bool,
    ) -> Option<HostClipboardChange> {
        if !is_active() {
            return None;
        }
        if let Some(text) = backend.text().filter(|text| !text.is_empty()) {
            if !is_active() || self.known_text.as_deref() == Some(text.as_str()) {
                return None;
            }
            self.known_text = Some(text.clone());
            self.known_image = None;
            return Some(HostClipboardChange::Text(text));
        }
        if !is_active() {
            return None;
        }
        let Some(image) = backend.image() else {
            if is_active() {
                self.known_text = None;
                self.known_image = None;
            }
            return None;
        };
        if !is_active() {
            return None;
        }
        let hash = raw_image_hash(&image);
        if self.known_image == Some(hash) {
            return None;
        }
        self.known_image = Some(hash);
        self.known_text = None;
        self.png_encodes += 1;
        let png = rgba_to_png(&image)?;
        if !is_active() {
            return None;
        }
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
    #[cfg(test)]
    pub(crate) fn apply_from_viewer(
        &mut self,
        backend: &mut dyn ClipboardBackend,
        payload: &ClipboardPayload,
    ) {
        self.apply_from_viewer_if_active(backend, payload, || true);
    }

    pub(crate) fn apply_from_viewer_if_active(
        &mut self,
        backend: &mut dyn ClipboardBackend,
        payload: &ClipboardPayload,
        is_active: impl Fn() -> bool,
    ) {
        if !is_active() {
            return;
        }
        if let (Some(bytes), Some(mime)) = (payload.image_bytes(), payload.mime_type.as_deref()) {
            if !is_active() {
                return;
            }
            match decode_image_for_clipboard(mime, &bytes) {
                Some(image) => {
                    if !is_active() {
                        return;
                    }
                    self.known_image = Some(raw_image_hash(&image));
                    self.known_text = None;
                    backend.set_image(image);
                }
                None => warn!("unsupported clipboard image mime type: {mime}"),
            }
        }
        if !payload.text.is_empty() && is_active() {
            self.known_text = Some(payload.text.clone());
            self.known_image = None;
            backend.set_text(&payload.text);
        }
    }

    #[cfg(test)]
    pub(crate) fn png_encodes(&self) -> u64 {
        self.png_encodes
    }
}

/// Bounded per-session inbox for viewer clipboard updates.
///
/// Retains at most one pending text update and one pending image update so
/// bursts of either format coalesce without one format clobbering an
/// independent pending update of the other. Arrival sequence preserves
/// chronological ordering between the two slots.
struct ClipboardMailbox {
    state: parking_lot::Mutex<MailboxState>,
    notify: parking_lot::Condvar,
}

struct MailboxState {
    latest_text: Option<(u64, String)>,
    latest_image: Option<(u64, ClipboardPayload)>,
    next_seq: u64,
    closed: bool,
}

impl ClipboardMailbox {
    fn new() -> Self {
        Self {
            state: parking_lot::Mutex::new(MailboxState {
                latest_text: None,
                latest_image: None,
                next_seq: 0,
                closed: false,
            }),
            notify: parking_lot::Condvar::new(),
        }
    }

    fn publish(&self, payload: ClipboardPayload) {
        let mut state = self.state.lock();
        if state.closed {
            return;
        }
        let mut updated = false;
        if let (Some(mime_type), Some(image_base64)) = (payload.mime_type, payload.image_base64)
            && !image_base64.is_empty()
        {
            let seq = state.next_seq;
            state.next_seq += 1;
            state.latest_image = Some((
                seq,
                ClipboardPayload {
                    text: String::new(),
                    mime_type: Some(mime_type),
                    image_base64: Some(image_base64),
                },
            ));
            updated = true;
        }
        if !payload.text.is_empty() {
            let seq = state.next_seq;
            state.next_seq += 1;
            state.latest_text = Some((seq, payload.text));
            updated = true;
        }
        if updated {
            drop(state);
            self.notify.notify_one();
        }
    }

    fn close(&self) {
        let mut state = self.state.lock();
        state.closed = true;
        state.latest_text = None;
        state.latest_image = None;
        drop(state);
        self.notify.notify_all();
    }

    fn is_closed(&self) -> bool {
        self.state.lock().closed
    }

    fn take_next_locked(state: &mut MailboxState) -> Option<ClipboardPayload> {
        let take_image = match (&state.latest_image, &state.latest_text) {
            (Some((image_seq, _)), Some((text_seq, _))) => image_seq <= text_seq,
            (Some(_), None) => true,
            (None, Some(_)) => false,
            (None, None) => return None,
        };
        if take_image {
            state.latest_image.take().map(|(_, payload)| payload)
        } else {
            state
                .latest_text
                .take()
                .map(|(_, text)| ClipboardPayload::text_only(text))
        }
    }

    fn wait_take_timeout(&self, timeout: Duration) -> Option<ClipboardPayload> {
        let mut state = self.state.lock();
        let deadline = Instant::now() + timeout;
        loop {
            if state.closed {
                return None;
            }
            if let Some(payload) = Self::take_next_locked(&mut state) {
                return Some(payload);
            }
            if Instant::now() >= deadline {
                return None;
            }
            let _ = self.notify.wait_until(&mut state, deadline);
        }
    }
}

/// One session's clipboard thread. Dropping the worker signals immediate
/// retirement; [`Self::shutdown`] additionally joins the native thread so
/// session exit observes truthful cleanup with no detached authority.
pub(crate) struct ClipboardWorker {
    commands: Arc<ClipboardMailbox>,
    changes: tokio::sync::mpsc::Receiver<HostClipboardChange>,
    worker: Option<std::thread::JoinHandle<()>>,
}

impl ClipboardWorker {
    pub(crate) fn spawn() -> Self {
        Self::spawn_with(SystemClipboard::default(), POLL_INTERVAL)
    }

    pub(crate) fn spawn_with(backend: impl ClipboardBackend, interval: Duration) -> Self {
        let commands = Arc::new(ClipboardMailbox::new());
        let command_rx = commands.clone();
        let (change_tx, changes) = tokio::sync::mpsc::channel(4);
        let worker = match std::thread::Builder::new()
            .name("lumina-clipboard".to_owned())
            .spawn(move || run_worker(backend, interval, command_rx, change_tx))
        {
            Ok(handle) => Some(handle),
            Err(error) => {
                // The closed channels make the loop treat sync as unavailable.
                warn!("clipboard worker could not start: {error}");
                None
            }
        };
        Self {
            commands,
            changes,
            worker,
        }
    }

    /// Hand a viewer update to the worker; never blocks the caller.
    pub(crate) fn apply_from_viewer(&self, payload: ClipboardPayload) {
        self.commands.publish(payload);
    }

    /// Next host change; `None` once the worker stopped.
    pub(crate) async fn next_change(&mut self) -> Option<HostClipboardChange> {
        self.changes.recv().await
    }

    fn retire(&mut self) {
        self.commands.close();
        self.changes.close();
    }

    /// Retire this worker and join its native OS thread off the async runtime.
    pub(crate) async fn shutdown(&mut self) {
        self.retire();
        if let Some(handle) = self.worker.take() {
            match tokio::task::spawn_blocking(move || handle.join()).await {
                Ok(Ok(())) => {}
                Ok(Err(_)) => warn!("clipboard worker thread panicked during shutdown"),
                Err(error) => warn!("clipboard worker join task failed: {error}"),
            }
        }
    }
}

impl Drop for ClipboardWorker {
    fn drop(&mut self) {
        self.retire();
        // Never block a Tokio worker thread on a stalled native backend during
        // cancellation; orderly session exit joins via `shutdown().await`.
        self.worker.take();
    }
}

fn run_worker(
    mut backend: impl ClipboardBackend,
    interval: Duration,
    commands: Arc<ClipboardMailbox>,
    changes: tokio::sync::mpsc::Sender<HostClipboardChange>,
) {
    let is_active = || !commands.is_closed() && !changes.is_closed();
    let mut watch = HostClipboardWatch::default();
    watch.prime_if_active(&mut backend, is_active);
    let mut next_poll = Instant::now() + interval;
    loop {
        if !is_active() {
            return;
        }
        let pending =
            commands.wait_take_timeout(next_poll.saturating_duration_since(Instant::now()));
        if !is_active() {
            return;
        }
        if let Some(payload) = pending {
            watch.apply_from_viewer_if_active(&mut backend, &payload, is_active);
            continue;
        }
        next_poll = Instant::now() + interval;
        if let Some(change) = watch.poll_if_active(&mut backend, is_active)
            && (!is_active() || changes.blocking_send(change).is_err())
        {
            return;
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

pub(crate) fn apply_viewer_clipboard(
    message: &ControlMessage,
    clipboard: Option<&ClipboardWorker>,
    session_id: &str,
) {
    match message.parse_clipboard() {
        Ok(payload) => {
            if !payload.text.is_empty() {
                info!(
                    "clipboard updated from viewer ({} chars)",
                    payload.text.len()
                );
            }
            if payload.has_image() {
                let encoded_len = payload.image_base64.as_deref().map_or(0, str::len);
                info!("clipboard image queued from viewer ({encoded_len} base64 bytes)");
            }
            // Base64/image decoding and the clipboard write happen on the
            // native worker, which also remembers the update so it is not
            // echoed back.
            if let Some(worker) = clipboard {
                worker.apply_from_viewer(payload);
            }
            crate::audit::record_clipboard_sync(session_id, "to_host");
        }
        Err(error) => warn!("invalid clipboard payload: {error}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn oversized_clipboard_content_is_skipped_and_the_next_small_update_delivers() {
        let (sender, mut received) = tokio::sync::mpsc::channel(1);
        let sink = crate::control_transport::ControlSink::MemoryBounded(sender);
        let large_text =
            HostClipboardChange::Text("a".repeat(lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE));
        let large_image = HostClipboardChange::Image(
            ClipboardPayload::image(
                "image/png",
                &vec![0; lumina_transport::webrtc::MAX_SCTP_MESSAGE_SIZE],
            )
            .unwrap(),
        );
        for large in [large_text, large_image] {
            deliver_host_clipboard(&sink, "size-test", large)
                .await
                .unwrap();
            assert!(
                received.try_recv().is_err(),
                "an unsupported record never reaches the writer"
            );
        }
        deliver_host_clipboard(
            &sink,
            "size-test",
            HostClipboardChange::Text("small copy".into()),
        )
        .await
        .unwrap();
        assert_eq!(
            received
                .recv()
                .await
                .unwrap()
                .parse_clipboard()
                .unwrap()
                .text,
            "small copy"
        );
    }

    #[tokio::test]
    async fn a_stalled_image_write_delivers_the_latest_pending_image_then_text() {
        let (changes, receiver) = tokio::sync::watch::channel(None);
        let (written, mut received) = tokio::sync::mpsc::unbounded_channel();
        let gate = Arc::new(tokio::sync::Semaphore::new(0));
        let blocked = gate.clone();
        let relay = tokio::spawn(relay_host_clipboard(receiver, move |change| {
            let written = written.clone();
            let gate = blocked.clone();
            async move {
                written.send(change).unwrap();
                gate.acquire().await.unwrap().forget();
                Ok(())
            }
        }));
        let image = |bytes: &[u8]| {
            HostClipboardChange::Image(ClipboardPayload::image("image/png", bytes).unwrap())
        };
        let first = image(b"first");
        changes.send_replace(Some(first.clone()));
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(1), received.recv())
                .await
                .unwrap(),
            Some(first),
        );
        changes.send_replace(Some(image(b"superseded")));
        let newest = image(b"newest");
        changes.send_replace(Some(newest.clone()));
        gate.add_permits(1);
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(1), received.recv())
                .await
                .unwrap(),
            Some(newest)
        );
        let text = HostClipboardChange::Text("text after screenshot".into());
        changes.send_replace(Some(text.clone()));
        gate.add_permits(1);
        assert_eq!(
            tokio::time::timeout(Duration::from_secs(1), received.recv())
                .await
                .unwrap(),
            Some(text)
        );
        gate.add_permits(1);
        drop(changes);
        relay.await.unwrap().unwrap();
        assert!(received.recv().await.is_none());
    }

    #[tokio::test]
    async fn retired_host_clipboard_relay_cancels_a_pending_write() {
        let (messages, _receiver) = tokio::sync::mpsc::channel(1);
        let sink = crate::control_transport::ControlSink::MemoryBounded(messages.clone());
        messages
            .send(lumina_core::control::ControlMessage::clipboard(
                "block writer",
            ))
            .await
            .unwrap();
        let relay = HostClipboardRelay::new(sink, Arc::new(|| {}), "retired-clipboard".into());
        relay.publish(HostClipboardChange::Text("pending old session".into()));
        tokio::task::yield_now().await;
        let task = relay._task.0.abort_handle();
        drop(relay);
        tokio::time::timeout(Duration::from_secs(1), async {
            while !task.is_finished() {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        assert_eq!(messages.capacity(), 0, "no stale clipboard write completed");
    }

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
        text_reads: usize,
        image_reads: usize,
    }

    #[derive(Clone, Default)]
    struct FakeClipboard(Arc<parking_lot::Mutex<FakeState>>);

    impl ClipboardBackend for FakeClipboard {
        fn text(&mut self) -> Option<String> {
            let mut state = self.0.lock();
            state.text_reads += 1;
            state.text.clone()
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
    fn existing_host_text_is_primed_without_forwarding_then_real_copy_is_emitted() {
        let mut backend = FakeClipboard::default();
        backend.set_text("existing host clipboard");
        let mut watch = HostClipboardWatch::default();
        watch.prime(&mut backend);
        assert_eq!(watch.poll(&mut backend), None);
        backend.set_text("first real copy");
        assert_eq!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Text("first real copy".into()))
        );
    }

    #[test]
    fn existing_host_image_is_primed_without_encoding_then_real_copy_is_emitted() {
        let mut backend = FakeClipboard::default();
        backend.set_image(sample_image(5, 5));
        let mut watch = HostClipboardWatch::default();
        watch.prime(&mut backend);
        assert_eq!(watch.poll(&mut backend), None);
        assert_eq!(watch.png_encodes(), 0);
        backend.set_image(sample_image(6, 5));
        assert!(matches!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Image(_))
        ));
        assert_eq!(watch.png_encodes(), 1);
    }

    #[test]
    fn empty_host_clipboard_is_primed_without_losing_the_first_real_copy() {
        let mut backend = FakeClipboard::default();
        let mut watch = HostClipboardWatch::default();
        watch.prime(&mut backend);
        assert_eq!(watch.poll(&mut backend), None);
        backend.set_text("first real copy");
        assert_eq!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Text("first real copy".into()))
        );
    }

    #[test]
    fn worker_primes_before_applying_a_queued_viewer_update() {
        struct OrderedClipboard {
            primed: bool,
            applied: std::sync::mpsc::SyncSender<bool>,
        }
        impl ClipboardBackend for OrderedClipboard {
            fn text(&mut self) -> Option<String> {
                self.primed = true;
                Some("existing host content".into())
            }
            fn image(&mut self) -> Option<ImageData<'static>> {
                None
            }
            fn set_image(&mut self, _: ImageData<'static>) {}
            fn set_text(&mut self, _: &str) {
                self.applied.send(self.primed).unwrap();
            }
        }
        let (applied, observed) = std::sync::mpsc::sync_channel(1);
        let worker = ClipboardWorker::spawn_with(
            OrderedClipboard {
                primed: false,
                applied,
            },
            Duration::from_secs(1),
        );
        worker.apply_from_viewer(ClipboardPayload::text_only("viewer copy"));
        assert!(observed.recv_timeout(Duration::from_secs(2)).unwrap());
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

    #[test]
    fn copying_previous_content_after_switching_clipboard_format_is_a_change() {
        let mut backend = FakeClipboard::default();
        let mut watch = HostClipboardWatch::default();
        backend.set_text("first text");
        assert!(matches!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Text(_))
        ));
        let image = sample_image(5, 5);
        backend.set_image(image.clone());
        assert!(matches!(
            watch.poll(&mut backend),
            Some(HostClipboardChange::Image(_))
        ));
        backend.set_text("first text");
        assert!(
            matches!(watch.poll(&mut backend), Some(HostClipboardChange::Text(_))),
            "a previous text becomes new content after an image"
        );
        backend.set_image(image);
        assert!(
            matches!(
                watch.poll(&mut backend),
                Some(HostClipboardChange::Image(_))
            ),
            "a previous image becomes new content after text"
        );
        assert_eq!(watch.poll(&mut backend), None);
    }

    #[test]
    fn copying_previous_text_after_an_empty_clipboard_is_a_change() {
        let mut backend = FakeClipboard::default();
        let mut watch = HostClipboardWatch::default();
        backend.set_text("copy again");
        assert!(watch.poll(&mut backend).is_some());
        backend.0.lock().text = None;
        assert_eq!(watch.poll(&mut backend), None);
        backend.set_text("copy again");
        assert!(watch.poll(&mut backend).is_some());
    }

    #[tokio::test]
    async fn worker_thread_reports_changes_and_stops_with_its_owner() {
        let backend = FakeClipboard::default();
        let shared = backend.0.clone();
        let mut worker = ClipboardWorker::spawn_with(backend, Duration::from_millis(10));
        tokio::time::timeout(Duration::from_secs(2), async {
            while shared.lock().text_reads == 0 {
                tokio::task::yield_now().await;
            }
        })
        .await
        .expect("worker establishes its existing-clipboard baseline");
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
    fn a_busy_clipboard_backend_retains_only_the_latest_viewer_update() {
        struct HeldClipboard {
            started: std::sync::mpsc::SyncSender<()>,
            release: std::sync::mpsc::Receiver<()>,
            writes: Arc<parking_lot::Mutex<Vec<String>>>,
        }
        impl ClipboardBackend for HeldClipboard {
            fn text(&mut self) -> Option<String> {
                None
            }
            fn image(&mut self) -> Option<ImageData<'static>> {
                None
            }
            fn set_image(&mut self, _: ImageData<'static>) {}
            fn set_text(&mut self, text: &str) {
                if text == "held write" {
                    self.started.send(()).unwrap();
                    self.release.recv_timeout(Duration::from_secs(5)).unwrap();
                }
                self.writes.lock().push(text.into());
            }
        }
        let (started, observed) = std::sync::mpsc::sync_channel(1);
        let (release, held) = std::sync::mpsc::sync_channel(1);
        let writes = Arc::new(parking_lot::Mutex::new(Vec::new()));
        let worker = ClipboardWorker::spawn_with(
            HeldClipboard {
                started,
                release: held,
                writes: writes.clone(),
            },
            Duration::from_millis(10),
        );
        worker.apply_from_viewer(ClipboardPayload::text_only("held write"));
        observed.recv_timeout(Duration::from_secs(5)).unwrap();
        for index in 0..1000 {
            worker.apply_from_viewer(ClipboardPayload::text_only(format!("update {index}")));
        }
        release.send(()).unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        while writes.lock().len() < 2 && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(2));
        }
        drop(worker);
        assert_eq!(*writes.lock(), ["held write", "update 999"]);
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

    #[tokio::test]
    async fn busy_clipboard_backend_preserves_independent_latest_text_and_image_updates() {
        #[derive(Debug, PartialEq)]
        enum WriteOp {
            Text(String),
            Image(usize, usize),
        }
        struct HeldMixedClipboard {
            started: std::sync::mpsc::SyncSender<()>,
            release: std::sync::mpsc::Receiver<()>,
            writes: Arc<parking_lot::Mutex<Vec<WriteOp>>>,
        }
        impl ClipboardBackend for HeldMixedClipboard {
            fn text(&mut self) -> Option<String> {
                None
            }
            fn image(&mut self) -> Option<ImageData<'static>> {
                None
            }
            fn set_text(&mut self, text: &str) {
                if text == "held write" {
                    self.started.send(()).unwrap();
                    self.release.recv_timeout(Duration::from_secs(5)).unwrap();
                }
                self.writes.lock().push(WriteOp::Text(text.into()));
            }
            fn set_image(&mut self, image: ImageData<'static>) {
                self.writes
                    .lock()
                    .push(WriteOp::Image(image.width, image.height));
            }
        }
        let (started, observed) = std::sync::mpsc::sync_channel(1);
        let (release, held) = std::sync::mpsc::sync_channel(1);
        let writes = Arc::new(parking_lot::Mutex::new(Vec::new()));
        let mut worker = ClipboardWorker::spawn_with(
            HeldMixedClipboard {
                started,
                release: held,
                writes: writes.clone(),
            },
            Duration::from_secs(10),
        );
        worker.apply_from_viewer(ClipboardPayload::text_only("held write"));
        observed.recv_timeout(Duration::from_secs(5)).unwrap();

        let img1 = rgba_to_png(&sample_image(3, 3)).unwrap();
        let img2 = rgba_to_png(&sample_image(7, 5)).unwrap();
        worker.apply_from_viewer(ClipboardPayload::image("image/png", &img1).unwrap());
        worker.apply_from_viewer(ClipboardPayload::text_only("superseded text"));
        worker.apply_from_viewer(ClipboardPayload::image("image/png", &img2).unwrap());
        worker.apply_from_viewer(ClipboardPayload::text_only("latest text"));

        release.send(()).unwrap();
        tokio::time::timeout(Duration::from_secs(5), async {
            while writes.lock().len() < 3 {
                tokio::time::sleep(Duration::from_millis(2)).await;
            }
        })
        .await
        .expect("latest image and latest text both apply");
        worker.shutdown().await;
        assert_eq!(
            *writes.lock(),
            vec![
                WriteOp::Text("held write".into()),
                WriteOp::Image(7, 5),
                WriteOp::Text("latest text".into()),
            ]
        );
    }

    #[tokio::test]
    async fn retiring_worker_during_held_poll_skips_stale_change_and_joins_cleanly() {
        struct HeldPollClipboard {
            primed: bool,
            entered: std::sync::mpsc::SyncSender<()>,
            release: std::sync::mpsc::Receiver<()>,
            dropped: Arc<std::sync::atomic::AtomicBool>,
        }
        impl ClipboardBackend for HeldPollClipboard {
            fn text(&mut self) -> Option<String> {
                None
            }
            fn image(&mut self) -> Option<ImageData<'static>> {
                if !self.primed {
                    self.primed = true;
                    return None;
                }
                let _ = self.entered.send(());
                let _ = self.release.recv_timeout(Duration::from_secs(5));
                Some(sample_image(16, 16))
            }
            fn set_text(&mut self, _: &str) {}
            fn set_image(&mut self, _: ImageData<'static>) {}
        }
        impl Drop for HeldPollClipboard {
            fn drop(&mut self) {
                self.dropped
                    .store(true, std::sync::atomic::Ordering::Release);
            }
        }
        let (entered, observed) = std::sync::mpsc::sync_channel(1);
        let (release, held) = std::sync::mpsc::sync_channel(1);
        let dropped = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let mut worker = ClipboardWorker::spawn_with(
            HeldPollClipboard {
                primed: false,
                entered,
                release: held,
                dropped: dropped.clone(),
            },
            Duration::from_millis(5),
        );
        observed.recv_timeout(Duration::from_secs(5)).unwrap();

        let mut shutdown = tokio::spawn(async move {
            worker.shutdown().await;
            assert!(
                worker.next_change().await.is_none(),
                "retired worker never publishes a stale host update"
            );
        });
        tokio::time::sleep(Duration::from_millis(20)).await;
        assert!(
            !shutdown.is_finished(),
            "shutdown truthfully awaits the held native thread instead of detaching it"
        );
        release.send(()).unwrap();
        tokio::time::timeout(Duration::from_secs(5), &mut shutdown)
            .await
            .expect("shutdown completes after backend unblocks")
            .unwrap();
        assert!(
            dropped.load(std::sync::atomic::Ordering::Acquire),
            "native backend dropped cleanly on worker exit"
        );
    }
}
