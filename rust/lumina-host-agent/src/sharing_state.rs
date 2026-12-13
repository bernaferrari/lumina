//! Published readiness of the host's shared video service (state.json).

use std::path::PathBuf;
use std::sync::Arc;

use parking_lot::Mutex;
use tracing::warn;

/// Honest readiness of the shared capture/encode worker, published in the
/// sharing state file (state.json).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum VideoServiceState {
    /// Worker started; capture or encoder not yet proven.
    Initializing,
    /// Capture pipeline and encoder are open and frames flow.
    Ready,
    /// Worker stopped (open/encoder failure or panic) with a reason.
    Failed,
}

impl VideoServiceState {
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::Initializing => "initializing",
            Self::Ready => "ready",
            Self::Failed => "failed",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct VideoServiceStatus {
    pub(crate) state: VideoServiceState,
    pub(crate) reason: Option<String>,
}

impl VideoServiceStatus {
    #[cfg(test)]
    pub(crate) fn is_ready(&self) -> bool {
        matches!(self.state, VideoServiceState::Ready)
    }
    pub(crate) fn initializing() -> Self {
        Self {
            state: VideoServiceState::Initializing,
            reason: None,
        }
    }

    pub(crate) fn ready() -> Self {
        Self {
            state: VideoServiceState::Ready,
            reason: None,
        }
    }

    pub(crate) fn failed(reason: impl Into<String>) -> Self {
        Self {
            state: VideoServiceState::Failed,
            reason: Some(reason.into()),
        }
    }
}

/// Atomic writer of the sharing state file (state.json).
///
/// The file is rewritten by atomic rename when video status or viewer count
/// changes. `videoState` reports the honest
/// capture/encode readiness instead of implying the whole service is sharing
/// before the first frame could flow.
#[derive(Clone)]
pub(crate) struct SharingState {
    inner: Arc<SharingStateInner>,
}

struct SharingStateInner {
    path: Option<PathBuf>,
    /// Static fields captured once at startup: nearbyReady, pid, port,
    /// fingerprint. Kept for compatibility with existing consumers.
    base: serde_json::Value,
    video: Mutex<VideoServiceStatus>,
    publication: Mutex<()>,
    parent: Option<SharingState>,
    /// Authenticated sessions, including control-only sessions.
    viewers: std::sync::atomic::AtomicUsize,
    viewer_transition: Mutex<()>,
}

/// Holds one viewer in the published count; dropping it releases the seat.
pub(crate) struct ViewerPresence(Option<SharingState>);

impl ViewerPresence {
    pub(crate) fn finish(mut self, on_last_viewer: impl FnOnce()) {
        if let Some(root) = self.0.take() {
            root.retire_viewer(on_last_viewer);
        }
    }
}

impl Drop for ViewerPresence {
    fn drop(&mut self) {
        if let Some(root) = self.0.take() {
            root.retire_viewer(|| {});
        }
    }
}

impl SharingState {
    pub(crate) fn new(path: Option<PathBuf>, base: serde_json::Value) -> Self {
        let state = Self {
            inner: Arc::new(SharingStateInner {
                path,
                base,
                video: Mutex::new(VideoServiceStatus::initializing()),
                publication: Mutex::default(),
                parent: None,
                viewers: std::sync::atomic::AtomicUsize::new(0),
                viewer_transition: Mutex::default(),
            }),
        };
        state.publish();
        state
    }

    /// Whether video should be offered to newly admitted sessions. Video is
    /// offered while the worker is still initializing (subscribers simply
    /// wait for the first frame) and withheld once it has failed, leaving
    /// control-only sessions.
    pub(crate) fn video_offered(&self) -> bool {
        self.inner.video.lock().state != VideoServiceState::Failed
    }

    /// Encoder failures belong to the viewer. Successful encoded delivery can
    /// prove host readiness, but cannot override a shared capture failure.
    pub(crate) fn viewer(&self) -> Self {
        Self {
            inner: Arc::new(SharingStateInner {
                path: None,
                base: serde_json::json!({}),
                video: Mutex::new(VideoServiceStatus::initializing()),
                publication: Mutex::default(),
                parent: Some(self.clone()),
                viewers: std::sync::atomic::AtomicUsize::new(0),
                viewer_transition: Mutex::default(),
            }),
        }
    }

    /// Counts a watching viewer until the returned guard drops; `omarchy` and the
    /// desktop app read the count from state.json to show who is connected.
    pub(crate) fn presence(&self) -> ViewerPresence {
        let root = self.inner.parent.clone().unwrap_or_else(|| self.clone());
        {
            let _transition = root.inner.viewer_transition.lock();
            root.inner
                .viewers
                .fetch_add(1, std::sync::atomic::Ordering::AcqRel);
        }
        root.publish();
        ViewerPresence(Some(root))
    }

    fn retire_viewer(&self, on_last_viewer: impl FnOnce()) {
        {
            let _transition = self.inner.viewer_transition.lock();
            if self
                .inner
                .viewers
                .fetch_sub(1, std::sync::atomic::Ordering::AcqRel)
                == 1
            {
                on_last_viewer();
            }
        }
        self.publish();
    }

    /// Current video status snapshot (test- and rule-facing).
    pub(crate) fn video(&self) -> VideoServiceStatus {
        self.inner.video.lock().clone()
    }

    /// True once the capture/encode worker has proven readiness (test-facing).
    #[cfg(test)]
    pub(crate) fn video_ready(&self) -> bool {
        self.inner.video.lock().is_ready()
    }

    /// Update the video status and republish the state file on change.
    pub(crate) fn set_video(&self, next: VideoServiceStatus) {
        if next.state == VideoServiceState::Ready
            && let Some(parent) = &self.inner.parent
        {
            // Serialize with capture failure publication. Readiness from
            // another encoder must never erase that failure.
            let mut status = parent.inner.video.lock();
            if status.state != VideoServiceState::Failed && *status != next {
                *status = next.clone();
                drop(status);
                parent.publish();
            }
        }
        {
            let mut video = self.inner.video.lock();
            if *video == next {
                return;
            }
            *video = next;
        }
        self.publish();
    }

    fn publish(&self) {
        let Some(path) = &self.inner.path else {
            return;
        };
        // Take the snapshot within the publication lock so neither the staged
        // file nor an older snapshot can replace another writer's result.
        let _publication = self.inner.publication.lock();
        let mut document = self.inner.base.clone();
        {
            let video = self.inner.video.lock();
            document["serviceRunning"] = serde_json::Value::Bool(true);
            document["controlReady"] = serde_json::Value::Bool(true);
            document["videoState"] = serde_json::Value::String(video.state.as_str().to_owned());
            document["viewers"] = serde_json::json!(
                self.inner
                    .viewers
                    .load(std::sync::atomic::Ordering::Acquire)
            );
            if let Some(reason) = &video.reason {
                document["videoFailReason"] = serde_json::Value::String(reason.clone());
            }
        }
        #[cfg(target_os = "macos")]
        publish_mac_permissions(&mut document);
        let bytes = match serde_json::to_vec(&document) {
            Ok(bytes) => bytes,
            Err(error) => {
                warn!("failed to encode sharing state: {error}");
                return;
            }
        };
        let tmp = path.with_extension(format!("{}.tmp", std::process::id()));
        if let Err(error) = std::fs::write(&tmp, &bytes).and_then(|()| std::fs::rename(&tmp, path))
        {
            warn!("failed to update sharing state {}: {error}", path.display());
        }
    }
}

// Check the process actually capturing the screen and posting input. The
// desktop launcher may have a different macOS privacy identity. Neither
// preflight function requests access or opens a system prompt.
#[cfg(target_os = "macos")]
fn publish_mac_permissions(document: &mut serde_json::Value) {
    #[link(name = "CoreGraphics", kind = "framework")]
    unsafe extern "C" {
        fn CGPreflightScreenCaptureAccess() -> bool;
        fn CGPreflightPostEventAccess() -> bool;
    }
    // SAFETY: Both functions take no arguments, have no caller-owned
    // resources, and are available since macOS 10.15.
    let (screen, input) = unsafe {
        (
            CGPreflightScreenCaptureAccess(),
            CGPreflightPostEventAccess(),
        )
    };
    document["screenCaptureAllowed"] = serde_json::Value::Bool(screen);
    document["postEventsAllowed"] = serde_json::Value::Bool(input);
}
