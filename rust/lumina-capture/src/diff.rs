//! Tile-based frame differencing for static-desktop skip optimization.
//!
//! The screen is partitioned into `TILE_SIZE`×`TILE_SIZE` cells. For each tile a
//! cheap checksum (the wrapping sum of its raw pixel bytes) is computed. Two
//! frames are compared tile-by-tile; tiles whose checksum differs — and only
//! those — are reported back as [`DirtyRect`] regions.
//!
//! On a typical static desktop the vast majority of tiles are unchanged between
//! captures, so an encoder consuming the returned rects can skip re-encoding
//! the static regions. The checksum is intentionally non-cryptographic: it only
//! needs a negligible false-negative rate for visible change, which a byte-sum
//! over ~4 KiB of pixel data provides cheaply.
//!
//! Packed RGBA/BGRA frames hash every channel byte; NV12 frames hash the luma
//! plane plus a coarse interleaved-chroma term (a luma-only hash would miss
//! color-only changes). Partial edge tiles are handled correctly by clamping
//! to the frame dimensions.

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

/// A frame decomposed into per-tile checksums. Cheap to build and store, and
/// the natural comparison baseline for the next captured frame.
#[derive(Debug, Clone)]
pub struct TileGrid {
    width: u32,
    height: u32,
    cols: u32,
    rows: u32,
    hashes: Vec<u64>,
}

impl TileGrid {
    /// Compute the tile grid for a captured frame.
    pub fn from_frame(frame: &CapturedFrame) -> Result<Self> {
        let (bytes_per_pixel, plane_height) = frame_layout(frame);
        let stride = frame.stride as usize;
        let width_bytes = frame.width as usize * bytes_per_pixel;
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

        let cols = frame.width.div_ceil(TILE_SIZE);
        let rows = frame.height.div_ceil(TILE_SIZE);
        let mut hashes = Vec::with_capacity(usize::try_from(cols * rows).unwrap_or(0));
        for ty in 0..rows {
            for tx in 0..cols {
                let mut hash = tile_checksum(
                    &frame.data,
                    stride,
                    tx,
                    ty,
                    bytes_per_pixel,
                    frame.width,
                    frame.height,
                );
                if chroma_rows > 0 {
                    // Fold a coarse chroma term into the tile hash: without
                    // it, a color-only change (identical luma, different
                    // chroma) hashes to the same tile and the static-desktop
                    // skip would freeze the on-screen colors.
                    hash = mix_chroma_term(
                        hash,
                        nv12_tile_chroma_checksum(
                            &frame.data,
                            stride,
                            tx,
                            ty,
                            frame.width,
                            frame.height,
                        ),
                    );
                }
                hashes.push(hash);
            }
        }
        Ok(Self {
            width: frame.width,
            height: frame.height,
            cols,
            rows,
            hashes,
        })
    }

    /// Tiles of `other` that differ from `self`. Returns the minimal set of
    /// pixel-space [`DirtyRect`]s: horizontally-adjacent dirty tiles in the same
    /// tile row are coalesced into a single wider rect.
    pub fn dirty_regions(&self, other: &Self) -> Vec<DirtyRect> {
        // A resolution change invalidates every tile — the whole frame is dirty.
        if self.cols != other.cols
            || self.rows != other.rows
            || self.width != other.width
            || self.height != other.height
        {
            return vec![DirtyRect {
                x: 0,
                y: 0,
                width: other.width,
                height: other.height,
            }];
        }

        let mut rects = Vec::new();
        for ty in 0..other.rows {
            let mut run_start: Option<u32> = None;
            for tx in 0..other.cols {
                let idx = usize::try_from(ty * other.cols + tx).unwrap_or(usize::MAX);
                let dirty = self
                    .hashes
                    .get(idx)
                    .zip(other.hashes.get(idx))
                    .is_some_and(|(a, b)| a != b);
                if dirty {
                    if run_start.is_none() {
                        run_start = Some(tx);
                    }
                } else if let Some(start) = run_start.take() {
                    rects.push(tile_run_rect(start, tx, ty, other));
                }
            }
            if let Some(start) = run_start {
                rects.push(tile_run_rect(start, other.cols, ty, other));
            }
        }
        rects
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

    /// Diff `frame` against the previously-seen frame, then remember it.
    pub fn diff(&mut self, frame: &CapturedFrame) -> Result<Vec<DirtyRect>> {
        let grid = TileGrid::from_frame(frame)?;
        let rects = match &self.prev {
            Some(prev) => prev.dirty_regions(&grid),
            None => vec![DirtyRect {
                x: 0,
                y: 0,
                width: grid.width,
                height: grid.height,
            }],
        };
        self.prev = Some(grid);
        Ok(rects)
    }

    /// Drop the stored baseline so the next [`Self::diff`] forces a full redraw.
    pub fn reset(&mut self) {
        self.prev = None;
    }
}

/// Bytes-per-pixel and the height of the luma plane for a format.
fn frame_layout(frame: &CapturedFrame) -> (usize, usize) {
    match frame.format {
        PixelFormat::Rgba | PixelFormat::Bgra => (4, frame.height as usize),
        // NV12 is planar; the luma plane is the strongest motion signal, and
        // the interleaved chroma plane is folded in separately (see
        // [`nv12_tile_chroma_checksum`]) so color-only changes still register.
        PixelFormat::Nv12 => (1, frame.height as usize),
    }
}

/// Rows of interleaved chroma that follow the luma plane (NV12 only).
#[inline]
fn chroma_plane_rows(frame: &CapturedFrame) -> usize {
    match frame.format {
        PixelFormat::Nv12 => frame.height as usize / 2,
        PixelFormat::Rgba | PixelFormat::Bgra => 0,
    }
}

/// Fold a coarse chroma term into a tile's luma checksum. The odd multiplier
/// decorrelates the two sums so an equal-and-opposite luma delta cannot
/// silently cancel a chroma change.
#[inline]
fn mix_chroma_term(luma: u64, chroma: u64) -> u64 {
    luma.wrapping_add(chroma.wrapping_mul(0x9E37_79B9_7F4A_7C15))
}

/// Sum of the interleaved UV bytes covering one luma tile. The chroma plane
/// starts at `stride × height`, shares the luma stride, and subsamples 2× in
/// each axis, so a 32×32 luma tile maps to a 32-byte × 16-row UV block
/// (half the luma bytes — cheap enough for the hot capture path).
#[inline]
fn nv12_tile_chroma_checksum(
    data: &[u8],
    stride: usize,
    tile_x: u32,
    tile_y: u32,
    width: u32,
    height: u32,
) -> u64 {
    let uv_offset = stride.saturating_mul(height as usize);
    let uv_rows = height as usize / 2;
    // Chroma columns subsample 2× (two interleaved bytes per 2-px luma run);
    // clamp the byte range to whole UV sample pairs at the right edge.
    let start_x = (tile_x * TILE_SIZE) as usize;
    let end_x = (((tile_x + 1) * TILE_SIZE).min(width) & !1) as usize;
    let start_y = (tile_y * TILE_SIZE / 2) as usize;
    let end_y = (((tile_y + 1) * TILE_SIZE / 2).min(uv_rows as u32)) as usize;

    let mut sum: u64 = 0;
    for row in start_y..end_y {
        let row_start = uv_offset + row * stride + start_x;
        let row_end = uv_offset + row * stride + end_x;
        sum = sum.wrapping_add(
            data.get(row_start..row_end)
                .map(|slice| slice.iter().map(|&b| b as u64).sum::<u64>())
                .unwrap_or(0),
        );
    }
    sum
}

/// Sum of the raw bytes inside one (possibly edge-clamped) tile.
#[inline]
fn tile_checksum(
    data: &[u8],
    stride: usize,
    tile_x: u32,
    tile_y: u32,
    bytes_per_pixel: usize,
    width: u32,
    height: u32,
) -> u64 {
    let start_x_px = tile_x * TILE_SIZE;
    let end_x_px = (start_x_px + TILE_SIZE).min(width);
    let start_y = tile_y * TILE_SIZE;
    let end_y = (start_y + TILE_SIZE).min(height);

    let start_x = start_x_px as usize * bytes_per_pixel;
    let end_x = end_x_px as usize * bytes_per_pixel;
    let mut sum: u64 = 0;
    for y in start_y..end_y {
        let row_start = y as usize * stride + start_x;
        let row_end = y as usize * stride + end_x;
        // Safety bounds already validated against `data.len()` in `from_frame`.
        sum = sum.wrapping_add(
            data.get(row_start..row_end)
                .map(|slice| slice.iter().map(|&b| b as u64).sum::<u64>())
                .unwrap_or(0),
        );
    }
    sum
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
        // Drop the chroma plane: from_frame must refuse instead of hashing
        // out-of-bounds bytes.
        frame.data.truncate((64 * 64) as usize + 64);
        let error = TileGrid::from_frame(&frame).unwrap_err();
        assert!(error.to_string().contains("plane height"));
    }
}
