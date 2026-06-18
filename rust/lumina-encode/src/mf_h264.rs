//! Windows Media Foundation H.264 MFT encoder (feature `windows-mf`).

use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Once;

use lumina_capture::CapturedFrame;
use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

use crate::motion::MotionMetrics;
use crate::video::{EncodedVideoFrame, VideoEncoderConfig};
use crate::yuv::{pack_nv12, rgba_to_nv12_with_matrix};

#[cfg(all(feature = "windows-mf", target_os = "windows"))]
mod imp {
    use windows::core::{Interface, GUID};
    use windows::Win32::Foundation::{E_UNEXPECTED, RPC_E_CHANGED_MODE};
    use windows::Win32::Media::MediaFoundation::*;
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_INPROC_SERVER,
        COINIT_MULTITHREADED,
    };
    use windows::Win32::System::Variant::InitVariantFromInt32Array;

    use super::*;

    static MF_INIT: Once = Once::new();
    static MF_REFS: AtomicUsize = AtomicUsize::new(0);

    struct MfRuntime;

    impl MfRuntime {
        fn acquire() -> Result<Self> {
            MF_INIT.call_once(|| {
                let hr = unsafe { MFStartup(MF_VERSION, MFSTARTUP_LITE) };
                if hr.is_err() {
                    tracing::error!("MFStartup failed: {hr:?}");
                }
            });
            if MF_REFS.fetch_add(1, Ordering::SeqCst) == 0 && MF_INIT.is_completed() {
                // First ref after startup; startup errors surface on transform creation.
            }
            Ok(Self)
        }
    }

    impl Drop for MfRuntime {
        fn drop(&mut self) {
            if MF_REFS.fetch_sub(1, Ordering::SeqCst) == 1 {
                unsafe {
                    let _ = MFShutdown();
                }
            }
        }
    }

    struct ComApartment;

    impl ComApartment {
        fn new() -> Result<Self> {
            let hr = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
            if hr.is_err() && hr != RPC_E_CHANGED_MODE {
                return Err(LuminaError::Codec(format!(
                    "CoInitializeEx failed ({hr:?})"
                )));
            }
            Ok(Self)
        }
    }

    impl Drop for ComApartment {
        fn drop(&mut self) {
            unsafe {
                CoUninitialize();
            }
        }
    }

    pub struct MfH264Encoder {
        config: VideoEncoderConfig,
        transform: IMFTransform,
        _runtime: MfRuntime,
        _com: ComApartment,
        width: u32,
        height: u32,
        frame_count: u64,
        needs_input: bool,
    }

    impl MfH264Encoder {
        pub fn new(config: VideoEncoderConfig) -> Result<Self> {
            if config.codec != VideoCodec::H264 {
                return Err(LuminaError::Codec(format!(
                    "MF H264 encoder does not support {:?}",
                    config.codec
                )));
            }

            let runtime = MfRuntime::acquire()?;
            let com = ComApartment::new()?;
            let width = even_dimension(config.encode_width.max(2));
            let height = even_dimension(config.encode_height.max(2));
            let transform = open_h264_transform(width, height, &config)?;
            tracing::info!("Media Foundation H264 encoder active ({width}x{height})");

            Ok(Self {
                config,
                transform,
                _runtime: runtime,
                _com: com,
                width,
                height,
                frame_count: 0,
                needs_input: true,
            })
        }

        pub fn encode(
            &mut self,
            frame: &CapturedFrame,
            force_keyframe: bool,
            _motion: &MotionMetrics,
        ) -> Result<Vec<EncodedVideoFrame>> {
            let encode_width = even_dimension(frame.width);
            let encode_height = even_dimension(frame.height);
            if self.width != encode_width || self.height != encode_height {
                self.reconfigure(encode_width, encode_height)?;
            }

            let nv12 = rgba_to_nv12_with_matrix(frame, self.config.color_matrix)?;
            let nv12_bytes = pack_nv12(&nv12);
            let pts = i64::try_from(self.frame_count).unwrap_or(i64::MAX);
            self.frame_count = self.frame_count.saturating_add(1);

            if force_keyframe {
                request_keyframe(&self.transform)?;
            }

            submit_nv12_sample(
                &self.transform,
                &nv12_bytes,
                pts,
                self.config.max_fps,
            )?;
            self.needs_input = false;
            collect_output(
                &self.transform,
                self.width,
                self.height,
                false,
            )
        }

        pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
            if self.needs_input {
                return Ok(Vec::new());
            }
            unsafe {
                let _ = self
                    .transform
                    .ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0);
            }
            let packets = collect_output(&self.transform, self.width, self.height, true)?;
            self.needs_input = true;
            Ok(packets)
        }

        fn reconfigure(&mut self, width: u32, height: u32) -> Result<()> {
            unsafe {
                let _ = self
                    .transform
                    .ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
            }
            configure_transform(&self.transform, width, height, &self.config)?;
            self.width = width;
            self.height = height;
            self.needs_input = true;
            Ok(())
        }
    }

    fn open_h264_transform(
        width: u32,
        height: u32,
        config: &VideoEncoderConfig,
    ) -> Result<IMFTransform> {
        if let Ok(transform) = create_hardware_transform(width, height, config) {
            return Ok(transform);
        }
        tracing::warn!("MF hardware H264 encoder unavailable; using CMSH264EncoderMFT");
        create_software_transform(width, height, config)
    }

    fn create_hardware_transform(
        width: u32,
        height: u32,
        config: &VideoEncoderConfig,
    ) -> Result<IMFTransform> {
        let input = register_type_info(MFMediaType_Video, MFVideoFormat_NV12);
        let output = register_type_info(MFMediaType_Video, MFVideoFormat_H264);
        let mut activates: *mut Option<IMFActivate> = std::ptr::null_mut();
        let mut count = 0u32;

        unsafe {
            MFTEnumEx(
                MFT_CATEGORY_VIDEO_ENCODER,
                MFT_ENUM_FLAG_HARDWARE | MFT_ENUM_FLAG_SORTANDFILTER,
                Some(&input),
                Some(&output),
                &mut activates,
                &mut count,
            )
            .map_err(|error| LuminaError::Codec(format!("MFTEnumEx failed: {error}")))?;
        }

        if count == 0 || activates.is_null() {
            return Err(LuminaError::Codec("no hardware H264 MFT found".into()));
        }

        let result = (|| {
            let activate = unsafe { (*activates).clone() }
                .ok_or_else(|| LuminaError::Codec("null hardware MFT activate".into()))?;
            let transform: IMFTransform = unsafe { activate.ActivateObject() }
                .map_err(|error| LuminaError::Codec(format!("ActivateObject failed: {error}")))?;
            configure_transform(&transform, width, height, config)?;
            Ok(transform)
        })();

        unsafe {
            for index in 0..count as usize {
                if let Some(activate) = (*activates.add(index)).as_ref() {
                    let _ = activate.ShutdownObject();
                }
            }
            CoTaskMemFree(Some(activates.cast_const()));
        }

        result
    }

    fn create_software_transform(
        width: u32,
        height: u32,
        config: &VideoEncoderConfig,
    ) -> Result<IMFTransform> {
        let transform: IMFTransform = unsafe {
            CoCreateInstance(&CLSID_MSH264EncoderMFT, None, CLSCTX_INPROC_SERVER)
                .map_err(|error| LuminaError::Codec(format!("CoCreateInstance failed: {error}")))?
        };
        configure_transform(&transform, width, height, config)?;
        Ok(transform)
    }

    fn configure_transform(
        transform: &IMFTransform,
        width: u32,
        height: u32,
        config: &VideoEncoderConfig,
    ) -> Result<()> {
        let fps = u32::try_from(config.max_fps.max(1)).unwrap_or(60);
        let bitrate = u32::try_from(config.target_bitrate_kbps.saturating_mul(1000))
            .unwrap_or(12_000_000);

        let input_type = build_video_type(
            &MFMediaType_Video,
            &MFVideoFormat_NV12,
            width,
            height,
            fps,
            None,
        )?;
        unsafe {
            transform
                .SetInputType(0, &input_type, 0)
                .map_err(|error| LuminaError::Codec(format!("SetInputType failed: {error}")))?;
        }

        let output_type = build_video_type(
            &MFMediaType_Video,
            &MFVideoFormat_H264,
            width,
            height,
            fps,
            Some(bitrate),
        )?;
        unsafe {
            transform
                .SetOutputType(0, &output_type, 0)
                .map_err(|error| LuminaError::Codec(format!("SetOutputType failed: {error}")))?;
        }

        unsafe {
            transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0)
                .map_err(|error| {
                    LuminaError::Codec(format!("BEGIN_STREAMING failed: {error}"))
                })?;
            transform
                .ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0)
                .map_err(|error| {
                    LuminaError::Codec(format!("START_OF_STREAM failed: {error}"))
                })?;
        }
        Ok(())
    }

    fn build_video_type(
        major: &GUID,
        subtype: &GUID,
        width: u32,
        height: u32,
        fps: u32,
        bitrate: Option<u32>,
    ) -> Result<IMFMediaType> {
        let media_type: IMFMediaType = unsafe {
            MFCreateMediaType()
                .map_err(|error| LuminaError::Codec(format!("MFCreateMediaType failed: {error}")))?
        };
        unsafe {
            media_type
                .SetGUID(&MF_MT_MAJOR_TYPE, major)
                .map_err(|error| LuminaError::Codec(format!("SetGUID major failed: {error}")))?;
            media_type
                .SetGUID(&MF_MT_SUBTYPE, subtype)
                .map_err(|error| LuminaError::Codec(format!("SetGUID subtype failed: {error}")))?;
            MFSetAttributeSize(&media_type, &MF_MT_FRAME_SIZE, width, height)
                .map_err(|error| LuminaError::Codec(format!("MF_MT_FRAME_SIZE failed: {error}")))?;
            MFSetAttributeRatio(&media_type, &MF_MT_FRAME_RATE, fps, 1)
                .map_err(|error| LuminaError::Codec(format!("MF_MT_FRAME_RATE failed: {error}")))?;
            MFSetAttributeRatio(&media_type, &MF_MT_PIXEL_ASPECT_RATIO, 1, 1).map_err(
                |error| LuminaError::Codec(format!("MF_MT_PIXEL_ASPECT_RATIO failed: {error}")),
            )?;
            media_type
                .SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)
                .map_err(|error| {
                    LuminaError::Codec(format!("MF_MT_INTERLACE_MODE failed: {error}"))
                })?;
            if let Some(bitrate) = bitrate {
                media_type
                    .SetUINT32(&MF_MT_AVG_BITRATE, bitrate)
                    .map_err(|error| {
                        LuminaError::Codec(format!("MF_MT_AVG_BITRATE failed: {error}"))
                    })?;
                let spacing = fps.saturating_mul(2).max(1);
                media_type
                    .SetUINT32(&MF_MT_MAX_KEYFRAME_SPACING, spacing)
                    .map_err(|error| {
                        LuminaError::Codec(format!(
                            "MF_MT_MAX_KEYFRAME_SPACING failed: {error}"
                        ))
                    })?;
            }
        }
        Ok(media_type)
    }

    fn request_keyframe(transform: &IMFTransform) -> Result<()> {
        if let Ok(codec_api) = transform.cast::<ICodecAPI>() {
            let value = unsafe {
                InitVariantFromInt32Array(&[1]).map_err(|error| {
                    LuminaError::Codec(format!("InitVariantFromInt32Array failed: {error}"))
                })?
            };
            unsafe {
                let _ = codec_api.SetValue(&CODECAPI_AVEncVideoForceKeyFrame, &value);
            }
        }
        Ok(())
    }

    fn submit_nv12_sample(
        transform: &IMFTransform,
        nv12: &[u8],
        pts: i64,
        fps: u32,
    ) -> Result<()> {
        let sample: IMFSample = unsafe {
            MFCreateSample()
                .map_err(|error| LuminaError::Codec(format!("MFCreateSample failed: {error}")))?
        };
        let buffer: IMFMediaBuffer = unsafe {
            MFCreateMemoryBuffer(u32::try_from(nv12.len()).unwrap_or(u32::MAX))
                .map_err(|error| LuminaError::Codec(format!("MFCreateMemoryBuffer failed: {error}")))?
        };
        let mut lock = std::ptr::null_mut();
        let mut max_len = 0u32;
        let mut current_len = 0u32;
        unsafe {
            buffer
                .Lock(&mut lock, Some(&mut max_len), Some(&mut current_len))
                .map_err(|error| LuminaError::Codec(format!("IMFMediaBuffer::Lock failed: {error}")))?;
            if max_len < nv12.len() as u32 {
                buffer.Unlock().ok();
                return Err(LuminaError::Codec("NV12 buffer too small for MF sample".into()));
            }
            std::ptr::copy_nonoverlapping(nv12.as_ptr(), lock, nv12.len());
            buffer.Unlock().map_err(|error| {
                LuminaError::Codec(format!("IMFMediaBuffer::Unlock failed: {error}"))
            })?;
            buffer
                .SetCurrentLength(u32::try_from(nv12.len()).unwrap_or(u32::MAX))
                .map_err(|error| {
                    LuminaError::Codec(format!("SetCurrentLength failed: {error}"))
                })?;
            sample
                .AddBuffer(&buffer)
                .map_err(|error| LuminaError::Codec(format!("AddBuffer failed: {error}")))?;
            let duration = 10_000_000i64 / i64::from(fps.max(1));
            let _ = sample.SetSampleTime(pts * duration);
            let _ = sample.SetSampleDuration(duration);
            transform
                .ProcessInput(0, &sample, 0)
                .map_err(|error| LuminaError::Codec(format!("ProcessInput failed: {error}")))?;
        }
        Ok(())
    }

    fn collect_output(
        transform: &IMFTransform,
        width: u32,
        height: u32,
        draining: bool,
    ) -> Result<Vec<EncodedVideoFrame>> {
        let mut packets = Vec::new();
        loop {
            let mut status = 0u32;
            let mut output_buffer = MFT_OUTPUT_DATA_BUFFER {
                dwStreamID: 0,
                pSample: None,
                dwStatus: 0,
                pEvents: None,
            };

            let result = unsafe {
                transform.ProcessOutput(0, std::slice::from_mut(&mut output_buffer), &mut status)
            };

            match result {
                Ok(()) => {
                    if let Some(sample) = output_buffer.pSample {
                        if let Ok(packet) = sample_to_frame(&sample, width, height) {
                            packets.push(packet);
                        }
                    }
                }
                Err(error) => {
                    let code = error.code();
                    if code == MF_E_TRANSFORM_NEED_MORE_INPUT {
                        break;
                    }
                    if draining && code == E_UNEXPECTED {
                        break;
                    }
                    return Err(LuminaError::Codec(format!(
                        "ProcessOutput failed: {error}"
                    )));
                }
            }
        }
        Ok(packets)
    }

    fn sample_to_frame(sample: &IMFSample, width: u32, height: u32) -> Result<EncodedVideoFrame> {
        let mut buffer: Option<IMFMediaBuffer> = None;
        unsafe {
            sample
                .ConvertToContiguousBuffer(&mut buffer)
                .map_err(|error| {
                    LuminaError::Codec(format!("ConvertToContiguousBuffer failed: {error}"))
                })?;
        }
        let buffer = buffer.ok_or_else(|| LuminaError::Codec("MF sample missing buffer".into()))?;
        let mut lock = std::ptr::null_mut();
        let mut max_len = 0u32;
        let mut current_len = 0u32;
        unsafe {
            buffer
                .Lock(&mut lock, Some(&mut max_len), Some(&mut current_len))
                .map_err(|error| LuminaError::Codec(format!("output Lock failed: {error}")))?;
            let data = std::slice::from_raw_parts(lock, current_len as usize).to_vec();
            buffer
                .Unlock()
                .map_err(|error| LuminaError::Codec(format!("output Unlock failed: {error}")))?;
            let is_keyframe = sample
                .GetUINT32(&MFSampleExtension_CleanPoint)
                .ok()
                .map(|value| value != 0)
                .unwrap_or_else(|| is_h264_keyframe(&data));
            Ok(EncodedVideoFrame {
                data,
                is_keyframe,
                timestamp_us: 0,
                width,
                height,
                codec: VideoCodec::H264,
            })
        }
    }

    fn is_h264_keyframe(data: &[u8]) -> bool {
        let mut index = 0usize;
        while index + 4 < data.len() {
            if data[index] == 0 && data[index + 1] == 0 {
                let start = if data[index + 2] == 1 {
                    index + 3
                } else if data[index + 2] == 0 && data[index + 3] == 1 {
                    index + 4
                } else {
                    index += 1;
                    continue;
                };
                if start < data.len() {
                    let nal_type = data[start] & 0x1F;
                    if matches!(nal_type, 5 | 7 | 8) {
                        return true;
                    }
                }
            }
            index += 1;
        }
        false
    }

    fn register_type_info(major: GUID, subtype: GUID) -> MFT_REGISTER_TYPE_INFO {
        MFT_REGISTER_TYPE_INFO {
            guidMajorType: major,
            guidSubtype: subtype,
        }
    }

    fn even_dimension(value: u32) -> u32 {
        if value.is_multiple_of(2) {
            value
        } else {
            value.saturating_sub(1).max(2)
        }
    }
}

#[cfg(all(feature = "windows-mf", target_os = "windows"))]
pub use imp::MfH264Encoder;

#[cfg(not(all(feature = "windows-mf", target_os = "windows")))]
pub struct MfH264Encoder;

#[cfg(not(all(feature = "windows-mf", target_os = "windows")))]
impl MfH264Encoder {
    pub fn new(_config: VideoEncoderConfig) -> Result<Self> {
        Err(LuminaError::Codec(
            "Media Foundation H264 encoder is only available on Windows with windows-mf"
                .into(),
        ))
    }

    pub fn encode(
        &mut self,
        _frame: &CapturedFrame,
        _force_keyframe: bool,
        _motion: &MotionMetrics,
    ) -> Result<Vec<EncodedVideoFrame>> {
        Err(LuminaError::Codec(
            "Media Foundation H264 encoder is only available on Windows with windows-mf"
                .into(),
        ))
    }

    pub fn drain_packets(&mut self) -> Result<Vec<EncodedVideoFrame>> {
        Err(LuminaError::Codec(
            "Media Foundation H264 encoder is only available on Windows with windows-mf"
                .into(),
        ))
    }
}