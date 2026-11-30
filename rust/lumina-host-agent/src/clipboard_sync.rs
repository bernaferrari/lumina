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
mod tests;
