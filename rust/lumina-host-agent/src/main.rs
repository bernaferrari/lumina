mod audio_capture;
mod audio_playback;
mod audit;
mod capture_fanout;
mod clipboard_sync;
mod viewer_video;
// Keep the platform-independent parser tests available on every host; the
// Hyprland adapter is intentionally inactive outside Linux.
mod access_request;
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod companion;
mod companion_replay;
mod companion_snapshots;
mod control;
mod device_activity;
mod direct_viewers;
mod doctor;
mod encoder_runtime;
mod frame_analysis;
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod input_injection;
mod moq_control;
mod moq_publish;
mod output_mapping;
mod output_metadata;
mod power_action;
mod relay_host;
mod remote_cursor;
mod session_limits;
mod session_media;
mod stream_runtime;
mod trust_store;
mod update_guard;
mod vpn_tunnel;

mod webrtc_control;

use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant, SystemTime};

use base64::Engine;
use clap::{Parser, ValueEnum};
mod sharing_service;
use frame_analysis::FrameAnalysis;
use ipnet::IpNet;
use lumina_capture::pipeline::{CaptureConfig, CapturePipeline};
#[cfg(test)]
use lumina_capture::FrameDiffer;
use lumina_capture::{downscale_cpu_frame, CameraBackend, CameraConfig, CapturedFrame, DirtyRect};
use lumina_core::capabilities::VideoCodec;
use lumina_core::file_transfer::set_incoming_directory;
use lumina_core::protocol::VideoPacket;
use lumina_crypto::keys::KeyPair;
use lumina_crypto::{encrypt_video_packet, Encryptor, LABEL_VIDEO_S2C};
use lumina_encode::video::{
    EncodedVideoFrame, EncoderPreference, PendingOutput, VideoEncoderBackend, VideoEncoderConfig,
};
use lumina_encode::{compute_motion_diff, MotionMetrics};
use lumina_transport::quic::{QuicConfig, QuicServer};
use lumina_transport::relay::{RelayConfig, RelayConnector};
use lumina_transport::tls;
use parking_lot::Mutex;
use stream_runtime::StreamRuntimeConfig;
use tracing::{debug, info, warn};
use tracing_subscriber::EnvFilter;
use trust_store::{DeviceTrustStore, TrustedCredential};

const CAPTURE_RETRY_INTERVAL: Duration = Duration::from_secs(1);
/// Cadence of the independent per-session trust supervisor and of the
/// admission refresh: a revocation must take effect within roughly one
/// interval even while a session's video pump is parked on a stalled send.
const TRUST_CHECK_INTERVAL: Duration = Duration::from_secs(1);

/// After how many consecutive failures the capture worker reports the video
/// service as stopped with a reason (it keeps retrying regardless).
const CAPTURE_FAILURE_REPORT_AT: u32 = 5;

/// After how many consecutive encode failures the capture worker reports the
/// video service as failed with a reason (it keeps retrying regardless).
const ENCODE_FAILURE_REPORT_AT: u32 = 10;

/// Minimum spacing between viewer-driven reconfiguration attempts once one
/// has failed: the requested config keeps differing from the committed one,
/// and reopening the pipeline + encoder every frame would burn a core.
const RECONFIG_RETRY_INTERVAL: Duration = Duration::from_secs(1);

/// While the video service is failed and no viewer is subscribed, re-attempt
/// the full pipeline open on this cadence so a recovered display or encoder
/// brings video back without waiting for a new viewer to trip over the
/// corpse. Bounded work: one attempt per interval, none once recovered.
const RECOVERY_PROBE_INTERVAL: Duration = Duration::from_secs(5);

/// Honest readiness of the shared capture/encode worker, published in the
/// sharing state file (state.json).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum VideoServiceState {
    /// Worker started; capture or encoder not yet proven.
    Initializing,
    /// Capture pipeline and encoder are open and frames flow.
    Ready,
    /// Worker stopped (open/encoder failure or panic) with a reason.
    Failed,
}

impl VideoServiceState {
    fn as_str(self) -> &'static str {
        match self {
            Self::Initializing => "initializing",
            Self::Ready => "ready",
            Self::Failed => "failed",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct VideoServiceStatus {
    state: VideoServiceState,
    reason: Option<String>,
}

impl VideoServiceStatus {
    #[cfg(test)]
    fn is_ready(&self) -> bool {
        matches!(self.state, VideoServiceState::Ready)
    }
    fn initializing() -> Self {
        Self {
            state: VideoServiceState::Initializing,
            reason: None,
        }
    }

    fn ready() -> Self {
        Self {
            state: VideoServiceState::Ready,
            reason: None,
        }
    }

    fn failed(reason: impl Into<String>) -> Self {
        Self {
            state: VideoServiceState::Failed,
            reason: Some(reason.into()),
        }
    }
}

/// Atomic writer of the sharing state file (state.json).
///
/// The file is rewritten (private temp file + rename, same as startup) only
/// when the video status changes, so consumers that poll it never observe a
/// torn write and never miss a transition. `videoState` reports the honest
/// capture/encode readiness instead of implying the whole service is sharing
/// before the first frame could flow.
#[derive(Clone)]
struct SharingState {
    inner: Arc<SharingStateInner>,
}

struct SharingStateInner {
    path: Option<PathBuf>,
    /// Static fields captured once at startup: nearbyReady, pid, port,
    /// fingerprint. Kept for compatibility with existing consumers.
    base: serde_json::Value,
    video: Mutex<VideoServiceStatus>,
    parent: Option<SharingState>,
    /// Viewers watching right now; only the root state's count is published.
    viewers: std::sync::atomic::AtomicUsize,
}

/// Holds one viewer in the published count; dropping it releases the seat.
pub(crate) struct ViewerPresence(SharingState);

impl Drop for ViewerPresence {
    fn drop(&mut self) {
        self.0
            .inner
            .viewers
            .fetch_sub(1, std::sync::atomic::Ordering::AcqRel);
        self.0.publish();
    }
}

impl SharingState {
    fn new(path: Option<PathBuf>, base: serde_json::Value) -> Self {
        let state = Self {
            inner: Arc::new(SharingStateInner {
                path,
                base,
                video: Mutex::new(VideoServiceStatus::initializing()),
                parent: None,
                viewers: std::sync::atomic::AtomicUsize::new(0),
            }),
        };
        state.publish();
        state
    }

    /// Whether video should be offered to newly admitted sessions. Video is
    /// offered while the worker is still initializing (subscribers simply
    /// wait for the first frame) and withheld once it has failed, leaving
    /// control-only sessions.
    fn video_offered(&self) -> bool {
        self.inner.video.lock().state != VideoServiceState::Failed
    }

    /// Encoder failures belong to the viewer. Successful encoded delivery can
    /// prove host readiness, but cannot override a shared capture failure.
    fn viewer(&self) -> Self {
        Self {
            inner: Arc::new(SharingStateInner {
                path: None,
                base: serde_json::json!({}),
                video: Mutex::new(VideoServiceStatus::initializing()),
                parent: Some(self.clone()),
                viewers: std::sync::atomic::AtomicUsize::new(0),
            }),
        }
    }

    /// Counts a watching viewer until the returned guard drops; `omarchy` and the
    /// desktop app read the count from state.json to show who is connected.
    pub(crate) fn presence(&self) -> ViewerPresence {
        let root = self.inner.parent.clone().unwrap_or_else(|| self.clone());
        root.inner
            .viewers
            .fetch_add(1, std::sync::atomic::Ordering::AcqRel);
        root.publish();
        ViewerPresence(root)
    }

    /// Current video status snapshot (test- and rule-facing).
    fn video(&self) -> VideoServiceStatus {
        self.inner.video.lock().clone()
    }

    /// True once the capture/encode worker has proven readiness (test-facing).
    #[cfg(test)]
    fn video_ready(&self) -> bool {
        self.inner.video.lock().is_ready()
    }

    /// Update the video status and republish the state file on change.
    fn set_video(&self, next: VideoServiceStatus) {
        if next.state == VideoServiceState::Ready {
            if let Some(parent) = &self.inner.parent {
                // Serialize with capture failure publication. Readiness from
                // another encoder must never erase that failure.
                let mut status = parent.inner.video.lock();
                if status.state != VideoServiceState::Failed && *status != next {
                    *status = next.clone();
                    drop(status);
                    parent.publish();
                }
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
        let mut document = self.inner.base.clone();
        {
            let video = self.inner.video.lock();
            document["serviceRunning"] = serde_json::Value::Bool(true);
            document["controlReady"] = serde_json::Value::Bool(true);
            document["videoState"] = serde_json::Value::String(video.state.as_str().to_owned());
            document["viewers"] = serde_json::json!(self
                .inner
                .viewers
                .load(std::sync::atomic::Ordering::Acquire));
            if let Some(reason) = &video.reason {
                document["videoFailReason"] = serde_json::Value::String(reason.clone());
            }
        }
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

/// Repeated failures to open the requested display never re-target another
/// output: the worker keeps retrying the SAME output identity and only an
/// explicit viewer selection re-targets. Past the threshold, the video
/// service is reported stopped with the underlying error.
fn capture_open_failure_status(
    failures: u32,
    display: usize,
    error: &str,
) -> Option<VideoServiceStatus> {
    (failures >= CAPTURE_FAILURE_REPORT_AT).then(|| {
        VideoServiceStatus::failed(format!(
            "selected display unavailable (display {display}: {error})"
        ))
    })
}

/// Readiness rule for the shared capture/encode worker: `ready` means
/// encoded output was actually produced and delivered — never merely that
/// the encoder opened. One delivered frame is the bound (the smallest count
/// for which the claim is true); a frame that only fed the encoder's
/// one-frame lookahead (zero packets) leaves the current status untouched.
fn video_status_after_encode(
    current: VideoServiceStatus,
    delivered_packets: usize,
) -> VideoServiceStatus {
    if delivered_packets > 0 {
        VideoServiceStatus::ready()
    } else {
        current
    }
}

/// Map a capture worker termination to the published video status. The
/// encode loop never returns normally, so any exit — clean return, startup
/// error, or panic caught at the thread boundary — means video is down
/// while control-only sessions keep working.
fn capture_worker_exit_status(
    outcome: std::thread::Result<Result<(), String>>,
) -> VideoServiceStatus {
    match outcome {
        Ok(Ok(())) => VideoServiceStatus::failed("capture worker exited unexpectedly"),
        Ok(Err(reason)) => VideoServiceStatus::failed(reason),
        Err(payload) => VideoServiceStatus::failed(format!(
            "capture worker panicked: {}",
            panic_message(payload.as_ref())
        )),
    }
}

fn panic_message(payload: &(dyn std::any::Any + Send)) -> String {
    if let Some(message) = payload.downcast_ref::<&'static str>() {
        (*message).to_owned()
    } else if let Some(message) = payload.downcast_ref::<String>() {
        message.clone()
    } else {
        "unknown panic payload".to_owned()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum StaticCaptureAction {
    Encode,
    FlushPending,
    Skip,
}

/// The capture/encode loop's encode-attempt bookkeeping.
///
/// `FrameAnalysis::diff` adopts every capture as its comparison baseline
/// BEFORE the encode of that capture runs. When an encode then fails, the
/// baseline describes a frame the viewer never received: if the desktop
/// stays unchanged from there on, every later capture compares as static,
/// the skip branches never re-attempt, and the viewer keeps the last
/// delivered frame forever — with readiness retained and the failure
/// streak frozen, because no second attempt ever happens to grow it.
///
/// Every failed encode therefore owes a retry that cannot be skipped away:
///
/// - [`Self::note_encode_failure`] invalidates the differ baseline (the
///   next identical capture compares as fully dirty), forces the retry to
///   be encoded as a keyframe — a fresh reference after the dropped frame —
///   and sets the owed flag that both skip decisions consult before any
///   skip, for every backend. That explicitly includes the
///   `pending_output() == None` encoders, which have no flush budget that
///   would otherwise force the issue.
/// - The retry happens on the very next captured frame at the normal frame
///   pacing (the failure branch already sleeps exactly one frame interval).
/// - The consecutive-failure streak is kept, so a persistent failure still
///   crosses [`ENCODE_FAILURE_REPORT_AT`] and reports the video service as
///   failed while the worker keeps retrying.
#[derive(Debug)]
struct EncodeRetryState {
    /// Encode the next attempt as a keyframe.
    force_keyframe: bool,
    /// A previously failed encode still owes the viewer its frame.
    owed: bool,
    /// Consecutive failed encode attempts.
    failures: u32,
}

impl EncodeRetryState {
    /// Fresh loop start, and every committed pipeline replacement: the
    /// first frame of a pipeline is always a keyframe baseline and owes
    /// nothing.
    fn fresh_pipeline() -> Self {
        Self {
            force_keyframe: true,
            owed: false,
            failures: 0,
        }
    }

    fn note_encode_failure(&mut self, differ: &mut FrameAnalysis) {
        self.failures = self.failures.saturating_add(1);
        differ.reset();
        self.force_keyframe = true;
        self.owed = true;
    }

    /// The encode call itself succeeded (even if the one-frame lookahead
    /// has not released its packet yet): the streak and any owed retry
    /// clear, and later frames follow the normal skip rules again.
    fn note_encode_success(&mut self) {
        self.failures = 0;
        self.force_keyframe = false;
        self.owed = false;
    }
}

fn static_capture_action(
    force_keyframe: bool,
    dirty_empty: bool,
    pending_output: PendingOutput,
    encode_retry_owed: bool,
) -> StaticCaptureAction {
    if force_keyframe || encode_retry_owed || !dirty_empty {
        StaticCaptureAction::Encode
    } else if pending_output.can_flush() {
        StaticCaptureAction::FlushPending
    } else {
        StaticCaptureAction::Skip
    }
}

/// Stamps the shared idle-healthy signal ([`AtomicU64`] of UNIX millis) at
/// the moment the capture/encode loop takes a DELIBERATE skip branch:
/// capture succeeded, the desktop is unchanged, and the encode is skipped
/// on purpose. Called on the exact static-skip branch, never on encode,
/// flush, capture-failure, or
/// encode-failure paths — the control loop relays a fresh stamp to viewers
/// as [`lumina_core::control::MSG_DESKTOP_IDLE`] so their video-health
/// policy can say "idle but healthy" instead of "interrupted".
fn note_deliberate_capture_skip(idle_signal: &AtomicU64, now_ms: u64) {
    idle_signal.store(now_ms, Ordering::Relaxed);
}

/// The capture/encoder configuration the capture/encode loop is currently
/// committed to. A viewer-driven reconfiguration swaps this **atomically**:
/// the replacement pipeline and encoder are both opened first, and all
/// fields (plus the objects they describe) switch together or not at all.
/// On a failed reopen the struct keeps describing the OLD pipeline, so the
/// published config never lies about what is streaming, and the still-pending
/// request retries on the [`RECONFIG_RETRY_INTERVAL`] cadence.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ActivePipeline {
    display: usize,
    max_width: u32,
    max_height: u32,
    bitrate_kbps: u32,
    fps: u32,
    matrix: lumina_encode::yuv::ColorMatrix,
}

impl ActivePipeline {
    fn differs_from(
        &self,
        display: usize,
        max_width: u32,
        max_height: u32,
        bitrate_kbps: u32,
        fps: u32,
        matrix: lumina_encode::yuv::ColorMatrix,
    ) -> bool {
        self.display != display
            || self.max_width != max_width
            || self.max_height != max_height
            || self.bitrate_kbps != bitrate_kbps
            || self.fps != fps
            || self.matrix != matrix
    }
}

/// Pure reconfiguration decision: which config is committed after a
/// reconfiguration attempt. A successful replacement open commits the
/// requested config; a failed one keeps the previous config (and with it the
/// previous encoder — the two are only ever swapped together).
fn reconfig_decision(
    requested: &ActivePipeline,
    active: &ActivePipeline,
    opened: bool,
) -> ActivePipeline {
    if opened {
        *requested
    } else {
        *active
    }
}

/// Consecutive-encode-failure threshold crossing, mirroring
/// [`capture_open_failure_status`]: below the threshold the worker keeps
/// trying silently; at it the video service is reported failed with the
/// underlying error.
fn encode_failure_status(encode_failures: u32, error: &str) -> Option<VideoServiceStatus> {
    (encode_failures >= ENCODE_FAILURE_REPORT_AT)
        .then(|| VideoServiceStatus::failed(format!("video encode failed repeatedly ({error})")))
}

/// A pending viewer-driven reconfiguration is retried at most once per
/// [`RECONFIG_RETRY_INTERVAL`], and only while the request still differs
/// from the committed config.
fn reconfig_retry_due(config_differs: bool, since_last_attempt: Duration) -> bool {
    config_differs && since_last_attempt >= RECONFIG_RETRY_INTERVAL
}

/// While the worker is failed, the idle loop (zero video subscribers)
/// re-attempts the full pipeline open once per [`RECOVERY_PROBE_INTERVAL`].
/// A healthy or initializing worker never probes.
fn recovery_probe_due(video_failed: bool, since_last_probe: Duration) -> bool {
    video_failed && since_last_probe >= RECOVERY_PROBE_INTERVAL
}

/// Monotonic counter for direct-QUIC session ids used in audit records.
static SESSION_ID: AtomicU64 = AtomicU64::new(1);

fn next_session_id() -> String {
    format!("sess-{}", SESSION_ID.fetch_add(1, Ordering::Relaxed))
}

fn read_private_credential(path: &std::path::Path) -> anyhow::Result<String> {
    use std::io::Read as _;
    let before = std::fs::symlink_metadata(path)?;
    if !before.is_file() || before.file_type().is_symlink() {
        anyhow::bail!("credential file must be a regular private file");
    }
    let file = std::fs::File::open(path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::{MetadataExt, PermissionsExt};
        let opened = file.metadata()?;
        if before.dev() != opened.dev()
            || before.ino() != opened.ino()
            || opened.permissions().mode() & 0o077 != 0
        {
            anyhow::bail!("credential file must be unchanged and private (mode 0600)");
        }
    }
    let mut bytes = Vec::new();
    file.take(4_097).read_to_end(&mut bytes)?;
    if bytes.len() > 4_096 {
        anyhow::bail!("credential file is empty or too large");
    }
    let credential = String::from_utf8(bytes)?.trim().to_owned();
    if credential.is_empty() {
        return Err(anyhow::anyhow!("credential file is empty or too large"));
    }
    Ok(credential)
}

pub(crate) fn generate_device_credential() -> anyhow::Result<String> {
    // KeyPair generation supplies fresh cryptographic randomness without
    // exposing a private key. The public encoding is used only as a high
    // entropy opaque access credential and is stored in the private trust file.
    Ok(KeyPair::generate()?.public_key_base64())
}

fn export_pairing_profile(
    args: &Args,
    identity: &tls::SelfSigned,
    device_trust: &mut DeviceTrustStore,
) -> anyhow::Result<()> {
    let path = args
        .export_pairing
        .as_ref()
        .ok_or_else(|| anyhow::anyhow!("Missing pairing output path"))?;
    if let Some(relay_id) = args.relay_device_id.as_deref() {
        if relay_id.len() != 9 || !relay_id.bytes().all(|byte| byte.is_ascii_digit()) {
            anyhow::bail!("Invalid relay routing id; expected the relay's 9-digit device code");
        }
    }
    let address = args
        .advertise_address
        .as_deref()
        .ok_or_else(|| anyhow::anyhow!("--advertise-address is required with --export-pairing"))?;
    let device_id = args.pairing_device_id.as_deref().ok_or_else(|| {
        anyhow::anyhow!("Create an independent pairing with --pairing-device-id; old shared credentials cannot connect.")
    })?;
    let relay_url = args
        .relay
        .as_deref()
        .map(validate_pairing_relay)
        .transpose()?;
    let routing_password = args
        .relay_routing_password_file
        .as_deref()
        .map(read_private_credential)
        .transpose()?;
    if (relay_url.is_some() || routing_password.is_some()) && args.relay_device_id.is_none() {
        anyhow::bail!("Relay pairing needs its registered --relay-device-id");
    }
    if routing_password.is_some() && relay_url.is_none() {
        anyhow::bail!("Relay routing credentials need --relay for the pairing destination");
    }
    if routing_password.as_ref().is_some_and(|password| {
        password.len() > 512 || !password.bytes().all(|byte| byte.is_ascii_graphic())
    }) {
        anyhow::bail!("Relay routing credential is invalid or too large");
    }
    let credential = generate_device_credential()?;
    let device_name = args
        .pairing_device_name
        .as_deref()
        .unwrap_or("Paired device");
    let mut scopes = vec![
        "view".to_owned(),
        "input".to_owned(),
        "clipboard".to_owned(),
        "file_transfer".to_owned(),
    ];
    scopes.extend(pairing_companion_scopes(
        args.allow_app_launch,
        args.allow_theme,
        args.allow_system,
    ));
    device_trust.enroll(device_id, device_name, &credential, &scopes)?;
    let mut payload = serde_json::json!({"version":1,"name":args.host_name,"address":address,"certificate":base64::engine::general_purpose::STANDARD.encode(identity.cert().as_ref()),"credential":credential});
    if let Some(relay_id) = args.relay_device_id.as_deref() {
        payload["relayDeviceId"] = serde_json::Value::String(relay_id.to_owned());
    }
    if let Some(relay_url) = relay_url {
        payload["relayUrl"] = serde_json::Value::String(relay_url);
    }
    if let Some(password) = routing_password {
        payload["relayRoutingPassword"] = serde_json::Value::String(password);
    }
    payload["deviceId"] = serde_json::Value::String(device_id.to_owned());
    payload["deviceName"] = serde_json::Value::String(device_name.to_owned());
    payload["permissions"] = serde_json::to_value(&scopes)?;
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    // Create privately from the first byte; never follow an existing temp symlink.
    let tmp = path.with_extension(format!("{}.tmp", std::process::id()));
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut output = options.open(&tmp)?;
    use std::io::Write as _;
    let direct_only = payload.get("relayDeviceId").is_none();
    if direct_only {
        // Pairing v2: the certificate's SHA-256 fingerprint instead of the certificate
        // itself, and plain query fields instead of base64 JSON, so the QR code stays
        // small enough to scan from across a desk.
        let hex = lumina_crypto::cert_fingerprint_hex(identity.cert().as_ref());
        let fingerprint = (0..hex.len() / 2)
            .map(|index| u8::from_str_radix(&hex[index * 2..index * 2 + 2], 16))
            .collect::<Result<Vec<u8>, _>>()?;
        let field = |value: &str| {
            url::form_urlencoded::byte_serialize(value.as_bytes()).collect::<String>()
        };
        writeln!(
            output,
            "lumina://pair?n={}&a={}&f={}&c={}&d={}&p={}",
            field(&args.host_name),
            field(address),
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&fingerprint),
            field(&credential),
            field(device_id),
            field(&scopes.join(",")),
        )?;
    } else {
        writeln!(
            output,
            "lumina://host?data={}",
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload)?)
        )?;
    }
    output.sync_all()?;
    std::fs::rename(tmp, path)?;
    println!("Pairing profile written to {}", path.display());
    Ok(())
}

fn validate_pairing_relay(raw: &str) -> anyhow::Result<String> {
    if raw.len() > 2_048 {
        anyhow::bail!("Relay address is too large");
    }
    let url = url::Url::parse(raw).map_err(|_| anyhow::anyhow!("Relay address is invalid"))?;
    let loopback = match url.host() {
        Some(url::Host::Domain("localhost")) => true,
        Some(url::Host::Ipv4(address)) => address.is_loopback(),
        Some(url::Host::Ipv6(address)) => address.is_loopback(),
        _ => false,
    };
    if url.host().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !(url.scheme() == "https" || (url.scheme() == "http" && loopback))
    {
        anyhow::bail!("Use an HTTPS relay address, or loopback HTTP for local development");
    }
    Ok(url.to_string())
}

/// Application hosts may bind before their first pairing, but have no
/// anonymous candidate. The bare loopback CLI remains a development tool.
fn anonymous_development_allowed(args: &Args, store: &DeviceTrustStore) -> anyhow::Result<bool> {
    let unconfigured = store.list().next().is_none();
    let anonymous = !args.require_pairing && unconfigured;
    if anonymous && !args.bind.ip().is_loopback() {
        anyhow::bail!("Pairing is required for a network listener. Use --require-pairing and export a viewer profile with --pairing-device-id; anonymous development is limited to loopback.");
    }
    if args.moq_relay.is_some() && !anonymous {
        anyhow::bail!("Paired sharing uses per-device QUIC or WebRTC. Shared MoQ publication does not support paired device authorization; remove --moq-relay.");
    }
    Ok(anonymous)
}

/// Monotonic-ish wall-clock milliseconds since UNIX epoch. Used for session
/// timeout bookkeeping (minute-granularity policies); falls back to 0 if the
/// clock is before the epoch (only possible on misconfigured systems).
pub(crate) fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(SystemTime::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

/// Companion-capability scopes a pairing export includes: exactly the ones
/// the host operator enabled via `--allow-app-launch` / `--allow-theme` /
/// `--allow-system`. Disabled capabilities stay absent, so a paired device
/// can never widen them later — the host-side permission intersection
/// remains the authority even for exports made while enabled.
fn pairing_companion_scopes(
    allow_app_launch: bool,
    allow_theme: bool,
    allow_system: bool,
) -> Vec<String> {
    [
        (allow_app_launch, "app_launch"),
        (allow_theme, "theme"),
        (allow_system, "system"),
    ]
    .into_iter()
    .filter(|(enabled, _)| *enabled)
    .map(|(_, scope)| scope.to_owned())
    .collect()
}

/// Whether a viewer address is allowed to open a direct session. An empty
/// allow-list permits any source (the default, backward-compatible behavior).
fn ip_allowed(addr: IpAddr, allow: &[IpNet]) -> bool {
    allow.is_empty() || allow.iter().any(|net| net.contains(&addr))
}

/// Reason string for the first satisfied timeout policy, or `None` when the
/// session is still within both limits. Durations are expressed in milliseconds;
/// `None` means the policy is disabled (unlimited).
pub(crate) fn check_session_timeouts(
    session_start_millis: u64,
    last_input_millis: u64,
    max_session_millis: Option<u64>,
    idle_timeout_millis: Option<u64>,
) -> Option<&'static str> {
    let now = now_millis();
    if let Some(max) = max_session_millis {
        if now.saturating_sub(session_start_millis) >= max {
            return Some("max_session_exceeded");
        }
    }
    if let Some(idle) = idle_timeout_millis {
        if now.saturating_sub(last_input_millis) >= idle {
            return Some("idle_timeout");
        }
    }
    None
}

#[derive(Debug, Clone, Copy, ValueEnum)]
enum HostCodec {
    Av1,
    Vp9,
    Vp8,
    H264,
    H265,
}

impl From<HostCodec> for VideoCodec {
    fn from(value: HostCodec) -> Self {
        match value {
            HostCodec::Av1 => VideoCodec::Av1,
            HostCodec::Vp9 => VideoCodec::Vp9,
            HostCodec::Vp8 => VideoCodec::Vp8,
            HostCodec::H264 => VideoCodec::H264,
            HostCodec::H265 => VideoCodec::H265,
        }
    }
}

/// What the host streams to viewers.
#[derive(Debug, Clone, Copy, ValueEnum, PartialEq, Eq)]
enum Source {
    /// Capture and stream the display (default).
    Screen,
    /// Capture and stream a system camera.
    Camera,
}

/// Cursor presentation is independent of the screen encoder.
#[derive(Debug, Clone, Copy, ValueEnum, PartialEq, Eq)]
enum CursorMode {
    /// Include the host cursor where the capture backend supports it.
    Embedded,
    /// Omit the cursor from video; the viewer uses its immediate local pointer.
    /// Host cursor shapes and other viewers' pointer positions are not shown.
    Local,
}

#[derive(Parser)]
#[command(
    name = "lumina-host-agent",
    version = env!("CARGO_PKG_VERSION"),
    about = "Share this computer with Lumina",
    before_help = "Start here:\n  lumina-host-agent doctor          Check this machine; changes nothing (--json for scripts)\n  lumina-host-agent share start     Share in the background (systemd --user)\n  lumina-host-agent share pair      Pair a new viewer\n  lumina-host-agent share status    See what is running\n  lumina-host-agent share stop      Stop, keeping paired devices\n  lumina-host-agent companion       Phone controls for Omarchy, alongside Sunshine\n\nThe options below run the host in the foreground, for advanced setups.",
    after_help = "Examples:\n  Phone controls for an Omarchy desktop, alongside Sunshine:\n    lumina-host-agent companion --allow-theme\n  Share over Tailscale only:\n    lumina-host-agent --bind 100.64.0.10:4433 --no-nearby\n  A lighter stream for a slow link:\n    lumina-host-agent --fps 30 --bitrate-kbps 4000 --max-width 1280 --max-height 720"
)]
struct Args {
    /// Inspect Linux host prerequisites without starting capture or opening a listener.
    #[arg(long, hide = true)]
    doctor: bool,

    /// Verify CPU H.264 with synthetic pixels, without capture, identity or a listener.
    #[arg(long, hide = true)]
    probe_cpu_encoder: bool,

    /// Run semantic desktop controls alongside Sunshine, without capture or encoding.
    #[arg(long, conflicts_with_all = ["audio", "moq_relay", "relay"], hide = true)]
    companion_only: bool,

    /// Print the diagnostic report as JSON (requires --doctor).
    #[arg(long, requires = "doctor", hide = true)]
    doctor_json: bool,

    /// Address and UDP port to listen on.
    #[arg(long, default_value = "0.0.0.0:4433", help_heading = "Network")]
    bind: SocketAddr,

    /// Opt into the experimental bounded FEC media path for development acceptance.
    #[arg(long, hide = true)]
    experimental_video_datagrams: bool,

    /// Do not announce this host on the local network. Direct connections still work.
    #[arg(long, help_heading = "Network")]
    no_nearby: bool,

    /// Start sharing safely before enrollment; only independently paired
    /// devices may authenticate. Never enables anonymous development mode.
    #[arg(long, help_heading = "Identity and pairing")]
    require_pairing: bool,

    #[arg(long, hide = true)]
    sharing_state: Option<PathBuf>,

    /// Relay server URL, for connections that cannot reach this computer directly.
    #[arg(long, help_heading = "Relay")]
    relay: Option<String>,

    /// This computer's 9-digit ID on the relay.
    #[arg(long, help_heading = "Relay")]
    relay_device_id: Option<String>,

    /// Relay credential. Prefer --relay-device-token-file, which keeps it out of the process list.
    #[arg(long, help_heading = "Relay")]
    relay_device_token: Option<String>,

    /// Read the relay credential from a protected file.
    #[arg(long, conflicts_with = "relay_device_token", help_heading = "Relay")]
    relay_device_token_file: Option<PathBuf>,

    /// Private relay routing password. Used only by routing and pairing
    /// metadata; it never authenticates an endpoint or derives media keys.
    #[arg(long, help_heading = "Relay")]
    relay_routing_password_file: Option<PathBuf>,

    /// Stable identifier for this computer.
    #[arg(
        long,
        default_value = "lumina-host",
        help_heading = "Identity and pairing"
    )]
    host_id: String,

    /// Highest frame rate to stream.
    #[arg(long, default_value = "60", help_heading = "Picture and sound")]
    fps: u32,

    /// Target video bitrate in kilobits per second.
    #[arg(long, default_value = "12000", help_heading = "Picture and sound")]
    bitrate_kbps: u32,

    /// Largest picture width to stream; larger displays are scaled down.
    #[arg(long, default_value = "1920", help_heading = "Picture and sound")]
    max_width: u32,

    /// Largest picture height to stream; larger displays are scaled down.
    #[arg(long, default_value = "1080", help_heading = "Picture and sound")]
    max_height: u32,

    /// Capture and encoder metadata currently support SDR sRGB only.
    #[arg(long, default_value = "SRGB", value_parser = ["SRGB", "srgb"], help_heading = "Picture and sound")]
    color_space: String,

    /// Display to share, by index (see --doctor).
    #[arg(long, default_value = "0", help_heading = "Picture and sound")]
    display: usize,

    /// Stream source: screen (default) or camera.
    #[arg(long, value_enum, default_value_t = Source::Screen, help_heading = "Picture and sound")]
    source: Source,

    /// Cursor presentation. Local avoids a delayed video cursor on desktop
    /// viewers; embedded also shows the host pointer to touch/watch-only viewers.
    #[arg(long, value_enum, default_value_t = CursorMode::Embedded, help_heading = "Picture and sound")]
    cursor_mode: CursorMode,

    /// Encoder acceleration. Auto tries hardware with same-codec CPU fallback;
    /// cpu never opens a GPU encoder; gpu reports an error if unavailable.
    #[arg(long, default_value = "auto", value_parser = ["auto", "cpu", "gpu"], help_heading = "Picture and sound")]
    encoder: String,

    /// Camera device index when `--source camera` (0 = default camera).
    #[arg(long, default_value = "0", help_heading = "Picture and sound")]
    camera_index: usize,

    /// rav1e speed 0 (best quality) – 10 (fastest). Default 10 for interactive remote desktop.
    #[arg(long, default_value = "10", help_heading = "Picture and sound")]
    speed_preset: u8,
    /// Video codec: AV1 (default, motion-adaptive rav1e), VP9, VP8, H264, or H265.
    /// H264 also supports CPU encode with linux-software-h264. Hardware paths
    /// use VideoToolbox on macOS, Media Foundation on Windows, or VAAPI on
    /// Linux with --features linux-vaapi. Unavailable encoders report an error.
    #[arg(long, value_enum, default_value_t = HostCodec::Av1, help_heading = "Picture and sound")]
    codec: HostCodec,

    /// Where to write this computer's public certificate for viewers to check.
    #[arg(
        long,
        default_value = "config/host-cert.der",
        help_heading = "Identity and pairing"
    )]
    cert_out: PathBuf,

    /// Directory containing the persistent host certificate and private key.
    #[arg(
        long,
        default_value = "config/host-identity",
        help_heading = "Identity and pairing"
    )]
    identity_dir: PathBuf,

    /// Atomic per-device trust record store. Missing stores migrate the legacy
    /// device-password-file into the reserved `legacy` record.
    #[arg(
        long,
        default_value = "config/host-identity/device-trust.json",
        help_heading = "Identity and pairing"
    )]
    trust_store: PathBuf,

    /// Write a local 0600 pairing profile and exit before starting the host.
    #[arg(long, help_heading = "Identity and pairing")]
    export_pairing: Option<PathBuf>,

    /// Add a new independently revocable device record. Required for export.
    #[arg(long, help_heading = "Identity and pairing")]
    pairing_device_id: Option<String>,

    /// Readable name for the device being paired.
    #[arg(long, help_heading = "Identity and pairing")]
    pairing_device_name: Option<String>,

    /// Revoke one device record and exit without starting the host.
    #[arg(long, help_heading = "Identity and pairing")]
    revoke_device: Option<String>,

    /// Delete one device record and exit without starting the host.
    #[arg(long, help_heading = "Identity and pairing")]
    delete_device: Option<String>,

    /// Rotate one device credential and exit. The new credential is printed
    /// once; pass --rotation-credential-file to avoid putting it in argv.
    #[arg(long, help_heading = "Identity and pairing")]
    rotate_device: Option<String>,

    /// Write the rotated credential to this file instead of printing it.
    #[arg(long, help_heading = "Identity and pairing")]
    rotation_credential_file: Option<PathBuf>,

    /// Explicit address placed in exported pairing profiles.
    #[arg(long, help_heading = "Network")]
    advertise_address: Option<String>,

    /// Name viewers see for this computer. Defaults to its hostname.
    #[arg(
        long,
        default_value_t = default_host_name(),
        help_heading = "Identity and pairing"
    )]
    host_name: String,

    /// Don't let devices that aren't paired ask the person at this computer to connect.
    #[arg(long, help_heading = "Session rules")]
    no_ask_to_connect: bool,

    /// Action when the viewer disconnects: none, lock, sleep, shutdown. None by default:
    /// a locked screen can't be captured, so a dropped connection would lock you out.
    #[arg(long, default_value = "none", help_heading = "Session rules")]
    on_disconnect: String,

    /// Inspect or migrate old credentials; retained records cannot authenticate.
    #[arg(long, hide = true)]
    device_password: Option<String>,

    /// Read an old migration credential; it cannot authenticate an endpoint.
    #[arg(long, hide = true, conflicts_with = "device_password")]
    device_password_file: Option<PathBuf>,

    /// Capture and stream system audio to viewers (off by default).
    #[arg(long, default_value_t = false, help_heading = "Picture and sound")]
    audio: bool,

    /// MoQT relay URL for Media over QUIC (e.g. `https://127.0.0.1:4443/`). Requires `moq-relay-ietf` listening.
    #[arg(long, help_heading = "Relay")]
    moq_relay: Option<String>,
    /// Maximum simultaneous viewers per transport (direct QUIC or relay). 0 disables new viewers.
    #[arg(long, default_value_t = relay_host::DEFAULT_MAX_VIEWERS, help_heading = "Network")]
    max_viewers: usize,

    /// Path to a SQLite file for structured audit logging of security-relevant
    /// events (viewer connect/disconnect, auth, transfers, clipboard, input).
    /// Omit to disable persistence (events are still emitted via tracing).
    #[arg(long, help_heading = "Session rules")]
    audit_log: Option<PathBuf>,

    /// Restrict direct (QUIC) viewer connections to these CIDR ranges.
    /// Repeatable, e.g. `--allow-cidr 192.168.1.0/24 --allow-cidr 10.0.0.0/8`.
    /// Empty (default) allows any source address (backward compatible).
    #[arg(long = "allow-cidr", value_name = "CIDR", help_heading = "Network")]
    allow_cidr: Vec<String>,

    /// Hard cap on a single viewer session, in minutes. 0 (default) = unlimited.
    #[arg(long, default_value_t = 0, help_heading = "Session rules")]
    max_session_minutes: u64,

    /// Disconnect a viewer after this many minutes with no remote input.
    /// 0 (default) = unlimited.
    #[arg(long, default_value_t = 0, help_heading = "Session rules")]
    idle_timeout_minutes: u64,

    /// Allow viewers to trigger remote power actions (reboot / shutdown / lock /
    /// logoff) over the control channel. Off by default for safety — the host
    /// operator opts in to expose this privileged surface.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    allow_power_actions: bool,

    /// Let paired viewers launch apps from the companion menu. Opt-in by the
    /// host operator: off by default, and even when on, only devices whose
    /// pairing export includes the `app_launch` scope can use it.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    allow_app_launch: bool,

    /// Let paired viewers switch the host's theme from the companion deck.
    /// Opt-in by the host operator: off by default, and also gated by the
    /// device's `theme` pairing scope.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    allow_theme: bool,

    /// Let paired viewers run host system controls from the companion deck.
    /// Opt-in by the host operator: off by default, and also gated by the
    /// device's `system` pairing scope.
    #[arg(long, default_value_t = false, help_heading = "Omarchy companion")]
    allow_system: bool,

    /// Disable all remote keyboard, pointer, and scroll-control input.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    watch_only: bool,

    /// Disable bidirectional clipboard synchronization at the host boundary.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    disable_clipboard: bool,

    /// Disable remote directory browsing and file upload/download.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    disable_file_transfer: bool,

    /// Allow arbitrary TCP tunnel streams. Off by default because this exposes
    /// the host's network reachability to the viewer.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    allow_tunnels: bool,

    /// Allow viewers to start a VPN tunnel (TUN/TAP over QUIC). Off by default.
    /// VPN requires the `vpn` cargo feature at build time and root/admin
    /// privileges (CAP_NET_ADMIN on Linux, sudo on macOS) at runtime; when those
    /// are absent the host refuses a VPN request with an audit record instead of
    /// crashing.
    #[arg(long, default_value_t = false, help_heading = "Session rules")]
    enable_vpn: bool,
}

/// The command line's verbs (`doctor`, `companion`) are spellings of the
/// foreground flags they lead to, so both forms keep working.
fn verbs_to_flags(argv: impl IntoIterator<Item = std::ffi::OsString>) -> Vec<std::ffi::OsString> {
    let mut argv: Vec<std::ffi::OsString> = argv.into_iter().collect();
    match argv.get(1).and_then(|verb| verb.to_str()) {
        Some("doctor") => {
            argv[1] = "--doctor".into();
            for argument in argv.iter_mut().skip(2) {
                if argument == "--json" {
                    *argument = "--doctor-json".into();
                }
            }
        }
        Some("companion") => argv[1] = "--companion-only".into(),
        _ => {}
    }
    argv
}

/// Installer preflight executes under the same CPU sandbox as the service.
fn probe_cpu_encoder() -> anyhow::Result<()> {
    let config = VideoEncoderConfig {
        codec: VideoCodec::H264,
        encode_width: 64,
        encode_height: 64,
        ..Default::default()
    };
    let mut encoder = VideoEncoderBackend::open_with_preference(config, EncoderPreference::Cpu)?;
    let frame = CapturedFrame::from_cpu_pixels(
        64,
        64,
        64 * 4,
        0,
        vec![128; 64 * 64 * 4],
        lumina_capture::PixelFormat::Rgba,
    );
    let packets = encoder.encode(&frame, true, &MotionMetrics::default())?;
    anyhow::ensure!(
        packets
            .iter()
            .any(|p| p.codec == VideoCodec::H264 && p.is_keyframe && !p.data.is_empty()),
        "CPU H.264 encoder produced no keyframe"
    );
    Ok(())
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    // rustls 0.23 requires an explicit process-level CryptoProvider when both
    // ring and aws-lc-rs may be pulled transitively (reqwest/quinn/webrtc).
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("lumina=info".parse()?))
        .init();
    if sharing_service::dispatch()? {
        return Ok(());
    }
    let mut args = Args::parse_from(verbs_to_flags(std::env::args_os()));
    if args.probe_cpu_encoder {
        probe_cpu_encoder()?;
        println!("lumina-cpu-encoder-ready/v1");
        return Ok(());
    }
    if let Some(path) = &args.relay_device_token_file {
        args.relay_device_token = Some(read_private_credential(path)?);
    }
    if args.doctor {
        let report = doctor::inspect();
        if args.doctor_json {
            println!("{}", serde_json::to_string_pretty(&report)?);
        } else {
            print!("{}", report.render());
        }
        if report.has_blockers() {
            std::process::exit(1);
        }
        return Ok(());
    }
    output_metadata::prewarm();
    // Prepare display metadata independently before the first viewer arrives.
    #[cfg(target_os = "linux")]
    companion::prewarm_menu();
    let cert_path = args.identity_dir.join("host-cert.der");
    let key_path = args.identity_dir.join("host-key.der");
    let identity = match (cert_path.exists(), key_path.exists()) {
        (true, true) => lumina_transport::tls::load_identity(&cert_path, &key_path)?,
        (false, false) => {
            let generated = lumina_transport::tls::generate_self_signed()?;
            lumina_transport::tls::write_identity(&cert_path, &key_path, &generated)?;
            generated
        }
        _ => {
            return Err(anyhow::anyhow!(
                "host identity is incomplete; refusing to regenerate"
            ));
        }
    };
    if let Some(path) = args.device_password_file.as_ref() {
        let credential = read_private_credential(path)?;
        if credential.len() > 512 {
            return Err(anyhow::anyhow!(
                "device password file is empty or too large"
            ));
        }
        args.device_password = Some(credential);
    }
    if (args.pairing_device_id.is_some() || args.pairing_device_name.is_some())
        && args.export_pairing.is_none()
    {
        return Err(anyhow::anyhow!(
            "--pairing-device-id/--pairing-device-name require --export-pairing"
        ));
    }
    let mut device_trust = DeviceTrustStore::load_or_migrate(
        &args.trust_store,
        identity.cert().as_ref(),
        args.device_password.as_deref(),
    )?;
    let management_count = [
        args.revoke_device.is_some(),
        args.delete_device.is_some(),
        args.rotate_device.is_some(),
    ]
    .into_iter()
    .filter(|selected| *selected)
    .count();
    if management_count > 1 {
        return Err(anyhow::anyhow!(
            "revoke, delete, and rotate device operations are mutually exclusive"
        ));
    }
    if let Some(device_id) = args.revoke_device.as_deref() {
        device_trust.revoke(device_id)?;
        println!("Revoked device trust for {device_id}.");
        return Ok(());
    }
    if let Some(device_id) = args.delete_device.as_deref() {
        if !device_trust.delete(device_id)? {
            return Err(anyhow::anyhow!("device trust not found: {device_id}"));
        }
        println!("Deleted device trust for {device_id}.");
        return Ok(());
    }
    if let Some(device_id) = args.rotate_device.as_deref() {
        let credential = if let Some(path) = args.rotation_credential_file.as_ref() {
            read_private_credential(path)?
        } else {
            generate_device_credential()?
        };
        device_trust.rotate(device_id, &credential)?;
        println!("Rotated device trust for {device_id}. New credential: {credential}");
        return Ok(());
    }
    if args.rotation_credential_file.is_some() {
        return Err(anyhow::anyhow!(
            "--rotation-credential-file requires --rotate-device"
        ));
    }

    if args.export_pairing.is_some() {
        return export_pairing_profile(&args, &identity, &mut device_trust);
    }
    let allow_anonymous_development = anonymous_development_allowed(&args, &device_trust)?;
    let host_permissions = control::HostPermissions {
        view: true,
        input: !args.watch_only,
        clipboard: !args.disable_clipboard,
        files: !args.disable_file_transfer,
        // Companion capabilities are host-operator opt-in; the device-scope
        // intersection still applies on top of these bits.
        app_launch: args.allow_app_launch,
        theme: args.allow_theme,
        system: args.allow_system,
        admin: args.allow_power_actions || args.enable_vpn,
    };
    // IP allow-list: parse each `--allow-cidr` into an `IpNet` up front so the
    // accept loop never admits a connection it would reject, and bad input
    // fails fast instead of at first connection.
    let allowed_cidrs: Vec<IpNet> = args
        .allow_cidr
        .iter()
        .map(|raw| {
            raw.parse::<IpNet>()
                .map_err(|error| anyhow::anyhow!("invalid --allow-cidr '{raw}': {error}"))
        })
        .collect::<anyhow::Result<_>>()?;
    if allowed_cidrs.is_empty() {
        info!("IP allow-list empty — direct viewers accepted from any address");
    } else {
        info!("IP allow-list active: {}", args.allow_cidr.join(", "));
    }
    // Session timeout policies (0 = unlimited), converted to milliseconds once.
    let max_session_millis =
        (args.max_session_minutes > 0).then(|| args.max_session_minutes.saturating_mul(60_000));
    let idle_timeout_millis =
        (args.idle_timeout_minutes > 0).then(|| args.idle_timeout_minutes.saturating_mul(60_000));
    if max_session_millis.is_some() {
        info!("max session duration: {} min", args.max_session_minutes);
    }
    if idle_timeout_millis.is_some() {
        info!("idle timeout: {} min", args.idle_timeout_minutes);
    }
    if let Some(path) = &args.audit_log {
        audit::init(path)?;
        info!("audit log enabled: {}", path.display());
    } else {
        info!("audit log disabled (pass --audit-log <path> to enable persistence)");
    }
    let incoming = dirs::home_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join(".lumina")
        .join("incoming");
    if let Err(error) = set_incoming_directory(&incoming) {
        tracing::warn!("failed to create incoming directory: {error}");
    }
    info!("incoming files directory: {}", incoming.display());
    info!(
        "Lumina host agent — bind={} codec={:?} fps={} bitrate={}kbps max={}x{} speed={}",
        args.bind,
        args.codec,
        args.fps,
        args.bitrate_kbps,
        args.max_width,
        args.max_height,
        args.speed_preset
    );

    let keypair = KeyPair::generate()?;
    info!("host public key: {}", keypair.public_key_base64());

    if let Some(relay_url) = &args.relay {
        // Prefer explicit device credentials from CLI; otherwise register a new
        // device via the authenticated devices API (never legacy /v1/hosts/register).
        if args.relay_device_id.is_none() || args.relay_device_token.is_none() {
            let connector = RelayConnector::new(RelayConfig {
                url: relay_url.clone(),
                host_id: args.host_id.clone(),
                token: args.relay_device_token.clone(),
                password: args
                    .relay_routing_password_file
                    .as_deref()
                    .map(read_private_credential)
                    .transpose()?,
            });
            let reg = connector
                .register_host(&keypair.public_key_base64())
                .await?;
            info!(
                "registered with relay device_id={} (password issued once; pass --relay-device-id/--relay-device-token to reuse)",
                reg.device_id
            );
            // Stash into args so the poller below can start if the operator only
            // passed --relay. Password is not logged.
            args.relay_device_id = Some(reg.device_id);
            args.relay_device_token = Some(reg.token);
        } else {
            info!(
                "using existing relay device credentials for {}",
                args.relay_device_id.as_deref().unwrap_or("?")
            );
        }
    }

    // Trust is consulted LIVE, not from this startup snapshot: the revoke
    // CLI runs as a separate process and only edits the store file, so both
    // admission and authenticated sessions re-read it through LiveTrustState.
    let anonymous_seed = {
        allow_anonymous_development.then(|| {
            // Preserve explicit development/ECDHE-only mode when no password
            // was configured. A configured trust store never falls back to it.
            let mut scopes = vec![
                "view".into(),
                "input".into(),
                "clipboard".into(),
                "file_transfer".into(),
            ];
            if args.allow_power_actions || args.enable_vpn {
                // Anonymous development mode has no durable device grant. The
                // existing explicit host flags remain its authority boundary.
                scopes.push("admin".into());
            }
            // The companion capability flags follow the same explicit-flag
            // authority boundary for anonymous development sessions.
            scopes.extend(pairing_companion_scopes(
                args.allow_app_launch,
                args.allow_theme,
                args.allow_system,
            ));
            TrustedCredential {
                device_id: "anonymous".to_owned(),
                credential: Vec::new(),
                scopes,
            }
        })
    };
    device_activity::configure(&args.trust_store);
    if args.require_pairing && !args.no_ask_to_connect {
        let mut scopes: Vec<String> = ["view", "input", "clipboard", "file_transfer"]
            .map(String::from)
            .to_vec();
        scopes.extend(pairing_companion_scopes(
            args.allow_app_launch,
            args.allow_theme,
            args.allow_system,
        ));
        access_request::configure(
            args.trust_store.clone(),
            identity.cert().as_ref().to_vec(),
            args.host_name.clone(),
            scopes,
        );
    }
    let live_trust = Arc::new(trust_store::LiveTrustState::new(
        device_trust,
        anonymous_seed,
    ));

    let quic_server = QuicServer::new_with_identity(
        QuicConfig {
            bind_addr: args.bind,
            experimental_video_datagrams: args.experimental_video_datagrams,
            ..Default::default()
        },
        identity,
    )?;
    tls::write_certificate(&args.cert_out, quic_server.identity())?;
    let _host_cert = quic_server.identity().cert().as_ref().to_vec();
    let fingerprint = lumina_crypto::cert_fingerprint_hex(&_host_cert);
    info!(
        "QUIC listening on {} (cert written to {})",
        quic_server.local_addr()?,
        args.cert_out.display()
    );

    // Nearby discovery announces the listening endpoint, never pairing secrets.
    // Keep the registry alive with this server; mDNS failure must not stop QUIC.
    let _nearby = if !args.no_nearby && !args.bind.ip().is_loopback() {
        match lumina_discovery::MdnsRegistry::new().and_then(|registry| {
            registry.advertise_on_address(
                &format!("cert_{fingerprint}"),
                &args.host_name,
                quic_server
                    .local_addr()
                    .map_err(|error| lumina_core::error::LuminaError::Transport(error.to_string()))?
                    .port(),
                std::env::consts::OS,
                Some(&fingerprint),
                Some(args.bind.ip()),
            )?;
            Ok(registry)
        }) {
            Ok(registry) => Some(registry),
            Err(error) => {
                warn!("Nearby advertisement unavailable: {error}");
                None
            }
        }
    } else {
        None
    };

    // Sharing state (state.json) publishes honest readiness: the service is
    // running and control is ready, while videoState tracks the capture and
    // encode worker separately (initializing → ready | failed+reason).
    // Publishing rewrites the file atomically only on status changes.
    let sharing_state = SharingState::new(
        args.sharing_state.clone(),
        serde_json::json!({
            "nearbyReady": _nearby.is_some(),
            "pid": std::process::id(),
            "port": quic_server.local_addr()?.port(),
            "fingerprint": fingerprint,
            "updateGuard": cfg!(target_os = "linux"),
            "version": env!("CARGO_PKG_VERSION"),
        }),
    );

    let stream_config = Arc::new(StreamRuntimeConfig::new(
        args.max_width,
        args.max_height,
        args.bitrate_kbps,
        args.fps,
        &args.color_space,
    ));
    let display_index = Arc::new(AtomicUsize::new(args.display));
    if !args.companion_only && args.cursor_mode == CursorMode::Local {
        remote_cursor::start(display_index.clone());
    }
    // Unix-millis stamp of the capture loop's most recent DELIBERATE skip:
    // capture succeeded, the desktop was unchanged, and the encode was
    // skipped on purpose (exact static tile-skip). The
    // control loop relays this to subscribed viewers as the idle-but-healthy
    // production statement (MSG_DESKTOP_IDLE) so their video-health policy
    // can tell "unchanged desktop" apart from "frames stopped". 0 = never.
    let (packet_tx, _) = tokio::sync::broadcast::channel::<EncodedVideoFrame>(8);
    let (audio_tx, _) = tokio::sync::broadcast::channel::<lumina_encode::EncodedAudioFrame>(64);
    let capture = Arc::new(capture_fanout::CaptureFanout::default());
    let preference = match args.encoder.as_str() {
        "cpu" => EncoderPreference::Cpu,
        "gpu" => EncoderPreference::Gpu,
        _ => EncoderPreference::Auto,
    };
    let video_factory = Arc::new(viewer_video::ViewerVideoFactory {
        capture: capture.clone(),
        display: display_index.clone(),
        defaults: (args.max_width, args.max_height, args.bitrate_kbps, args.fps),
        codec: VideoCodec::from(args.codec),
        speed: args.speed_preset,
        preference,
        state: sharing_state.clone(),
    });
    if args.audio {
        let _audio_enabled = audio_capture::spawn_audio_capture(audio_tx.clone(), capture.demand());
        info!("host audio capture enabled");
    } else {
        info!("host audio capture disabled (pass --audio to enable)");
    }
    if args.enable_vpn {
        info!("VPN tunneling enabled (viewers may request a TUN tunnel; needs root/admin)");
    } else {
        info!("VPN tunneling disabled (pass --enable-vpn to allow)");
    }
    let _publication_video = if !args.companion_only {
        let runtime = Arc::new(encoder_runtime::EncoderRuntime::new(
            video_factory.codec,
            preference,
        ));
        encoder_runtime::register(runtime.clone());
        moq_publish::spawn_if_enabled(
            args.moq_relay.as_deref(),
            &args.cert_out,
            &packet_tx,
            &[], // Shared publication is restricted above to explicit loopback development.
        );
        let capture_display = display_index.clone();
        let capture_source = args.source;
        let capture_cursor = args.cursor_mode;
        let camera_index = args.camera_index;
        let capture_fps = args.fps;
        let capture_state = sharing_state.clone();
        let supervision = sharing_state.clone();
        let worker = std::thread::Builder::new()
            .name("lumina-capture".into())
            .spawn(move || {
                let signal = capture.clone();
                let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    run_shared_capture_loop(
                        capture_display,
                        capture_fps,
                        capture_source,
                        camera_index,
                        capture_cursor,
                        capture_state,
                        capture,
                    )
                }));
                let status = capture_worker_exit_status(outcome);
                signal.failed(
                    status
                        .reason
                        .clone()
                        .unwrap_or_else(|| "capture stopped".into()),
                );
                supervision.set_video(status);
            });
        if let Err(error) = worker {
            sharing_state.set_video(VideoServiceStatus::failed(format!(
                "failed to start capture worker: {error}"
            )));
        }
        Some(
            video_factory
                .start(
                    stream_config.clone(),
                    packet_tx.clone(),
                    runtime,
                    sharing_state.viewer(),
                )
                .map_err(anyhow::Error::msg)?,
        )
    } else {
        sharing_state.set_video(VideoServiceStatus::failed(
            "companion-only host: Sunshine owns screen sharing; this agent publishes no video",
        ));
        None
    };

    if let (Some(relay_url), Some(device_id), Some(device_token)) = (
        args.relay.as_ref(),
        args.relay_device_id.as_ref(),
        args.relay_device_token.as_ref(),
    ) {
        relay_host::spawn_relay_poll(
            relay_url.clone(),
            device_id.clone(),
            device_token.clone(),
            live_trust.clone(),
            video_factory.clone(),
            audio_tx.clone(),
            display_index.clone(),
            args.max_viewers,
            host_permissions,
        );
        info!(
            "relay WebRTC poll enabled for device {device_id} (max_viewers={})",
            args.max_viewers
        );
    }

    // A dead mobile process may take one QUIC idle timeout to disappear. Keep
    // accepting bounded new sessions meanwhile so reopening the app can reconnect.
    let direct_slots = Arc::new(tokio::sync::Semaphore::new(args.max_viewers));
    let mut direct_sessions = tokio::task::JoinSet::new();
    loop {
        let connection = direct_viewers::accept_while_reaping(
            quic_server.accept(),
            &mut direct_sessions,
            |completed, empty| match completed {
                Ok((action, true)) if empty => power_action::execute(action),
                Err(error) => warn!("direct viewer task failed: {error}"),
                _ => {}
            },
        )
        .await;
        let connection = match connection {
            Ok(connection) => connection,
            Err(error) => {
                warn!("direct viewer handshake failed: {error}");
                continue;
            }
        };
        let remote = connection.remote_address();
        // Enforce the --allow-cidr list at the acceptance boundary. An empty
        // list admits everyone (backward compatible); a non-empty list drops
        // out-of-policy viewers before any stream or audit "connected" record.
        if !ip_allowed(remote.ip(), &allowed_cidrs) {
            warn!("rejected direct viewer from {remote}: IP not allowed");
            audit::record_connection_rejected(&remote.to_string(), "ip_not_allowed");
            continue;
        }
        let Ok(slot) = direct_slots.clone().try_acquire_owned() else {
            connection.close(0, b"viewer limit reached");
            audit::record_connection_rejected(&remote.to_string(), "viewer_limit");
            continue;
        };
        let update_guard = match update_guard::UpdateGuard::connection() {
            Ok(guard) => guard,
            Err(_) => {
                connection.close(0, b"update in progress; retry shortly");
                continue;
            }
        };
        let display_index = display_index.clone();
        let stream_config = stream_config.clone();
        // Pairing/revocation is managed by a separate CLI process. Refresh
        // the live trust view at admission so new handshakes consult the
        // CURRENT store: a revoked device fails immediately.
        if let Err(error) = live_trust.refresh() {
            warn!("Cannot read device trust: {error}");
            connection.close(0, b"device trust unavailable");
            continue;
        }
        let session_live_trust = live_trust.clone();
        let video_factory = video_factory.clone();
        let audio_tx = audio_tx.clone();
        let on_disconnect = power_action::DisconnectPowerAction::from_cli(&args.on_disconnect);
        let moq_enabled = args.moq_relay.is_some();
        let allow_power_actions = args.allow_power_actions;
        let enable_vpn = args.enable_vpn;
        let allow_tunnels = args.allow_tunnels;
        // Honest capability advertising: video is offered while the worker is
        // initializing or ready, and withheld once it has failed so control
        // remains available without pretending to stream.
        //
        // Residual (documented rather than half-wired): this is an
        // admission-time snapshot. A session admitted while video was
        // initializing/ready does NOT observe a later Failed transition —
        // its video stream simply stops producing frames while control (and
        // the companion protocol) keep working until the worker recovers
        // (see the recovery probe in `run_encode_loop`) or the
        // session ends. Wiring live health into sessions would mean either
        // closing the connection on Failed — which contradicts the
        // control-only-keeps-working failure design — or defining
        // per-session media degradation semantics in the companion protocol;
        // both are deliberate product decisions, not mechanical ones. New
        // sessions re-evaluate this flag at their own admission.
        let video_available = !args.companion_only && sharing_state.video_offered();
        let configured_video_codec = VideoCodec::from(args.codec);
        direct_sessions.spawn(async move {
        let _slot = slot;
        let _update_guard = update_guard;
        let session_id = next_session_id();
        let started = Instant::now();
        let session_start = chrono::Utc::now();
        info!("viewer connected from {remote}");
        audit::record_viewer_connected(&session_id, &remote.to_string());
        let result = if moq_enabled {
            moq_control::stream_moq_control_only(
                connection,
                moq_control::MoqControlSession {
                    display_index: display_index.clone(),
                    stream_config: stream_config.clone(),
                    on_disconnect: power_action::DisconnectPowerAction::None,
                    session_id: session_id.clone(),
                    audio_rx: audio_tx.subscribe(),
                    max_session_millis,
                    idle_timeout_millis,
                    allow_power_actions,
                    permissions: host_permissions,
                    host_policy: host_permissions,
                },
            )
            .await
        } else {
            stream_to_client(
                connection,
                display_index.clone(),
                video_factory,
                session_live_trust.clone(),
                session_id.clone(),
                power_action::DisconnectPowerAction::None,
                audio_tx.subscribe(),
                max_session_millis,
                idle_timeout_millis,
                allow_power_actions,
                enable_vpn,
                allow_tunnels,
                host_permissions,
                video_available && host_permissions.view,
                configured_video_codec,
            )
            .await
        };
        let completed = result.is_ok();
        let reason = match result {
            Ok(()) => "completed",
            Err(error) => {
                warn!("streaming session ended: {error}");
                "error"
            }
        };
        audit::record_viewer_disconnected(&session_id, reason, started.elapsed());
        device_activity::ended(&session_id);
        if audit::is_enabled() {
            let session_events = audit::get_audit_events(session_start);
            info!(session = %session_id, audit_events = session_events.len(), "session audit summary");
        }
        // The accept loop applies disconnect policy only once all direct viewers
        // are gone; an expired old session must not lock a reconnected phone out.
        (on_disconnect, completed)
        });
    }
}

/// Aborts the per-session trust supervisor when the session future ends, on
/// any path — including early handshake errors and panics unwinding through
/// `stream_to_client` — so a closed session never leaves a live supervisor
/// behind.
struct TrustSupervisorGuard {
    task: tokio::task::JoinHandle<()>,
}

impl Drop for TrustSupervisorGuard {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// Owns revocation for one authenticated session (N05b).
///
/// Closing the connection is the terminal action: it (a) aborts a parked
/// `video.send_packet(...).await` with a connection-lost error and (b) ends
/// the control loop, which drops its input injector and releases held
/// keys/buttons on the owner thread — the existing input-release/cleanup
/// path. Partially written frames are NOT cancelled mid-stream; the
/// connection close is the correct terminal action.
fn spawn_trust_supervisor(
    live_trust: Arc<trust_store::LiveTrustState>,
    admitted_grant: TrustedCredential,
    session_id: String,
    connection: lumina_transport::quic::QuicConnection,
) -> TrustSupervisorGuard {
    TrustSupervisorGuard {
        task: tokio::spawn(run_trust_supervisor(
            TRUST_CHECK_INTERVAL,
            live_trust,
            admitted_grant,
            session_id,
            move || connection.close(0u32, b"device_revoked"),
        )),
    }
}

/// Revocation check loop for one session, independent of that session's
/// video pump: the stream loop's `select!` only reached its trust tick when
/// it was not parked in `video.send_packet(...).await`, so a viewer that
/// stopped draining video (but kept the connection) could delay revocation
/// indefinitely. This task owns the check on its own interval instead; on
/// revocation it terminates the session through the injected `terminate`
/// action. A transient read failure keeps the last good snapshot (the
/// bounded freshness deadline is documented on `LiveTrustState`).
async fn run_trust_supervisor<F>(
    interval: Duration,
    live_trust: Arc<trust_store::LiveTrustState>,
    admitted_grant: TrustedCredential,
    session_id: String,
    mut terminate: F,
) where
    F: FnMut() + Send + 'static,
{
    let mut ticker = tokio::time::interval(interval);
    ticker.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // The first tick fires immediately; consume it so a fresh session is not
    // evaluated against the store before its handshake snapshot settles.
    ticker.tick().await;
    loop {
        ticker.tick().await;
        if let Err(error) = live_trust.refresh() {
            debug!("cannot refresh device trust for {session_id}: {error}");
        }
        if !live_trust.grant_current(&admitted_grant) {
            let credential_id = &admitted_grant.device_id;
            warn!("disconnecting {session_id}: device trust for {credential_id} was revoked");
            audit::record_session_timeout(&session_id, "device_revoked");
            terminate();
            return;
        }
    }
}

/// The direct listener and its real-peer regression fixture use one admission
/// seam so candidate selection cannot diverge from the public connection path.
async fn authenticate_direct_control(
    control: &mut dyn lumina_transport::handshake::HandshakeIo,
    live_trust: &trust_store::LiveTrustState,
) -> lumina_core::error::Result<(
    lumina_transport::handshake::AuthenticatedSession,
    TrustedCredential,
)> {
    live_trust.refresh().map_err(|_| {
        lumina_core::error::LuminaError::Auth(
            "Device pairing is unavailable; restore the host trust store before connecting.".into(),
        )
    })?;
    let trusted_credentials = live_trust.active_credentials();
    let credential_candidates: Vec<(String, Vec<u8>)> = trusted_credentials
        .iter()
        .map(|credential| (credential.device_id.clone(), credential.credential.clone()))
        .collect();
    let authenticated =
        lumina_transport::server_handshake_io_with_credentials(control, &credential_candidates)
            .await?;
    let admitted_grant = trusted_credentials
        .into_iter()
        .find(|grant| grant.device_id == authenticated.credential_id)
        .ok_or_else(|| {
            lumina_core::error::LuminaError::Auth("Device pairing is unavailable.".into())
        })?;
    // A key or scope may change while the peer is proving it. Admission has
    // no freshness grace and must revalidate before session intent or media.
    live_trust.refresh().map_err(|_| {
        lumina_core::error::LuminaError::Auth(
            "Device pairing is unavailable; restore the host trust store before connecting.".into(),
        )
    })?;
    if !live_trust.grant_current(&admitted_grant) {
        return Err(lumina_core::error::LuminaError::Auth(
            "Device pairing changed; reconnect with its current invitation.".into(),
        ));
    }
    Ok((authenticated, admitted_grant))
}

#[allow(clippy::too_many_arguments)]
async fn stream_to_client(
    connection: lumina_transport::quic::QuicConnection,
    display_index: Arc<AtomicUsize>,
    video_factory: Arc<viewer_video::ViewerVideoFactory>,
    live_trust: Arc<trust_store::LiveTrustState>,
    session_id: String,
    on_disconnect: power_action::DisconnectPowerAction,
    audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    max_session_millis: Option<u64>,
    idle_timeout_millis: Option<u64>,
    allow_power_actions: bool,
    enable_vpn: bool,
    allow_tunnels: bool,
    fallback_permissions: control::HostPermissions,
    video_available: bool,
    configured_video_codec: VideoCodec,
) -> lumina_core::error::Result<()> {
    let session_start_millis = now_millis();
    // Shared with the control loop: every injected input refreshes this so the
    // idle-timeout policy measures real viewer activity, not wall-clock alone.
    let last_input = Arc::new(AtomicU64::new(session_start_millis));
    let control_display = display_index.clone();
    // The viewer opens control and writes ClientHello first. Only after the
    // authenticated handshake does the host open the video stream it writes.
    let mut control_stream =
        tokio::time::timeout(Duration::from_secs(3), connection.accept_control_stream())
            .await
            .map_err(|_| {
                lumina_core::error::LuminaError::Transport(
                    "timed out waiting for control stream".into(),
                )
            })??;
    // E2EE handshake (host side). Control and tunnel traffic remain unavailable
    // until the viewer proves the session credential and control crypto is on.
    // A device that isn't paired opens with an access request instead of a handshake.
    let first = tokio::time::timeout(Duration::from_secs(3), control_stream.recv_message())
        .await
        .map_err(|_| {
            lumina_core::error::LuminaError::Auth("viewer handshake timed out".into())
        })??;
    if first.kind == lumina_core::control::MSG_ACCESS_REQUEST {
        access_request::handle(&mut control_stream, first, connection.remote_address()).await?;
        let _ = live_trust.refresh();
        return Ok(());
    }
    let mut peeked = access_request::Peeked {
        first: Some(first),
        inner: &mut control_stream,
    };
    let (video_key, permissions, host_permissions, admitted_grant) =
        match authenticate_direct_control(&mut peeked, &live_trust).await {
            Ok((authenticated, admitted_grant)) => {
                audit::record_auth_attempt(&session_id, true);
                device_activity::admitted(
                    &session_id,
                    &admitted_grant.device_id,
                    connection.remote_address(),
                );
                // Session permissions are ALWAYS the intersection of the
                // host's own policy (CLI flags), the paired device's scopes,
                // and current host capabilities: a device grant can never
                // widen a host restriction. `permissions_for_scopes` is
                // private to control.rs, so this is the only scope→session
                // permission path in the binary.
                let capabilities = control::HostPermissions {
                    view: true,
                    input: true,
                    clipboard: true,
                    files: true,
                    app_launch: true,
                    theme: true,
                    system: true,
                    admin: true,
                };
                let permissions = control::effective_permissions(
                    &fallback_permissions,
                    &admitted_grant.scopes,
                    &capabilities,
                );
                let host_policy = fallback_permissions;
                (
                    authenticated.secret.key(LABEL_VIDEO_S2C),
                    permissions,
                    host_policy,
                    admitted_grant,
                )
            }
            Err(error) => {
                warn!("viewer E2EE handshake failed: {error}");
                audit::record_auth_attempt(&session_id, false);
                return Err(error);
            }
        };

    // Revocation is owned by a dedicated supervisor task, NOT the video pump
    // below: a viewer that stops draining video can park `send_packet`
    // forever, and the trust guarantee must not depend on that send
    // completing. On revocation the supervisor closes the connection, which
    // tears down the control loop (dropping its input injector and
    // releasing held keys/buttons) — the existing cleanup path.
    let _trust_supervisor = spawn_trust_supervisor(
        live_trust.clone(),
        admitted_grant,
        session_id.clone(),
        connection.clone(),
    );
    let _timeout_guard = session_limits::SessionTimeoutSupervisor::start(
        connection.clone(),
        session_id.clone(),
        session_start_millis,
        last_input.clone(),
        max_session_millis,
        idle_timeout_millis,
    );
    let cursor_rx = remote_cursor::receiver();
    let (video_enabled, cursor_enabled, profile) =
        lumina_transport::session_intent::server_with_cursor_codec_and_profile(
            &mut control_stream,
            video_available && permissions.view,
            configured_video_codec,
            cursor_rx.is_some(),
            {
                let (max_width, max_height, bitrate_kbps, max_fps) = video_factory.defaults;
                lumina_core::control::StreamConfigPayload {
                    max_width,
                    max_height,
                    bitrate_kbps,
                    max_fps,
                    color_space: "SRGB".into(),
                }
            },
        )
        .await?;
    let video = if video_available && permissions.view {
        Some(
            video_factory
                .open(&session_id, profile)
                .map_err(lumina_core::error::LuminaError::Capture)?,
        )
    } else {
        None
    };
    let stream_config = video
        .as_ref()
        .map(|video| video.settings.clone())
        .unwrap_or_else(|| {
            let (width, height, bitrate, fps) = video_factory.defaults;
            Arc::new(StreamRuntimeConfig::viewer(width, height, bitrate, fps))
        });
    let control_stream_config = stream_config.clone();
    let packet_tx = video
        .as_ref()
        .map(|video| video.packets.clone())
        .unwrap_or_else(|| tokio::sync::broadcast::channel(8).0);
    let desktop_idle_signal = video
        .as_ref()
        .map(|video| video.idle.clone())
        .unwrap_or_else(|| Arc::new(AtomicU64::new(0)));
    let (media_tx, mut media_rx) = tokio::sync::watch::channel(video_enabled);
    let mut packet_rx = video_enabled.then(|| packet_tx.subscribe());
    let mut stream = if video_enabled {
        Some(connection.open_video_stream().await?)
    } else {
        None
    };
    let control_session_id = session_id.clone();
    let control_last_input = last_input.clone();
    let control_connection = connection.clone();
    let mut control_task = tokio::spawn(async move {
        if let Err(error) = control::run_control_loop(
            control_stream,
            control_connection,
            control_display,
            control_stream_config,
            on_disconnect,
            control_session_id,
            audio_rx,
            control_last_input,
            allow_power_actions,
            enable_vpn,
            permissions,
            host_permissions,
            Some((media_tx, video_available)),
            desktop_idle_signal,
            cursor_rx.filter(|_| cursor_enabled),
        )
        .await
        {
            warn!("control loop ended: {error}");
        }
    });
    let _session_guard =
        session_media::SessionGuard::new(connection.clone(), control_task.abort_handle());
    info!(
        video_enabled,
        "authenticated session opened to {}",
        connection.remote_address()
    );
    // Accept TCP tunnel bi-streams opened by the viewer and dial their targets
    // on this host. Runs until the QUIC connection stops accepting streams.
    if allow_tunnels {
        let tunnel_conn = connection.clone();
        tokio::spawn(lumina_transport::quic::run_tunnel_acceptor(tunnel_conn));
    }

    let (_, _, _, initial_fps, _) = stream_config.snapshot();
    let mut current_fps = initial_fps;
    let mut frame_interval = Duration::from_micros(1_000_000 / u64::from(initial_fps.max(1)));
    let mut next_send = Instant::now();
    let mut frames_sent = 0u64;
    let mut encryptor = Encryptor::new(&video_key);
    let mut waiting_for_keyframe = true;

    loop {
        if stream
            .as_ref()
            .is_some_and(|video| video.take_keyframe_request())
        {
            stream_config.request_keyframe();
            waiting_for_keyframe = true;
        }
        let recovery_wakeup = stream
            .as_ref()
            .map(lumina_transport::quic::VideoStream::keyframe_recovery_wakeup);
        let encoded = tokio::select! {
            result = &mut control_task => {
                if let Err(error) = result { warn!("control task ended: {error}"); }
                break;
            },
            changed = media_rx.changed() => {
                if changed.is_err() { break; }
                if *media_rx.borrow_and_update() {
                    if packet_rx.is_none() {
                        packet_rx = Some(packet_tx.subscribe());
                        stream_config.request_keyframe();
                        waiting_for_keyframe = true;
                        next_send = Instant::now();
                    }
                    if stream.is_none() { stream = Some(connection.open_video_stream().await?); }
                } else {
                    packet_rx = None;
                    if let Some(video) = stream.as_mut() { video.pause(); }
                }
                continue;
            },
            _ = async {
                match recovery_wakeup {
                    Some(wakeup) => wakeup.await,
                    None => std::future::pending().await,
                }
            } => {
                if let Some(video) = stream.as_ref() { video.retry_keyframe_recovery(); }
                continue;
            },
            recv = async {
                if packet_rx.is_some() {
                    if let Some(video) = stream.as_mut() {
                        let (_, _, _, fps, _) = stream_config.snapshot();
                        video.set_frame_rate(fps);
                        video.ready_for_packet().await?;
                    }
                }
                let span = lumina_core::stage_trace::Span::start(
                    lumina_core::stage_trace::Stage::BroadcastRead,
                    stream.as_ref().map(|video| video.trace_owner()).unwrap_or(0), 0,
                );
                let result = match packet_rx.as_mut() {
                    Some(receiver) => receiver.recv().await,
                    None => std::future::pending().await,
                };
                span.source_pts(result.as_ref().map(|frame| frame.timestamp_us).unwrap_or(0)).finish(
                    if result.is_ok() { lumina_core::stage_trace::Outcome::Success }
                    else { lumina_core::stage_trace::Outcome::Error },
                    match &result {
                        Ok(frame) => [frame.timestamp_us, u64::from(frame.is_keyframe), 0, 0],
                        Err(tokio::sync::broadcast::error::RecvError::Lagged(count)) => [0, 0, *count, 0],
                        _ => [0; 4],
                    },
                );
                Ok::<_, lumina_core::error::LuminaError>(result)
            } => match recv? {
                Ok(frame) => frame,
                Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => {
                    waiting_for_keyframe = true;
                    stream_config.request_keyframe();
                    continue;
                },
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            },
        };

        // Mid-session MSG_STREAM_CONFIG fps changes must re-engage the send
        // pacing: recompute the interval and drop any accumulated deficit so
        // a burst after lowering the cap cannot fire immediately.
        let (_, _, _, fps, _) = stream_config.snapshot();
        if fps != current_fps {
            current_fps = fps;
            frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
            next_send = Instant::now();
        }
        // Encoded interframes depend on preceding frames. Dropping arbitrary
        // packets to coalesce a backlog corrupts that dependency chain.
        if waiting_for_keyframe {
            if !encoded.is_keyframe {
                lumina_core::stage_trace::Span::start(
                    lumina_core::stage_trace::Stage::KeyframeSkip,
                    stream
                        .as_ref()
                        .map(|video| video.trace_owner())
                        .unwrap_or(0),
                    encoded.timestamp_us,
                )
                .finish(lumina_core::stage_trace::Outcome::Rejected, [0; 4]);
                continue;
            }
            waiting_for_keyframe = false;
        }

        let mut packet = VideoPacket {
            timestamp_us: encoded.timestamp_us,
            width: encoded.width,
            height: encoded.height,
            keyframe: encoded.is_keyframe,
            encrypted: false,
            payload: encoded.data,
        };
        encrypt_video_packet(&mut encryptor, &mut packet, &[])?;
        if let Some(video) = stream.as_mut() {
            if !video.send_packet(&packet).await? {
                stream_config.request_keyframe();
                waiting_for_keyframe = true;
                continue;
            }
        }
        frames_sent += 1;
        if frames_sent == 1 {
            info!(
                keyframe = packet.keyframe,
                bytes = packet.payload.len(),
                "first video packet sent to viewer"
            );
        }
        if frames_sent.is_multiple_of(60) {
            info!("streamed {frames_sent} video packets to viewer");
        }

        next_send += frame_interval;
        let delay = next_send.saturating_duration_since(Instant::now());
        if !delay.is_zero() {
            let span = lumina_core::stage_trace::Span::start(
                lumina_core::stage_trace::Stage::Pacing,
                stream
                    .as_ref()
                    .map(|video| video.trace_owner())
                    .unwrap_or(0),
                packet.timestamp_us,
            );
            tokio::time::sleep(delay).await;
            span.finish(
                lumina_core::stage_trace::Outcome::Success,
                [delay.as_micros() as u64, 0, 0, 0],
            );
        }
    }

    Ok(())
}

fn try_open_capture_pipeline(
    display_index: usize,
    fps: u32,
    source: Source,
    camera_index: usize,
    cursor_mode: CursorMode,
) -> Result<CapturePipeline, String> {
    let pipeline = match source {
        Source::Screen => CapturePipeline::new(CaptureConfig {
            display_index,
            target_fps: fps,
            show_cursor: cursor_mode == CursorMode::Embedded,
            ..Default::default()
        }),
        Source::Camera => CameraBackend::new(&CameraConfig {
            device_index: camera_index,
            target_fps: fps,
            ..Default::default()
        })
        .map(|backend| CapturePipeline::with_backend(Box::new(backend))),
    };
    pipeline.map_err(|error| error.to_string())
}

/// Open a capture pipeline, retrying the SAME output identity until it
/// succeeds. Repeated failures never silently substitute another display
/// (that would stream the wrong screen to a viewer who selected this one):
/// the video service is reported stopped with a reason instead, and only an
/// explicit viewer selection re-targets the output.
fn open_capture_pipeline(
    active_display: usize,
    fps: u32,
    source: Source,
    camera_index: usize,
    cursor_mode: CursorMode,
    sharing_state: &SharingState,
) -> CapturePipeline {
    let mut failures = 0u32;
    loop {
        match try_open_capture_pipeline(active_display, fps, source, camera_index, cursor_mode) {
            Ok(pipeline) => return pipeline,
            Err(error) => {
                let label = match source {
                    Source::Screen => "screen",
                    Source::Camera => "camera",
                };
                failures = failures.saturating_add(1);
                warn!(
                    "{label} capture unavailable on display {active_display} ({error}); retrying in 1s"
                );
                if let Some(status) = capture_open_failure_status(failures, active_display, &error)
                {
                    sharing_state.set_video(status);
                }
                thread::sleep(CAPTURE_RETRY_INTERVAL);
            }
        }
    }
}

fn run_shared_capture_loop(
    display: Arc<AtomicUsize>,
    fps: u32,
    source: Source,
    camera_index: usize,
    cursor_mode: CursorMode,
    state: SharingState,
    fanout: Arc<capture_fanout::CaptureFanout>,
) -> Result<(), String> {
    let mut active = display.load(Ordering::SeqCst);
    let mut pipeline =
        open_capture_pipeline(active, fps, source, camera_index, cursor_mode, &state);
    let interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
    let mut next = Instant::now();
    let mut failures = 0u32;
    loop {
        if !fanout.has_viewers() && state.video_offered() {
            pipeline.pause();
            fanout.clear();
            next = Instant::now();
            thread::sleep(Duration::from_millis(10));
            continue;
        }
        let requested = display.load(Ordering::SeqCst);
        if requested != active {
            match try_open_capture_pipeline(requested, fps, source, camera_index, cursor_mode) {
                Ok(replacement) => {
                    pipeline = replacement;
                    active = requested;
                    failures = 0;
                }
                Err(error) => {
                    fanout.failed(error.clone());
                    state.set_video(VideoServiceStatus::failed(error));
                    thread::sleep(CAPTURE_RETRY_INTERVAL);
                    continue;
                }
            }
        }
        match pipeline.capture_frame() {
            Ok(frame) => {
                failures = 0;
                if !state.video_offered() {
                    // A fresh native capture restores admission. Readiness
                    // still waits for successful encoded delivery to a viewer.
                    state.set_video(VideoServiceStatus::initializing());
                }
                if let Some(recovered) = pipeline.active_display_index() {
                    active = recovered;
                    display.store(recovered, Ordering::SeqCst);
                }
                if source == Source::Screen {
                    output_mapping::publish_capture_frame(active, frame.width, frame.height);
                }
                let timing = pipeline
                    .last_frame_timing()
                    .map(|value| (value.source_us, value.queue_us));
                fanout.publish(frame, Some(active), timing);
            }
            Err(error) => {
                failures = failures.saturating_add(1);
                fanout.failed(error.to_string());
                if failures >= CAPTURE_FAILURE_REPORT_AT {
                    state.set_video(VideoServiceStatus::failed(format!(
                        "screen frame unavailable (display {active}: {error})"
                    )));
                }
                thread::sleep(CAPTURE_RETRY_INTERVAL);
                continue;
            }
        }
        next += interval;
        if next < Instant::now() - interval {
            next = Instant::now();
        }
        thread::sleep(next.saturating_duration_since(Instant::now()));
    }
}

// Media pipeline wiring is inherently wide; grouped in a struct only when it grows further.
#[allow(clippy::too_many_arguments)]
fn run_encode_loop(
    display_index: Arc<AtomicUsize>,
    stream_config: Arc<StreamRuntimeConfig>,
    packet_tx: tokio::sync::broadcast::Sender<EncodedVideoFrame>,
    speed_preset: u8,
    video_codec: VideoCodec,
    mut encoder_preference: EncoderPreference,
    encoder_runtime: Arc<encoder_runtime::EncoderRuntime>,
    sharing_state: SharingState,
    desktop_idle_signal: Arc<AtomicU64>,
    shared_capture: Arc<capture_fanout::CaptureFanout>,
    stop: Arc<AtomicBool>,
) -> Result<(), String> {
    // Control-only connections and an unused publication must not allocate an
    // encoder or activate capture. A subscription proves demand; Drop cancels
    // this bounded wait along with the viewer's media lifetime.
    while packet_tx.receiver_count() == 0 {
        if stop.load(Ordering::Acquire) {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(10));
    }
    let (max_width, max_height, bitrate_kbps, fps, color_matrix) = stream_config.snapshot();
    let mut frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
    let mut active = ActivePipeline {
        display: display_index.load(Ordering::SeqCst),
        max_width,
        max_height,
        bitrate_kbps,
        fps,
        matrix: color_matrix,
    };
    let mut capture = shared_capture.subscribe();
    let mut encoder = match open_encoder(
        video_codec,
        active.fps,
        active.bitrate_kbps,
        active.max_width,
        active.max_height,
        active.matrix,
        speed_preset,
        encoder_preference,
    ) {
        Ok(encoder) => encoder,
        Err(error) => {
            // Startup failure is reported through video_state=failed (the
            // supervisor publishes the returned reason) instead of exiting
            // the process or silently disabling video; control-only
            // sessions keep working.
            return Err(format!(
                "{video_codec:?} encoder failed at startup ({error}); pick a supported codec via --codec"
            ));
        }
    };
    // Capture pipeline and encoder are open, but readiness is only claimed
    // once encoded output has actually been produced (see the ready rule at
    // the encode step below). Publishing `initializing` also clears any
    // failed status left over from the bounded startup retry loop above.
    let mut video_failed = false;
    sharing_state.set_video(VideoServiceStatus::initializing());
    let mut previous: Option<Arc<CapturedFrame>> = None;
    // Encode-attempt bookkeeping: the keyframe baseline, the retry an
    // encode failure owes the viewer, and the consecutive-failure streak
    // reported past ENCODE_FAILURE_REPORT_AT (see EncodeRetryState).
    let mut retry = EncodeRetryState::fresh_pipeline();
    let mut encoder_generation_changed = false;
    let mut next_frame = Instant::now();
    // Exact static detection skips all encoding work on an unchanged desktop.
    // CPU H264 retains shared pixels; other encoders keep their tile regions.
    let mut differ = FrameAnalysis::for_encoder(&encoder);
    // Reusable encode-output buffer: cleared (not reallocated) each frame. The
    // capture loop is single-threaded, but a `parking_lot::Mutex` keeps the
    // pool borrow discipline explicit and costs only ~ns uncontended.
    let packet_pool = Mutex::new(Vec::<EncodedVideoFrame>::new());
    // Consecutive reopen failures for the currently requested display;
    // reported as a stopped video service past the threshold.
    // Consecutive capture_frame failures; same reporting threshold.
    let mut frame_failures = 0u32;
    // Pacing timestamps for the bounded reconfiguration and recovery-probe
    // retry loops below.
    let mut last_reconfig_attempt = Instant::now();
    let mut last_recovery_probe = Instant::now();
    let mut profiled_frames = 0u64;

    while !stop.load(Ordering::Acquire) {
        if packet_tx.receiver_count() == 0 {
            capture.pause();
            // A broadcast channel without viewers is idle, not disconnected.
            // Keep the worker alive for a later connection, without capturing.
            retry.force_keyframe = true;
            next_frame = Instant::now();
            if recovery_probe_due(video_failed, last_recovery_probe.elapsed()) {
                last_recovery_probe = Instant::now();
                // Bounded recovery probe: a failed pipeline with no viewers
                // must still heal itself (reattached display, freed encoder
                // resources) instead of sleeping until the next viewer trips
                // over the corpse. One full open attempt per interval, none
                // once recovered.
                let (max_width, max_height, bitrate_kbps, fps, color_matrix) =
                    stream_config.snapshot();
                let requested_display = display_index.load(Ordering::SeqCst);
                let probe = open_encoder(
                    video_codec,
                    fps,
                    bitrate_kbps,
                    max_width,
                    max_height,
                    color_matrix,
                    speed_preset,
                    encoder_preference,
                );
                match probe {
                    Ok(new_encoder) => {
                        capture = shared_capture.subscribe();
                        encoder = new_encoder;
                        active = ActivePipeline {
                            display: requested_display,
                            max_width,
                            max_height,
                            bitrate_kbps,
                            fps,
                            matrix: color_matrix,
                        };
                        frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
                        next_frame = Instant::now();
                        previous = None;
                        differ = FrameAnalysis::for_encoder(&encoder);
                        retry = EncodeRetryState::fresh_pipeline();
                        frame_failures = 0;
                        video_failed = false;
                        // Not `ready`: with no subscriber nothing has been
                        // encoded yet. The first viewer's first frame will
                        // prove the reopened pipeline end to end.
                        sharing_state.set_video(VideoServiceStatus::initializing());
                        info!(
                            "recovery probe reopened the video pipeline (display {requested_display})"
                        );
                    }
                    Err(error) => {
                        debug!(
                            "recovery probe still failing (display {requested_display}: {error}); \
                             next attempt in {:?}",
                            RECOVERY_PROBE_INTERVAL
                        );
                    }
                }
            }
            thread::sleep(Duration::from_millis(100));
            continue;
        }
        if let Some((id, preference)) = encoder_runtime.pending() {
            match open_encoder(
                video_codec,
                active.fps,
                active.bitrate_kbps,
                active.max_width,
                active.max_height,
                active.matrix,
                speed_preset,
                preference,
            ) {
                Ok(candidate) if encoder_runtime.acknowledge(id) => {
                    encoder = candidate;
                    encoder_preference = preference;
                    encoder_generation_changed = true;
                    previous = None;
                    differ = FrameAnalysis::for_encoder(&encoder);
                    retry = EncodeRetryState::fresh_pipeline();
                }
                Ok(_) => {} // Superseded while opening; discard this candidate.
                Err(error) => encoder_runtime.fail(id, error.to_string()),
            }
        }
        retry.force_keyframe |= stream_config.take_keyframe_request();
        let (max_width, max_height, bitrate_kbps, fps, color_matrix) = stream_config.snapshot();
        let requested_display = display_index.load(Ordering::SeqCst);
        let reconfig_requested = active.differs_from(
            requested_display,
            max_width,
            max_height,
            bitrate_kbps,
            fps,
            color_matrix,
        );
        if reconfig_retry_due(reconfig_requested, last_reconfig_attempt.elapsed()) {
            last_reconfig_attempt = Instant::now();
            let target_display = requested_display;
            // Open the replacement encoder before committing this viewer's
            // configuration. Shared capture remains open and other viewers
            // continue. Failed requests retry on the paced cadence.
            match open_encoder(
                video_codec,
                fps,
                bitrate_kbps,
                max_width,
                max_height,
                color_matrix,
                speed_preset,
                encoder_preference,
            ) {
                Ok(new_encoder) => {
                    let requested = ActivePipeline {
                        display: target_display,
                        max_width,
                        max_height,
                        bitrate_kbps,
                        fps,
                        matrix: color_matrix,
                    };
                    active = reconfig_decision(&requested, &active, true);
                    capture = shared_capture.subscribe();
                    encoder = new_encoder;
                    frame_interval = Duration::from_micros(1_000_000 / u64::from(fps.max(1)));
                    next_frame = Instant::now();
                    previous = None;
                    differ = FrameAnalysis::for_encoder(&encoder);
                    retry = EncodeRetryState::fresh_pipeline();
                    video_failed = false;
                    // The new pipeline is unproven until it encodes.
                    sharing_state.set_video(VideoServiceStatus::initializing());
                    info!(
                        "stream config updated — display={} {}x{} {}kbps {}fps {:?}",
                        active.display,
                        active.max_width,
                        active.max_height,
                        active.bitrate_kbps,
                        active.fps,
                        active.matrix
                    );
                }
                Err(error) => {
                    // Keep the working encoder and its committed settings.
                    warn!(
                        "encoder reopen failed ({error}); keeping previous capture \
                                 pipeline, encoder and config (display={} {}x{})",
                        active.display, active.max_width, active.max_height
                    );
                }
            }
        }

        let capture_started = Instant::now();
        let mut raw_frame = match capture.capture_frame() {
            Ok(frame) => {
                if frame_failures > 0 {
                    // Frames flow again after a reported outage: force a
                    // keyframe so the recovered frame is actually encoded
                    // and readiness re-proven (see the ready rule at the
                    // encode step) instead of staying `failed` on a desktop
                    // that happens to be identical to the pre-outage one.
                    retry.force_keyframe = true;
                    frame_failures = 0;
                }
                frame
            }
            Err(error) => {
                frame_failures = frame_failures.saturating_add(1);
                warn!("screen frame unavailable ({error}); retrying in 1s");
                if frame_failures >= CAPTURE_FAILURE_REPORT_AT {
                    video_failed = true;
                    sharing_state.set_video(VideoServiceStatus::failed(format!(
                        "screen frame unavailable (display {}: {error})",
                        active.display
                    )));
                }
                thread::sleep(CAPTURE_RETRY_INTERVAL);
                continue;
            }
        };
        let capture_wait_us = capture_started.elapsed().as_micros() as u64;
        let capture_us = capture
            .last_frame_timing()
            .map(|timing| timing.0.saturating_add(timing.1))
            .unwrap_or(capture_wait_us);
        let preparation_started = Instant::now();
        if let Some(recovered_display) = capture.active_display_index() {
            if recovered_display != active.display {
                info!(
                    "capture output re-enumerated: display {} -> {recovered_display}",
                    active.display
                );
                active.display = recovered_display;
                display_index.store(recovered_display, Ordering::SeqCst);
                previous = None;
                differ.reset();
                retry.force_keyframe = true;
            }
        }
        let zero_copy = raw_frame.prefers_zero_copy_encode(active.max_width, active.max_height);
        if !zero_copy {
            if raw_frame.data.is_empty() {
                Arc::make_mut(&mut raw_frame).ensure_cpu_pixels();
            }
            if let Some(prev) = &mut previous {
                if prev.data.is_empty() {
                    Arc::make_mut(prev).ensure_cpu_pixels();
                }
            }
        }
        if encoder_runtime.activity_active() {
            encoder_runtime.paint_activity(Arc::make_mut(&mut raw_frame));
        }
        let frame = if raw_frame.width <= active.max_width && raw_frame.height <= active.max_height
        {
            raw_frame
        } else {
            match downscale_cpu_frame(&raw_frame, active.max_width, active.max_height) {
                Ok(frame) => Arc::new(frame),
                Err(error) => {
                    warn!("frame resize failed: {error}");
                    continue;
                }
            }
        };

        let scale_us = preparation_started.elapsed().as_micros() as u64;
        let analysis_started = Instant::now();

        // --- Exact frame differencing (static-desktop skip) ------------------
        // CPU H264 only needs exact changed/unchanged detection; it ignores
        // tile regions. Other encoders retain the exact 32×32 tile comparison.
        // A fully static desktop
        // yields zero dirty regions → we skip the encode entirely (no YUV
        // conversion, no encoder work, no packet allocation). On a differ error
        // we fall back to "everything dirty" so the frame is still encoded.
        let dirty = differ.diff(&frame).unwrap_or_else(|_| {
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: frame.width,
                height: frame.height,
            }]
        });
        // Static AV1 captures may skip work, except when the encoder explicitly
        // grants a bounded duplicate budget to release a buffered real frame.
        let static_action = static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            encoder.pending_output(),
            retry.owed,
        );
        if static_action == StaticCaptureAction::Skip {
            debug!(pending = ?encoder.pending_output(), "Skipping encode: frame identical");
            // Deliberate skip on an unchanged desktop: the viewer's health
            // policy may count this as idle-but-healthy (see
            // `note_deliberate_capture_skip`).
            note_deliberate_capture_skip(&desktop_idle_signal, now_millis());
            next_frame += frame_interval;
            thread::sleep(next_frame.saturating_duration_since(Instant::now()));
            continue;
        }
        let flush_pending = static_action == StaticCaptureAction::FlushPending;
        let full_frame = dirty.len() == 1
            && dirty[0].x == 0
            && dirty[0].y == 0
            && dirty[0].width == frame.width
            && dirty[0].height == frame.height;
        if !full_frame {
            debug!(
                "Encoding {} dirty region(s) of {}×{} (partial update)",
                dirty.len(),
                frame.width,
                frame.height
            );
        }

        let motion = if flush_pending || !encoder.uses_motion_tuning() {
            MotionMetrics::default()
        } else {
            previous
                .as_ref()
                .map(|prev| MotionMetrics::from_diff(&compute_motion_diff(prev, &frame)))
                .unwrap_or_default()
        };
        // Motion estimates tune quality; they must never discard visible
        // changes. The exact comparison above already skips unchanged
        // captures. Sampling can miss a cursor, caret or single text edit,
        // and FrameAnalysis has adopted this frame before encoding it.

        let analysis_us = analysis_started.elapsed().as_micros() as u64;
        // --- Encode into a pooled output buffer ------------------------------
        // The buffer is borrowed from `packet_pool`, filled, drained onto the
        // broadcast channel, then returned — its capacity is reused across
        // frames instead of allocating a fresh Vec every time.
        let mut packet_buf = std::mem::take(&mut *packet_pool.lock());
        let encode_started = Instant::now();
        let encode_result = if flush_pending {
            debug!("Flushing one bounded AV1 duplicate");
            encoder.flush_pending_into(&frame, &mut packet_buf)
        } else {
            encoder.encode_into(
                &frame,
                retry.force_keyframe,
                &motion,
                &dirty,
                &mut packet_buf,
            )
        };
        if let Err(error) = encode_result {
            // The retry obligation (see EncodeRetryState): the differ has
            // already adopted this capture as its baseline, so without
            // invalidating it a subsequently unchanged desktop would skip
            // the re-attempt forever and the viewer would keep the last
            // delivered frame.
            retry.note_encode_failure(&mut differ);
            warn!("video encode failed ({error}); attempt {}", retry.failures);
            // A post-ready encoder that keeps failing must not stay Ready
            // forever: past the bounded streak the service is reported
            // failed with its reason while the worker keeps retrying.
            if let Some(status) = encode_failure_status(retry.failures, &error.to_string()) {
                video_failed = true;
                sharing_state.set_video(status);
            }
            packet_buf.clear();
            *packet_pool.lock() = packet_buf;
            next_frame += frame_interval;
            thread::sleep(next_frame.saturating_duration_since(Instant::now()));
            continue;
        }
        // The encode call itself succeeded (even if the one-frame lookahead
        // has not released its packet yet): the failure streak and any owed
        // retry clear.
        retry.note_encode_success();
        let encode_us = encode_started.elapsed().as_micros() as u64;
        if !packet_buf.is_empty() {
            encoder_runtime.commit(
                &encoder,
                frame.width,
                frame.height,
                active.fps,
                active.bitrate_kbps,
                encoder_generation_changed,
            );
            encoder_generation_changed = false;
            encoder_runtime.record(
                packet_buf.len() as u64,
                packet_buf
                    .iter()
                    .map(|packet| packet.data.len() as u64)
                    .sum(),
                encode_us,
            );
        }
        profiled_frames += 1;
        if profiled_frames.is_multiple_of(60) {
            info!(
                capture_us,
                capture_wait_us, scale_us, analysis_us, encode_us, "native pipeline timing"
            );
        }
        lumina_core::pipeline_latency::record_sample(
            lumina_core::pipeline_latency::PipelineSample {
                capture_us: Some(
                    capture_us
                        .saturating_add(scale_us)
                        .saturating_add(analysis_us),
                ),
                encode_us: Some(encode_us),
                ..Default::default()
            },
        );
        let frame_timestamp_us = frame.timestamp_us;
        previous =
            if encoder.uses_motion_tuning() || encoder.pending_output() != PendingOutput::None {
                Some(frame)
            } else {
                None
            };

        for encoded in &mut packet_buf {
            // Hardware encoders may release an earlier frame after a bounded
            // lookahead. Keep its original capture timestamp for latency and
            // presentation ordering; software backends may leave it unset.
            if encoded.timestamp_us == 0 {
                encoded.timestamp_us = frame_timestamp_us;
            }
        }
        let delivered = packet_buf.len();
        if delivered > 0 {
            debug!(
                delivered,
                keyframes = packet_buf
                    .iter()
                    .filter(|packet| packet.is_keyframe)
                    .count(),
                "capture/encode produced packets"
            );
        }
        for encoded in packet_buf.drain(..) {
            // The final viewer may leave between receiver_count and send.
            // The next loop iteration will idle until another viewer arrives.
            let span = lumina_core::stage_trace::Span::start(
                lumina_core::stage_trace::Stage::CapturePublish,
                0,
                encoded.timestamp_us,
            );
            let keyframe = u64::from(encoded.is_keyframe);
            let bytes = encoded.data.len() as u64;
            let result = packet_tx.send(encoded);
            span.finish(
                if result.is_ok() {
                    lumina_core::stage_trace::Outcome::Success
                } else {
                    lumina_core::stage_trace::Outcome::Rejected
                },
                [keyframe, bytes, capture_us, encode_us],
            );
        }
        // Readiness rule (see `video_status_after_encode`): `ready` means
        // encoded output was actually produced and delivered — never merely
        // that the encoder opened. One delivered frame also re-proves the
        // pipeline after any recovered failure. set_video is change-gated,
        // so the steady state writes nothing.
        if delivered > 0 {
            video_failed = false;
        }
        sharing_state.set_video(video_status_after_encode(sharing_state.video(), delivered));
        *packet_pool.lock() = packet_buf;

        next_frame += frame_interval;
        thread::sleep(next_frame.saturating_duration_since(Instant::now()));
    }
    Ok(())
}

fn even_dimension(value: u32) -> u32 {
    if value.is_multiple_of(2) {
        value
    } else {
        value.saturating_sub(1).max(2)
    }
}

#[allow(clippy::too_many_arguments)]
fn open_encoder(
    codec: VideoCodec,
    max_fps: u32,
    target_bitrate_kbps: u32,
    encode_width: u32,
    encode_height: u32,
    color_matrix: lumina_encode::yuv::ColorMatrix,
    speed_preset: u8,
    preference: EncoderPreference,
) -> lumina_core::error::Result<VideoEncoderBackend> {
    let config = VideoEncoderConfig {
        codec,
        max_fps,
        target_bitrate_kbps,
        encode_width: even_dimension(encode_width),
        encode_height: even_dimension(encode_height),
        color_matrix,
        speed_preset,
    };
    VideoEncoderBackend::open_with_preference(config, preference)
}

#[cfg(test)]
/// Test helper: an all-true host permission set for intersection tests.
#[cfg(test)]
fn sample_permissions() -> control::HostPermissions {
    control::HostPermissions {
        view: true,
        input: true,
        clipboard: true,
        files: true,
        app_launch: true,
        theme: true,
        system: true,
        admin: true,
    }
}

#[cfg(test)]
mod tests {
    struct SupervisedDirectPeer {
        client_connection: lumina_transport::quic::QuicConnection,
        client_control: lumina_transport::quic::ControlStream,
        host_connection: lumina_transport::quic::QuicConnection,
        host_control: lumina_transport::quic::ControlStream,
        _supervisor: TrustSupervisorGuard,
    }

    async fn supervised_direct_peer(
        server: Arc<QuicServer>,
        trust: Arc<trust_store::LiveTrustState>,
        credential: &[u8],
    ) -> SupervisedDirectPeer {
        let accepting = server.clone();
        let host = tokio::spawn(async move {
            let connection = accepting.accept().await.unwrap();
            let mut control = connection.accept_control_stream().await.unwrap();
            let (_authenticated, admitted_grant) =
                authenticate_direct_control(&mut control, &trust)
                    .await
                    .unwrap();
            let guard = spawn_trust_supervisor(
                trust,
                admitted_grant,
                "actual-direct-grant-fixture".into(),
                connection.clone(),
            );
            (connection, control, guard)
        });
        let client = lumina_transport::QuicClient::new(
            QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            },
            server.identity(),
        )
        .unwrap();
        let client_connection = client.connect(server.local_addr().unwrap()).await.unwrap();
        let mut client_control = client_connection.open_control_stream().await.unwrap();
        lumina_transport::client_handshake(&mut client_control, credential)
            .await
            .unwrap();
        let (host_connection, host_control, supervisor) = host.await.unwrap();
        assert!(client_control.crypto_enabled() && host_control.crypto_enabled());
        SupervisedDirectPeer {
            client_connection,
            client_control,
            host_connection,
            host_control,
            _supervisor: supervisor,
        }
    }

    async fn direct_grant_change_retires_only_its_admitted_peer(rotate: bool) {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let server = Arc::new(
            QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap(),
        );
        let root = std::env::temp_dir().join(format!(
            "lumina-direct-grant-change-{}-{rotate}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&root);
        let path = root.join("trust.json");
        let mut store =
            DeviceTrustStore::load_or_migrate(&path, server.identity().cert().as_ref(), None)
                .unwrap();
        let affected_secret = generate_device_credential().unwrap();
        let unaffected_secret = generate_device_credential().unwrap();
        let scopes = vec!["view".into(), "input".into()];
        store
            .enroll("affected", "Affected", &affected_secret, &scopes)
            .unwrap();
        store
            .enroll("unaffected", "Unaffected", &unaffected_secret, &scopes)
            .unwrap();
        let trust = Arc::new(trust_store::LiveTrustState::new(store, None));
        let mut affected =
            supervised_direct_peer(server.clone(), trust.clone(), affected_secret.as_bytes()).await;
        let mut unaffected =
            supervised_direct_peer(server.clone(), trust, unaffected_secret.as_bytes()).await;
        let mut editor =
            DeviceTrustStore::load_or_migrate(&path, server.identity().cert().as_ref(), None)
                .unwrap();
        if rotate {
            editor
                .rotate("affected", &generate_device_credential().unwrap())
                .unwrap();
        } else {
            editor
                .enroll("affected", "Affected", &affected_secret, &["view".into()])
                .unwrap();
        }
        let retirement = tokio::time::timeout(
            Duration::from_secs(3),
            affected.client_control.recv_message(),
        )
        .await;
        assert!(retirement.is_ok_and(|result| result.is_err()), "an authenticated peer parked on controls must retire when its admitted credential or scopes change");
        // The unaffected peer still transfers an actual encrypted record.
        unaffected
            .host_control
            .send_message(&lumina_core::control::ControlMessage {
                kind: lumina_core::control::MSG_DESKTOP_IDLE,
                payload: vec![],
            })
            .await
            .unwrap();
        let response = tokio::time::timeout(
            Duration::from_secs(1),
            unaffected.client_control.recv_message(),
        )
        .await
        .unwrap()
        .unwrap();
        assert_eq!(response.kind, lumina_core::control::MSG_DESKTOP_IDLE);
        affected.host_connection.close(0, b"fixture complete");
        affected.client_connection.close(0, b"fixture complete");
        unaffected.host_connection.close(0, b"fixture complete");
        unaffected.client_connection.close(0, b"fixture complete");
        drop((affected, unaffected));
        std::fs::remove_dir_all(root).unwrap();
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn direct_peer_rotation_retires_only_the_affected_parked_session() {
        direct_grant_change_retires_only_its_admitted_peer(true).await;
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn direct_peer_scope_reduction_retires_only_the_affected_parked_session() {
        direct_grant_change_retires_only_its_admitted_peer(false).await;
    }

    #[test]
    fn application_cli_can_require_pairing_without_an_endpoint_password() {
        let parsed = Args::try_parse_from([
            "lumina-host-agent",
            "--require-pairing",
            "--relay-routing-password-file",
            "/tmp/unused-routing-only-secret",
        ]);
        assert!(
            parsed.is_ok(),
            "application sharing must accept the modern pairing and independent routing options"
        );
        let args = parsed.unwrap();
        assert!(args.require_pairing);
        assert!(args.device_password.is_none() && args.device_password_file.is_none());
    }

    #[test]
    fn pairing_export_keeps_endpoint_identity_and_routing_credentials_separate() {
        let identity = tls::generate_self_signed().unwrap();
        let root =
            std::env::temp_dir().join(format!("lumina-routed-export-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let routing = root.join("routing-only");
        let output = root.join("pairing.lumina");
        sharing_service::write_test_private_file(&routing, b"relay-known-routing-secret");
        let args = Args::try_parse_from([
            "lumina-host-agent",
            "--pairing-device-id",
            "independent-viewer",
            "--advertise-address",
            "192.0.2.1:4433",
            "--export-pairing",
            output.to_str().unwrap(),
            "--relay",
            "https://relay.example.test/",
            "--relay-device-id",
            "123456789",
            "--relay-routing-password-file",
            routing.to_str().unwrap(),
            "--allow-theme",
        ])
        .unwrap();
        let mut store = DeviceTrustStore::load_or_migrate(
            root.join("trust.json"),
            identity.cert().as_ref(),
            None,
        )
        .unwrap();
        export_pairing_profile(&args, &identity, &mut store).unwrap();
        let file = std::fs::read_to_string(&output).unwrap();
        let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
            .decode(file.trim().strip_prefix("lumina://host?data=").unwrap())
            .unwrap();
        let payload: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(payload["relayDeviceId"].as_str(), Some("123456789"));
        assert_eq!(
            payload["relayUrl"].as_str(),
            Some("https://relay.example.test/")
        );
        assert!(payload["relayRoutingPassword"].as_str() == Some("relay-known-routing-secret"));
        let enrolled = store.active_credentials();
        assert_eq!(enrolled.len(), 1);
        assert_eq!(enrolled[0].device_id, "independent-viewer");
        assert!(payload["credential"].as_str().unwrap().as_bytes() == enrolled[0].credential);
        assert!(payload["credential"] != payload["relayRoutingPassword"]);
        assert!(
            payload["certificate"].as_str().unwrap()
                == base64::engine::general_purpose::STANDARD.encode(identity.cert().as_ref())
        );
        let permissions = payload["permissions"].as_array().unwrap();
        assert!(permissions.contains(&serde_json::json!("theme")));
        assert!(!permissions.contains(&serde_json::json!("app_launch")));
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_eq!(
                std::fs::metadata(output).unwrap().permissions().mode() & 0o777,
                0o600
            );
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn invalid_routing_cannot_leave_an_enrolled_partial_pairing() {
        let identity = tls::generate_self_signed().unwrap();
        let root =
            std::env::temp_dir().join(format!("lumina-invalid-route-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let output = root.join("pairing.lumina");
        let mut args = Args::try_parse_from([
            "lumina-host-agent",
            "--pairing-device-id",
            "independent-viewer",
            "--advertise-address",
            "127.0.0.1:4433",
            "--export-pairing",
            output.to_str().unwrap(),
            "--relay",
            "https://relay.example.test/",
            "--relay-device-id",
            "123456789",
        ])
        .unwrap();
        let mut store = DeviceTrustStore::load_or_migrate(
            root.join("trust.json"),
            identity.cert().as_ref(),
            None,
        )
        .unwrap();
        for (id, url) in [
            ("123", "https://relay.example.test/"),
            ("123456789", "http://localhost.attacker.test/"),
            ("123456789", "https://user:password@relay.example.test/"),
        ] {
            args.relay_device_id = Some(id.into());
            args.relay = Some(url.into());
            assert!(export_pairing_profile(&args, &identity, &mut store).is_err());
            assert_eq!(store.list().count(), 0);
            assert!(!output.exists());
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn private_routing_file_is_bounded_and_rejects_public_or_linked_data() {
        let root = std::env::temp_dir().join(format!("lumina-routing-file-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("routing");
        sharing_service::write_test_private_file(&path, &vec![b'x'; 4097]);
        assert!(read_private_credential(&path).is_err());
        sharing_service::write_test_private_file(&path, b"routing-only\n");
        assert!(read_private_credential(&path).is_ok());
        #[cfg(unix)]
        {
            use std::os::unix::fs::{symlink, PermissionsExt};
            symlink(&path, root.join("link")).unwrap();
            assert!(read_private_credential(&root.join("link")).is_err());
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o644)).unwrap();
            assert!(read_private_credential(&path).is_err());
        }
        std::fs::remove_dir_all(root).unwrap();
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn unpaired_application_listener_rejects_empty_credentials() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let server = Arc::new(
            QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap(),
        );
        let root =
            std::env::temp_dir().join(format!("lumina-unpaired-listener-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let store = DeviceTrustStore::load_or_migrate(
            root.join("trust.json"),
            server.identity().cert().as_ref(),
            None,
        )
        .unwrap();
        let mut args = Args::try_parse_from(["lumina-host-agent", "--require-pairing"]).unwrap();
        assert!(!anonymous_development_allowed(&args, &store).unwrap());
        args.moq_relay = Some("https://moq.example.test/".into());
        assert!(anonymous_development_allowed(&args, &store).is_err());
        args.moq_relay = None;
        args.require_pairing = false;
        assert!(
            anonymous_development_allowed(&args, &store).is_err(),
            "a bare LAN listener never starts anonymously"
        );
        args.bind = "127.0.0.1:4433".parse().unwrap();
        assert!(anonymous_development_allowed(&args, &store).unwrap());
        let trust = Arc::new(trust_store::LiveTrustState::new(store, None));
        let (accepted, id, encrypted) = real_direct_authentication(server, trust, b"").await;
        assert!(!accepted && id.is_none() && !encrypted);
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn pairing_export_refuses_the_legacy_relay_known_secret() {
        let identity = tls::generate_self_signed().unwrap();
        let root =
            std::env::temp_dir().join(format!("lumina-legacy-export-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let output = root.join("pairing.lumina");
        let args = Args::try_parse_from([
            "lumina-host-agent",
            "--device-password",
            "relay-known-routing-secret",
            "--advertise-address",
            "127.0.0.1:4433",
            "--export-pairing",
            output.to_str().unwrap(),
        ])
        .unwrap();
        let mut store = DeviceTrustStore::load_or_migrate(
            root.join("trust.json"),
            identity.cert().as_ref(),
            args.device_password.as_deref(),
        )
        .unwrap();
        assert!(
            export_pairing_profile(&args, &identity, &mut store).is_err(),
            "pairing export must require independent device enrollment"
        );
        assert!(!output.exists());
        std::fs::remove_dir_all(root).unwrap();
    }

    async fn real_direct_authentication(
        server: Arc<lumina_transport::QuicServer>,
        trust: Arc<trust_store::LiveTrustState>,
        credential: &[u8],
    ) -> (bool, Option<String>, bool) {
        let accepting = server.clone();
        let host = tokio::spawn(async move {
            let connection = accepting.accept().await.unwrap();
            let mut control = connection.accept_control_stream().await.unwrap();
            let result = authenticate_direct_control(&mut control, &trust).await;
            let id = result
                .as_ref()
                .ok()
                .map(|(auth, _)| auth.credential_id.clone());
            if result.is_err() {
                connection.close(0, b"pairing required");
            }
            (connection, control, id)
        });
        let client = lumina_transport::QuicClient::new(
            QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            },
            server.identity(),
        )
        .unwrap();
        let connection = client.connect(server.local_addr().unwrap()).await.unwrap();
        let mut control = connection.open_control_stream().await.unwrap();
        let result = tokio::time::timeout(
            Duration::from_secs(3),
            lumina_transport::client_handshake(&mut control, credential),
        )
        .await
        .expect("the actual direct listener must complete or reject authentication");
        let (host_connection, host_control, id) = host.await.unwrap();
        let encrypted = host_control.crypto_enabled() && control.crypto_enabled();
        host_connection.close(0, b"fixture complete");
        (result.is_ok(), id, encrypted)
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 2)]
    async fn direct_listener_rejects_relay_known_legacy_but_accepts_independent_pairing() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let server = Arc::new(
            QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap(),
        );
        let root =
            std::env::temp_dir().join(format!("lumina-direct-pairing-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let mut store = DeviceTrustStore::load_or_migrate(
            root.join("device-trust.json"),
            server.identity().cert().as_ref(),
            Some("relay-known-routing-secret"),
        )
        .unwrap();
        let independent = generate_device_credential().unwrap();
        store
            .enroll(
                "independent-viewer",
                "Viewer",
                &independent,
                &["view".into()],
            )
            .unwrap();
        // Renaming a migrated credential is not independent enrollment.
        store
            .enroll(
                "renamed-legacy",
                "Old viewer",
                "relay-known-routing-secret",
                &["view".into()],
            )
            .unwrap();
        let trust = Arc::new(trust_store::LiveTrustState::new(store, None));
        let (accepted, id, encrypted) =
            real_direct_authentication(server.clone(), trust.clone(), independent.as_bytes()).await;
        assert!(accepted && encrypted);
        assert_eq!(id.as_deref(), Some("independent-viewer"));
        let (accepted, id, encrypted) = real_direct_authentication(
            server.clone(),
            trust.clone(),
            b"relay-known-routing-secret",
        )
        .await;
        assert!(
            !accepted && id.is_none() && !encrypted,
            "relay-known legacy credentials must not authenticate the production direct listener"
        );
        let mut editor = DeviceTrustStore::load_or_migrate(
            root.join("device-trust.json"),
            server.identity().cert().as_ref(),
            None,
        )
        .unwrap();
        editor.revoke(trust_store::LEGACY_DEVICE_ID).unwrap();
        let (accepted, id, encrypted) =
            real_direct_authentication(server, trust, b"relay-known-routing-secret").await;
        assert!(
            !accepted && id.is_none() && !encrypted,
            "revoking the retained legacy record cannot revive a renamed copy"
        );
        std::fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn viewer_failure_is_scoped_and_capture_recovery_requires_encoded_delivery() {
        let host = SharingState::new(None, serde_json::json!({}));
        let first = host.viewer();
        let second = host.viewer();
        first.set_video(VideoServiceStatus::ready());
        assert!(host.video_ready());
        second.set_video(VideoServiceStatus::failed("encoder unavailable"));
        assert!(host.video_ready());
        host.set_video(VideoServiceStatus::failed("capture unavailable"));
        first.set_video(VideoServiceStatus::ready());
        assert!(!host.video_offered());
        host.set_video(VideoServiceStatus::initializing());
        assert!(host.video_offered());
        assert!(!host.video_ready());
        first.set_video(VideoServiceStatus::ready());
        assert!(host.video_ready());
        assert!(!second.video_ready());
    }

    use super::*;

    #[test]
    fn video_status_transitions_are_truthful() {
        // init -> ready
        let initializing = VideoServiceStatus::initializing();
        assert!(!initializing.is_ready());
        let ready = VideoServiceStatus::ready();
        assert!(ready.is_ready());
        assert_eq!(ready.reason, None);
        assert_eq!(VideoServiceState::Ready.as_str(), "ready");

        // init -> failed(reason)
        let failed = VideoServiceStatus::failed("encoder failed at startup");
        assert!(!failed.is_ready());
        assert_eq!(failed.state, VideoServiceState::Failed);
        assert_eq!(failed.reason.as_deref(), Some("encoder failed at startup"));
        assert_eq!(VideoServiceState::Failed.as_str(), "failed");
        assert_eq!(VideoServiceState::Initializing.as_str(), "initializing");
    }

    #[test]
    fn capture_open_failures_report_stopped_state_without_retargeting() {
        // Below the threshold the worker keeps initializing/retrying.
        for failures in 0..CAPTURE_FAILURE_REPORT_AT {
            assert_eq!(capture_open_failure_status(failures, 2, "no signal"), None);
        }
        // At and past the threshold the video service is stopped with the
        // requested display and underlying error in the reason...
        let status = capture_open_failure_status(CAPTURE_FAILURE_REPORT_AT, 2, "no signal")
            .expect("stopped status");
        assert_eq!(status.state, VideoServiceState::Failed);
        let reason = status.reason.expect("reason");
        assert!(
            reason.contains("selected display unavailable"),
            "unexpected reason: {reason}"
        );
        assert!(reason.contains("display 2"), "unexpected reason: {reason}");
        assert!(reason.contains("no signal"), "unexpected reason: {reason}");
        // ...and repeated failures keep reporting the SAME output identity
        // (no silent substitution of another display can be expressed here).
        let later = capture_open_failure_status(CAPTURE_FAILURE_REPORT_AT + 3, 2, "still down")
            .expect("stopped status");
        assert!(later.reason.expect("reason").contains("display 2"));
    }

    #[test]
    fn capture_worker_exit_is_always_a_failure_with_reason() {
        // A clean return from the never-ending encode loop is still a dead
        // worker and must not leave videoState at ready/initializing.
        let unexpected = capture_worker_exit_status(Ok(Ok(())));
        assert_eq!(unexpected.state, VideoServiceState::Failed);
        assert_eq!(
            unexpected.reason.as_deref(),
            Some("capture worker exited unexpectedly")
        );

        let startup = capture_worker_exit_status(Ok(Err("encoder failed at startup".to_owned())));
        assert_eq!(startup.reason.as_deref(), Some("encoder failed at startup"));

        let panicked = capture_worker_exit_status(Err(
            Box::new("encoder exploded") as Box<dyn std::any::Any + Send>
        ));
        assert_eq!(
            panicked.reason.as_deref(),
            Some("capture worker panicked: encoder exploded")
        );

        let panicked_string = capture_worker_exit_status(Err(
            Box::new("boom".to_owned()) as Box<dyn std::any::Any + Send>
        ));
        assert_eq!(
            panicked_string.reason.as_deref(),
            Some("capture worker panicked: boom")
        );

        let opaque =
            capture_worker_exit_status(Err(Box::new(42u8) as Box<dyn std::any::Any + Send>));
        assert_eq!(
            opaque.reason.as_deref(),
            Some("capture worker panicked: unknown panic payload")
        );
    }

    #[test]
    fn sharing_state_counts_watching_viewers() {
        let root = std::env::temp_dir().join(format!("lumina-viewers-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("state.json");
        let read = || -> serde_json::Value {
            serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap()
        };
        let state = SharingState::new(Some(path.clone()), serde_json::json!({"pid": 1}));
        assert_eq!(read()["viewers"], serde_json::json!(0));
        // A viewer's own encoder state counts against the root, never itself.
        let phone = state.viewer().presence();
        let laptop = state.presence();
        assert_eq!(read()["viewers"], serde_json::json!(2));
        drop(phone);
        assert_eq!(read()["viewers"], serde_json::json!(1));
        drop(laptop);
        assert_eq!(read()["viewers"], serde_json::json!(0));
        let _ = std::fs::remove_dir_all(&root);
    }

    #[test]
    fn sharing_state_publishes_honest_video_fields() {
        let root = std::env::temp_dir().join(format!(
            "lumina-sharing-state-{}-{:?}",
            std::process::id(),
            std::thread::current().id()
        ));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("state.json");

        let state = SharingState::new(
            Some(path.clone()),
            serde_json::json!({"nearbyReady": false, "pid": 4242, "port": 9000, "fingerprint": "abc"}),
        );
        let initial: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
        // Existing fields stay for compatibility; the new readiness split is
        // published before video is proven.
        assert_eq!(initial["nearbyReady"], serde_json::json!(false));
        assert_eq!(initial["pid"], serde_json::json!(4242));
        assert_eq!(initial["port"], serde_json::json!(9000));
        assert_eq!(initial["serviceRunning"], serde_json::json!(true));
        assert_eq!(initial["controlReady"], serde_json::json!(true));
        assert_eq!(initial["videoState"], serde_json::json!("initializing"));
        assert!(initial.get("videoFailReason").is_none());
        // Video is offered while initializing (subscribers wait for frames).
        assert!(state.video_offered());
        assert!(!state.video_ready());

        // init -> ready clears any reason field.
        state.set_video(VideoServiceStatus::ready());
        let ready: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
        assert_eq!(ready["videoState"], serde_json::json!("ready"));
        assert!(ready.get("videoFailReason").is_none());
        assert!(state.video_offered());
        assert!(state.video_ready());

        // ready -> failed(reason) surfaces why video stopped.
        state.set_video(VideoServiceStatus::failed(
            "selected display unavailable (display 2: no signal)",
        ));
        let failed: serde_json::Value =
            serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
        assert_eq!(failed["videoState"], serde_json::json!("failed"));
        assert_eq!(
            failed["videoFailReason"],
            serde_json::json!("selected display unavailable (display 2: no signal)")
        );
        // Failed withholds video; control-only remains.
        assert!(!state.video_offered());
        assert!(!state.video_ready());

        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn revoked_device_is_detected_between_auth_and_next_tick() {
        // Simulates the session loop's decision fn: a session authenticated
        // before the revocation must observe it on its next trust tick.
        let root = std::env::temp_dir().join(format!(
            "lumina-live-trust-{}-{:?}",
            std::process::id(),
            std::thread::current().id()
        ));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store =
            trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None)
                .unwrap();
        store
            .enroll(
                "phone-a",
                "A",
                "secret-a",
                &["view".to_owned(), "input".to_owned()],
            )
            .unwrap();
        let live = Arc::new(trust_store::LiveTrustState::new(store, None));
        live.refresh().unwrap();
        assert!(!live.session_revoked("phone-a"));

        // The CLI revokes while the session is streaming.
        let mut cli =
            trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None)
                .unwrap();
        cli.revoke("phone-a").unwrap();

        // Next tick: refresh + check => the loop closes the connection (and
        // the control loop's input injector drop releases held input).
        live.refresh().unwrap();
        assert!(live.session_revoked("phone-a"));

        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn ip_allowed_empty_list_admits_all() {
        assert!(ip_allowed("203.0.113.9".parse().unwrap(), &[]));
        assert!(ip_allowed("2001:db8::1".parse().unwrap(), &[]));
    }

    #[test]
    fn ip_allowed_cidr_v4_match_and_mismatch() {
        let allow: Vec<IpNet> = vec!["203.0.113.0/24".parse().unwrap()];
        assert!(ip_allowed("203.0.113.7".parse().unwrap(), &allow));
        assert!(!ip_allowed("198.51.100.1".parse().unwrap(), &allow));
    }

    #[test]
    fn ip_allowed_cidr_v6_match_and_mismatch() {
        let allow: Vec<IpNet> = vec!["2001:db8:1::/48".parse().unwrap()];
        assert!(ip_allowed("2001:db8:1::a".parse().unwrap(), &allow));
        assert!(!ip_allowed("2001:db8:2::a".parse().unwrap(), &allow));
    }

    #[test]
    fn timeout_none_policies_never_fire() {
        assert_eq!(
            check_session_timeouts(0, 0, None, None),
            None,
            "disabled policies must not disconnect"
        );
    }

    #[test]
    fn timeout_precedence_max_session_first() {
        let start = now_millis();
        // Both windows elapsed: max_session is checked (and reported) first.
        assert_eq!(
            check_session_timeouts(
                start.saturating_sub(10_000),
                start.saturating_sub(10_000),
                Some(5_000),
                Some(5_000)
            ),
            Some("max_session_exceeded")
        );
    }

    #[test]
    fn timeout_idle_fires_when_session_within_limit() {
        let start = now_millis();
        assert_eq!(
            check_session_timeouts(start, start.saturating_sub(10_000), None, Some(5_000)),
            Some("idle_timeout")
        );
    }

    #[test]
    fn timeout_saturates_before_epoch_inputs() {
        // last_input of 0 with a huge policy must not panic/overflow.
        assert_eq!(
            check_session_timeouts(0, 0, Some(u64::MAX), Some(u64::MAX)),
            None
        );
    }

    #[test]
    fn static_capture_action_flushes_once_then_skips() {
        assert_eq!(
            static_capture_action(
                false,
                true,
                PendingOutput::Flushable { remaining: 2 },
                false
            ),
            StaticCaptureAction::FlushPending
        );
        assert_eq!(
            static_capture_action(false, true, PendingOutput::Held, false),
            StaticCaptureAction::Skip
        );
        assert_eq!(
            static_capture_action(false, true, PendingOutput::None, false),
            StaticCaptureAction::Skip
        );
    }

    #[test]
    fn static_capture_action_keeps_first_and_changed_frames() {
        assert_eq!(
            static_capture_action(true, true, PendingOutput::None, false),
            StaticCaptureAction::Encode
        );
        assert_eq!(
            static_capture_action(false, false, PendingOutput::Held, false),
            StaticCaptureAction::Encode
        );
    }

    #[test]
    fn small_text_change_is_encoded_even_when_motion_sampling_misses_it() {
        let first = CapturedFrame {
            width: 1920,
            height: 1080,
            stride: 1920 * 4,
            timestamp_us: 1,
            data: vec![255; 1920 * 1080 * 4],
            format: lumina_capture::PixelFormat::Rgba,
            #[cfg(all(feature = "macos-hw", target_os = "macos"))]
            pixel_buffer: None,
        };
        let mut changed = first.clone();
        changed.timestamp_us = 2;
        // A small glyph/caret occupies much less than the old 0.3% gate.
        for y in 100..112 {
            for x in 100..108 {
                changed.data[(y * 1920 + x) * 4..][..3].fill(0);
            }
        }
        let first = Arc::new(first);
        let changed = Arc::new(changed);
        let motion = MotionMetrics::from_diff(&compute_motion_diff(&first, &changed));
        assert!(motion.change_percentage < 0.3);
        let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
            codec: VideoCodec::Vp9,
            encode_width: 1920,
            encode_height: 1080,
            max_fps: 30,
            target_bitrate_kbps: 2000,
            ..Default::default()
        })
        .unwrap();
        let mut differ = FrameAnalysis::for_encoder(&encoder);
        assert!(matches!(differ, FrameAnalysis::Tiles(_)));
        let mut packets = Vec::new();
        let dirty = differ.diff(&first).unwrap();
        encoder
            .encode_into(
                &first,
                true,
                &MotionMetrics::default(),
                &dirty,
                &mut packets,
            )
            .unwrap();
        assert!(!packets.is_empty());
        let dirty = differ.diff(&changed).unwrap();
        assert_eq!(
            static_capture_action(false, dirty.is_empty(), encoder.pending_output(), false),
            StaticCaptureAction::Encode
        );
        encoder
            .encode_into(&changed, false, &motion, &dirty, &mut packets)
            .unwrap();
        assert!(
            !packets.is_empty(),
            "small edit must produce a reference update"
        );
        // The next identical capture can skip only after the edit was encoded.
        assert!(differ.diff(&changed).unwrap().is_empty());
    }

    #[test]
    fn deliberate_static_skips_note_the_idle_healthy_signal() {
        // Decision-level replay of the capture/encode loop: a baseline and
        // a CHANGED frame encode (no idle statement), then identical
        // captures take the exact static-skip branch and stamp the shared signal the
        // control loop relays as MSG_DESKTOP_IDLE.
        let first = rgba_frame(0x33);
        let changed = rgba_frame(0x99);
        let mut differ = FrameAnalysis::Tiles(FrameDiffer::new());
        let mut retry = EncodeRetryState::fresh_pipeline();
        let idle_signal = Arc::new(AtomicU64::new(0));
        let mut now_ms = 1_000u64;

        // Baseline + changed frame: real encodes, never an idle statement.
        for frame in [&first, &changed] {
            let dirty = differ.diff(frame).expect("grid build");
            let action = static_capture_action(
                retry.force_keyframe,
                dirty.is_empty(),
                PendingOutput::None,
                retry.owed,
            );
            assert_eq!(action, StaticCaptureAction::Encode);
            retry.note_encode_success();
            now_ms += 16;
            assert_eq!(
                idle_signal.load(Ordering::Relaxed),
                0,
                "an encoded frame is production itself, not an idle statement"
            );
        }

        // Identical captures: the exact tile-skip branch stamps the signal.
        let dirty = differ.diff(&changed).expect("grid build");
        let action = static_capture_action(
            retry.force_keyframe,
            dirty.is_empty(),
            PendingOutput::None,
            retry.owed,
        );
        assert_eq!(action, StaticCaptureAction::Skip);
        note_deliberate_capture_skip(&idle_signal, now_ms);
        assert_eq!(idle_signal.load(Ordering::Relaxed), now_ms);

        // The relaying control loop only speaks while the stamp is fresh:
        // a worker that stops skipping (encodes again, fails, or dies) goes
        // quiet past the freshness window.
        assert!(control::should_relay_desktop_idle(
            true,
            idle_signal.load(Ordering::Relaxed),
            now_ms
        ));
        assert!(!control::should_relay_desktop_idle(
            true,
            idle_signal.load(Ordering::Relaxed),
            now_ms + control::DESKTOP_IDLE_SIGNAL_FRESHNESS_MS + 1
        ));
    }

    #[cfg(feature = "linux-software-h264")]
    #[test]
    fn cpu_h264_static_skip_forced_keyframe_and_failed_encode_recovery() {
        let mut encoder = VideoEncoderBackend::open_with_preference(
            VideoEncoderConfig {
                codec: VideoCodec::H264,
                encode_width: 64,
                encode_height: 64,
                ..Default::default()
            },
            EncoderPreference::Cpu,
        )
        .unwrap();
        assert!(!encoder.uses_motion_tuning());
        let mut differ = FrameAnalysis::for_encoder(&encoder);
        assert!(matches!(differ, FrameAnalysis::FullFrame(_)));
        let mut retry = EncodeRetryState::fresh_pipeline();
        let frame = rgba_frame(0x33);
        let mut packets = Vec::new();
        let idle = AtomicU64::new(0);

        let dirty = differ.diff(&frame).unwrap();
        assert_eq!(
            static_capture_action(
                retry.force_keyframe,
                dirty.is_empty(),
                encoder.pending_output(),
                retry.owed
            ),
            StaticCaptureAction::Encode
        );
        encoder
            .encode_into(
                &frame,
                retry.force_keyframe,
                &MotionMetrics::default(),
                &dirty,
                &mut packets,
            )
            .unwrap();
        assert!(packets[0].is_keyframe);
        retry.note_encode_success();

        let dirty = differ.diff(&frame).unwrap();
        assert_eq!(
            static_capture_action(
                retry.force_keyframe,
                dirty.is_empty(),
                encoder.pending_output(),
                retry.owed
            ),
            StaticCaptureAction::Skip
        );
        note_deliberate_capture_skip(&idle, 1_000);
        assert!(control::should_relay_desktop_idle(
            true,
            idle.load(Ordering::Relaxed),
            1_000
        ));

        // A keyframe request re-encodes even the same immutable pixels.
        retry.force_keyframe = true;
        assert_eq!(
            static_capture_action(
                retry.force_keyframe,
                dirty.is_empty(),
                encoder.pending_output(),
                retry.owed
            ),
            StaticCaptureAction::Encode
        );
        encoder
            .encode_into(
                &frame,
                retry.force_keyframe,
                &MotionMetrics::default(),
                &dirty,
                &mut packets,
            )
            .unwrap();
        assert!(packets[0].is_keyframe);
        retry.note_encode_success();

        // The real malformed-frame fallback reaches the codec and fails; it
        // must not strand the previously valid, subsequently static desktop.
        let mut invalid = (*frame).clone();
        invalid.data.pop();
        let invalid = Arc::new(invalid);
        assert!(differ.diff(&invalid).is_err());
        let dirty = vec![DirtyRect {
            x: 0,
            y: 0,
            width: 64,
            height: 64,
        }];
        assert!(encoder
            .encode_into(
                &invalid,
                false,
                &MotionMetrics::default(),
                &dirty,
                &mut packets
            )
            .is_err());
        retry.note_encode_failure(&mut differ);
        let dirty = differ.diff(&frame).unwrap();
        assert_eq!(
            static_capture_action(
                retry.force_keyframe,
                dirty.is_empty(),
                encoder.pending_output(),
                retry.owed
            ),
            StaticCaptureAction::Encode
        );
        encoder
            .encode_into(
                &frame,
                retry.force_keyframe,
                &MotionMetrics::default(),
                &dirty,
                &mut packets,
            )
            .unwrap();
        assert!(packets[0].is_keyframe);
        retry.note_encode_success();
        assert_eq!(
            static_capture_action(
                retry.force_keyframe,
                differ.diff(&frame).unwrap().is_empty(),
                encoder.pending_output(),
                retry.owed
            ),
            StaticCaptureAction::Skip
        );

        // Pipeline/output replacement invalidates static detection.
        differ = FrameAnalysis::for_encoder(&encoder);
        assert!(!differ.diff(&frame).unwrap().is_empty());
    }

    #[test]
    fn owed_encode_retry_is_never_skipped_even_without_a_flush_budget() {
        // A failed encode still owes the viewer its frame. The owed retry
        // must reach the encoder even on the pending_output() == None
        // backends (non-rav1e), where no flush budget would otherwise
        // force an attempt, and even when the desktop is fully static.
        assert_eq!(
            static_capture_action(false, true, PendingOutput::None, true),
            StaticCaptureAction::Encode
        );
        assert_eq!(
            static_capture_action(false, true, PendingOutput::Held, true),
            StaticCaptureAction::Encode
        );
        // A flushable budget keeps its meaning while nothing is owed.
        assert_eq!(
            static_capture_action(
                false,
                true,
                PendingOutput::Flushable { remaining: 1 },
                false
            ),
            StaticCaptureAction::FlushPending
        );
    }

    /// Solid RGBA test frame; identical construction implies identical bytes.
    fn rgba_frame(fill: u8) -> Arc<CapturedFrame> {
        Arc::new(CapturedFrame {
            width: 64,
            height: 64,
            stride: 64 * 4,
            timestamp_us: 0,
            data: vec![fill; 64 * 4 * 64],
            format: lumina_capture::PixelFormat::Rgba,
            #[cfg(all(feature = "macos-hw", target_os = "macos"))]
            pixel_buffer: None,
        })
    }

    #[test]
    fn single_failure_then_unchanged_desktop_still_redelivers() {
        // Decision-level replay of the capture/encode loop around exactly
        // ONE injected encode failure followed by a completely unchanged
        // desktop. The differ, skip decision, and retry bookkeeping are the
        // loop's real primitives; only the encoder is modeled inline.
        let first = rgba_frame(0x11);
        let changed = rgba_frame(0x77);
        for mut differ in [
            FrameAnalysis::Tiles(FrameDiffer::new()),
            FrameAnalysis::FullFrame(lumina_capture::SharedFrameDiffer::default()),
        ] {
            let mut retry = EncodeRetryState::fresh_pipeline();
            let mut encode_calls = 0usize;
            let mut keyframe_calls = 0usize;
            let mut delivered = 0usize;

            // Frame 1 (baseline) then a CHANGED frame 2 whose encode fails,
            // then the desktop stays frozen on frame 2's content.
            for frame in [&first, &changed, &changed, &changed, &changed] {
                let dirty = differ.diff(frame).expect("grid build");
                let action = static_capture_action(
                    retry.force_keyframe,
                    dirty.is_empty(),
                    PendingOutput::None,
                    retry.owed,
                );
                if action == StaticCaptureAction::Skip {
                    continue;
                }
                encode_calls += 1;
                if encode_calls == 2 {
                    // Inject exactly one encoder failure: the frame was never
                    // delivered, yet the differ already adopted it.
                    retry.note_encode_failure(&mut differ);
                    continue;
                }
                if retry.force_keyframe {
                    keyframe_calls += 1;
                }
                retry.note_encode_success();
                delivered += 1;
            }

            // The unchanged desktop still got its re-attempt: a third encode
            // call, as a keyframe, and the frame was delivered afterwards.
            assert_eq!(
                encode_calls, 3,
                "the loop must re-attempt after one failure"
            );
            assert_eq!(keyframe_calls, 2, "the retry must be encoded as a keyframe");
            assert_eq!(
                delivered, 2,
                "the unchanged frame must still be redelivered"
            );
            assert!(!retry.owed, "the successful retry clears the obligation");
            assert_eq!(retry.failures, 0, "the successful retry clears the streak");
            // Steady state resumed: nothing further is owed and the skip rules
            // apply again (the fifth, identical frame produced no 4th call).
        }
    }

    #[test]
    fn consecutive_encode_failures_still_cross_the_report_threshold() {
        // The retry obligation must not weaken the honest failure bound:
        // repeated failures keep counting and cross ENCODE_FAILURE_REPORT_AT.
        let mut differ = FrameAnalysis::Tiles(FrameDiffer::new());
        let mut retry = EncodeRetryState::fresh_pipeline();
        let frame = rgba_frame(0x22);
        for attempt in 1..=ENCODE_FAILURE_REPORT_AT {
            let _ = differ.diff(&frame).expect("grid build");
            retry.note_encode_failure(&mut differ);
            assert_eq!(retry.failures, attempt);
            assert!(retry.owed);
            assert!(retry.force_keyframe);
            let status = encode_failure_status(retry.failures, "boom");
            assert_eq!(
                status.is_some(),
                attempt >= ENCODE_FAILURE_REPORT_AT,
                "the failed status must appear exactly at the threshold"
            );
        }
    }

    #[test]
    fn encode_failures_report_failed_state_past_threshold() {
        // Below the threshold the worker keeps retrying silently.
        for failures in 0..ENCODE_FAILURE_REPORT_AT {
            assert_eq!(encode_failure_status(failures, "boom"), None);
        }
        // At and past the threshold the video service is failed with the reason.
        let status = encode_failure_status(ENCODE_FAILURE_REPORT_AT, "boom").expect("status");
        assert_eq!(status.state, VideoServiceState::Failed);
        let reason = status.reason.expect("reason");
        assert!(
            reason.contains("video encode failed repeatedly"),
            "{reason}"
        );
        assert!(reason.contains("boom"), "{reason}");
        let later =
            encode_failure_status(ENCODE_FAILURE_REPORT_AT + 5, "still boom").expect("status");
        assert_eq!(later.state, VideoServiceState::Failed);
    }

    fn sample_pipeline(display: usize) -> ActivePipeline {
        ActivePipeline {
            display,
            max_width: 1920,
            max_height: 1080,
            bitrate_kbps: 12_000,
            fps: 30,
            matrix: lumina_encode::yuv::ColorMatrix::Bt709,
        }
    }

    #[test]
    fn failed_reconfig_preserves_previous_encoder_and_config() {
        // A failed replacement open must keep the committed config — and
        // with it the previous encoder, since the two only ever swap
        // together — so the published state never describes a pipeline that
        // is not the one running.
        let active = sample_pipeline(0);
        let requested = sample_pipeline(2);
        assert_ne!(active, requested);
        assert_eq!(
            reconfig_decision(&requested, &active, false),
            active,
            "failed reopen must preserve BOTH previous encoder and config"
        );
        assert_eq!(
            reconfig_decision(&requested, &active, true),
            requested,
            "successful reopen commits the requested config"
        );
        // The pending request keeps differing from the committed config,
        // which is exactly what drives the paced retry.
        assert!(active.differs_from(
            requested.display,
            requested.max_width,
            requested.max_height,
            requested.bitrate_kbps,
            requested.fps,
            requested.matrix
        ));
        assert!(!active.differs_from(
            active.display,
            active.max_width,
            active.max_height,
            active.bitrate_kbps,
            active.fps,
            active.matrix
        ));
    }

    #[test]
    fn reconfig_retry_is_paced_only_while_config_differs() {
        assert!(
            !reconfig_retry_due(false, RECONFIG_RETRY_INTERVAL * 10),
            "no request pending → no retry"
        );
        assert!(
            !reconfig_retry_due(true, RECONFIG_RETRY_INTERVAL - Duration::from_millis(1)),
            "backoff not elapsed → no retry"
        );
        assert!(reconfig_retry_due(true, RECONFIG_RETRY_INTERVAL));
        assert!(reconfig_retry_due(true, RECONFIG_RETRY_INTERVAL * 10));
    }

    #[test]
    fn recovery_probe_runs_only_when_failed_and_bounded() {
        assert!(
            !recovery_probe_due(false, RECOVERY_PROBE_INTERVAL * 10),
            "a healthy worker never probes"
        );
        assert!(
            !recovery_probe_due(true, RECOVERY_PROBE_INTERVAL - Duration::from_millis(1)),
            "probe cadence must bound the retry rate"
        );
        assert!(recovery_probe_due(true, RECOVERY_PROBE_INTERVAL));
        assert!(recovery_probe_due(true, RECOVERY_PROBE_INTERVAL * 60));
    }

    #[test]
    fn ready_means_encoded_output_produced() {
        // An open-but-unproven worker stays initializing: neither the
        // encoder opening nor a frame that only fed the one-frame lookahead
        // (zero delivered packets) may claim readiness.
        let initializing = VideoServiceStatus::initializing();
        assert_eq!(
            video_status_after_encode(initializing.clone(), 0),
            initializing
        );
        // The first delivered packet is exactly when ready becomes true.
        assert_eq!(
            video_status_after_encode(initializing, 1),
            VideoServiceStatus::ready()
        );
        assert_eq!(
            video_status_after_encode(VideoServiceStatus::ready(), 3),
            VideoServiceStatus::ready()
        );
        // A recovered failure also only flips back on delivered output.
        let failed = VideoServiceStatus::failed("screen frame unavailable (display 1: no signal)");
        assert_eq!(video_status_after_encode(failed.clone(), 0), failed);
        assert_eq!(
            video_status_after_encode(failed, 2),
            VideoServiceStatus::ready()
        );
    }

    /// Two enrolled devices on one live trust view; revoke only phone-a.
    fn live_trust_with_revoked_viewer(
        temp_tag: &str,
    ) -> (Arc<trust_store::LiveTrustState>, std::path::PathBuf) {
        let root = std::env::temp_dir().join(format!(
            "lumina-supervisor-{tag}-{pid}",
            tag = temp_tag,
            pid = std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(&root).unwrap();
        let path = root.join("device-trust.json");
        let mut store =
            trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None)
                .unwrap();
        store
            .enroll(
                "phone-a",
                "A",
                "secret-a",
                &["view".to_owned(), "input".to_owned()],
            )
            .unwrap();
        store
            .enroll(
                "phone-b",
                "B",
                "secret-b",
                &["view".to_owned(), "input".to_owned()],
            )
            .unwrap();
        let live = Arc::new(trust_store::LiveTrustState::new(store, None));
        live.refresh().unwrap();
        let mut cli =
            trust_store::DeviceTrustStore::load_or_migrate(&path, b"host-certificate", None)
                .unwrap();
        cli.revoke("phone-a").unwrap();
        (live, root)
    }

    #[tokio::test]
    async fn supervisor_terminates_revoked_session_while_video_send_is_parked() {
        let (live, root) = live_trust_with_revoked_viewer("parked");
        // Model the stalled viewer: its video send is parked forever (never
        // drains a frame) while the connection stays up. The stream loop
        // would never reach an in-band trust tick in this state.
        let parked_video_send = tokio::spawn(std::future::pending::<()>());

        let closed = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let fired = Arc::new(tokio::sync::Notify::new());
        let supervisor = tokio::spawn(run_trust_supervisor(
            Duration::from_millis(20),
            live.clone(),
            TrustedCredential {
                device_id: "phone-a".into(),
                credential: b"secret-a".to_vec(),
                scopes: vec!["view".into(), "input".into()],
            },
            "sess-a".to_owned(),
            {
                let closed = closed.clone();
                let fired = fired.clone();
                move || {
                    closed.fetch_add(1, Ordering::Relaxed);
                    fired.notify_one();
                }
            },
        ));

        // The connection close + cleanup must arrive within the interval,
        // without any help from the parked send.
        tokio::time::timeout(Duration::from_secs(2), fired.notified())
            .await
            .expect("revoked session terminated within the interval");
        assert_eq!(closed.load(Ordering::Relaxed), 1);
        // The video send never completed: the guarantee did not depend on it.
        assert!(!parked_video_send.is_finished());
        supervisor.await.unwrap();

        let _ = std::fs::remove_dir_all(root);
    }

    #[tokio::test]
    async fn supervisor_leaves_second_legitimate_viewer_connected() {
        let (live, root) = live_trust_with_revoked_viewer("two-viewers");
        let closed_b = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let supervisor_b = tokio::spawn(run_trust_supervisor(
            Duration::from_millis(20),
            live.clone(),
            TrustedCredential {
                device_id: "phone-b".into(),
                credential: b"secret-b".to_vec(),
                scopes: vec!["view".into(), "input".into()],
            },
            "sess-b".to_owned(),
            {
                let closed_b = closed_b.clone();
                move || {
                    closed_b.fetch_add(1, Ordering::Relaxed);
                }
            },
        ));

        // The revoked viewer (phone-a) is terminated on its own session's
        // timescale; several full intervals later the still-trusted viewer's
        // session is untouched.
        tokio::time::sleep(Duration::from_millis(150)).await;
        assert_eq!(closed_b.load(Ordering::Relaxed), 0, "second viewer closed");
        assert!(!live.session_revoked("phone-b"));
        assert!(live.session_revoked("phone-a"));
        supervisor_b.abort();

        let _ = std::fs::remove_dir_all(root);
    }

    #[test]
    fn quick_share_cli_enrolls_an_explicit_device_and_exports_private_pairing() {
        let args = Args::try_parse_from([
            "lumina-host-agent",
            "--identity-dir",
            "private/identity",
            "--trust-store",
            "private/trust.json",
            "--cert-out",
            "private/cert.der",
            "--export-pairing",
            "private/pairing.lumina",
            "--advertise-address",
            "127.0.0.1:4433",
            "--pairing-device-id",
            "quick-share",
            "--pairing-device-name",
            "Quick share viewer",
        ])
        .unwrap();
        assert_eq!(args.pairing_device_id.as_deref(), Some("quick-share"));
        assert_eq!(
            args.export_pairing,
            Some(PathBuf::from("private/pairing.lumina"))
        );
        assert_eq!(args.identity_dir, PathBuf::from("private/identity"));
        assert_eq!(args.trust_store, PathBuf::from("private/trust.json"));
    }

    #[test]
    fn encoder_modes_are_explicit_and_unknown_modes_are_rejected() {
        assert_eq!(
            Args::try_parse_from(["lumina-host-agent"]).unwrap().encoder,
            "auto"
        );
        for mode in ["auto", "cpu", "gpu"] {
            assert_eq!(
                Args::try_parse_from(["lumina-host-agent", "--encoder", mode])
                    .unwrap()
                    .encoder,
                mode
            );
        }
        assert!(Args::try_parse_from(["lumina-host-agent", "--encoder", "legacy"]).is_err());
    }

    #[test]
    fn local_cursor_is_explicit_and_unknown_modes_are_rejected() {
        let defaults = Args::try_parse_from(["lumina-host-agent"]).unwrap();
        assert_eq!(defaults.cursor_mode, CursorMode::Embedded);
        let local = Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "local"]).unwrap();
        assert_eq!(local.cursor_mode, CursorMode::Local);
        assert!(Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "metadata"]).is_err());
    }

    #[test]
    fn companion_capability_flags_default_off_and_parse() {
        use clap::Parser as _;
        let defaults = Args::try_parse_from(["lumina-host-agent"]).expect("defaults parse");
        assert!(!defaults.allow_app_launch);
        assert!(!defaults.allow_theme);
        assert!(!defaults.allow_system);

        let opted_in = Args::try_parse_from([
            "lumina-host-agent",
            "--allow-app-launch",
            "--allow-theme",
            "--allow-system",
        ])
        .expect("flags parse");
        assert!(opted_in.allow_app_launch);
        assert!(opted_in.allow_theme);
        assert!(opted_in.allow_system);
    }

    #[test]
    fn pairing_export_includes_companion_scopes_only_when_enabled() {
        // Flags off (the default): the export carries only the base scopes,
        // so a paired device can never widen the disabled capabilities.
        assert!(pairing_companion_scopes(false, false, false).is_empty());
        // Each flag adds exactly its own scope.
        assert_eq!(
            pairing_companion_scopes(true, false, false),
            vec!["app_launch".to_owned()]
        );
        assert_eq!(
            pairing_companion_scopes(false, true, false),
            vec!["theme".to_owned()]
        );
        assert_eq!(
            pairing_companion_scopes(false, false, true),
            vec!["system".to_owned()]
        );
        assert_eq!(
            pairing_companion_scopes(true, true, true),
            vec![
                "app_launch".to_owned(),
                "theme".to_owned(),
                "system".to_owned()
            ]
        );
    }

    #[test]
    fn companion_capabilities_stay_denied_when_host_flags_off() {
        // Host policy with the flags off denies the capabilities even when
        // the device's pairing scopes are broad enough to include them: the
        // intersection is the authority, not the device grant.
        let mut host = sample_permissions();
        host.app_launch = false;
        host.theme = false;
        host.system = false;
        let broad_scopes = vec![
            "view".to_owned(),
            "input".to_owned(),
            "app_launch".to_owned(),
            "theme".to_owned(),
            "system".to_owned(),
        ];
        let permissions =
            control::effective_permissions(&host, &broad_scopes, &sample_permissions());
        assert!(!permissions.app_launch);
        assert!(!permissions.theme);
        assert!(!permissions.system);
    }

    #[test]
    fn companion_capabilities_allowed_when_flags_on_and_scope_present() {
        // Flags on AND the device scope present: allowed.
        let host = sample_permissions();
        let with_scopes = vec![
            "view".to_owned(),
            "app_launch".to_owned(),
            "theme".to_owned(),
            "system".to_owned(),
        ];
        let permissions =
            control::effective_permissions(&host, &with_scopes, &sample_permissions());
        assert!(permissions.app_launch);
        assert!(permissions.theme);
        assert!(permissions.system);

        // A scope cannot widen a host that kept the flag off, and a flag
        // cannot grant a scope the device was not paired with.
        let without_scope =
            control::effective_permissions(&host, &["view".to_owned()], &sample_permissions());
        assert!(!without_scope.app_launch);
        assert!(!without_scope.theme);
        assert!(!without_scope.system);
    }

    #[test]
    fn enabling_companion_flags_later_grants_nothing_to_existing_devices() {
        // A device paired before the operator enabled a capability keeps its
        // pairing-time scopes: the stored grant is the record enrolled at
        // pairing, and host flags turning on later never rewrite it.
        let root = std::env::temp_dir().join(format!("lumina-flags-later-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let mut store = trust_store::DeviceTrustStore::load_or_migrate(
            root.join("device-trust.json"),
            b"host-certificate",
            None,
        )
        .unwrap();
        let pairing_time_scopes = vec![
            "view".to_owned(),
            "input".to_owned(),
            "clipboard".to_owned(),
            "file_transfer".to_owned(),
        ];
        store
            .enroll("phone-a", "Phone A", "secret-a", &pairing_time_scopes)
            .unwrap();
        // The host restarts with every companion capability enabled.
        let host = sample_permissions();
        for credential in store.active_credentials() {
            assert_eq!(credential.scopes, pairing_time_scopes);
            let permissions =
                control::effective_permissions(&host, &credential.scopes, &sample_permissions());
            assert!(!permissions.app_launch);
            assert!(!permissions.theme);
            assert!(!permissions.system);
        }
        assert_eq!(store.list().next().unwrap().scopes, pairing_time_scopes);
        let _ = std::fs::remove_dir_all(root);
    }
}

#[cfg(test)]
mod verb_tests {
    use super::verbs_to_flags;

    fn rewrite(args: &[&str]) -> Vec<String> {
        verbs_to_flags(args.iter().map(std::ffi::OsString::from))
            .into_iter()
            .map(|argument| argument.into_string().unwrap())
            .collect()
    }

    #[test]
    fn verbs_are_spellings_of_their_flags() {
        assert_eq!(rewrite(&["agent", "doctor"]), ["agent", "--doctor"]);
        assert_eq!(
            rewrite(&["agent", "doctor", "--json"]),
            ["agent", "--doctor", "--doctor-json"]
        );
        assert_eq!(
            rewrite(&["agent", "companion", "--allow-theme"]),
            ["agent", "--companion-only", "--allow-theme"]
        );
    }

    #[test]
    fn flags_and_other_arguments_pass_through() {
        assert_eq!(rewrite(&["agent", "--doctor"]), ["agent", "--doctor"]);
        assert_eq!(
            rewrite(&["agent", "--bind", "doctor"]),
            ["agent", "--bind", "doctor"]
        );
        assert_eq!(rewrite(&["agent"]), ["agent"]);
    }
}

/// The computer's own name, as people already know it: the hostname, else a neutral default.
fn default_host_name() -> String {
    let from_os = std::process::Command::new("hostname")
        .output()
        .ok()
        .filter(|output| output.status.success())
        .and_then(|output| String::from_utf8(output.stdout).ok())
        .map(|name| name.trim().trim_end_matches(".local").to_owned());
    from_os
        .filter(|name| !name.is_empty() && name.len() <= 63 && !name.chars().any(char::is_control))
        .map(|name| display_host_name(&name))
        .unwrap_or_else(|| "Lumina Host".to_owned())
}

/// Host names are usually lowercase ("omarchy"); people read "Omarchy".
fn display_host_name(name: &str) -> String {
    let mut chars = name.chars();
    match chars.next() {
        Some(first) if name.chars().all(|c| !c.is_uppercase()) => {
            first.to_uppercase().chain(chars).collect()
        }
        _ => name.to_owned(),
    }
}
