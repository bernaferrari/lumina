use lumina_capture::CapturedFrame;
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};
use rav1e::config::EncoderConfig;
use rav1e::prelude::{
    ChromaSampling, Config, Context, EncoderStatus, Frame, FrameParameters, FrameType,
    FrameTypeOverride, Packet, SceneDetectionSpeed,
};

use crate::yuv::{rgba_to_yuv420_with_matrix, ColorMatrix, Yuv420Frame};

#[derive(Debug, Clone)]
pub struct VideoEncoderConfig {
    pub codec: VideoCodec,
    pub target_bitrate_kbps: u32,
    pub max_fps: u32,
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

pub struct VideoEncoder {
    config: VideoEncoderConfig,
    context: Option<Context<u8>>,
    width: u32,
    height: u32,
}

impl VideoEncoder {
    pub fn new(config: VideoEncoderConfig) -> Self {
        Self {
            config,
            context: None,
            width: 0,
            height: 0,
        }
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        let mut packets = Vec::new();
        while let Some(packet) = receive_packet(
            self
                .context
                .as_mut()
                .ok_or_else(|| LuminaError::Codec("encoder not initialized".into()))?,
        )? {
            packets.push(packet_to_frame(packet, self.width, self.height, self.config.codec));
        }
        Ok(packets)
    }

    pub fn encode(&mut self, frame: &CapturedFrame, force_keyframe: bool) -> Result<Vec<EncodedVideoFrame>> {
        if self.config.codec != VideoCodec::Av1 {
            return Err(LuminaError::Codec("only AV1 encoder is implemented".into()));
        }

        let encode_width = even_dimension(frame.width);
        let encode_height = even_dimension(frame.height);
        if self.context.is_none() || self.width != encode_width || self.height != encode_height {
            self.init_context(encode_width, encode_height)?;
        }

        let yuv = rgba_to_yuv420_with_matrix(frame, self.config.color_matrix)?;
        let context = self
            .context
            .as_ref()
            .ok_or_else(|| LuminaError::Codec("encoder not initialized".into()))?;
        let mut rav1e_frame = context.new_frame();
        copy_yuv_to_frame(&yuv, &mut rav1e_frame)?;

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

        let mut packets = Vec::new();
        while let Some(packet) = receive_packet(context)? {
            packets.push(packet_to_frame(
                packet,
                frame.width,
                frame.height,
                self.config.codec,
            ));
        }
        Ok(packets)
    }

    fn init_context(&mut self, width: u32, height: u32) -> Result<()> {
        let width_usize = usize::try_from(width).map_err(|_| LuminaError::Codec("width overflow".into()))?;
        let height_usize = usize::try_from(height).map_err(|_| LuminaError::Codec("height overflow".into()))?;
        let bitrate = i32::try_from(self.config.target_bitrate_kbps.saturating_mul(1000))
            .unwrap_or(i32::MAX);

        let preset = self.config.speed_preset.min(10);
        let mut encoder_config = EncoderConfig::with_speed_preset(preset);
        encoder_config.width = width_usize;
        encoder_config.height = height_usize;
        encoder_config.bitrate = bitrate;
        encoder_config.low_latency = true;
        encoder_config.min_key_frame_interval = u64::from(self.config.max_fps.max(1));
        encoder_config.max_key_frame_interval = u64::from(self.config.max_fps.saturating_mul(2).max(1));
        encoder_config.chroma_sampling = ChromaSampling::Cs420;

        // Preset 10 still leaves 10-frame RDO lookahead; minimum valid value is 1.
        encoder_config.speed_settings.rdo_lookahead_frames = 1;
        encoder_config.speed_settings.scene_detection_mode = SceneDetectionSpeed::None;

        let threads = std::thread::available_parallelism()
            .map(std::num::NonZeroUsize::get)
            .unwrap_or(4);
        encoder_config.tiles = threads.clamp(1, 16);

        let cfg = Config::new()
            .with_encoder_config(encoder_config)
            .with_threads(threads);
        let context = cfg
            .new_context()
            .map_err(|error| LuminaError::Codec(error.to_string()))?;
        self.context = Some(context);
        self.width = width;
        self.height = height;
        Ok(())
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
            Err(EncoderStatus::NeedMoreData) => return Ok(None),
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

/// Selects the best available encoder for the host platform.
pub enum VideoEncoderBackend {
    Software(VideoEncoder),
    #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
    VideoToolbox(crate::videotoolbox::VideoToolboxEncoder),
}

impl VideoEncoderBackend {
    pub fn open(config: VideoEncoderConfig) -> Result<Self> {
        #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
        {
            if let Ok(hw) = crate::videotoolbox::VideoToolboxEncoder::new(config.clone()) {
                tracing::info!("host encoder: VideoToolbox AV1 path (rav1e fallback until VT session wired)");
                return Ok(Self::VideoToolbox(hw));
            }
        }
        Ok(Self::Software(VideoEncoder::new(config)))
    }

    pub fn encode(
        &mut self,
        frame: &CapturedFrame,
        force_keyframe: bool,
    ) -> Result<Vec<EncodedVideoFrame>> {
        match self {
            Self::Software(encoder) => encoder.encode(frame, force_keyframe),
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(encoder) => encoder.encode(frame, force_keyframe),
        }
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        match self {
            Self::Software(encoder) => encoder.drain_packets(),
            #[cfg(all(feature = "videotoolbox", target_os = "macos"))]
            Self::VideoToolbox(encoder) => encoder.drain_packets(),
        }
    }
}