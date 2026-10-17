mod audio_capture;
mod audio_playback;
mod audit;
mod capture_fanout;
mod capture_worker;
use capture_worker::*;
mod clipboard_sync;
mod viewer_video;
// Keep the platform-independent parser tests available on every host; the
// Hyprland adapter is intentionally inactive outside Linux.
mod access_request;
mod cli;
use cli::{Args, CursorMode, Source};
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod companion;
mod companion_replay;
mod companion_snapshots;
mod control;
mod control_transport;
mod device_activity;
mod direct_viewers;
mod display_selection;
mod doctor;
#[cfg(feature = "e2e-test-hooks")]
mod e2e_hooks;
mod encoder_runtime;
mod frame_analysis;
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
mod input_injection;
mod moq_control;
mod moq_publish;
mod output_mapping;
mod output_metadata;
mod pairing_validation;
mod power_action;
mod private_paths;
mod relay_host;
mod remote_cursor;
mod session_limits;
mod session_media;
mod stream_runtime;
mod trust_key;
mod trust_store;
mod update_guard;
mod vpn_tunnel;

mod webrtc_control;

use std::net::IpAddr;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::atomic::{AtomicBool, AtomicU64};
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant, SystemTime};

use base64::Engine;
use clap::Parser;
mod sharing_service;
use frame_analysis::FrameAnalysis;
use ipnet::IpNet;
use lumina_capture::pipeline::{CaptureConfig, CapturePipeline};
#[cfg(test)]
use lumina_capture::FrameDiffer;
use lumina_capture::{downscale_cpu_frame, CapturedFrame, DirtyRect};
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
    let scopes = exported_pairing_scopes(args);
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

/// Scopes recorded for an exported pairing. `tunnels` is never implied by
/// the host's `--allow-tunnels`; the operator grants it per device with
/// `--pairing-allow-tunnels`.
fn exported_pairing_scopes(args: &Args) -> Vec<String> {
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
    if args.pairing_allow_tunnels {
        scopes.push(trust_store::TUNNELS_SCOPE.to_owned());
    }
    scopes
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
    // Before any listener exists: remote file operations must never reach
    // this host's own identity, trust store, or credential files.
    private_paths::protect(&args);
    #[cfg(feature = "e2e-test-hooks")]
    e2e_hooks::configure(&args);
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
    if let Some(path) = args.check_pairing.as_ref() {
        let invitation = read_private_credential(path)?;
        pairing_validation::verify(&invitation, &device_trust, identity.cert().as_ref())?;
        println!("Invitation is authorized.");
        return Ok(());
    }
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
        let supplied = args.rotation_credential_file.as_ref();
        let credential = match supplied {
            Some(path) => {
                let credential = read_private_credential(path)?;
                trust_store::validate_supplied_credential(&credential)?;
                credential
            }
            None => generate_device_credential()?,
        };
        device_trust.rotate(device_id, &credential)?;
        println!(
            "{}",
            trust_store::rotation_report(device_id, &credential, supplied)
        );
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
    // One policy for every transport: direct, MoQ control-only and relay.
    let session_limit_policy = session_limits::SessionLimitPolicy {
        max_session_millis,
        idle_timeout_millis,
    };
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
            // Loopback-only development: --allow-tunnels is the explicit grant.
            if args.allow_tunnels {
                scopes.push(trust_store::TUNNELS_SCOPE.into());
            }
            TrustedCredential {
                device_id: "anonymous".to_owned(),
                credential: Vec::new(),
                scopes,
            }
        })
    };
    device_activity::configure(&args.trust_store);
    if args.require_pairing && args.ask_to_connect {
        // The most an owner's approval can grant; apps, theme and system need a pairing link.
        let scopes: Vec<String> = ["view", "input", "clipboard", "file_transfer"]
            .map(String::from)
            .to_vec();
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
    let display_index = Arc::new(display_selection::DisplaySelection::new(args.display));
    let _ = display_index.current_output();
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
            {
                // Reconnects and publisher lag restart the chain at a keyframe.
                let stream_config = stream_config.clone();
                Arc::new(move || stream_config.request_keyframe())
            },
        );
        let capture_display = display_index.clone();
        let capture_source = args.source;
        let capture_cursor = args.cursor_mode;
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
            session_limit_policy,
        );
        info!(
            "relay WebRTC poll enabled for device {device_id} (max_viewers={})",
            args.max_viewers
        );
    }

    // A dead mobile process may take one QUIC idle timeout to disappear. Keep
    // accepting bounded new sessions meanwhile so reopening the app can reconnect.
    let direct_slots = Arc::new(tokio::sync::Semaphore::new(args.max_viewers));
    // Unauthenticated connections (handshake, access request) never hold a
    // viewer slot; they draw from this separate, per-source-capped budget.
    let direct_admissions = direct_viewers::pre_auth_budget();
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
        let admission = match direct_admissions.try_acquire(remote.ip()) {
            Ok(admission) => admission,
            Err(exceeded) => {
                connection.close(0, b"too many pending connections; retry shortly");
                audit::record_connection_rejected(
                    &remote.to_string(),
                    direct_viewers::pre_auth_rejection_reason(exceeded),
                );
                continue;
            }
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
        let viewer_slots = direct_slots.clone();
        direct_sessions.spawn(async move {
            let _admission = admission;
            let _update_guard = update_guard;
            let session_id = next_session_id();
            let started = Instant::now();
            info!("viewer connected from {remote}");
            audit::record_viewer_connected(&session_id, &remote.to_string());
            let result = if moq_enabled {
                async {
                    drop(_admission);
                    let _viewer_slot = viewer_slots.try_acquire_owned().map_err(|_| {
                        lumina_core::error::LuminaError::Transport(
                            "This computer is at its viewer limit. Try again shortly.".into(),
                        )
                    })?;
                    moq_control::stream_moq_control_only(
                        connection,
                        moq_control::MoqControlSession {
                            display_index: display_index.clone(),
                            stream_config: stream_config.clone(),
                            on_disconnect: power_action::DisconnectPowerAction::None,
                            session_id: session_id.clone(),
                            audio_rx: audio_tx.subscribe(),
                            limits: session_limit_policy,
                            allow_power_actions,
                            permissions: host_permissions,
                            host_policy: host_permissions,
                        },
                    )
                    .await
                }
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
                    session_limit_policy,
                    allow_power_actions,
                    enable_vpn,
                    allow_tunnels,
                    host_permissions,
                    video_available && host_permissions.view,
                    configured_video_codec,
                    viewer_slots,
                    _admission,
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
            // No synchronous audit query here: it would park this async worker
            // behind the SQLite writer (up to its query timeout) just to log a count.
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
            move || connection.close_authentication_failed(),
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
        lumina_core::error::LuminaError::Transport(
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
        lumina_core::error::LuminaError::Transport(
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
    display_index: Arc<crate::display_selection::DisplaySelection>,
    video_factory: Arc<viewer_video::ViewerVideoFactory>,
    live_trust: Arc<trust_store::LiveTrustState>,
    session_id: String,
    on_disconnect: power_action::DisconnectPowerAction,
    audio_rx: tokio::sync::broadcast::Receiver<lumina_encode::EncodedAudioFrame>,
    limit_policy: session_limits::SessionLimitPolicy,
    allow_power_actions: bool,
    enable_vpn: bool,
    allow_tunnels: bool,
    fallback_permissions: control::HostPermissions,
    video_available: bool,
    configured_video_codec: VideoCodec,
    viewer_slots: Arc<tokio::sync::Semaphore>,
    admission: lumina_transport::source_budget::SourcePermit,
) -> lumina_core::error::Result<()> {
    // The limit clocks start at connection admission. The control loop owns
    // their enforcement (and the input-activity clock) once it runs.
    let limits = limit_policy.start_now();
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
            lumina_core::error::LuminaError::Transport("viewer handshake timed out".into())
        })??;
    if matches!(
        first.kind,
        lumina_core::control::MSG_ACCESS_ASK | lumina_core::control::MSG_ACCESS_REQUEST
    ) {
        access_request::handle(
            &mut control_stream,
            first,
            connection.remote_address(),
            connection.access_channel_binding()?,
        )
        .await?;
        let _ = live_trust.refresh();
        return Ok(());
    }
    let mut peeked = access_request::Peeked {
        first: Some(first),
        inner: &mut control_stream,
    };
    let (video_key, permissions, host_permissions, admitted_grant) = match tokio::time::timeout(
        Duration::from_secs(8),
        authenticate_direct_control(&mut peeked, &live_trust),
    )
    .await
    .map_err(|_| lumina_core::error::LuminaError::Transport("Authentication timed out".into()))?
    {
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
            if matches!(error, lumina_core::error::LuminaError::Auth(_)) {
                connection.close_authentication_failed();
            }
            return Err(error);
        }
    };

    drop(admission);
    let _viewer_slot = viewer_slots.try_acquire_owned().map_err(|_| {
        connection.close(0, b"viewer limit reached");
        lumina_core::error::LuminaError::Transport("viewer limit reached".into())
    })?;

    // Revocation is owned by a dedicated supervisor task, NOT the video pump
    // below: a viewer that stops draining video can park `send_packet`
    // forever, and the trust guarantee must not depend on that send
    // completing. On revocation the supervisor closes the connection, which
    // tears down the control loop (dropping its input injector and
    // releasing held keys/buttons) — the existing cleanup path.
    let tunnel_grant = admitted_grant.clone();
    let _trust_supervisor = spawn_trust_supervisor(
        live_trust.clone(),
        admitted_grant,
        session_id.clone(),
        connection.clone(),
    );
    // Session intent and media setup run before the control loop: the same
    // limit clocks cover them until the loop takes over enforcement.
    let setup_limits = limits.supervise(&session_id, {
        let connection = connection.clone();
        Arc::new(move || connection.close(0, b"session_timeout"))
    });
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
    let control_session = control::ControlSession {
        display_index: control_display,
        stream_config: control_stream_config,
        on_disconnect,
        session_id: session_id.clone(),
        audio_rx,
        limits,
        allow_power_actions,
        enable_vpn,
        permissions,
        host_policy: host_permissions,
        companion_media: Some((media_tx, video_available)),
        desktop_idle_signal,
        cursor_rx: cursor_rx.filter(|_| cursor_enabled),
    };
    let control_transport = control_transport::QuicControl::new(control_stream, connection.clone());
    drop(setup_limits);
    let mut control_task = tokio::spawn(async move {
        if let Err(error) = control::run_control_loop(control_transport, control_session).await {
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
    // Tunnels need the host flag AND the device's explicit `tunnels` scope,
    // re-checked against live trust on every stream the viewer opens.
    if allow_tunnels && tunnel_grant.has_scope(trust_store::TUNNELS_SCOPE) {
        let tunnel_conn = connection.clone();
        let tunnel_trust = live_trust.clone();
        tokio::spawn(lumina_transport::quic::run_tunnel_acceptor(
            tunnel_conn,
            move || trust_store::tunnel_open_permitted(&tunnel_trust, &tunnel_grant),
        ));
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
            // Race the (time-bounded) write against control completion: a
            // viewer that stops reading must not keep this session and its
            // viewer slot alive after control has ended.
            let sent = match session_media::unless_control_ended(
                &mut control_task,
                video.send_packet(&packet),
            )
            .await
            {
                Some(sent) => sent?,
                None => break,
            };
            if !sent {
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

#[cfg(test)]
#[path = "main_tests.rs"]
mod tests;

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
