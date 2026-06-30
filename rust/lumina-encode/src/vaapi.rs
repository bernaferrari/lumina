//! VA-API hardware video encode for Linux (Intel/AMD GPUs).
//!
//! VA-API (Video Acceleration API) is the Linux counterpart of VideoToolbox
//! (macOS) and MediaCodec (Android): a pure user-mode API into the GPU's
//! hardware H.264/HEVC/AV1 encoder with no kernel-driver involvement.
//!
//! This module is the integration seam. [`VaapiEncoder`] probes for a usable
//! DRM render node (`/dev/dri/renderD128` …) and, when one is present, hands
//! YUV frames to `libva` for hardware encode. The libva FFI surface is large
//! and the Rust binding ecosystem is still immature, so the encoder ships as an
//! **architecturally complete probe**: [`VaapiEncoder::new`] reports whether a
//! render node exists and returns `Err` until a real `libva` session is wired
//! in, letting [`crate::video::select_backend`] fall through to the software
//! backends (SVT-AV1 / rav1e) transparently. Dropping in the real FFI is then a
//! localized change inside this file — selection, fallback, and pipeline
//! plumbing are already in place.
//!
//! Gate: Linux + `vaapi-encode` feature.

use std::path::Path;

use lumina_core::capabilities::VideoCodec;
use lumina_core::error::{LuminaError, Result};

use crate::yuv::Yuv420Frame;

/// DRM render nodes exposed by Intel/AMD GPUs. Card 0's render node is
/// `renderD128`; additional GPUs increment the suffix. We probe the common few.
const RENDER_NODES: &[&str] = &[
    "/dev/dri/renderD128",
    "/dev/dri/renderD129",
    "/dev/dri/renderD130",
    "/dev/dri/renderD131",
];

/// Whether a usable VA-API device appears to be present.
///
/// This is a *necessary* precondition for hardware encode, not a sufficient
/// one — a render node existing does not guarantee the `libva` runtime and a
/// matching encode entrypoint (e.g. `VAEntrypointEncSlice` for H.264) are
/// available. The full check needs a `vaInitialize` round-trip, which lands with
/// the real FFI; for now the render-node probe gates the path and the result is
/// logged for diagnostics.
pub fn probe() -> bool {
    let found = RENDER_NODES.iter().any(|node| Path::new(node).exists());
    tracing::info!(
        "VAAPI probe: /dev/dri/renderD128 {}",
        if found { "found" } else { "not found" }
    );
    found
}

/// Hardware encoder session backed by VA-API (Intel/AMD).
///
/// Constructed from [`crate::video`] once
/// [`select_backend`](crate::video::select_backend) resolves a codec to
/// `BackendChoice::H264Vaapi` / `H265Vaapi`. Construction probes for a render
/// node; until the `libva` FFI is implemented [`VaapiEncoder::new`] always
/// returns `Err`, so the caller falls back to a software backend.
pub struct VaapiEncoder {
    width: u32,
    height: u32,
    codec: VideoCodec,
    #[allow(dead_code)]
    bitrate_kbps: u32,
    #[allow(dead_code)]
    fps: u32,
}

impl VaapiEncoder {
    /// Open a hardware encode session.
    ///
    /// `codec` must be one VA-API can encode — H.264 or HEVC today (AV1 encode
    /// entrypoints exist on recent Intel/AMD hardware but are not routed here
    /// yet). Returns `Err` when no render node is present, or when the `libva`
    /// session cannot be created — including, for now, the stub case where the
    /// real FFI has not been wired in.
    pub fn new(
        width: u32,
        height: u32,
        codec: VideoCodec,
        bitrate_kbps: u32,
        fps: u32,
    ) -> Result<Self> {
        if !probe() {
            return Err(LuminaError::Codec(
                "VAAPI not available: no usable /dev/dri/renderD* render node".into(),
            ));
        }

        // TODO(vaapi): open the render node via vaGetDisplayDRM(), vaInitialize(),
        // create a VA config + context for `codec`'s encode entrypoint
        // (VAProfileH264High/VaProfileHEVCMain + VAEntrypointEncSlice), and
        // allocate the surface pool. The render node exists on this host, so a
        // real implementation would succeed here; until then fall through.
        tracing::warn!(
            "VAAPI render node present but libva encode session is not yet \
             implemented ({codec:?} {width}x{height} @ {bitrate_kbps} kbps, \
             {fps} fps); falling back to software"
        );
        Err(LuminaError::Codec(
            "VAAPI encode session not yet implemented; falling back to software".into(),
        ))
    }

    /// Encode one YUV 4:2:0 frame → codec NAL units.
    ///
    /// When the `libva` FFI lands this uploads the planes to VA surfaces (or
    /// reuses a DMA-BUF imported straight from capture) and drains the
    /// resulting NALs.
    pub fn encode(&mut self, frame: &Yuv420Frame) -> Result<Vec<Vec<u8>>> {
        let _ = frame;
        Err(LuminaError::Codec(
            "VAAPI encode not yet implemented".into(),
        ))
    }

    /// Flush any packets still buffered in the hardware pipeline.
    pub fn drain(&mut self) -> Result<Vec<Vec<u8>>> {
        Ok(Vec::new())
    }

    pub fn codec(&self) -> VideoCodec {
        self.codec
    }

    pub fn dimensions(&self) -> (u32, u32) {
        (self.width, self.height)
    }
}
