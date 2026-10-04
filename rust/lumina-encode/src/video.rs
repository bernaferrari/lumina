use lumina_capture::{CapturedFrame, DirtyRect};
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use rav1e::config::EncoderConfig;
use rav1e::prelude::{
    ChromaSampling, ColorDescription, ColorPrimaries, Config, Context, EncoderStatus, Frame,
    FrameParameters, FrameType, FrameTypeOverride, MatrixCoefficients, Packet, PixelRange,
    SceneDetectionSpeed, TransferCharacteristics,
};

use crate::fast_av1::{tune_from_metrics, FastAv1Tuning};
use crate::motion::MotionMetrics;
use crate::yuv::{rgba_to_yuv420_into, ColorMatrix, Yuv420Frame};

#[derive(Debug, Clone)]
pub struct VideoEncoderConfig {
    pub codec: VideoCodec,
    pub target_bitrate_kbps: u32,
    pub max_fps: u32,
    /// Expected encode frame size (even dimensions); VT session is created at this resolution.
    pub encode_width: u32,
    pub encode_height: u32,
    /// rav1e speed preset 0 (slowest/best) – 10 (fastest). 10 targets interactive latency.
    pub speed_preset: u8,
    pub color_matrix: ColorMatrix,
}

impl Default for VideoEncoderConfig {
    fn default() -> Self {
        Self {
            codec: VideoCodec::Av1,
            target_bitrate_kbps: 12_000,
            max_fps: 60,
            encode_width: 1920,
            encode_height: 1080,
            speed_preset: 10,
            color_matrix: ColorMatrix::Bt709,
        }
    }
}

#[derive(Debug, Clone)]
pub struct EncodedVideoFrame {
    pub data: Vec<u8>,
    pub is_keyframe: bool,
    pub timestamp_us: u64,
    pub width: u32,
    pub height: u32,
    pub codec: VideoCodec,
}

/// Streaming state for bounded lookahead recovery. `Flushable` carries the
/// remaining duplicate-input budget; `Held` means it is exhausted and the
/// next action must wait for a real capture. This is not rav1e's terminal
/// `Context::flush` operation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PendingOutput {
    None,
    Flushable { remaining: u8 },
    Held,
}

impl PendingOutput {
    pub const fn can_flush(self) -> bool {
        matches!(self, Self::Flushable { remaining: 1.. })
    }
}

/// Bound recovery from rav1e's one-frame lookahead on static desktops.
const MAX_PENDING_DUPLICATE_FRAMES: u8 = 8;

/// Frames a different motion bucket must persist before we pay for a rav1e
/// `Context` rebuild. At 60 fps this is ~133 ms — short enough to re-tune on a
/// real scene change, long enough to ignore a single-frame motion spike.
const BUCKET_HYSTERESIS_FRAMES: u32 = 8;

pub struct VideoEncoder {
    config: VideoEncoderConfig,
    context: Option<Context<u8>>,
    width: u32,
    height: u32,
    active_tuning: Option<FastAv1Tuning>,
    motion_bucket: Option<u8>,
    /// Hysteresis: motion bucket we are considering adopting.
    pending_bucket: u8,
    /// Consecutive frames spent at `pending_bucket` without committing.
    bucket_streak: u32,
    /// Reusable YUV 4:2:0 scratch: `rgba_to_yuv420_into` resizes (never
    /// reallocates) its three planes here every frame, eliminating the per-frame
    /// heap allocations on the rav1e hot path.
    yuv_scratch: Yuv420Frame,
    thread_count: usize,
    pending_output: PendingOutput,
}

impl VideoEncoder {
    pub fn new(config: VideoEncoderConfig) -> Self {
        let thread_count = std::thread::available_parallelism()
            .map(std::num::NonZeroUsize::get)
            .unwrap_or(4);
        Self {
            config,
            context: None,
            width: 0,
            height: 0,
            active_tuning: None,
            motion_bucket: None,
            pending_bucket: 0,
            bucket_streak: 0,
            yuv_scratch: Yuv420Frame::default(),
            thread_count,
            pending_output: PendingOutput::None,
        }
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        let mut packets = Vec::new();
        while let Some(packet) = receive_packet(
            self.context
                .as_mut()
                .ok_or_else(|| LuminaError::Codec("encoder not initialized".into()))?,
        )? {
            packets.push(packet_to_frame(
                packet,
                self.width,
                self.height,
                self.config.codec,
            ));
        }
        Ok(packets)
    }

    pub fn pending_output(&self) -> PendingOutput {
        self.pending_output
    }

    /// Encode one frame, appending the resulting packets to `out` (cleared
    /// first). This is the **hot path**: it converts RGBA→YUV420 into the reusable
    /// [`yuv_scratch`] (zero heap allocation once warm) and appends packets to a
    /// caller-owned buffer so the capture loop can pool it.
    ///
    /// `dirty` carries the tile-diff dirty regions from the capture loop. No
    /// rav1e path consumes them *yet* — they are plumbed here so a future
    /// tile-level optimization (skip/reuse static tiles) has the data ready
    /// without re-threading the encode signature. Emitted at `trace` so the
    /// plumbing is observable.
    pub fn encode_into(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
        dirty: &[DirtyRect],
        out: &mut Vec<EncodedVideoFrame>,
    ) -> Result<PendingOutput> {
        if self.config.codec != VideoCodec::Av1 {
            return Err(LuminaError::Codec("only AV1 encoder is implemented".into()));
        }
        if dirty.is_empty() {
            tracing::trace!("rav1e encode: full frame (no dirty-region hint)");
        } else {
            tracing::trace!("rav1e encode: {} dirty region(s)", dirty.len());
        }

        let encode_width = even_dimension(frame.width);
        let encode_height = even_dimension(frame.height);
        let tuning = tune_from_metrics(
            self.config.target_bitrate_kbps,
            self.config.speed_preset,
            motion,
            self.thread_count,
        );
        // --- Context (re)initialization with hysteresis ----------------------
        // rav1e cannot retune bitrate/tiles/speed without rebuilding the
        // `Context`, and a rebuild stalls the frame threads (stutter). We
        // therefore reinitialize only on resolution change or first frame, and
        // adopt a *new* motion bucket only after it has persisted for
        // `BUCKET_HYSTERESIS_FRAMES` consecutive frames — a one-frame motion
        // spike (window popup, scroll burst) no longer thrashes the encoder.
        let bucket = motion_bucket(motion.motion_score);
        let (pending, streak, sustained) = evaluate_bucket_hysteresis(
            self.motion_bucket,
            bucket,
            self.pending_bucket,
            self.bucket_streak,
        );
        self.pending_bucket = pending;
        self.bucket_streak = streak;
        let first_frame = self.context.is_none();
        let needs_reinit =
            first_frame || self.width != encode_width || self.height != encode_height || sustained;
        if needs_reinit {
            self.init_context(encode_width, encode_height, &tuning)?;
            self.motion_bucket = Some(bucket);
            self.pending_bucket = bucket;
            self.bucket_streak = 0;
        }
        self.active_tuning = Some(tuning);

        // --- RGBA → YUV420 into the reusable scratch -------------------------
        // `rgba_to_yuv420_into` resizes the scratch's three planes in place, so
        // the steady-state frame pays zero allocation (luma is ~3 MiB at 1080p).
        rgba_to_yuv420_into(frame, self.config.color_matrix, &mut self.yuv_scratch)?;

        // Chroma is always sent as converted: an earlier "reuse cached chroma
        // during low luma motion" cheat froze color-only changes on the viewer
        // (the trigger was luma-motion-only, so identical-luma recolorings
        // never reached the encoder output). Making the reuse provably
        // correct would require proving the current U/V planes equal the
        // cached baseline — at which point reusing them is a no-op. See
        // fast_av1.rs.

        // Copy the scratch into the rav1e frame inside a block so the immutable
        // context borrow ends before we mutably borrow it to send the frame.
        let rav1e_frame = {
            let context = self
                .context
                .as_ref()
                .ok_or_else(|| LuminaError::Codec("encoder not initialized".into()))?;
            let mut rav1e_frame = context.new_frame();
            copy_yuv_to_frame(&self.yuv_scratch, &mut rav1e_frame)?;
            rav1e_frame
        };

        let context = self
            .context
            .as_mut()
            .ok_or_else(|| LuminaError::Codec("encoder not initialized".into()))?;

        if force_keyframe {
            let params = FrameParameters {
                frame_type_override: FrameTypeOverride::Key,
                ..Default::default()
            };
            context
                .send_frame((rav1e_frame, params))
                .map_err(|error| LuminaError::Codec(error.to_string()))?;
        } else {
            context
                .send_frame(rav1e_frame)
                .map_err(|error| LuminaError::Codec(error.to_string()))?;
        }

        out.clear();
        while let Some(packet) = receive_packet(context)? {
            out.push(packet_to_frame(
                packet,
                frame.width,
                frame.height,
                self.config.codec,
            ));
        }
        self.pending_output = PendingOutput::Flushable {
            remaining: MAX_PENDING_DUPLICATE_FRAMES,
        };
        Ok(self.pending_output)
    }

    /// Submit only the bounded duplicate inputs needed to release buffered
    /// output. Once the budget is exhausted, static callers must wait for a
    /// real frame instead of pumping duplicates forever.
    pub fn flush_pending_into(
        &mut self,
        frame: &CapturedFrame,
        out: &mut Vec<EncodedVideoFrame>,
    ) -> Result<PendingOutput> {
        out.clear();
        let remaining = match self.pending_output {
            PendingOutput::Flushable { remaining } => remaining,
            state => return Ok(state),
        };
        self.encode_into(frame, false, &MotionMetrics::default(), &[], out)?;
        self.pending_output = if remaining > 1 {
            PendingOutput::Flushable {
                remaining: remaining - 1,
            }
        } else {
            PendingOutput::Held
        };
        Ok(self.pending_output)
    }

    /// Convenience wrapper around [`encode_into`](Self::encode_into) for callers
    /// that do not pool an output buffer or supply dirty-region hints. Returns a
    /// fresh `Vec`; the hot path in the capture loop uses `encode_into` instead.
    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        let mut out = Vec::new();
        self.encode_into(frame, force_keyframe, motion, &[], &mut out)?;
        Ok(out)
    }

    fn init_context(&mut self, width: u32, height: u32, tuning: &FastAv1Tuning) -> Result<()> {
        let width_usize =
            usize::try_from(width).map_err(|_| LuminaError::Codec("width overflow".into()))?;
        let height_usize =
            usize::try_from(height).map_err(|_| LuminaError::Codec("height overflow".into()))?;
        let bitrate = i32::try_from(tuning.bitrate_kbps.saturating_mul(1000)).unwrap_or(i32::MAX);

        let preset = tuning.speed_preset.min(10);
        let mut encoder_config = EncoderConfig::with_speed_preset(preset);
        encoder_config.width = width_usize;
        encoder_config.height = height_usize;
        encoder_config.bitrate = bitrate;
        encoder_config.low_latency = true;
        encoder_config.min_key_frame_interval = u64::from(self.config.max_fps.max(1));
        encoder_config.max_key_frame_interval =
            u64::from(self.config.max_fps.saturating_mul(2).max(1));
        encoder_config.chroma_sampling = ChromaSampling::Cs420;
        encoder_config.pixel_range = PixelRange::Limited;
        encoder_config.color_description = Some(ColorDescription {
            color_primaries: ColorPrimaries::BT709,
            transfer_characteristics: TransferCharacteristics::BT709,
            matrix_coefficients: if self.config.color_matrix == ColorMatrix::Bt601 {
                MatrixCoefficients::BT601
            } else {
                MatrixCoefficients::BT709
            },
        });

        // rav1e requires at least one lookahead frame (zero is rejected by
        // current rav1e). The stream remains open between frames; callers
        // must continue feeding frames while waiting for the bounded encoder
        // pipeline to emit the first keyframe.
        encoder_config.speed_settings.rdo_lookahead_frames = 1;
        encoder_config.speed_settings.scene_detection_mode = SceneDetectionSpeed::None;
        encoder_config.speed_settings.multiref = false;
        encoder_config.speed_settings.fast_deblock = true;
        encoder_config.speed_settings.cdef = false;
        encoder_config.speed_settings.lrf = false;

        encoder_config.tiles = tuning.tile_count;

        let cfg = Config::new()
            .with_encoder_config(encoder_config)
            .with_threads(self.thread_count);
        let context = cfg
            .new_context()
            .map_err(|error| LuminaError::Codec(error.to_string()))?;
        self.context = Some(context);
        self.width = width;
        self.height = height;
        self.pending_output = PendingOutput::None;
        Ok(())
    }
}

fn motion_bucket(motion_score: f64) -> u8 {
    if motion_score < 0.12 {
        0
    } else if motion_score < 0.45 {
        1
    } else {
        2
    }
}

/// Hysteresis decision for adopting a new motion bucket.
///
/// Returns `(new_pending_bucket, new_streak, commit)`, where `commit` is true
/// when the change has persisted long enough to justify a rav1e `Context`
/// rebuild. Kept pure so the thrash-avoidance logic is unit-testable without
/// instantiating a real encoder.
///
/// - `active`: the bucket the live `Context` was built for (`None` on frame 0).
/// - `observed`: the bucket computed for the current frame.
/// - `pending` / `streak`: the hysteresis state carried over from the last call.
fn evaluate_bucket_hysteresis(
    active: Option<u8>,
    observed: u8,
    pending: u8,
    streak: u32,
) -> (u8, u32, bool) {
    match active {
        // First frame: commit immediately so the encoder is initialized.
        None => (observed, 0, true),
        // Back in agreement with the live bucket — reset the pending change.
        Some(active) if observed == active => (active, 0, false),
        // Diverged: accumulate a streak, committing only once it is sustained.
        Some(_) => {
            let (pending, streak) = if observed == pending {
                (pending, streak.saturating_add(1))
            } else {
                (observed, 1)
            };
            (pending, streak, streak >= BUCKET_HYSTERESIS_FRAMES)
        }
    }
}

fn packet_to_frame(
    packet: Packet<u8>,
    width: u32,
    height: u32,
    codec: VideoCodec,
) -> EncodedVideoFrame {
    EncodedVideoFrame {
        data: packet.data,
        is_keyframe: matches!(packet.frame_type, FrameType::KEY | FrameType::INTRA_ONLY),
        timestamp_us: 0,
        width,
        height,
        codec,
    }
}

fn receive_packet(context: &mut Context<u8>) -> Result<Option<Packet<u8>>> {
    loop {
        match context.receive_packet() {
            Ok(packet) => return Ok(Some(packet)),
            Err(EncoderStatus::NeedMoreData | EncoderStatus::LimitReached) => return Ok(None),
            Err(EncoderStatus::Encoded) => continue,
            Err(other) => return Err(LuminaError::Codec(other.to_string())),
        }
    }
}

fn copy_yuv_to_frame(yuv: &Yuv420Frame, frame: &mut Frame<u8>) -> Result<()> {
    frame.planes[0].copy_from_raw_u8(&yuv.y_plane, yuv.y_stride, 1);
    frame.planes[1].copy_from_raw_u8(&yuv.u_plane, yuv.uv_stride, 1);
    frame.planes[2].copy_from_raw_u8(&yuv.v_plane, yuv.uv_stride, 1);
    Ok(())
}

fn even_dimension(value: u32) -> u32 {
    if value.is_multiple_of(2) {
        value
    } else {
        value.saturating_sub(1).max(2)
    }
}

/// Which encoder implementation `VideoEncoderBackend::open` should instantiate,
/// decided up front so the preference is unit-testable without touching any
/// platform API.
///
/// **Hardware is preferred** whenever its feature is compiled in for the host
/// platform; rav1e is the software fallback for AV1.
/// H.264 supports the source-built OpenH264 software backend. HEVC requires
/// hardware in this build. `open_with_preference(Auto)` also handles recoverable
/// initialization failures using the same codec's CPU backend, if compiled in.
/// It cannot recover an operating-system GPU hang.
///
/// Variants are intentionally *not* `cfg`-gated: the enum is a pure choice and
/// `select_backend` is what restricts which one a given build can ever return.
/// Backend selection sentinel — simple and Copy so it's unit-testable on every platform.
/// This keeps `open`'s match exhaustive on every platform.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BackendChoice {
    /// SVT-AV1 software encoder (3-5× faster than rav1e + screen-content coding).
    Av1Svt,
    /// rav1e software AV1 — the pure-Rust fallback.
    Av1Rav1e,
    /// libvpx software VP8/VP9.
    Vpx,
    /// macOS VideoToolbox hardware (AV1/H264/H265; feature `videotoolbox`).
    VideoToolbox,
    /// Windows Media Foundation H.264 hardware (feature `windows-mf`).
    MediaFoundationH264,
    /// Linux VA-API hardware H.264 (Intel/AMD; feature `vaapi-encode`).
    H264Vaapi,
    /// Source-built CPU H.264 (feature `software-h264`).
    H264Software,
    /// Linux VA-API hardware HEVC (Intel/AMD; feature `vaapi-encode`).
    H265Vaapi,
}

/// Runtime choice independent of compiled features. CPU mode never opens a
/// hardware encoder; GPU mode never silently substitutes software.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum EncoderPreference {
    #[default]
    Auto,
    Cpu,
    Gpu,
}

/// Selects the best available encoder for the host platform and negotiated codec.
pub enum VideoEncoderBackend {
    #[cfg(feature = "software-h264")]
    SoftwareH264(Box<crate::software_h264::SoftwareH264Encoder>),
    #[cfg(feature = "svt-av1-encode")]
    Av1Svt(Box<crate::svt_av1::SvtAv1Encoder>),
    Av1Rav1e(Box<VideoEncoder>),
    #[cfg(feature = "vpx")]
    Vpx(crate::vpx::VpxEncoder),
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    VideoToolbox(Box<crate::videotoolbox::VideoToolboxEncoder>),
    #[cfg(all(feature = "windows-mf", target_os = "windows"))]
    MfH264(crate::mf_h264::MfH264Encoder),
    #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
    Vaapi(Box<crate::vaapi::VaapiEncoder>),
}

/// Pure backend-selection logic: given the negotiated codec and the compiled-in
/// features, returns the **preferred** backend.
///
/// This is the single source of truth for "which encoder wins"; `open` consults
/// it and then performs the actual instantiation (with runtime HW fallback).
/// Preference follows [`lumina_core::capabilities::codec_rank`]:
/// H265 > H264 > AV1 > VP9 > VP8 — H.264/HEVC win because hardware encode
/// support is near-universal across VideoToolbox, Media Foundation, MediaCodec,
/// and VA-API on Linux (Intel/AMD), while AV1 hardware is still uneven.
///
/// H264 can use source-built CPU encoding with `software-h264`.
/// When a codec has no backend compiled in for the host platform,
/// `Av1Rav1e` is returned as a sentinel: `open` then errors for any non-AV1
/// codec rather than mislabelling AV1 output. Android MediaCodec would slot in
/// identically behind a `mediacodec` feature + `target_os = "android"` arm once
/// that backend lands.
#[allow(unreachable_code)]
pub fn select_backend(codec: VideoCodec) -> BackendChoice {
    match codec {
        VideoCodec::H265 => {
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            return BackendChoice::VideoToolbox;
            #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
            return BackendChoice::H265Vaapi;
            BackendChoice::Av1Rav1e
        }
        VideoCodec::H264 => {
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            return BackendChoice::VideoToolbox;
            #[cfg(all(feature = "windows-mf", target_os = "windows"))]
            return BackendChoice::MediaFoundationH264;
            #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
            return BackendChoice::H264Vaapi;
            #[cfg(feature = "software-h264")]
            return BackendChoice::H264Software;
            BackendChoice::Av1Rav1e
        }
        VideoCodec::Av1 => {
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            return BackendChoice::VideoToolbox;
            // SVT-AV1 is preferred over rav1e for software AV1 (3-5× faster + SCC).
            #[cfg(feature = "svt-av1-encode")]
            return BackendChoice::Av1Svt;
            BackendChoice::Av1Rav1e
        }
        VideoCodec::Vp8 | VideoCodec::Vp9 => {
            #[cfg(feature = "vpx")]
            return BackendChoice::Vpx;
            BackendChoice::Av1Rav1e
        }
    }
}

impl VideoEncoderBackend {
    pub fn open_with_preference(
        config: VideoEncoderConfig,
        preference: EncoderPreference,
    ) -> Result<Self> {
        config.color_matrix.require_supported()?;
        if preference == EncoderPreference::Cpu {
            return Self::open_software(config);
        }
        let result = Self::open_preferred(config.clone());
        if preference == EncoderPreference::Gpu {
            return result.and_then(|backend| {
                if backend.hardware_accelerated() {
                    Ok(backend)
                } else {
                    Err(LuminaError::Codec(
                        "requested GPU encoder is unavailable".into(),
                    ))
                }
            });
        }
        match result {
            Ok(backend) => Ok(backend),
            Err(error) => {
                tracing::warn!(
                    "preferred encoder unavailable ({error}); trying CPU for {:?}",
                    config.codec
                );
                Self::open_software(config).map_err(|fallback| {
                    LuminaError::Codec(format!(
                        "preferred encoder: {error}; CPU fallback: {fallback}"
                    ))
                })
            }
        }
    }

    fn open_software(config: VideoEncoderConfig) -> Result<Self> {
        match config.codec {
            #[cfg(feature = "software-h264")]
            VideoCodec::H264 => Ok(Self::SoftwareH264(Box::new(
                crate::software_h264::SoftwareH264Encoder::new(config)?,
            ))),
            VideoCodec::Av1 => {
                #[cfg(feature = "svt-av1-encode")]
                return Ok(Self::Av1Svt(Box::new(crate::svt_av1::SvtAv1Encoder::new(
                    config.encode_width,
                    config.encode_height,
                    config.target_bitrate_kbps,
                    config.max_fps,
                )?)));
                #[cfg(not(feature = "svt-av1-encode"))]
                Ok(Self::Av1Rav1e(Box::new(VideoEncoder::new(config))))
            }
            #[cfg(feature = "vpx")]
            VideoCodec::Vp8 | VideoCodec::Vp9 => {
                Ok(Self::Vpx(crate::vpx::VpxEncoder::new(config)?))
            }
            codec => Err(LuminaError::Codec(format!(
                "CPU {codec:?} encoder is unavailable in this build"
            ))),
        }
    }

    pub fn open(config: VideoEncoderConfig) -> Result<Self> {
        Self::open_with_preference(config, EncoderPreference::Auto)
    }

    fn open_preferred(config: VideoEncoderConfig) -> Result<Self> {
        config.color_matrix.require_supported()?;
        // Single source of truth for the preference: `select_backend`. Each arm
        // instantiates its choice. H.264/HEVC fail with an encoder error if
        // no encoder opens; emitting AV1 under their negotiated labels would
        // corrupt the stream.
        match select_backend(config.codec) {
            BackendChoice::H264Software => {
                #[cfg(feature = "software-h264")]
                {
                    Ok(Self::SoftwareH264(Box::new(
                        crate::software_h264::SoftwareH264Encoder::new(config)?,
                    )))
                }
                #[cfg(not(feature = "software-h264"))]
                {
                    Err(LuminaError::Codec(
                        "CPU H264 requires software-h264 feature".into(),
                    ))
                }
            }
            BackendChoice::Vpx => {
                #[cfg(feature = "vpx")]
                {
                    tracing::info!("host encoder: libvpx {:?}", config.codec);
                    Ok(Self::Vpx(crate::vpx::VpxEncoder::new(config)?))
                }
                #[cfg(not(feature = "vpx"))]
                {
                    Err(LuminaError::Codec(format!(
                        "{:?} encoding requires the vpx feature",
                        config.codec
                    )))
                }
            }
            BackendChoice::MediaFoundationH264 => {
                #[cfg(all(feature = "windows-mf", target_os = "windows"))]
                {
                    tracing::info!("host encoder: Media Foundation H264 hardware");
                    Ok(Self::MfH264(crate::mf_h264::MfH264Encoder::new(config)?))
                }
                #[cfg(not(all(feature = "windows-mf", target_os = "windows")))]
                {
                    Err(LuminaError::Codec(
                        "H264 encoding requires the windows-mf feature on Windows".into(),
                    ))
                }
            }
            BackendChoice::H264Vaapi | BackendChoice::H265Vaapi => {
                #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
                {
                    match crate::vaapi::VaapiEncoder::new(
                        config.encode_width,
                        config.encode_height,
                        config.codec,
                        config.target_bitrate_kbps,
                        config.max_fps,
                        config.color_matrix,
                    ) {
                        Ok(encoder) => {
                            tracing::info!("host encoder: VA-API {:?} hardware", config.codec);
                            Ok(Self::Vaapi(Box::new(encoder)))
                        }
                        Err(error) => {
                            tracing::warn!("VA-API {:?} unavailable: {error}", config.codec);
                            Err(error)
                        }
                    }
                }
                #[cfg(not(all(feature = "vaapi-encode", target_os = "linux")))]
                {
                    Err(LuminaError::Codec(
                        "VA-API encode requires Linux with the vaapi-encode feature".into(),
                    ))
                }
            }
            BackendChoice::VideoToolbox => {
                // VideoToolbox handles AV1/H264/H265 from `config.codec`.
                // For AV1, `VideoToolboxEncoder::new` always succeeds (it keeps
                // a rav1e fallback when the HW session cannot be created); for
                // H264/H265 it returns Err with no software fallback.
                #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
                {
                    match crate::videotoolbox::VideoToolboxEncoder::new(config.clone()) {
                        Ok(hw) => {
                            if hw.hardware_active() {
                                tracing::info!(
                                    "host encoder: VideoToolbox {:?} hardware",
                                    config.codec
                                );
                            } else {
                                tracing::warn!(
                                    "host encoder: {:?} is using the rav1e software fallback",
                                    config.codec
                                );
                            }
                            Ok(Self::VideoToolbox(Box::new(hw)))
                        }
                        Err(error) => {
                            tracing::warn!("VideoToolbox {:?} unavailable: {error}", config.codec);
                            Err(error)
                        }
                    }
                }
                #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
                {
                    Err(LuminaError::Codec(format!(
                        "{:?} VideoToolbox encoder is only available on macOS",
                        config.codec
                    )))
                }
            }
            #[cfg(feature = "svt-av1-encode")]
            BackendChoice::Av1Svt => {
                tracing::info!("host encoder: SVT-AV1 (screen-content coding)");
                let encoder = crate::svt_av1::SvtAv1Encoder::new(
                    config.encode_width,
                    config.encode_height,
                    config.target_bitrate_kbps,
                    config.max_fps,
                )?;
                Ok(Self::Av1Svt(Box::new(encoder)))
            }
            #[cfg(not(feature = "svt-av1-encode"))]
            BackendChoice::Av1Svt => Err(LuminaError::Codec("SVT-AV1 feature not enabled".into())),
            BackendChoice::Av1Rav1e => {
                if config.codec != VideoCodec::Av1 {
                    return Err(LuminaError::Codec(format!(
                        "{:?} host encoding has no software fallback",
                        config.codec
                    )));
                }
                tracing::info!("host encoder: rav1e AV1 (motion-adaptive)");
                Ok(Self::Av1Rav1e(Box::new(VideoEncoder::new(config))))
            }
        }
    }

    /// Concrete backend that is active after runtime initialization.
    ///
    /// This deliberately differs from [`select_backend`], which reports only
    /// the compile-time preference. In particular, VideoToolbox AV1 may
    /// transparently retain a rav1e fallback when the OS cannot create a
    /// hardware session.
    pub fn runtime_name(&self) -> &'static str {
        match self {
            Self::Av1Rav1e(_) => "rav1e",
            #[cfg(feature = "software-h264")]
            Self::SoftwareH264(_) => "openh264",
            #[cfg(feature = "svt-av1-encode")]
            Self::Av1Svt(_) => "svt-av1",
            #[cfg(feature = "vpx")]
            Self::Vpx(_) => "libvpx",
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(encoder) => {
                if encoder.hardware_active() {
                    "videotoolbox"
                } else {
                    "rav1e"
                }
            }
            #[cfg(all(feature = "windows-mf", target_os = "windows"))]
            Self::MfH264(_) => "media-foundation",
            #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
            Self::Vaapi(_) => "va-api",
        }
    }

    /// Whether the active encoder consumes per-pixel motion estimates.
    /// Exact dirty detection remains independent of this quality-tuning hint.
    pub fn uses_motion_tuning(&self) -> bool {
        match self {
            Self::Av1Rav1e(_) => true,
            #[cfg(feature = "vpx")]
            Self::Vpx(_) => true,
            // VT AV1 can enter its software fallback on an individual frame.
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(_) => true,
            #[allow(unreachable_patterns)]
            _ => false,
        }
    }

    /// Only CPU H264 uses the copy-free full-frame static detector. It ignores
    /// dirty rectangles and motion metrics; other backends retain tile analysis.
    pub fn uses_full_frame_change_detection(&self) -> bool {
        match self {
            #[cfg(feature = "software-h264")]
            Self::SoftwareH264(_) => true,
            #[allow(unreachable_patterns)]
            _ => false,
        }
    }

    /// Whether frames will be encoded by a platform hardware session.
    pub fn hardware_accelerated(&self) -> bool {
        match self {
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(encoder) => encoder.hardware_active(),
            #[cfg(all(feature = "windows-mf", target_os = "windows"))]
            Self::MfH264(_) => true,
            #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
            Self::Vaapi(_) => true,
            _ => false,
        }
    }

    /// Hot-path encode: appends the resulting packets to `out` (cleared first)
    /// so the caller can reuse the buffer across frames. `dirty` carries the
    /// tile-diff regions from the capture loop; only the rav1e path threads them
    /// through (for future tile-level work) — the hardware/SVT backends ignore
    /// it and encode the full frame.
    pub fn encode_into(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
        dirty: &[DirtyRect],
        out: &mut Vec<EncodedVideoFrame>,
    ) -> Result<PendingOutput> {
        out.clear();
        match self {
            Self::Av1Rav1e(encoder) => {
                encoder.encode_into(frame, force_keyframe, motion, dirty, out)
            }
            #[cfg(feature = "software-h264")]
            Self::SoftwareH264(encoder) => {
                encoder.encode_into(frame, force_keyframe, out)?;
                Ok(PendingOutput::None)
            }
            #[cfg(feature = "svt-av1-encode")]
            Self::Av1Svt(encoder) => {
                // SVT-AV1 encode path: convert RGBA→YUV420, feed to encoder.
                // The full integration (motion-adaptive tuning) is a follow-up;
                // for now this uses the SCC-enabled SVT-AV1 directly.
                let yuv =
                    crate::yuv::rgba_to_yuv420_with_matrix(frame, crate::yuv::ColorMatrix::Bt709)?;
                let packets = encoder.encode(&yuv)?;
                out.extend(packets.into_iter().map(|data| EncodedVideoFrame {
                    data,
                    is_keyframe: false,
                    timestamp_us: 0,
                    width: frame.width,
                    height: frame.height,
                    codec: VideoCodec::Av1,
                }));
                Ok(PendingOutput::None)
            }
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(encoder) => {
                out.extend(encoder.encode(frame, force_keyframe, motion)?);
                Ok(PendingOutput::None)
            }
            #[cfg(feature = "vpx")]
            Self::Vpx(encoder) => {
                out.extend(encoder.encode(frame, force_keyframe, motion)?);
                Ok(PendingOutput::None)
            }
            #[cfg(all(feature = "windows-mf", target_os = "windows"))]
            Self::MfH264(encoder) => {
                out.extend(encoder.encode(frame, force_keyframe, motion)?);
                Ok(PendingOutput::None)
            }
            #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
            Self::Vaapi(encoder) => {
                let codec = encoder.codec();
                for packet in encoder.encode_frame(frame, force_keyframe)? {
                    out.push(EncodedVideoFrame {
                        data: packet.data,
                        is_keyframe: packet.is_keyframe,
                        timestamp_us: packet.timestamp_us,
                        width: frame.width,
                        height: frame.height,
                        codec,
                    });
                }
                Ok(PendingOutput::None)
            }
        }
    }

    #[allow(unreachable_patterns)]
    pub fn pending_output(&self) -> PendingOutput {
        match self {
            Self::Av1Rav1e(encoder) => encoder.pending_output(),
            _ => PendingOutput::None,
        }
    }

    #[allow(unreachable_patterns)]
    pub fn flush_pending_into(
        &mut self,
        frame: &CapturedFrame,
        out: &mut Vec<EncodedVideoFrame>,
    ) -> Result<PendingOutput> {
        out.clear();
        match self {
            Self::Av1Rav1e(encoder) => encoder.flush_pending_into(frame, out),
            _ => Ok(PendingOutput::None),
        }
    }

    /// Convenience wrapper around [`encode_into`](Self::encode_into) that returns
    /// a fresh `Vec` and supplies no dirty-region hints. The capture loop's hot
    /// path calls `encode_into` directly to pool its output buffer.
    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
        motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        let mut out = Vec::new();
        self.encode_into(frame, force_keyframe, motion, &[], &mut out)?;
        Ok(out)
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        match self {
            Self::Av1Rav1e(encoder) => encoder.drain_packets(),
            #[cfg(feature = "software-h264")]
            Self::SoftwareH264(_) => Ok(Vec::new()),
            #[cfg(feature = "svt-av1-encode")]
            Self::Av1Svt(_encoder) => {
                // drain_packets is invoked between frames, not at end of
                // stream. SVT-AV1's `encode()` already drains every available
                // packet in the same call (via its next_frame loop), so there
                // is nothing left to pull here. Calling `flush()` mid-stream
                // would emit an EOS marker and corrupt the bitstream.
                Ok(Vec::new())
            }
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(encoder) => encoder.drain_packets(),
            #[cfg(feature = "vpx")]
            Self::Vpx(encoder) => encoder.drain_packets(),
            #[cfg(all(feature = "windows-mf", target_os = "windows"))]
            Self::MfH264(encoder) => encoder.drain_packets(),
            #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
            Self::Vaapi(encoder) => {
                let codec = encoder.codec();
                let (width, height) = encoder.dimensions();
                let mut frames = Vec::new();
                for packet in encoder.drain()? {
                    frames.push(EncodedVideoFrame {
                        data: packet.data,
                        is_keyframe: packet.is_keyframe,
                        timestamp_us: packet.timestamp_us,
                        width,
                        height,
                        codec,
                    });
                }
                Ok(frames)
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use lumina_capture::PixelFormat;

    #[cfg(feature = "software-h264")]
    #[test]
    fn explicit_cpu_h264_emits_keyframe_even_in_a_hardware_build() {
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
        assert_eq!(encoder.runtime_name(), "openh264");
        assert!(!encoder.hardware_accelerated());
        let mut packets = Vec::new();
        encoder
            .encode_into(
                &solid_rgba(64, 64, 100, 150, 200),
                true,
                &MotionMetrics::default(),
                &[],
                &mut packets,
            )
            .unwrap();
        assert_eq!(packets.len(), 1);
        assert_eq!(packets[0].codec, VideoCodec::H264);
        assert!(packets[0].is_keyframe);
    }

    #[test]
    fn cpu_hevc_does_not_substitute_another_codec() {
        assert!(VideoEncoderBackend::open_with_preference(
            VideoEncoderConfig {
                codec: VideoCodec::H265,
                ..Default::default()
            },
            EncoderPreference::Cpu,
        )
        .is_err());
    }

    #[cfg(feature = "vpx")]
    #[test]
    fn explicit_gpu_rejects_software_vp9() {
        assert!(VideoEncoderBackend::open_with_preference(
            VideoEncoderConfig {
                codec: VideoCodec::Vp9,
                ..Default::default()
            },
            EncoderPreference::Gpu,
        )
        .is_err());
    }

    // --- Backend selection (Issue 1: hardware preferred by default) ---------

    #[test]
    fn select_backend_returns_a_choice_for_every_codec() {
        // No panic across the full codec space on any feature combination.
        for codec in [
            VideoCodec::Av1,
            VideoCodec::Vp8,
            VideoCodec::Vp9,
            VideoCodec::H264,
            VideoCodec::H265,
        ] {
            let _ = select_backend(codec);
        }
    }

    /// Without the `videotoolbox` feature, AV1 must resolve to a *software*
    /// encoder: SVT-AV1 when its feature is enabled (preferred — 3-5× faster
    /// with native screen-content coding), otherwise rav1e.
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    #[test]
    fn av1_falls_back_to_software_without_videotoolbox() {
        #[cfg(feature = "svt-av1-encode")]
        {
            assert_eq!(select_backend(VideoCodec::Av1), BackendChoice::Av1Svt);
        }
        #[cfg(not(feature = "svt-av1-encode"))]
        {
            assert_eq!(select_backend(VideoCodec::Av1), BackendChoice::Av1Rav1e);
        }
    }

    /// With `videotoolbox` on macOS, AV1 must PREFER the hardware path.
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    #[test]
    fn av1_prefers_videotoolbox_hardware() {
        assert_eq!(select_backend(VideoCodec::Av1), BackendChoice::VideoToolbox);
    }

    /// With `videotoolbox` on macOS, H.264 must PREFER the VideoToolbox HW path
    /// (kCMVideoCodecType_H264), not the rav1e sentinel.
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    #[test]
    fn h264_prefers_videotoolbox_hardware() {
        assert_eq!(
            select_backend(VideoCodec::H264),
            BackendChoice::VideoToolbox
        );
    }

    /// With `videotoolbox` on macOS, H.265 must PREFER the VideoToolbox HEVC
    /// path (kCMVideoCodecType_HEVC), not the rav1e sentinel.
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    #[test]
    fn h265_prefers_videotoolbox_hardware() {
        assert_eq!(
            select_backend(VideoCodec::H265),
            BackendChoice::VideoToolbox
        );
    }

    /// On Linux with `vaapi-encode`, H.264 must PREFER the VA-API hardware path
    /// (Intel/AMD GPU encode) over the rav1e sentinel.
    #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
    #[test]
    fn h264_prefers_vaapi_hardware() {
        assert_eq!(select_backend(VideoCodec::H264), BackendChoice::H264Vaapi);
    }

    /// On Linux with `vaapi-encode`, H.265 must PREFER the VA-API HEVC hardware
    /// path over the rav1e sentinel.
    #[cfg(all(feature = "vaapi-encode", target_os = "linux"))]
    #[test]
    fn h265_prefers_vaapi_hardware() {
        assert_eq!(select_backend(VideoCodec::H265), BackendChoice::H265Vaapi);
    }

    #[cfg(feature = "software-h264")]
    #[cfg(not(any(
        all(feature = "videotoolbox", target_os = "macos"),
        all(feature = "windows-mf", target_os = "windows"),
        all(feature = "vaapi-encode", target_os = "linux")
    )))]
    #[test]
    fn cpu_h264_selection_emits_h264_without_hardware_or_pending_frames() {
        assert_eq!(
            select_backend(VideoCodec::H264),
            BackendChoice::H264Software
        );
        let mut encoder = VideoEncoderBackend::open(VideoEncoderConfig {
            codec: VideoCodec::H264,
            encode_width: 64,
            encode_height: 64,
            ..Default::default()
        })
        .unwrap();
        assert_eq!(encoder.runtime_name(), "openh264");
        assert!(!encoder.hardware_accelerated());
        assert!(!encoder.uses_motion_tuning());
        let mut packets = Vec::new();
        let source = solid_rgba(64, 64, 100, 150, 200);
        assert_eq!(
            encoder
                .encode_into(&source, true, &MotionMetrics::default(), &[], &mut packets)
                .unwrap(),
            PendingOutput::None
        );
        assert_eq!(packets.len(), 1);
        assert_eq!(packets[0].codec, VideoCodec::H264);
        assert!(packets[0].is_keyframe);
        assert!(encoder.drain_packets().unwrap().is_empty());
    }

    /// Without any H.264 HW backend, select_backend must return the rav1e
    /// sentinel; `VideoEncoderBackend::open` then turns that into a hard error
    /// for H.264 (no software fallback) rather than emitting AV1.
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    #[cfg(not(all(feature = "windows-mf", target_os = "windows")))]
    #[cfg(not(all(feature = "vaapi-encode", target_os = "linux")))]
    #[test]
    #[cfg(not(feature = "software-h264"))]
    fn h264_without_hardware_selects_sentinel_and_open_errors() {
        assert_eq!(select_backend(VideoCodec::H264), BackendChoice::Av1Rav1e);
        assert!(VideoEncoderBackend::open(VideoEncoderConfig {
            codec: VideoCodec::H264,
            ..Default::default()
        })
        .is_err());
    }

    /// H.265 off-macOS has no HW backend: select returns the sentinel and open
    /// errors (HEVC software encode is far too slow for interactive use).
    #[cfg(not(all(feature = "videotoolbox", target_os = "macos")))]
    #[cfg(not(all(feature = "vaapi-encode", target_os = "linux")))]
    #[test]
    fn h265_without_hardware_selects_sentinel_and_open_errors() {
        assert_eq!(select_backend(VideoCodec::H265), BackendChoice::Av1Rav1e);
        assert!(VideoEncoderBackend::open(VideoEncoderConfig {
            codec: VideoCodec::H265,
            ..Default::default()
        })
        .is_err());
    }

    /// With `windows-mf` on Windows, H.264 must PREFER the hardware path.
    #[cfg(all(feature = "windows-mf", target_os = "windows"))]
    #[test]
    fn h264_prefers_media_foundation_hardware() {
        assert_eq!(
            select_backend(VideoCodec::H264),
            BackendChoice::MediaFoundationH264
        );
    }

    #[cfg(feature = "vpx")]
    #[test]
    fn vp8_vp9_select_vpx() {
        assert_eq!(select_backend(VideoCodec::Vp8), BackendChoice::Vpx);
        assert_eq!(select_backend(VideoCodec::Vp9), BackendChoice::Vpx);
    }

    // --- Hysteresis (Issue 3: no context thrash on transient motion) ---------

    #[test]
    fn first_frame_commits_immediately() {
        let (pending, streak, commit) = evaluate_bucket_hysteresis(None, 2, 0, 0);
        assert!(commit);
        assert_eq!((pending, streak), (2, 0));
    }

    #[test]
    fn transient_bucket_change_does_not_commit() {
        // Live context is bucket 0; a single high-motion frame (bucket 2) must
        // not rebuild the encoder.
        let (pending, streak, commit) = evaluate_bucket_hysteresis(Some(0), 2, 0, 0);
        assert!(!commit);
        assert_eq!((pending, streak), (2, 1));

        // Motion returns to the live bucket on the very next frame → reset.
        let (pending, streak, commit) = evaluate_bucket_hysteresis(Some(0), 0, 2, 1);
        assert!(!commit);
        assert_eq!((pending, streak), (0, 0));
    }

    #[test]
    fn sustained_bucket_change_eventually_commits() {
        let active = 0u8;
        let observed = 1u8;
        let mut pending = active;
        let mut streak = 0u32;
        let mut committed = false;
        for _ in 0..BUCKET_HYSTERESIS_FRAMES {
            let (p, s, c) = evaluate_bucket_hysteresis(Some(active), observed, pending, streak);
            pending = p;
            streak = s;
            committed = c;
        }
        assert!(
            committed,
            "sustained change should commit after hysteresis window"
        );
        assert!(streak >= BUCKET_HYSTERESIS_FRAMES);
    }

    #[test]
    fn bucket_change_just_under_hysteresis_does_not_commit() {
        // One frame short of the window must NOT commit yet.
        let active = 0u8;
        let observed = 1u8;
        let mut pending = observed;
        let mut streak = 0u32;
        let mut committed = false;
        for _ in 0..(BUCKET_HYSTERESIS_FRAMES - 1) {
            let (p, s, c) = evaluate_bucket_hysteresis(Some(active), observed, pending, streak);
            pending = p;
            streak = s;
            committed = c;
        }
        assert!(!committed);
    }

    // --- End-to-end rav1e path (Issues 2 & 3 at runtime) --------------------

    /// Encode several frames across a static→motion→static transition. This
    /// exercises the real rav1e Context and the hysteresis reinit logic —
    /// none of which the pure unit tests above touch.
    #[test]
    fn encode_roundtrip_across_motion_transitions() {
        let mut encoder = VideoEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            speed_preset: 10,
            target_bitrate_kbps: 1_000,
            max_fps: 30,
            color_matrix: ColorMatrix::Bt709,
        });
        let frame = CapturedFrame {
            width: 64,
            height: 64,
            stride: 256,
            timestamp_us: 0,
            data: vec![128u8; 256 * 64],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };

        // static → high motion → static again drives the tuning and bucket
        // transitions at both extremes.
        for &score in &[0.02_f64, 0.02, 0.8, 0.8, 0.02, 0.02] {
            let motion = MotionMetrics {
                change_percentage: score,
                luma_change_percentage: score,
                motion_score: score,
            };
            encoder
                .encode(&frame, false, &motion)
                .expect("encode must succeed across motion transitions");
        }
        encoder.drain_packets().expect("drain must succeed");
    }

    fn solid_rgba(width: u32, height: u32, r: u8, g: u8, b: u8) -> CapturedFrame {
        let stride = width * 4;
        let mut data = vec![0u8; (stride * height) as usize];
        for px in data.as_chunks_mut::<4>().0 {
            px[0] = r;
            px[1] = g;
            px[2] = b;
            px[3] = 255;
        }
        CapturedFrame {
            width,
            height,
            stride,
            timestamp_us: 0,
            data,
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        }
    }

    /// Encoded output of a two-frame sequence (`green` keyframe, then
    /// `second`), draining the bounded lookahead until output appears.
    fn encoded_bytes_after_second_frame(second: &CapturedFrame) -> Vec<u8> {
        let mut encoder = VideoEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            speed_preset: 10,
            target_bitrate_kbps: 1_000,
            max_fps: 30,
            color_matrix: ColorMatrix::Bt709,
        });
        let low_motion = MotionMetrics {
            change_percentage: 0.0,
            luma_change_percentage: 0.0,
            motion_score: 0.02,
        };
        let green = solid_rgba(64, 64, 0, 76, 0);
        let mut bytes = Vec::new();
        let mut out = Vec::new();
        encoder
            .encode_into(&green, true, &low_motion, &[], &mut out)
            .expect("first encode");
        // Discard the first frame's lookahead drain: it is byte-identical in
        // both runs by construction. What must be compared is the SECOND
        // frame's own packet, which the one-frame lookahead releases only
        // after a further input — so always flush at least once.
        out.clear();
        encoder
            .encode_into(second, false, &low_motion, &[], &mut out)
            .expect("second encode");
        for packet in &out {
            bytes.extend_from_slice(&packet.data);
        }
        for _ in 0..MAX_PENDING_DUPLICATE_FRAMES {
            let state = encoder
                .flush_pending_into(second, &mut out)
                .expect("bounded flush");
            for packet in &out {
                bytes.extend_from_slice(&packet.data);
            }
            if !state.can_flush() {
                break;
            }
        }
        assert!(!bytes.is_empty(), "second-frame output must drain");
        bytes
    }

    /// A color-only change (byte-identical BT.709 luma, different chroma)
    /// must alter the encoded output even while the tuning treats the scene
    /// as static. Regression test for the removed chroma-reuse cheat: with
    /// U/V frozen at the first frame's baseline, the recolored second frame
    /// encoded bit-identically to an unchanged one and the viewer never saw
    /// the new color. (If rav1e ever lost run-to-run determinism this test
    /// could false-pass, but never flake: identical inputs yielding
    /// different bytes is the only failure mode that hides.)
    #[test]
    fn color_only_change_reaches_the_bitstream_at_low_motion() {
        // BT.709 fixed-point luma of (0,76,0) and (255,0,0) is byte-equal
        // while their chroma differs strongly; verify the precondition with
        // the crate's own conversion so the colors cannot silently drift.
        let green = solid_rgba(64, 64, 0, 76, 0);
        let red = solid_rgba(64, 64, 255, 0, 0);
        let green_yuv = crate::yuv::rgba_to_yuv420_with_matrix(&green, ColorMatrix::Bt709).unwrap();
        let red_yuv = crate::yuv::rgba_to_yuv420_with_matrix(&red, ColorMatrix::Bt709).unwrap();
        assert_eq!(
            green_yuv.y_plane, red_yuv.y_plane,
            "test colors must share luma"
        );
        assert_eq!(
            green_yuv.u_plane, red_yuv.u_plane,
            "equal luma and blue must share Cb"
        );
        assert_ne!(
            green_yuv.v_plane, red_yuv.v_plane,
            "test colors must differ in chroma"
        );

        let unchanged = encoded_bytes_after_second_frame(&green);
        let recolored = encoded_bytes_after_second_frame(&red);
        assert!(!unchanged.is_empty(), "second-frame output must drain");
        assert_ne!(
            unchanged, recolored,
            "a chroma-only change must alter the encoded output at static-scene motion"
        );
    }
    #[test]
    fn forced_keyframes_emit_without_resetting_the_stream() {
        let mut encoder = VideoEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            speed_preset: 10,
            target_bitrate_kbps: 1_000,
            max_fps: 30,
            color_matrix: ColorMatrix::Bt709,
        });
        let frame = CapturedFrame {
            width: 64,
            height: 64,
            stride: 256,
            timestamp_us: 0,
            data: vec![128u8; 256 * 64],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        let mut first_keyframe = None;
        for index in 0..8 {
            let packets = encoder
                .encode(&frame, index == 0, &MotionMetrics::default())
                .expect("keyframe encode must succeed");
            if first_keyframe.is_none() {
                first_keyframe = packets
                    .iter()
                    .find(|packet| packet.is_keyframe && !packet.data.is_empty())
                    .map(|packet| packet.data.len());
            }
        }
        assert!(
            first_keyframe.is_some(),
            "first keyframe should drain from the bounded lookahead pipeline"
        );

        let mut later_keyframe = false;
        for index in 0..8 {
            let packets = encoder
                .encode(&frame, index == 0, &MotionMetrics::default())
                .expect("later forced keyframe encode must succeed");
            later_keyframe |= packets
                .iter()
                .any(|packet| packet.is_keyframe && !packet.data.is_empty());
        }
        assert!(
            later_keyframe,
            "forcing a later keyframe must not require resetting the context"
        );
    }

    #[test]
    fn pending_output_flush_is_bounded_and_preserves_updates() {
        let mut encoder = VideoEncoder::new(VideoEncoderConfig {
            codec: VideoCodec::Av1,
            encode_width: 64,
            encode_height: 64,
            speed_preset: 10,
            target_bitrate_kbps: 1_000,
            max_fps: 30,
            color_matrix: ColorMatrix::Bt709,
        });
        let frame = |value: u8, timestamp_us: u64| CapturedFrame {
            width: 64,
            height: 64,
            stride: 256,
            timestamp_us,
            data: vec![value; 256 * 64],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        let initial = frame(128, 1);
        let changed = frame(220, 2);
        let mut out = Vec::new();

        let state = encoder
            .encode_into(&initial, true, &MotionMetrics::default(), &[], &mut out)
            .expect("initial keyframe encode must succeed");
        assert!(state.can_flush());
        let mut saw_keyframe = out.iter().any(|packet| packet.is_keyframe);
        for _ in 0..MAX_PENDING_DUPLICATE_FRAMES {
            let state = encoder
                .flush_pending_into(&initial, &mut out)
                .expect("initial keyframe flush must succeed");
            saw_keyframe |= out.iter().any(|packet| packet.is_keyframe);
            if !state.can_flush() {
                break;
            }
        }
        assert!(saw_keyframe, "first keyframe must survive bounded flushing");
        assert_eq!(encoder.pending_output(), PendingOutput::Held);

        encoder
            .flush_pending_into(&initial, &mut out)
            .expect("held output query must succeed");
        assert!(
            out.is_empty(),
            "held output must not pump another duplicate"
        );

        let state = encoder
            .encode_into(&changed, false, &MotionMetrics::default(), &[], &mut out)
            .expect("changed frame encode must succeed");
        assert!(state.can_flush());
        let mut saw_final_update = !out.is_empty();
        for _ in 0..MAX_PENDING_DUPLICATE_FRAMES {
            let state = encoder
                .flush_pending_into(&changed, &mut out)
                .expect("final update flush must succeed");
            saw_final_update |= !out.is_empty();
            if !state.can_flush() {
                break;
            }
        }
        assert!(saw_final_update, "final update must be emitted");
        assert_eq!(encoder.pending_output(), PendingOutput::Held);

        encoder
            .flush_pending_into(&changed, &mut out)
            .expect("final held output query must succeed");
        assert!(out.is_empty(), "final update must not pump forever");
    }
}
