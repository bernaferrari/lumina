//! Sunshine sessions are independent of the companion transport and its decoder.
use crate::audio::{SUNSHINE_AUDIO_CHANNELS, SUNSHINE_AUDIO_SAMPLE_RATE, SunshineOpusDecoder};
use crate::{LuminaEncodedPacket, LuminaVideoFrame};
use lumina_sunshine::{
    AvSyncDecision, Identity, InputEvent, Session, SessionConfig, SunshineEndpoint, SyncAction,
    SyncConfidence,
};
use parking_lot::Mutex;
use std::sync::Arc;
use std::sync::mpsc::{Receiver, RecvTimeoutError, SyncSender, TrySendError, sync_channel};
use std::thread::JoinHandle;
use std::time::Duration;
#[cfg(feature = "software-decode")]
use std::time::Instant;

#[cfg(feature = "software-decode")]
struct SunshineVideoDecoder {
    decoder: lumina_decode::VideoDecoder,
    last_screenshot_at: Option<Instant>,
    screenshot: Option<LuminaVideoFrame>,
    consecutive_no_output: u32,
}

// The decoder is accessed only while holding `video_decoder`. The native
// codec handles are therefore never used concurrently or moved after the
// connection is published through UniFFI.
#[cfg(feature = "software-decode")]
unsafe impl Send for SunshineVideoDecoder {}

// Do not pass upstream errors across FFI: some contain URLs with session keys.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum SunshineError {
    #[error("Invalid Sunshine host or stream configuration")]
    InvalidInput,
    #[error("Sunshine identity could not be loaded")]
    Identity,
    #[error("Sunshine pairing failed. Check the PIN in Sunshine's web interface")]
    Pairing,
    #[error("The Sunshine host does not support the selected codec")]
    UnsupportedCodec,
    #[error("Sunshine streaming failed. Check that the host is available")]
    Session,
    #[error("Sunshine stream has stopped")]
    Stopped,
    /// Appended to preserve the wire discriminants of the existing variants.
    #[error("Sunshine is busy with another client and this client could not resume its session")]
    HostBusy,
    /// Appended so existing Sunshine error discriminants remain stable when
    /// audio-encode is disabled and callers request playback.
    #[error("Sunshine audio playback is unavailable in this build")]
    AudioUnavailable,
    #[error("Sunshine endpoint is unavailable; check its address family and local receive ports")]
    EndpointUnavailable,
    /// Keep existing UniFFI discriminants stable by appending new failures.
    #[error("Sunshine video stopped arriving")]
    VideoStalled,
}

const MAX_AUDIO_PACKETS_PER_POLL: usize = 32;
#[cfg(feature = "software-decode")]
const SCREENSHOT_INTERVAL: Duration = Duration::from_millis(500);
#[cfg(feature = "software-decode")]
const HARDWARE_STALL_LIMIT: u32 = 120;

#[derive(uniffi::Enum, Clone, Copy)]
pub enum SunshineSyncAction {
    AwaitOtherStream,
    HoldVideo,
    DropVideo,
    Present,
}

#[derive(uniffi::Enum, Clone, Copy)]
pub enum SunshineSyncConfidence {
    /// The wire format has no common absolute host capture timestamp. The
    /// session uses local monotonic arrival anchors and video host latency.
    LocalArrivalOnly,
}

#[derive(uniffi::Record, Clone)]
pub struct SunshineSyncContract {
    pub audio_clock_rate_hz: u32,
    pub audio_startup_latency_us: u64,
    pub max_audio_queue_packets: u32,
    pub max_video_queue_frames: u32,
    pub max_audio_queue_age_us: u64,
    pub max_video_queue_age_us: u64,
    pub max_av_skew_us: i64,
    pub remote_absolute_host_clock: bool,
}

#[derive(uniffi::Record, Clone)]
pub struct SunshineMediaQueueStats {
    pub audio_depth: u32,
    pub audio_dropped_packets: u64,
    pub audio_opus_packets: u64,
    pub audio_fec_packets: u64,
    pub audio_recovered_packets: u64,
    pub audio_malformed_packets: u64,
    pub audio_expired_packets: u64,
    pub audio_reordered_packets: u64,
    pub audio_startup_holds: u64,
    pub video_depth: u32,
    pub video_dropped_frames: u64,
    pub video_expired_frames: u64,
    pub video_stale_frames: u64,
    pub video_keyframe_requests: u64,
    pub video_datagrams_received: u64,
    pub video_authentication_failures: u64,
    pub video_reassembly_loss_events: u64,
    pub video_assembled_frames: u64,
    pub video_delivered_frames: u64,
}

/// One timing-annotated encoded Sunshine video access unit. The existing
/// `poll_frame` API remains available for callers that only need payloads;
/// this record is the narrow boundary for callers that participate in the
/// bounded local synchronization contract.
#[derive(uniffi::Record, Clone)]
pub struct SunshineVideoFrame {
    pub frame_index: u32,
    pub width: u32,
    pub height: u32,
    pub keyframe: bool,
    pub payload: Vec<u8>,
    pub frame_timestamp_us: i64,
    pub capture_timestamp_us: i64,
    pub local_timestamp_us: u64,
    pub host_latency_us: u64,
    pub sync_skew_us: i64,
    pub sync_action: SunshineSyncAction,
    pub sync_confidence: SunshineSyncConfidence,
}

/// One decoded Sunshine audio packet. `pcm_s16le` is interleaved signed
/// 16-bit little-endian PCM. Timestamps are RTP-derived and session-local;
/// they do not claim an absolute host clock or physical playback.
#[derive(uniffi::Record, Clone)]
pub struct SunshineAudioFrame {
    pub sequence: u16,
    pub rtp_timestamp: u32,
    pub marker: bool,
    pub sample_rate: u32,
    pub channels: u8,
    pub pcm_s16le: Vec<u8>,
    pub local_timestamp_us: u64,
    pub media_timestamp_us: i64,
    pub presentation_timestamp_us: i64,
    pub sync_skew_us: i64,
    pub sync_action: SunshineSyncAction,
    pub sync_confidence: SunshineSyncConfidence,
}

fn sync_action(decision: AvSyncDecision) -> SunshineSyncAction {
    match decision.action {
        SyncAction::AwaitOtherStream => SunshineSyncAction::AwaitOtherStream,
        SyncAction::HoldVideo => SunshineSyncAction::HoldVideo,
        SyncAction::DropVideo => SunshineSyncAction::DropVideo,
        SyncAction::Present => SunshineSyncAction::Present,
    }
}

fn sync_confidence(confidence: SyncConfidence) -> SunshineSyncConfidence {
    match confidence {
        SyncConfidence::LocalArrivalOnly => SunshineSyncConfidence::LocalArrivalOnly,
    }
}

impl From<lumina_sunshine::EncodedFrame> for LuminaEncodedPacket {
    fn from(frame: lumina_sunshine::EncodedFrame) -> Self {
        Self {
            width: frame.width,
            height: frame.height,
            timestamp_us: frame.frame_timestamp_us.max(0) as u64,
            keyframe: frame.keyframe,
            payload: frame.payload,
        }
    }
}

fn sync_contract() -> SunshineSyncContract {
    SunshineSyncContract {
        audio_clock_rate_hz: lumina_sunshine::AUDIO_CLOCK_RATE_HZ,
        audio_startup_latency_us: lumina_sunshine::AUDIO_STARTUP_LATENCY_US,
        max_audio_queue_packets: lumina_sunshine::MAX_AUDIO_QUEUE_PACKETS as u32,
        max_video_queue_frames: lumina_sunshine::MAX_VIDEO_QUEUE_FRAMES as u32,
        max_audio_queue_age_us: lumina_sunshine::MAX_AUDIO_QUEUE_AGE_US,
        max_video_queue_age_us: lumina_sunshine::MAX_VIDEO_QUEUE_AGE_US,
        max_av_skew_us: lumina_sunshine::MAX_AV_SKEW_US,
        remote_absolute_host_clock: false,
    }
}

fn validate_host(host: &str) -> Result<(), SunshineError> {
    SunshineEndpoint::parse(host)
        .map(|_| ())
        .map_err(|_| SunshineError::InvalidInput)
}

fn read_identity(json: &str) -> Result<Identity, SunshineError> {
    if json.len() > 64 * 1024 {
        return Err(SunshineError::Identity);
    }
    serde_json::from_str(json).map_err(|_| SunshineError::Identity)
}

/// Return only Sunshine codecs whose native decoder can be constructed in this build.
///
/// This deliberately probes the same `VideoDecoder::try_new` path used by
/// `SunshineConnection::poll_decoded_frame`. Platform names and compile-time
/// assumptions are not sufficient here: hardware decoder availability can vary
/// at runtime, and software decoder features can be disabled independently.
#[uniffi::export]
pub fn sunshine_available_codecs() -> Vec<String> {
    #[cfg(feature = "software-decode")]
    {
        [
            (lumina_core::capabilities::VideoCodec::Av1, "av1"),
            (lumina_core::capabilities::VideoCodec::H264, "h264"),
            (lumina_core::capabilities::VideoCodec::H265, "hevc"),
        ]
        .into_iter()
        .filter_map(|(codec, name)| {
            lumina_decode::VideoDecoder::try_new(codec)
                .ok()
                .map(|_| name.to_owned())
        })
        .collect()
    }
    #[cfg(not(feature = "software-decode"))]
    {
        Vec::new()
    }
}

#[uniffi::export]
pub fn sunshine_generate_identity(device_name: String) -> Result<String, SunshineError> {
    if device_name.is_empty() || device_name.len() > 64 || device_name.chars().any(char::is_control)
    {
        return Err(SunshineError::InvalidInput);
    }
    let identity = Identity::generate(device_name).map_err(|_| SunshineError::Identity)?;
    serde_json::to_string(&identity).map_err(|_| SunshineError::Identity)
}

#[uniffi::export]
pub fn sunshine_pair(
    host: String,
    pin: String,
    identity_json: String,
) -> Result<String, SunshineError> {
    validate_host(&host)?;
    let identity = read_identity(&identity_json)?;
    let paired = lumina_sunshine::pair(&host, &pin, identity).map_err(|error| match error {
        lumina_sunshine::Error::InvalidEndpoint(_) => SunshineError::InvalidInput,
        lumina_sunshine::Error::EndpointResolution(_)
        | lumina_sunshine::Error::ReceiveSocketUnavailable { .. } => {
            SunshineError::EndpointUnavailable
        }
        _ => SunshineError::Pairing,
    })?;
    serde_json::to_string(&paired).map_err(|_| SunshineError::Identity)
}

#[derive(uniffi::Object)]
pub struct SunshineConnection {
    session: Arc<Mutex<Option<Session>>>,
    #[cfg(feature = "software-decode")]
    codec: String,
    #[cfg(feature = "software-decode")]
    video_decoder: Mutex<Option<SunshineVideoDecoder>>,
    /// Registry handle of the desktop UI's view (`0` = none). The handle is
    /// resolved per frame, so a view the UI already destroyed is skipped
    /// instead of dereferenced. This lock is held through decoding and
    /// enqueue, so clearing it also orders before any later frame.
    #[cfg(feature = "software-decode")]
    presentation_view: Mutex<u64>,
    audio_decoder: Mutex<Option<SunshineOpusDecoder>>,
    input_tx: Mutex<Option<SyncSender<InputCommand>>>,
    input_thread: Mutex<Option<JoinHandle<()>>>,
    input_error: Arc<Mutex<Option<String>>>,
}

enum InputCommand {
    Event(InputEvent),
    Stop,
}

#[uniffi::export]
impl SunshineConnection {
    /// Describe the bounded timing/backpressure contract before polling. The
    /// `remote_absolute_host_clock` field is intentionally false: Sunshine's
    /// current media metadata cannot prove a common absolute capture clock.
    pub fn sync_contract(&self) -> SunshineSyncContract {
        sync_contract()
    }

    pub fn media_queue_stats(&self) -> Result<SunshineMediaQueueStats, SunshineError> {
        let guard = self.session.lock();
        let session = guard.as_ref().ok_or(SunshineError::Stopped)?;
        let audio = session.audio_stats();
        let video = session.video_stats();
        let transport = session.video_transport_stats();
        Ok(SunshineMediaQueueStats {
            audio_depth: audio.queue_depth,
            audio_dropped_packets: audio.dropped_packets,
            audio_opus_packets: audio.opus_packets,
            audio_fec_packets: audio.fec_packets,
            audio_recovered_packets: audio.recovered_packets,
            audio_malformed_packets: audio.malformed_packets,
            audio_expired_packets: audio.expired_packets,
            audio_reordered_packets: audio.reordered_packets,
            audio_startup_holds: audio.startup_holds,
            video_depth: video.queue_depth,
            video_dropped_frames: video.dropped_frames,
            video_expired_frames: video.expired_frames,
            video_stale_frames: video.stale_frames,
            video_keyframe_requests: video.keyframe_requests,
            video_datagrams_received: transport.datagrams_received,
            video_authentication_failures: transport.authentication_failures,
            video_reassembly_loss_events: transport.reassembly_loss_events,
            video_assembled_frames: transport.assembled_frames,
            video_delivered_frames: video.delivered_frames,
        })
    }

    /// Blocking setup. Call off the UI thread; always stop the returned object,
    /// including if the caller was cancelled while setup was in progress.
    #[uniffi::constructor]
    pub fn open(
        host: String,
        identity_json: String,
        codec: String,
        width: u32,
        height: u32,
        fps: u32,
        bitrate_kbps: u32,
    ) -> Result<Arc<Self>, SunshineError> {
        validate_host(&host)?;
        let identity = read_identity(&identity_json)?;
        let codec = match codec.as_str() {
            "av1" => lumina_sunshine::Codec::Av1,
            "hevc" => lumina_sunshine::Codec::Hevc,
            "h264" => lumina_sunshine::Codec::H264,
            _ => return Err(SunshineError::InvalidInput),
        };
        let config = SessionConfig {
            width,
            height,
            fps,
            bitrate_kbps,
            codec,
        };
        let session = Session::start(&host, &identity, config).map_err(|error| match error {
            lumina_sunshine::Error::CodecUnavailable { .. } => SunshineError::UnsupportedCodec,
            lumina_sunshine::Error::HostBusy => SunshineError::HostBusy,
            lumina_sunshine::Error::InvalidEndpoint(_) => SunshineError::InvalidInput,
            lumina_sunshine::Error::EndpointResolution(_)
            | lumina_sunshine::Error::ReceiveSocketUnavailable { .. } => {
                SunshineError::EndpointUnavailable
            }
            _ => SunshineError::Session,
        })?;
        let session = Arc::new(Mutex::new(Some(session)));
        let audio_decoder = SunshineOpusDecoder::new();
        let (input_tx, input_rx) = sync_channel(256);
        let worker_session = Arc::clone(&session);
        let input_error = Arc::new(Mutex::new(None));
        let worker_error = Arc::clone(&input_error);
        let input_thread = std::thread::Builder::new()
            .name("sunshine-input".into())
            .spawn(move || input_worker(worker_session, input_rx, worker_error))
            .map_err(|_| SunshineError::Session)?;
        Ok(Arc::new(Self {
            session,
            #[cfg(feature = "software-decode")]
            codec: codec_name(&codec).to_owned(),
            #[cfg(feature = "software-decode")]
            video_decoder: Mutex::new(None),
            #[cfg(feature = "software-decode")]
            presentation_view: Mutex::new(0),
            audio_decoder: Mutex::new(audio_decoder),
            input_tx: Mutex::new(Some(input_tx)),
            input_thread: Mutex::new(Some(input_thread)),
            input_error,
        }))
    }

    pub fn poll_frame(&self) -> Result<Option<LuminaEncodedPacket>, SunshineError> {
        if self.input_error.lock().is_some() {
            return Err(SunshineError::Session);
        }
        let mut guard = self.session.lock();
        let session = guard.as_mut().ok_or(SunshineError::Stopped)?;
        session
            .poll_frame_timed()
            .map(|frame| frame.map(Into::into))
            .map_err(map_stream_poll_error)
    }

    /// Set or clear (`0`) the desktop view handle from `lumina_present_create`.
    /// Destroying the view first is safe: its handle simply stops resolving.
    pub fn set_presentation_view(&self, view: u64) -> Result<(), SunshineError> {
        #[cfg(feature = "software-decode")]
        {
            *self.presentation_view.lock() = view;
            Ok(())
        }
        #[cfg(not(feature = "software-decode"))]
        {
            let _ = view;
            Err(SunshineError::UnsupportedCodec)
        }
    }

    /// Read a bounded screenshot cache without forcing readback on every frame.
    pub fn capture_screenshot_frame(&self) -> Option<LuminaVideoFrame> {
        #[cfg(feature = "software-decode")]
        {
            self.video_decoder
                .lock()
                .as_ref()
                .and_then(|decoder| decoder.screenshot.clone())
        }
        #[cfg(not(feature = "software-decode"))]
        {
            None
        }
    }

    /// Poll and decode one Sunshine video access unit to bounded RGBA pixels.
    ///
    /// This is primarily the desktop fallback boundary: Android uses MediaCodec
    /// surfaces and iOS uses its native sample-buffer presenter. The decoder is
    /// retained per connection so reference frames never cross sessions.
    pub fn poll_decoded_frame(&self) -> Result<Option<LuminaVideoFrame>, SunshineError> {
        #[cfg(not(feature = "software-decode"))]
        {
            Err(SunshineError::UnsupportedCodec)
        }
        #[cfg(feature = "software-decode")]
        {
            let Some(packet) = self.poll_frame()? else {
                return Ok(None);
            };
            let codec = match self.codec.as_str() {
                "av1" => lumina_core::capabilities::VideoCodec::Av1,
                "h264" => lumina_core::capabilities::VideoCodec::H264,
                "hevc" => lumina_core::capabilities::VideoCodec::H265,
                _ => return Err(SunshineError::UnsupportedCodec),
            };
            let presentation_view = self.presentation_view.lock();
            let view = match *presentation_view {
                0 => None,
                handle => crate::present_views::resolve(handle),
            };
            let mut decoder = self.video_decoder.lock();
            if decoder.is_none() {
                *decoder = lumina_decode::VideoDecoder::try_new(codec)
                    .ok()
                    .map(|decoder| SunshineVideoDecoder {
                        decoder,
                        last_screenshot_at: None,
                        screenshot: None,
                        consecutive_no_output: 0,
                    });
            }
            let decoder = decoder.as_mut().ok_or(SunshineError::UnsupportedCodec)?;
            if let Some(view) = view {
                match decoder.decoder.decode_zero_copy(
                    &packet.payload,
                    packet.timestamp_us,
                    packet.width,
                    packet.height,
                    packet.keyframe,
                ) {
                    Ok(Some(decoded)) => {
                        decoder.consecutive_no_output = 0;
                        let ptr = decoded.pixel_buffer_ptr();
                        if !view
                            .enqueue(ptr, i64::try_from(decoded.timestamp_us).unwrap_or(i64::MAX))
                        {
                            return Err(SunshineError::Session);
                        }
                        let now = Instant::now();
                        if decoder
                            .last_screenshot_at
                            .is_none_or(|last| now.duration_since(last) >= SCREENSHOT_INTERVAL)
                            && let Some((width, height, rgba)) =
                                lumina_decode::copy_pixel_buffer_rgba(ptr)
                            && let Some(stride) = width.checked_mul(4)
                        {
                            decoder.screenshot = Some(LuminaVideoFrame {
                                width,
                                height,
                                timestamp_us: decoded.timestamp_us,
                                data: rgba,
                                stride,
                            });
                            decoder.last_screenshot_at = Some(now);
                        }
                        return Ok(Some(LuminaVideoFrame {
                            width: decoded.width,
                            height: decoded.height,
                            timestamp_us: decoded.timestamp_us,
                            data: Vec::new(),
                            stride: 0,
                        }));
                    }
                    Ok(None) if decoder.decoder.uses_hardware_decode() => {
                        decoder.consecutive_no_output =
                            decoder.consecutive_no_output.saturating_add(1);
                        if decoder.consecutive_no_output >= HARDWARE_STALL_LIMIT {
                            if decoder.decoder.stall_fallback_supported() {
                                decoder
                                    .decoder
                                    .swap_to_software_after_stall()
                                    .map_err(|_| SunshineError::UnsupportedCodec)?;
                            } else {
                                return Err(SunshineError::UnsupportedCodec);
                            }
                            decoder.consecutive_no_output = 0;
                        }
                        return Ok(None);
                    }
                    Ok(None) => {}
                    Err(_) => return Err(SunshineError::UnsupportedCodec),
                }
            }
            let Some(decoded) = decoder
                .decoder
                .decode(
                    &packet.payload,
                    packet.timestamp_us,
                    packet.width,
                    packet.height,
                    packet.keyframe,
                )
                .map_err(|_| SunshineError::UnsupportedCodec)?
            else {
                return Ok(None);
            };
            // Once presentation has fallen back to RGBA, prefer the latest
            // frame in shared state over a stale hardware screenshot.
            decoder.screenshot = None;
            decoder.last_screenshot_at = None;
            let stride = decoded.width.checked_mul(4).ok_or(SunshineError::Session)?;
            Ok(Some(LuminaVideoFrame {
                width: decoded.width,
                height: decoded.height,
                timestamp_us: decoded.timestamp_us,
                data: decoded.rgba,
                stride,
            }))
        }
    }

    /// Poll one encoded frame with the local timing and alignment metadata.
    pub fn poll_frame_timed(&self) -> Result<Option<SunshineVideoFrame>, SunshineError> {
        if self.input_error.lock().is_some() {
            return Err(SunshineError::Session);
        }
        let mut guard = self.session.lock();
        let session = guard.as_mut().ok_or(SunshineError::Stopped)?;
        session
            .poll_frame_timed()
            .map(|frame| {
                frame.map(|frame| SunshineVideoFrame {
                    frame_index: frame.frame_index,
                    width: frame.width,
                    height: frame.height,
                    keyframe: frame.keyframe,
                    payload: frame.payload,
                    frame_timestamp_us: frame.frame_timestamp_us,
                    capture_timestamp_us: frame.capture_timestamp_us,
                    local_timestamp_us: frame.local_timestamp_us,
                    host_latency_us: u64::from(frame.host_latency_tenths_ms) * 100,
                    sync_skew_us: frame.sync_decision.skew_us,
                    sync_action: sync_action(frame.sync_decision),
                    sync_confidence: sync_confidence(frame.sync_decision.confidence),
                })
            })
            .map_err(map_stream_poll_error)
    }

    /// Poll one decoded Sunshine Opus frame without blocking. FEC and invalid
    /// Opus packets are discarded within a bounded per-call budget; the
    /// connection remains usable when a platform consumer falls behind.
    pub fn poll_audio(&self) -> Result<Option<SunshineAudioFrame>, SunshineError> {
        let mut decoder = self.audio_decoder.lock();
        let decoder = decoder.as_mut().ok_or(SunshineError::AudioUnavailable)?;
        if self.input_error.lock().is_some() {
            return Err(SunshineError::Session);
        }
        let mut session = self.session.lock();
        let session = session.as_mut().ok_or(SunshineError::Stopped)?;
        for _ in 0..MAX_AUDIO_PACKETS_PER_POLL {
            let Some(packet) = session
                .poll_audio_timed()
                .map_err(|_| SunshineError::Session)?
            else {
                return Ok(None);
            };
            if packet.packet.kind != lumina_sunshine::AudioPacketKind::Opus {
                continue;
            }
            let Some(pcm_s16le) = decoder.decode(&packet.packet.payload) else {
                continue;
            };
            return Ok(Some(SunshineAudioFrame {
                sequence: packet.packet.sequence,
                rtp_timestamp: packet.packet.timestamp,
                marker: packet.packet.marker,
                sample_rate: SUNSHINE_AUDIO_SAMPLE_RATE,
                channels: SUNSHINE_AUDIO_CHANNELS,
                pcm_s16le,
                local_timestamp_us: packet.local_timestamp_us,
                media_timestamp_us: packet.media_timestamp_us,
                presentation_timestamp_us: packet.presentation_timestamp_us,
                sync_skew_us: packet.sync_decision.skew_us,
                sync_action: sync_action(packet.sync_decision),
                sync_confidence: sync_confidence(packet.sync_decision.confidence),
            }));
        }
        Ok(None)
    }

    pub fn stop(&self) {
        // Stop the input owner first. It releases every key/button still held,
        // then session ownership is taken so later calls become no-ops/errors.
        if let Some(tx) = self.input_tx.lock().take() {
            let _ = tx.send(InputCommand::Stop);
        }
        if let Some(thread) = self.input_thread.lock().take() {
            let _ = thread.join();
        }
        let session = self.session.lock().take();
        if let Some(session) = session {
            session.detach();
        }
    }

    pub fn request_idr(&self) -> Result<(), SunshineError> {
        self.session
            .lock()
            .as_mut()
            .ok_or(SunshineError::Stopped)?
            .request_idr()
            .map_err(|_| SunshineError::Session)
    }

    pub fn send_mouse_move_absolute(&self, x: f32, y: f32) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::MoveAbsolute { x, y })
    }
    pub fn send_mouse_move_relative(&self, dx: f32, dy: f32) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::MoveRelative { dx, dy })
    }
    pub fn send_mouse_button(&self, button: u8, pressed: bool) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Button { button, pressed })
    }
    pub fn send_scroll(&self, dx: f32, dy: f32) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Scroll { dx, dy })
    }
    pub fn send_key(&self, key_code: u32, pressed: bool) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Key { key_code, pressed })
    }
    pub fn send_text(&self, text: String) -> Result<(), SunshineError> {
        enqueue(self, InputEvent::Text(text))
    }
}

#[cfg(feature = "software-decode")]
fn codec_name(codec: &lumina_sunshine::Codec) -> &'static str {
    match codec {
        lumina_sunshine::Codec::Av1 => "av1",
        lumina_sunshine::Codec::H264 => "h264",
        lumina_sunshine::Codec::Hevc => "hevc",
    }
}

fn map_stream_poll_error(error: lumina_sunshine::Error) -> SunshineError {
    match error {
        lumina_sunshine::Error::Stalled(_) => SunshineError::VideoStalled,
        _ => SunshineError::Session,
    }
}

fn enqueue(connection: &SunshineConnection, event: InputEvent) -> Result<(), SunshineError> {
    if connection.session.lock().is_none() {
        return Err(SunshineError::Stopped);
    }
    if connection.input_error.lock().is_some() {
        return Err(SunshineError::Session);
    }
    let tx = connection.input_tx.lock();
    let tx = tx.as_ref().ok_or(SunshineError::Stopped)?;
    tx.try_send(InputCommand::Event(event))
        .map_err(|error| match error {
            TrySendError::Full(_) => {
                // A full queue may contain a key-down without its key-up. Stop
                // the owner synchronously; it drains queued events and emits
                // release packets before returning the overflow error.
                let _ = tx.send(InputCommand::Stop);
                SunshineError::Session
            }
            TrySendError::Disconnected(_) => SunshineError::Stopped,
        })
}

trait InputSession {
    fn send_input(&mut self, event: InputEvent) -> Result<(), lumina_sunshine::Error>;
    fn maintain_connection(&mut self) -> Result<(), lumina_sunshine::Error>;
}

impl InputSession for Session {
    fn send_input(&mut self, event: InputEvent) -> Result<(), lumina_sunshine::Error> {
        Session::send_input(self, event)
    }
    fn maintain_connection(&mut self) -> Result<(), lumina_sunshine::Error> {
        Session::maintain_connection(self)
    }
}

fn input_worker<S: InputSession>(
    session: Arc<Mutex<Option<S>>>,
    rx: Receiver<InputCommand>,
    error: Arc<Mutex<Option<String>>>,
) {
    let mut buttons = [false; 3];
    let mut keys = std::collections::BTreeSet::new();
    loop {
        // Keep ENet and media hole-punches alive independently of decoder/UI
        // frame polling. A disconnected command owner still exits promptly.
        match rx.recv_timeout(Duration::from_millis(2)) {
            Ok(InputCommand::Event(event)) => {
                match &event {
                    InputEvent::Button { button, pressed } if *button < 3 => {
                        buttons[*button as usize] = *pressed
                    }
                    InputEvent::Key { key_code, pressed } => {
                        if *pressed {
                            keys.insert(*key_code);
                        } else {
                            keys.remove(key_code);
                        }
                    }
                    _ => {}
                }
                if let Some(session) = session.lock().as_mut()
                    && let Err(err) = session.send_input(event)
                {
                    *error.lock() = Some(err.to_string());
                    break;
                }
            }
            Ok(InputCommand::Stop) | Err(RecvTimeoutError::Disconnected) => break,
            Err(RecvTimeoutError::Timeout) => {}
        }
        let mut guard = session.lock();
        let Some(session) = guard.as_mut() else { break };
        if let Err(err) = session.maintain_connection() {
            *error.lock() = Some(err.to_string());
            break;
        }
    }
    if let Some(session) = session.lock().as_mut() {
        for (button, pressed) in buttons.into_iter().enumerate() {
            if pressed {
                let _ = session.send_input(InputEvent::Button {
                    button: button as u8,
                    pressed: false,
                });
            }
        }
        for key_code in keys {
            let _ = session.send_input(InputEvent::Key {
                key_code,
                pressed: false,
            });
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn idle_input_owner_maintains_connection_and_stop_releases_held_input() {
        #[derive(Debug, PartialEq)]
        enum Observed {
            Input(InputEvent),
            Maintenance,
        }
        struct RecordingSession(std::sync::mpsc::Sender<Observed>);
        impl InputSession for RecordingSession {
            fn send_input(&mut self, event: InputEvent) -> Result<(), lumina_sunshine::Error> {
                self.0.send(Observed::Input(event)).unwrap();
                Ok(())
            }
            fn maintain_connection(&mut self) -> Result<(), lumina_sunshine::Error> {
                self.0.send(Observed::Maintenance).unwrap();
                Ok(())
            }
        }
        let (events_tx, events_rx) = std::sync::mpsc::channel();
        let (commands_tx, commands_rx) = sync_channel(8);
        let error = Arc::new(Mutex::new(None));
        let worker_error = error.clone();
        let worker = std::thread::spawn(move || {
            input_worker(
                Arc::new(Mutex::new(Some(RecordingSession(events_tx)))),
                commands_rx,
                worker_error,
            );
        });
        let key = InputEvent::Key {
            key_code: 0xA2,
            pressed: true,
        };
        let button = InputEvent::Button {
            button: 0,
            pressed: true,
        };
        let mut observed = Vec::new();
        let maintained = loop {
            match events_rx.recv_timeout(Duration::from_secs(1)) {
                Ok(Observed::Maintenance) => break true,
                Ok(event) => observed.push(event),
                Err(_) => break false,
            }
        };
        // Always stop/join the owner, even when the liveness assertion fails.
        commands_tx.send(InputCommand::Event(key.clone())).unwrap();
        commands_tx
            .send(InputCommand::Event(button.clone()))
            .unwrap();
        commands_tx.send(InputCommand::Stop).unwrap();
        worker.join().unwrap();
        observed.extend(
            events_rx
                .try_iter()
                .filter(|event| *event != Observed::Maintenance),
        );
        assert_eq!(
            observed,
            vec![
                Observed::Input(key),
                Observed::Input(button),
                Observed::Input(InputEvent::Button {
                    button: 0,
                    pressed: false
                }),
                Observed::Input(InputEvent::Key {
                    key_code: 0xA2,
                    pressed: false
                }),
            ]
        );
        assert!(
            maintained,
            "No frame polls or input events must not stop transport maintenance"
        );
        assert!(error.lock().is_none());
    }

    #[test]
    fn validates_dns_ip_ipv6_and_custom_sunshine_base_ports() {
        for host in [
            "192.168.0.169",
            "omarchy",
            "desktop.tailnet.ts.net",
            "desktop:48089",
            "[::1]",
            "[2001:db8::10]:48089",
        ] {
            assert!(validate_host(host).is_ok());
        }
        for host in [
            "",
            "https://desktop",
            "desktop:1028",
            "desktop:65515",
            "desktop/path",
            "host?key=x",
            "-host",
            "a..b",
            "host\n",
            "2001:db8::10",
            "[::1",
            "[::1]:nope",
        ] {
            assert!(validate_host(host).is_err());
        }
    }

    #[test]
    fn identity_decode_is_bounded_and_errors_do_not_echo_secrets() {
        let secret = "private-key-material";
        assert_eq!(
            read_identity(secret).unwrap_err().to_string(),
            "Sunshine identity could not be loaded"
        );
        assert!(read_identity(&"x".repeat(65_537)).is_err());
    }

    #[test]
    fn sync_contract_is_explicitly_bounded_and_does_not_claim_host_clock_sync() {
        let contract = sync_contract();
        assert_eq!(contract.audio_clock_rate_hz, 1_000);
        assert_eq!(contract.audio_startup_latency_us, 20_000);
        assert_eq!(contract.max_audio_queue_packets, 32);
        assert_eq!(contract.max_video_queue_frames, 3);
        assert!(!contract.remote_absolute_host_clock);
    }

    #[test]
    fn no_video_frames_maps_to_a_specific_redacted_failure() {
        let error = map_stream_poll_error(lumina_sunshine::Error::Stalled(
            std::time::Duration::from_secs(10),
        ));
        assert!(matches!(error, SunshineError::VideoStalled));
        assert!(!error.to_string().contains("10"));
    }

    #[test]
    fn sync_mapping_preserves_typed_alignment_actions() {
        assert!(matches!(
            sync_action(AvSyncDecision {
                action: SyncAction::HoldVideo,
                skew_us: 50_001,
                confidence: SyncConfidence::LocalArrivalOnly,
            }),
            SunshineSyncAction::HoldVideo
        ));
        assert!(matches!(
            sync_confidence(SyncConfidence::LocalArrivalOnly),
            SunshineSyncConfidence::LocalArrivalOnly
        ));
    }

    #[test]
    fn encoded_packet_conversion_uses_capture_timeline_not_raw_frame_index() {
        let frame = lumina_sunshine::EncodedFrame {
            payload: vec![1, 2, 3],
            width: 64,
            height: 64,
            keyframe: false,
            timestamp: 0,
            frame_index: 0,
            host_latency_tenths_ms: 0,
            local_timestamp_us: 33_333,
            frame_timestamp_us: 33_333,
            capture_timestamp_us: 33_333,
            sync_decision: AvSyncDecision {
                action: SyncAction::AwaitOtherStream,
                skew_us: 0,
                confidence: SyncConfidence::LocalArrivalOnly,
            },
            codec: lumina_sunshine::Codec::H264,
        };
        let converted = LuminaEncodedPacket::from(frame);
        assert_eq!(converted.timestamp_us, 33_333);
        assert_eq!(converted.payload, vec![1, 2, 3]);
    }

    #[test]
    fn advertised_codecs_are_constructible_decoder_backends() {
        let advertised = sunshine_available_codecs();

        #[cfg(feature = "software-decode")]
        for (codec, name) in [
            (lumina_core::capabilities::VideoCodec::Av1, "av1"),
            (lumina_core::capabilities::VideoCodec::H264, "h264"),
            (lumina_core::capabilities::VideoCodec::H265, "hevc"),
        ] {
            assert_eq!(
                advertised.contains(&name.to_owned()),
                lumina_decode::VideoDecoder::try_new(codec).is_ok()
            );
        }

        #[cfg(not(feature = "software-decode"))]
        assert!(advertised.is_empty());
    }
}
