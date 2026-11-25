//! Wire constants, message kind IDs, limits, and pre-/post-authentication phase policy.

use crate::error::{LuminaError, Result};

pub const CONTROL_MAGIC: [u8; 4] = *b"LMNC";

pub const MSG_CLIPBOARD: u8 = 1;
pub const MSG_FILE_START: u8 = 2;
pub const MSG_FILE_CHUNK: u8 = 3;
pub const MSG_FILE_ACK: u8 = 4;
pub const MSG_LIST_DISPLAYS: u8 = 5;
pub const MSG_DISPLAY_LIST: u8 = 6;
pub const MSG_SELECT_DISPLAY: u8 = 7;
pub const MSG_COLLAB_CURSOR: u8 = 8;
pub const MSG_COLLAB_PARTICIPANT: u8 = 9;
pub const MSG_AUDIO_FRAME: u8 = 10;
pub const MSG_VIEWER_VIDEO: u8 = 11;
pub const MSG_STREAM_CONFIG: u8 = 12;
pub const MSG_INPUT: u8 = 13;
// Message kind 14 is retired; do not reuse it.
pub const MSG_LIST_DIR: u8 = 15;
pub const MSG_DIR_LIST: u8 = 16;
pub const MSG_FILE_DOWNLOAD_REQUEST: u8 = 17;
pub const MSG_HANDSHAKE: u8 = 18;
pub const MSG_CHAT: u8 = 20;
// Message kind 21 is retired; do not reuse it.
/// Switch sides (reverse control): a signal with no payload. The side that
/// receives it toggles its input-direction flag — the viewer begins accepting
/// remote input and the host stops injecting it locally.
pub const MSG_SWITCH_SIDES: u8 = 22;
/// Reverse scroll direction: when the payload's `reversed` is true the host
/// negates vertical scroll delta before injecting. Used for "natural scroll"
/// parity on the remote display regardless of the viewer's local setting.
pub const MSG_SET_SCROLL_DIR: u8 = 23;
/// A viewer is waiting in the connection queue for a busy device (relay → host).
/// Payload: JSON of [`super::ViewerWaitingPayload`] carrying the device id, queue
/// position, and a coarse wait estimate. Delivered via the host's polling
/// channel today; reserved as a control kind for a future push path.
pub const MSG_VIEWER_WAITING: u8 = 24;
/// A viewer requests an action the current permission profile denies
/// (viewer → host). Payload: JSON of [`super::PermissionRequestPayload`].
pub const MSG_PERMISSION_REQUEST: u8 = 25;
/// Host grants or denies a viewer's permission request (host → viewer). Payload:
/// JSON of [`super::PermissionResponsePayload`] with the decision and scope.
pub const MSG_PERMISSION_RESPONSE: u8 = 26;
/// Start a VPN tunnel over a dedicated QUIC bi-stream (viewer → host). The
/// payload is the JSON [`super::VpnConfig`] (interface name, MTU, subnet). On receipt
/// the host creates a TUN device and runs a bidirectional packet-forwarding
/// loop bridging the TUN to a new host-initiated QUIC stream. Requires the
/// `vpn` feature and root/admin privileges; the host refuses if `--enable-vpn`
/// was not passed.
pub const MSG_VPN_START: u8 = 30;
/// Stop an active VPN tunnel (viewer → host). No payload. The host tears down
/// its TUN device and closes the forwarding stream.
pub const MSG_VPN_STOP: u8 = 31;
/// A session transfer has been initiated (relay → host). Notifies the host —
/// and through it the current operator — that ownership of the active session
/// is being handed to another viewer. Payload: JSON of
/// [`super::SessionTransferPayload`] carrying the transfer id and the source/target
/// devices. The host surfaces a dialog so the operator can ack the handoff.
pub const MSG_SESSION_TRANSFER: u8 = 40;
/// The target viewer accepted an incoming session transfer (viewer → relay).
/// Carries the [`super::SessionTransferPayload`] so the relay can correlate it with
/// the pending request and complete the handoff.
pub const MSG_TRANSFER_ACCEPT: u8 = 41;
/// The target viewer declined an incoming session transfer (viewer → relay).
/// Carries the [`super::SessionTransferPayload`] so the relay can mark the pending
/// request as declined and notify the original viewer.
pub const MSG_TRANSFER_DECLINE: u8 = 42;
/// Authenticated direct-session intent, exchanged before media is subscribed.
pub const MSG_SESSION_OPEN: u8 = 48;
pub const MSG_SESSION_OPEN_ACK: u8 = 49;
pub const MSG_COMPANION_REQUEST: u8 = 50;
pub const MSG_COMPANION_RESPONSE: u8 = 51;
/// Host → viewer: the capture loop probed the desktop, found it unchanged,
/// and deliberately skipped the encode (static-desktop skip). This is an
/// explicit media-PRODUCTION statement — the viewer's video-health policy
/// counts it as "idle but healthy"; it is never a substitute for presented
/// frames and never derived from connection activity or generic metrics.
/// No payload.
pub const MSG_DESKTOP_IDLE: u8 = 52;
/// Viewer → host: recover a discarded decoder reference chain. No payload.
pub const MSG_REQUEST_KEYFRAME: u8 = 53;
pub const MSG_REMOTE_CURSOR: u8 = 54;
pub const SESSION_FEATURE_REMOTE_CURSOR: &str = "remote_cursor";
/// Negotiated, AEAD-protected zlib envelope for a large companion response.
pub const MSG_COMPANION_RESPONSE_DEFLATE: u8 = 55;
pub const SESSION_FEATURE_COMPANION_DEFLATE: &str = "companion_deflate_v1";
/// Legacy (pre-commitment) access request. Hosts now refuse it with an "update Lumina"
/// decision instead of showing a weaker code. Payload: [`super::AccessRequestPayload`].
pub const MSG_ACCESS_REQUEST: u8 = 56;
/// Host → viewer: the answer to an access request. Payload: [`super::AccessDecisionPayload`].
pub const MSG_ACCESS_DECISION: u8 = 57;
/// Viewer → host, as the first message instead of a handshake: a device that isn't paired
/// asks to be let in and commits to its nonce. Payload: [`super::AccessAskPayload`].
/// A new kind (rather than a versioned [`MSG_ACCESS_REQUEST`]) so older hosts never put a
/// question on screen that the viewer cannot verify.
pub const MSG_ACCESS_ASK: u8 = 58;
/// Host → viewer: the host's nonce for the security code. Payload: [`super::AccessNoncePayload`].
pub const MSG_ACCESS_HOST_NONCE: u8 = 59;
/// Viewer → host: the nonce committed to in [`MSG_ACCESS_ASK`]. Payload: [`super::AccessRevealPayload`].
pub const MSG_ACCESS_REVEAL: u8 = 60;
/// Host acceptance of a viewer display selection request.
pub const MSG_DISPLAY_SELECTION: u8 = 61;
/// One ordered part of a directory result over a size-limited control channel.
pub const MSG_DIR_LIST_PART: u8 = 62;
pub const MSG_DIR_LIST_REQUEST_PART: u8 = 63;
/// Authenticated WebRTC clipboard payload part, after session intent negotiation.
pub const MSG_CLIPBOARD_PART: u8 = 64;
pub const SESSION_FEATURE_CLIPBOARD_PARTS: &str = "clipboard_parts_v1";
/// Display selection that needs a keyframe timestamp in the correlated reply.
pub const MSG_SELECT_DISPLAY_PROVEN: u8 = 65;
/// Largest serialized ask, nonce or reveal payload a peer accepts.
pub const ACCESS_EXCHANGE_MAX_BYTES: usize = 1024;
/// Largest plaintext payload either side reads before the inner handshake has
/// authenticated the channel: handshake messages (including the host
/// certificate and its signature) and the ask-to-connect exchange.
pub const MAX_PRE_AUTH_PAYLOAD_BYTES: usize = 16 * 1024;

pub const SESSION_FEATURE_VIDEO_DATAGRAMS: &str = "video_datagrams_fec_v1";
pub const SESSION_FEATURE_VIDEO_RECEIPTS: &str = "video_receipts_v1";

/// The only session-intent protocol version currently understood on the wire.
pub const SESSION_PROTOCOL_VERSION: i32 = 1;
/// Maximum serialized session-intent or acknowledgement payload.
pub const SESSION_INTENT_MAX_BYTES: usize = 8 * 1024;
/// Maximum number of optional feature names carried by a session intent.
pub const SESSION_INTENT_MAX_FEATURES: usize = 8;
/// Maximum feature-name length measured in Unicode scalar values.
pub const SESSION_INTENT_MAX_FEATURE_NAME_LENGTH: usize = 32;
pub const SESSION_FEATURE_CONTROL_ONLY: &str = "control_only";
pub const SESSION_FEATURE_VIDEO: &str = "video";
/// A viewer may request the host's selected encoder in the authenticated ACK.
pub const SESSION_FEATURE_CODEC_REPORT: &str = "codec_report";
pub const SESSION_FEATURE_VIDEO_PROFILE: &str = "video_profile";
pub const SESSION_UNSUPPORTED_VERSION_CODE: &str = "unsupported_version";
pub const SESSION_UNSUPPORTED_VERSION_MESSAGE: &str =
    "Update the host and viewer to a compatible protocol version.";

/// Remote power action requested by the viewer (reboot / shutdown / lock /
/// logoff). The payload is the JSON [`super::PowerActionPayload`]; the host executes
/// the matching system command when power actions are enabled.
pub const MSG_POWER_ACTION: u8 = 100;
pub const FILE_CHUNK_SIZE: usize = 64 * 1024;
pub const MAX_TRANSFER_ID_BYTES: usize = 256;
pub const MAX_FILE_NAME_BYTES: usize = 4096;
pub const MAX_FILE_PATH_BYTES: usize = 4096;

/// Upper bound for a single control payload before allocation (OOM hardening).
/// Generous enough for a directory listing or a clipboard image; rejects
/// hostile length headers. File *chunks* use a dedicated stream/ack path and
/// are individually capped by [`FILE_CHUNK_SIZE`].
pub const MAX_CONTROL_PAYLOAD_BYTES: usize = 4 * 1024 * 1024;

/// The two halves of a control channel.
///
/// Kinds 56, 57 and 58 have one meaning before authentication (ask to connect)
/// and another after it (file cancel, folder request and response). The kind
/// spaces are kept apart by phase: every receiver decodes against the phase it
/// is in ([`super::ControlMessage::decode_in`]) and every sender checks the phase it
/// writes in, so a frame of one half can never be read as a frame of the other.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ControlPhase {
    /// Plaintext frames before the inner handshake completes.
    PreAuthentication,
    /// AEAD records after mutual authentication.
    Authenticated,
}

impl ControlPhase {
    /// Whether `kind` may appear in this phase.
    ///
    /// Before authentication only the handshake and the ask-to-connect kinds
    /// exist. After it, the handshake and the kinds used only by ask to
    /// connect (host nonce, reveal) are refused; 56, 57 and 58 carry their
    /// authenticated meaning.
    pub fn permits(self, kind: u8) -> bool {
        match self {
            Self::PreAuthentication => matches!(
                kind,
                MSG_HANDSHAKE
                    | MSG_ACCESS_REQUEST
                    | MSG_ACCESS_DECISION
                    | MSG_ACCESS_ASK
                    | MSG_ACCESS_HOST_NONCE
                    | MSG_ACCESS_REVEAL
            ),
            Self::Authenticated => !matches!(
                kind,
                MSG_HANDSHAKE | MSG_ACCESS_HOST_NONCE | MSG_ACCESS_REVEAL
            ),
        }
    }

    /// Largest payload a frame may carry in this phase.
    pub fn max_payload(self) -> usize {
        match self {
            Self::PreAuthentication => MAX_PRE_AUTH_PAYLOAD_BYTES,
            Self::Authenticated => MAX_CONTROL_PAYLOAD_BYTES,
        }
    }

    /// Check an encoded frame's header (magic, kind and declared length)
    /// without copying its payload.
    pub fn check_frame(self, bytes: &[u8]) -> Result<()> {
        if bytes.len() < 9 || bytes[..4] != CONTROL_MAGIC {
            return Err(LuminaError::Transport("invalid control frame".into()));
        }
        let declared = u32::from_le_bytes([bytes[5], bytes[6], bytes[7], bytes[8]]);
        self.check(bytes[4], usize::try_from(declared).unwrap_or(usize::MAX))
    }

    /// Refuse a frame of `kind` and `payload_len` that does not belong here.
    pub fn check(self, kind: u8, payload_len: usize) -> Result<()> {
        if !self.permits(kind) {
            return Err(LuminaError::Transport(match self {
                Self::PreAuthentication => {
                    format!("control kind {kind} is not valid before authentication")
                }
                Self::Authenticated => {
                    format!("control kind {kind} is not valid after authentication")
                }
            }));
        }
        if payload_len > self.max_payload() {
            return Err(LuminaError::Transport(match self {
                Self::PreAuthentication => {
                    "control payload exceeds the pre-authentication limit".to_owned()
                }
                Self::Authenticated => "control payload exceeds configured limit".to_owned(),
            }));
        }
        Ok(())
    }
}
