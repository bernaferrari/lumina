//! Tile-based frame differencing for static-desktop skip optimization.
//!
//! The screen is partitioned into `TILE_SIZE`×`TILE_SIZE` cells. Tiles are
//! compared against the previous frame with **exact byte equality**
//! (memcmp-style row comparisons with early exit): any byte that changes — in
//! any channel, at any position — marks its tile dirty, and only dirty tiles
//! are reported back as [`DirtyRect`] regions.
//!
//! On a typical static desktop the vast majority of tiles are unchanged between
//! captures, so an encoder consuming the returned rects can skip re-encoding
//! the static regions. Exact comparison is deliberately used instead of a
//! cheap arithmetic checksum: a byte *sum* is invariant to a red↔green channel
//! swap and to same-tile pixel movement, both of which are real visible
//! changes the static-desktop skip would have frozen on the viewer. Slice
//! equality on `[u8]` lowers to `memcmp`, so the per-tile cost stays
//! SIMD-friendly and early-exits on the first differing row.
//!
//! Packed RGBA/BGRA frames compare every channel byte; NV12 frames compare the
//! luma rows plus the covering interleaved-chroma rows (a luma-only compare
//! would miss color-only changes). Partial edge tiles are handled correctly by
//! clamping to the frame dimensions. Stride padding between rows is never
//! compared.
//!
//! The comparison baseline is the previous frame's bytes (kept in [`TileGrid`]),
//! not a digest of them.

use crate::frame::{CapturedFrame, PixelFormat};
use lumina_core::error::{LuminaError, Result};

/// Edge length (in pixels) of each comparison tile.
pub const TILE_SIZE: u32 = 32;

/// A rectangular region of a frame that changed relative to the previous one.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DirtyRect {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
}

/// The exact-byte baseline of one captured frame, tiled. Holding the frame
/// bytes (not a digest) is what makes the comparison exact; the copy is taken
/// once per frame and its allocation is reused by [`FrameDiffer`] across
/// frames.
#[derive(Debug, Clone)]
pub struct TileGrid {
    width: u32,
    height: u32,
    cols: u32,
    rows: u32,
    stride: usize,
    bytes_per_pixel: usize,
    format: PixelFormat,
    /// Rows of interleaved chroma that follow the luma plane (NV12 only).
    chroma_rows: usize,
    /// Exact copy of the frame's comparable bytes.
    data: Vec<u8>,
}

impl TileGrid {
    /// Compute the tile grid for a captured frame.
    pub fn from_frame(frame: &CapturedFrame) -> Result<Self> {
        let layout = FrameLayout::of(frame)?;
        Ok(Self::new(frame, &layout))
    }

    fn new(frame: &CapturedFrame, layout: &FrameLayout) -> Self {
        Self {
            width: frame.width,
            height: frame.height,
            cols: layout.cols,
            rows: layout.rows,
            stride: layout.stride,
            bytes_per_pixel: layout.bytes_per_pixel,
            format: frame.format,
            chroma_rows: layout.chroma_rows,
            data: frame.data.clone(),
        }
    }

    /// Adopt `frame` as the new baseline, reusing this grid's byte
    /// allocation (`clone_from` keeps the capacity, so the steady-state
    /// refill performs no heap allocation).
    fn adopt(&mut self, frame: &CapturedFrame, layout: &FrameLayout) {
        self.width = frame.width;
        self.height = frame.height;
        self.cols = layout.cols;
        self.rows = layout.rows;
        self.stride = layout.stride;
        self.bytes_per_pixel = layout.bytes_per_pixel;
        self.format = frame.format;
        self.chroma_rows = layout.chroma_rows;
        self.data.clone_from(&frame.data);
    }

    /// Tiles of `other` that differ from `self`. Returns the minimal set of
    /// pixel-space [`DirtyRect`]s: horizontally-adjacent dirty tiles in the same
    /// tile row are coalesced into a single wider rect.
    pub fn dirty_regions(&self, other: &Self) -> Vec<DirtyRect> {
        // A resolution or layout change invalidates every tile — the whole
        // frame is dirty.
        if self.cols != other.cols
            || self.rows != other.rows
            || self.width != other.width
            || self.height != other.height
            || self.stride != other.stride
            || self.bytes_per_pixel != other.bytes_per_pixel
            || self.format != other.format
            || self.chroma_rows != other.chroma_rows
        {
            return vec![DirtyRect {
                x: 0,
                y: 0,
                width: other.width,
                height: other.height,
            }];
        }
        self.dirty_regions_vs_bytes(&other.data)
    }

    /// Exact byte comparison of this baseline against `frame`'s bytes. A
    /// stride or format change re-maps every tile offset, so it is reported
    /// as a full redraw rather than compared.
    fn dirty_regions_vs(&self, frame: &CapturedFrame) -> Result<Vec<DirtyRect>> {
        let layout = FrameLayout::of(frame)?;
        if self.stride != layout.stride
            || self.bytes_per_pixel != layout.bytes_per_pixel
            || self.format != frame.format
            || self.chroma_rows != layout.chroma_rows
            || self.cols != layout.cols
            || self.rows != layout.rows
            || self.width != frame.width
            || self.height != frame.height
        {
            return Ok(vec![DirtyRect {
                x: 0,
                y: 0,
                width: frame.width,
                height: frame.height,
            }]);
        }
        Ok(self.dirty_regions_vs_bytes(&frame.data))
    }

    /// Compare tile-by-tile against `data` assumed to share this grid's
    /// layout. Bounds were validated when each side was built.
    fn dirty_regions_vs_bytes(&self, data: &[u8]) -> Vec<DirtyRect> {
        let mut rects = Vec::new();
        for ty in 0..self.rows {
            let mut run_start: Option<u32> = None;
            for tx in 0..self.cols {
                let dirty = !self.tile_equal(data, tx, ty);
                if dirty {
                    if run_start.is_none() {
                        run_start = Some(tx);
                    }
                } else if let Some(start) = run_start.take() {
                    rects.push(tile_run_rect(start, tx, ty, self));
                }
            }
            if let Some(start) = run_start {
                rects.push(tile_run_rect(start, self.cols, ty, self));
            }
        }
        rects
    }

    /// Exact byte equality of one (possibly edge-clamped) tile between the
    /// baseline and `data`. Packed formats compare the tile's RGBA/BGRA byte
    /// window row by row; NV12 additionally compares the covering
    /// interleaved-chroma rows. Row slices compare via `memcmp`, early-exit
    /// on the first differing row.
    #[inline]
    fn tile_equal(&self, data: &[u8], tile_x: u32, tile_y: u32) -> bool {
        let luma_equal = tile_luma_bytes_equal(
            &self.data,
            data,
            self.stride,
            tile_x,
            tile_y,
            self.bytes_per_pixel,
            self.width,
            self.height,
        );
        if !luma_equal {
            return false;
        }
        if self.chroma_rows == 0 {
            return true;
        }
        nv12_tile_chroma_bytes_equal(
            &self.data,
            data,
            self.stride,
            tile_x,
            tile_y,
            self.width,
            self.height,
        )
    }
}

/// Compare two frames directly and return the changed regions.
pub fn dirty_regions(prev: &CapturedFrame, curr: &CapturedFrame) -> Result<Vec<DirtyRect>> {
    let prev_grid = TileGrid::from_frame(prev)?;
    let curr_grid = TileGrid::from_frame(curr)?;
    Ok(prev_grid.dirty_regions(&curr_grid))
}

/// Stateful wrapper an encoder can hold across frames. The first frame is
/// treated as fully dirty (a forced keyframe baseline).
#[derive(Debug, Default)]
pub struct FrameDiffer {
    prev: Option<TileGrid>,
}

impl FrameDiffer {
    pub fn new() -> Self {
        Self::default()
    }

    /// Diff `frame` against the previously-seen frame, then remember it. The
    /// stored baseline keeps its byte allocation across frames.
    pub fn diff(&mut self, frame: &CapturedFrame) -> Result<Vec<DirtyRect>> {
        let rects = match self.prev.as_ref() {
            Some(prev) => prev.dirty_regions_vs(frame)?,
            None => vec![DirtyRect {
                x: 0,
                y: 0,
                width: frame.width,
                height: frame.height,
            }],
        };
        match self.prev.as_mut() {
            // Reuse the previous baseline's allocation.
            Some(prev) => prev.adopt(frame, &FrameLayout::of(frame)?),
            None => self.prev = Some(TileGrid::from_frame(frame)?),
        }
        Ok(rects)
    }

    /// Drop the stored baseline so the next [`Self::diff`] forces a full redraw.
    pub fn reset(&mut self) {
        self.prev = None;
    }
}

/// Validated tiling layout shared by the baseline and the compared frame.
struct FrameLayout {
    cols: u32,
    rows: u32,
    stride: usize,
    bytes_per_pixel: usize,
    /// Rows of interleaved chroma that follow the luma plane (NV12 only).
    chroma_rows: usize,
}

impl FrameLayout {
    fn of(frame: &CapturedFrame) -> Result<Self> {
        if !frame.has_valid_dimensions() {
            return Err(LuminaError::Capture("invalid frame dimensions".into()));
        }
        let (bytes_per_pixel, plane_height) = frame_layout(frame);
        let stride = frame.stride as usize;
        let width_bytes = if frame.format == PixelFormat::Nv12 {
            2 * (frame.width as usize).div_ceil(2)
        } else {
            frame.width as usize * bytes_per_pixel
        };
        // NV12 packs the interleaved chroma plane after `plane_height` luma
        // rows (same stride, half the rows); it must be present too.
        let chroma_rows = chroma_plane_rows(frame);
        let required = stride
            .saturating_mul(plane_height)
            .saturating_add(stride.saturating_mul(chroma_rows));
        if frame.data.len() < required {
            return Err(LuminaError::Capture(
                "frame buffer shorter than stride × plane height".into(),
            ));
        }
        if stride < width_bytes {
            return Err(LuminaError::Capture(
                "frame stride smaller than width × bytes-per-pixel".into(),
            ));
        }
        Ok(Self {
            cols: frame.width.div_ceil(TILE_SIZE),
            rows: frame.height.div_ceil(TILE_SIZE),
            stride,
            bytes_per_pixel,
            chroma_rows,
        })
    }
}

/// Bytes-per-pixel and the height of the luma plane for a format.
fn frame_layout(frame: &CapturedFrame) -> (usize, usize) {
    match frame.format {
        PixelFormat::Rgba | PixelFormat::Bgra => (4, frame.height as usize),
        // NV12 is planar; luma is compared exactly and the interleaved
        // chroma plane separately (see [`nv12_tile_chroma_bytes_equal`]) so
        // color-only changes still register.
        PixelFormat::Nv12 => (1, frame.height as usize),
    }
}

/// Rows of interleaved chroma that follow the luma plane (NV12 only).
#[inline]
fn chroma_plane_rows(frame: &CapturedFrame) -> usize {
    match frame.format {
        PixelFormat::Nv12 => (frame.height as usize).div_ceil(2),
        PixelFormat::Rgba | PixelFormat::Bgra => 0,
    }
}

/// Exact equality of one tile's luma (or packed RGBA/BGRA) byte window. Only
/// the tile's byte range inside each row is compared — stride padding is
/// never inspected.
#[inline]
#[allow(clippy::too_many_arguments)]
fn tile_luma_bytes_equal(
    a: &[u8],
    b: &[u8],
    stride: usize,
    tile_x: u32,
    tile_y: u32,
    bytes_per_pixel: usize,
    width: u32,
    height: u32,
) -> bool {
    let start_x_px = tile_x * TILE_SIZE;
    let end_x_px = (start_x_px + TILE_SIZE).min(width);
    let start_y = tile_y * TILE_SIZE;
    let end_y = (start_y + TILE_SIZE).min(height);

    let start_x = start_x_px as usize * bytes_per_pixel;
    let end_x = end_x_px as usize * bytes_per_pixel;
    for y in start_y..end_y {
        let row = y as usize * stride;
        // Bounds validated against both buffers in `FrameLayout::of`.
        if a[row + start_x..row + end_x] != b[row + start_x..row + end_x] {
            // First differing row decides the tile (memcmp early exit).
            return false;
        }
    }
    true
}

/// Exact equality of the interleaved UV bytes covering one luma tile. The
/// chroma plane starts at `stride × height`, shares the luma stride, and
/// subsamples 2× in each axis, so a 32×32 luma tile maps to a 32-byte ×
/// 16-row UV block. Chroma columns subsample 2× (two interleaved bytes per
/// 2-px luma run); the byte range is clamped to whole UV sample pairs at the
/// right edge.
#[inline]
fn nv12_tile_chroma_bytes_equal(
    a: &[u8],
    b: &[u8],
    stride: usize,
    tile_x: u32,
    tile_y: u32,
    width: u32,
    height: u32,
) -> bool {
    let uv_offset = stride.saturating_mul(height as usize);
    let uv_rows = (height as usize).div_ceil(2);
    let start_x = (tile_x * TILE_SIZE) as usize;
    let end_x = ((tile_x + 1) * TILE_SIZE).min(width).div_ceil(2) as usize * 2;
    let start_y = (tile_y * TILE_SIZE / 2) as usize;
    let end_y = (((tile_y + 1) * TILE_SIZE / 2).min(uv_rows as u32)) as usize;

    for row in start_y..end_y {
        let offset = uv_offset + row * stride;
        if a[offset + start_x..offset + end_x] != b[offset + start_x..offset + end_x] {
            return false;
        }
    }
    true
}

/// Pixel rect for a horizontal run of dirty tiles `[start_tile_x, end_tile_x)`.
#[inline]
fn tile_run_rect(start_tile_x: u32, end_tile_x: u32, tile_y: u32, grid: &TileGrid) -> DirtyRect {
    let x = start_tile_x * TILE_SIZE;
    let width = (end_tile_x * TILE_SIZE).min(grid.width) - x;
    let y = tile_y * TILE_SIZE;
    let height = ((tile_y + 1) * TILE_SIZE).min(grid.height) - y;
    DirtyRect {
        x,
        y,
        width,
        height,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rgba_frame(width: u32, height: u32, fill: u8) -> CapturedFrame {
        let stride = width * 4;
        let data = vec![fill; (stride * height) as usize];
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

    /// A solid RGBA frame of one exact color.
    fn rgba_solid(width: u32, height: u32, r: u8, g: u8, b: u8) -> CapturedFrame {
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

    fn nv12_frame(width: u32, height: u32, y_fill: u8, uv_fill: u8) -> CapturedFrame {
        let stride = width;
        let y_size = (stride * height) as usize;
        let uv_rows = (height / 2) as usize;
        let mut data = vec![0u8; y_size + stride as usize * uv_rows];
        data[..y_size].fill(y_fill);
        data[y_size..].fill(uv_fill);
        CapturedFrame {
            width,
            height,
            stride,
            timestamp_us: 0,
            data,
            format: PixelFormat::Nv12,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        }
    }

    #[test]
    fn identical_frames_have_no_dirty_tiles() {
        let a = rgba_frame(64, 64, 0xAA);
        let b = rgba_frame(64, 64, 0xAA);
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert!(dirty.is_empty(), "expected zero dirty rects, got {dirty:?}");
    }

    #[test]
    fn channel_swap_is_detected() {
        // Solid red vs solid green: every channel byte differs positionally,
        // but the per-pixel byte SUM is identical (510 per pixel either way) —
        // the exact comparison must still mark every tile dirty.
        let red = rgba_solid(64, 64, 255, 0, 0);
        let green = rgba_solid(64, 64, 0, 255, 0);
        let dirty = dirty_regions(&red, &green).expect("grid build");
        // Two tile rows, each coalesced across the full width.
        assert_eq!(
            dirty,
            vec![
                DirtyRect {
                    x: 0,
                    y: 0,
                    width: 64,
                    height: 32
                },
                DirtyRect {
                    x: 0,
                    y: 32,
                    width: 64,
                    height: 32
                },
            ],
            "a red→green channel swap must dirty the whole frame: {dirty:?}"
        );
    }

    #[test]
    fn intra_tile_pixel_movement_is_detected() {
        // One white pixel moves from (1,0) to (2,0), both inside the
        // top-left tile on a black background: the byte multiset (and thus
        // any sum) is unchanged, but the exact comparison sees it.
        let mut a = rgba_frame(64, 64, 0x00);
        let mut b = rgba_frame(64, 64, 0x00);
        a.data[4..8].fill(0xFF);
        b.data[8..12].fill(0xFF);
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 32,
                height: 32
            }],
            "same-tile pixel movement must dirty its tile: {dirty:?}"
        );
    }

    #[test]
    fn small_change_touches_few_tiles() {
        let a = rgba_frame(64, 64, 0x00);
        let mut b = rgba_frame(64, 64, 0x00);
        // Flip a 4×4 pixel block that lives entirely inside the top-left tile.
        for y in 0..4u32 {
            for x in 0..4u32 {
                let off = (y * 64 * 4 + x * 4) as usize;
                b.data[off..off + 4].fill(0xFF);
            }
        }
        let dirty = dirty_regions(&a, &b).expect("grid build");
        // Exactly the single 32×32 tile covering the change.
        assert_eq!(dirty.len(), 1, "{dirty:?}");
        assert_eq!(
            dirty[0],
            DirtyRect {
                x: 0,
                y: 0,
                width: 32,
                height: 32
            }
        );
    }

    #[test]
    fn adjacent_dirty_tiles_coalesce_into_one_run() {
        let a = rgba_frame(96, 32, 0x00);
        let mut b = rgba_frame(96, 32, 0x00);
        // Dirty the whole top row of tiles (3 tiles × 32px wide).
        for byte in b.data.iter_mut() {
            *byte = 0x11;
        }
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(dirty.len(), 1, "three adjacent tiles must merge: {dirty:?}");
        assert_eq!(
            dirty[0],
            DirtyRect {
                x: 0,
                y: 0,
                width: 96,
                height: 32
            }
        );
    }

    #[test]
    fn partial_edge_tile_is_clamped() {
        // 40×40 → two tile columns (32 + 8) and two tile rows (32 + 8). A fully
        // changed frame coalesces each row into one rect; partial edge tiles are
        // clamped to the frame dimension rather than reporting a full 32×32.
        let a = rgba_frame(40, 40, 0x00);
        let mut b = rgba_frame(40, 40, 0x00);
        b.data.fill(0xFF);
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![
                DirtyRect {
                    x: 0,
                    y: 0,
                    width: 40,
                    height: 32
                },
                DirtyRect {
                    x: 0,
                    y: 32,
                    width: 40,
                    height: 8
                },
            ],
            "{dirty:?}"
        );
    }

    #[test]
    fn partial_edge_column_is_clamped() {
        // 48×32 → two tile columns (32 + 16) in a single row. The merged rect
        // width is clamped to 48, not 64.
        let a = rgba_frame(48, 32, 0x00);
        let mut b = rgba_frame(48, 32, 0x00);
        b.data.fill(0xFF);
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 48,
                height: 32
            }],
            "{dirty:?}"
        );
    }

    #[test]
    fn resolution_change_marks_everything_dirty() {
        let a = rgba_frame(64, 64, 0x00);
        let b = rgba_frame(128, 64, 0x00);
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 128,
                height: 64
            }]
        );
    }

    #[test]
    fn stride_change_marks_everything_dirty() {
        // Same pixels, larger stride (with the padding bytes present): tile
        // byte windows move, so the whole frame is reported dirty instead of
        // comparing shifted offsets.
        let a = rgba_frame(64, 64, 0x00);
        let stride = 64 * 4 + 16;
        let mut b = CapturedFrame {
            width: 64,
            height: 64,
            stride,
            timestamp_us: 0,
            data: vec![0x00; (stride * 64) as usize],
            format: PixelFormat::Rgba,
            #[cfg(all(feature = "sck", target_os = "macos"))]
            pixel_buffer: None,
        };
        for row in 0..64u32 {
            let start = row as usize * stride as usize;
            b.data[start..start + 64 * 4].fill(0x00);
        }
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(dirty.len(), 1);
        assert_eq!(dirty[0].width, 64);
        assert_eq!(dirty[0].height, 64);
    }

    #[test]
    fn frame_differ_forces_full_redraw_on_first_frame() {
        let mut differ = FrameDiffer::new();
        let first = rgba_frame(64, 64, 0x00);
        let dirty = differ.diff(&first).expect("grid build");
        assert_eq!(dirty.len(), 1);
        assert_eq!(dirty[0].width, 64);
    }

    #[test]
    fn frame_differ_tracks_baseline_across_frames() {
        let mut differ = FrameDiffer::new();
        let a = rgba_frame(64, 64, 0x00);
        differ.diff(&a).expect("grid build");
        // Identical second frame → no dirty tiles.
        let b = rgba_frame(64, 64, 0x00);
        let dirty = differ.diff(&b).expect("grid build");
        assert!(dirty.is_empty(), "{dirty:?}");
    }

    #[test]
    fn frame_differ_detects_channel_swap_across_frames() {
        let mut differ = FrameDiffer::new();
        differ
            .diff(&rgba_solid(64, 64, 255, 0, 0))
            .expect("grid build");
        let dirty = differ
            .diff(&rgba_solid(64, 64, 0, 255, 0))
            .expect("grid build");
        assert!(!dirty.is_empty(), "channel swap must not be skipped");
    }

    #[test]
    fn nv12_static_frame_still_skips() {
        let a = nv12_frame(64, 64, 0x40, 0x80);
        let b = nv12_frame(64, 64, 0x40, 0x80);
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert!(dirty.is_empty(), "expected zero dirty rects, got {dirty:?}");
    }

    #[test]
    fn nv12_color_only_change_is_detected() {
        let a = nv12_frame(64, 64, 0x40, 0x80);
        let mut b = nv12_frame(64, 64, 0x40, 0x80);
        // Identical luma bytes; shift chroma inside the top-left tile only
        // (UV rows 0..16, interleaved bytes 0..32 of each row).
        let uv_offset = (64 * 64) as usize;
        for row in 0..16 {
            let start = uv_offset + row * 64;
            b.data[start..start + 32].fill(0xC0);
        }
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 32,
                height: 32
            }],
            "{dirty:?}"
        );
    }

    #[test]
    fn nv12_chroma_swap_preserving_byte_sum_is_detected() {
        // Swapping two adjacent UV bytes inside one tile leaves the byte sum
        // (and any checksum built on it) unchanged while visibly changing the
        // color of the covered 2×1 luma block — exact comparison catches it.
        let a = nv12_frame(64, 64, 0x40, 0x80);
        let mut b = nv12_frame(64, 64, 0x40, 0x80);
        let uv_offset = (64 * 64) as usize;
        b.data[uv_offset] = 0x90;
        b.data[uv_offset + 1] = 0x80;
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 32,
                height: 32
            }],
            "{dirty:?}"
        );
    }

    #[test]
    fn nv12_small_colored_region_is_detected() {
        let a = nv12_frame(64, 64, 0x60, 0x80);
        let mut b = nv12_frame(64, 64, 0x60, 0x80);
        // A 4×4 luma block at the origin is a 2-byte × 2-row chroma patch.
        let uv_offset = (64 * 64) as usize;
        for row in 0..2 {
            let start = uv_offset + row * 64;
            b.data[start..start + 2].fill(0x10);
        }
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 32,
                height: 32
            }],
            "{dirty:?}"
        );
    }

    #[test]
    fn nv12_luma_only_change_is_still_detected() {
        let a = nv12_frame(64, 64, 0x40, 0x80);
        let mut b = nv12_frame(64, 64, 0x40, 0x80);
        // Luma change confined to the second tile column, chroma untouched.
        for row in 0..16 {
            let start = row * 64 + 32;
            b.data[start..start + 32].fill(0x70);
        }
        let dirty = dirty_regions(&a, &b).expect("grid build");
        assert_eq!(
            dirty,
            vec![DirtyRect {
                x: 32,
                y: 0,
                width: 32,
                height: 32
            }],
            "{dirty:?}"
        );
    }

    #[test]
    fn nv12_truncated_chroma_plane_is_rejected() {
        let mut frame = nv12_frame(64, 64, 0x40, 0x80);
        // Drop the chroma plane: from_frame must refuse instead of comparing
        // out-of-bounds bytes.
        frame.data.truncate((64 * 64) as usize + 64);
        let error = TileGrid::from_frame(&frame).unwrap_err();
        assert!(error.to_string().contains("plane height"));
    }
    #[test]
    fn nv12_odd_width_bottom_right_v_change_is_detected_with_padded_stride() {
        fn odd_nv12() -> CapturedFrame {
            let stride = 4u32;
            let y_len = stride as usize * 3;
            let mut data = vec![0u8; y_len + stride as usize * 2];
            data[..y_len].fill(0x40);
            data[y_len..].fill(0x80);
            CapturedFrame {
                width: 3,
                height: 3,
                stride,
                timestamp_us: 0,
                data,
                format: PixelFormat::Nv12,
                #[cfg(all(feature = "sck", target_os = "macos"))]
                pixel_buffer: None,
            }
        }
        let a = odd_nv12();
        let mut b = odd_nv12();
        // Final V sample of the bottom-right odd-width chroma pair.
        b.data[4 * 3 + 4 + 3] = 0x90;
        assert_eq!(
            dirty_regions(&a, &b).expect("grid build"),
            vec![DirtyRect {
                x: 0,
                y: 0,
                width: 3,
                height: 3
            }]
        );
    }
    #[test]
    fn format_only_change_on_same_bytes_is_full_redraw() {
        fn packed(format: PixelFormat) -> CapturedFrame {
            CapturedFrame {
                width: 2,
                height: 1,
                stride: 8,
                timestamp_us: 0,
                data: vec![255, 0, 0, 255, 0, 0, 255, 255],
                format,
                #[cfg(all(feature = "sck", target_os = "macos"))]
                pixel_buffer: None,
            }
        }
        let rgba = packed(PixelFormat::Rgba);
        let bgra = packed(PixelFormat::Bgra);
        let full = vec![DirtyRect {
            x: 0,
            y: 0,
            width: 2,
            height: 1,
        }];
        assert_eq!(dirty_regions(&rgba, &bgra).expect("grid build"), full);
        let mut differ = FrameDiffer::new();
        assert_eq!(differ.diff(&rgba).expect("baseline"), full);
        assert_eq!(differ.diff(&bgra).expect("format diff"), full);
    }
}
