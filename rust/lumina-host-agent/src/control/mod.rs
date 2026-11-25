#[path = "../companion_outbound.rs"]
mod companion_outbound;
#[path = "../control_displays.rs"]
mod control_displays;

mod admission;
mod companion;
mod handlers;
mod power_vpn;
mod session_loop;

#[cfg(test)]
mod outbound_responsiveness_tests;
#[cfg(test)]
mod tests;

use std::sync::Arc;
use std::sync::atomic::AtomicU64;
#[cfg(test)]
use std::sync::atomic::{AtomicBool, Ordering};
#[cfg(test)]
use std::time::Duration;

use lumina_core::control::ControlMessage;
#[cfg(test)]
use lumina_core::control::{MSG_CHAT, MSG_DIR_LIST, MSG_DISPLAY_LIST, MSG_REQUEST_KEYFRAME};
use lumina_core::error::Result;
use lumina_encode::EncodedAudioFrame;
use tokio::sync::broadcast;
#[cfg(test)]
use tokio::time;
use tracing::info;

use crate::clipboard_sync::ClipboardWorker;
use crate::control_transport::ControlTransport;
#[cfg(test)]
use crate::input_injection;
use crate::power_action::DisconnectPowerAction;
#[cfg(test)]
use crate::power_action::RemotePowerAction;
use crate::session_limits::SessionLimits;
use crate::session_media::companion_lease;
use crate::stream_runtime::StreamRuntimeConfig;

use control_displays::available_displays;
#[cfg(test)]
use power_vpn::execute_confirmed_power_action;
use session_loop::SessionLoop;

#[cfg(test)]
pub(crate) use admission::raw_input_authorized;
pub(crate) use admission::{
    admit_control_message, release_input_if_control_lease_lost, take_input_failure_message,
};
#[cfg(test)]
use handlers::MAX_PENDING_DIR_LISTINGS;
#[cfg(test)]
pub(crate) use handlers::{VIEWER_AUDIO_PLAYED, dir_listing_gate};
pub(crate) use lumina_core::host_authorization::{HostPermissions, effective_permissions};

/// UNIX-epoch milliseconds, used for idle-timeout bookkeeping.
fn now_millis() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0)
}

/// Freshness window for relaying the capture loop's deliberate-skip stamp:
/// the skip branches run at frame cadence (≤ ~33 ms apart), so "a skip
/// within the last 2 s" means the loop is ACTIVELY skipping on an unchanged
/// desktop — anything staler is an encode path, a failure path, or a dead
/// worker, none of which may claim idle-but-healthy.
pub(crate) const DESKTOP_IDLE_SIGNAL_FRESHNESS_MS: u64 = 2_000;

/// Whether this session's control loop should relay the host's idle-but-
/// healthy production statement (`MSG_DESKTOP_IDLE`) on this tick: the
/// viewer subscribed to video AND the capture loop deliberately skipped an
/// unchanged desktop within the freshness window. Bounded to one message
/// per relay tick per subscribed session.
pub(crate) fn should_relay_desktop_idle(
    video_subscribed: bool,
    last_deliberate_skip_ms: u64,
    now_ms: u64,
) -> bool {
    video_subscribed
        && last_deliberate_skip_ms > 0
        && now_ms.saturating_sub(last_deliberate_skip_ms) <= DESKTOP_IDLE_SIGNAL_FRESHNESS_MS
}

/// Everything one session's dispatcher needs besides its transport. The
/// same struct drives direct QUIC, MoQ control-only and relay WebRTC
/// sessions, so limits, input activity, permissions, leases and
/// input-failure reporting cannot drift between transports.
pub(crate) struct ControlSession {
    pub display_index: Arc<crate::display_selection::DisplaySelection>,
    pub stream_config: Arc<StreamRuntimeConfig>,
    pub on_disconnect: DisconnectPowerAction,
    pub session_id: String,
    /// The paired device this session authenticated as, if it proved one;
    /// lets its own newer session take over a stale control lease.
    pub device: Option<companion_lease::DeviceClaim>,
    pub audio_rx: broadcast::Receiver<EncodedAudioFrame>,
    /// `--max-session` / `--idle-timeout` clocks. Every injected input (and
    /// every input-lease companion mutation) refreshes the idle clock.
    pub limits: SessionLimits,
    /// When false, viewer-requested power actions (reboot/shutdown/lock/
    /// logoff) are denied and audited. Sourced from `--allow-power-actions`.
    pub allow_power_actions: bool,
    /// Whether viewers may start a VPN tunnel (`--enable-vpn`); also requires
    /// a transport that can carry one.
    pub enable_vpn: bool,
    pub permissions: HostPermissions,
    /// The host-operator policy BEFORE the device-scope intersection, so
    /// companion denials can distinguish "disabled on this computer"
    /// (operator opt-in missing) from "not granted to this device".
    pub host_policy: HostPermissions,
    /// This session's video subscription and whether video is available.
    pub companion_media: Option<(tokio::sync::watch::Sender<bool>, bool)>,
    /// UNIX-millis stamp of the capture loop's most recent deliberate
    /// static-desktop skip, shared with the capture/encode worker (0 = never).
    pub desktop_idle_signal: Arc<AtomicU64>,
    pub cursor_rx: Option<
        tokio::sync::watch::Receiver<Option<lumina_core::remote_cursor::RemoteCursorUpdate>>,
    >,
}

/// Per-session values every message handler reads.
struct DispatchContext<'a> {
    display_index: &'a Arc<crate::display_selection::DisplaySelection>,
    stream_config: &'a Arc<StreamRuntimeConfig>,
    session_id: &'a str,
    allow_power_actions: bool,
    enable_vpn: bool,
    permissions: HostPermissions,
    host_policy: HostPermissions,
    limits: &'a SessionLimits,
    lease_registry: &'static companion_lease::CompanionLeaseRegistry,
    /// This session's video subscription and whether video is available.
    companion_media: Option<&'a (tokio::sync::watch::Sender<bool>, bool)>,
    on_disconnect: DisconnectPowerAction,
    desktop_idle_signal: &'a AtomicU64,
}

/// The one control dispatcher shared by every transport.
pub(crate) async fn run_control_loop<T: ControlTransport>(
    transport: T,
    session: ControlSession,
) -> Result<()> {
    run_control_loop_with_replies(
        transport,
        session,
        crate::companion_snapshots::SnapshotReplies::default(),
    )
    .await
}

/// Production dispatch with its owned read lane supplied explicitly. Tests
/// can complete that lane without running compositor queries; input handlers,
/// authenticated stream ownership and outbound ordering remain the same.
async fn run_control_loop_with_replies<T: ControlTransport>(
    mut transport: T,
    session: ControlSession,
    snapshot_replies: crate::companion_snapshots::SnapshotReplies,
) -> Result<()> {
    let supported_files = transport.file_transfer_status_enabled();
    let files = transport.file_sender().map(|sender| {
        lumina_transport::file_transfers::FileTransferSession::new(sender, supported_files)
            .with_completion_callback(crate::audit::file_transfer_completion_callback(
                session.session_id.clone(),
            ))
    });
    run_control_loop_with_file_session(transport, session, snapshot_replies, files).await
}

async fn run_control_loop_with_file_session<T: ControlTransport>(
    transport: T,
    session: ControlSession,
    snapshot_replies: crate::companion_snapshots::SnapshotReplies,
    files: Option<lumina_transport::file_transfers::FileTransferSession>,
) -> Result<()> {
    run_control_loop_with_workers(transport, session, snapshot_replies, files, None).await
}

async fn run_control_loop_with_workers<T: ControlTransport>(
    mut transport: T,
    session: ControlSession,
    mut snapshot_replies: crate::companion_snapshots::SnapshotReplies,
    files: Option<lumina_transport::file_transfers::FileTransferSession>,
    clipboard_override: Option<ClipboardWorker>,
) -> Result<()> {
    let ControlSession {
        display_index,
        stream_config,
        on_disconnect,
        session_id,
        device,
        audio_rx,
        limits,
        allow_power_actions,
        enable_vpn,
        permissions,
        host_policy,
        companion_media,
        desktop_idle_signal,
        mut cursor_rx,
    } = session;
    let mut files = files.map(lumina_transport::file_transfers::FileTransferActor::new);
    // Session limits are enforced on their own task through the transport's
    // closer, so they fire even while this loop is parked in a handler.
    let _limits = limits.supervise(&session_id, transport.closer());
    let (result, clipboard) = async {
        // The guard is intentionally created before the first fallible send so a
        // disconnect/cancellation on any exit path releases only this session's
        // companion control lease.
        let _lease_guard = companion_lease::SessionLeaseGuard::new(&session_id, device);
        let lease_registry = companion_lease::global_registry();

        let announced_displays = if permissions.view {
            let displays = available_displays();
            if let Err(error) = transport
                .send_now(&ControlMessage::display_list(&displays))
                .await
            {
                return (Err(error), clipboard_override);
            }
            info!("sent {} display(s) to viewer", displays.len());
            displays
        } else {
            Vec::new()
        };

        let mut session_loop = SessionLoop::start(
            &mut transport,
            &session_id,
            permissions,
            &stream_config,
            companion_media.as_ref(),
            &desktop_idle_signal,
            audio_rx,
            clipboard_override,
        );
        session_loop
            .displays
            .remember_initial_catalog(announced_displays);
        let context = DispatchContext {
            display_index: &display_index,
            stream_config: &stream_config,
            session_id: &session_id,
            allow_power_actions,
            enable_vpn,
            permissions,
            host_policy,
            limits: &limits,
            lease_registry,
            companion_media: companion_media.as_ref(),
            on_disconnect,
            desktop_idle_signal: &desktop_idle_signal,
        };
        let result = session_loop
            .run(
                &context,
                &mut transport,
                files.as_mut(),
                &mut snapshot_replies,
                &mut cursor_rx,
            )
            .await;
        (result, session_loop.clipboard.take())
    }
    .await;
    if let Some(mut clipboard) = clipboard {
        clipboard.shutdown().await;
    }
    let cleanup = match files {
        Some(mut files) => files.shutdown().await,
        None => Ok(()),
    };
    result.and(cleanup)
}
