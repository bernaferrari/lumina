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
//! plane (motion is most visible there). Partial edge tiles are handled
//! correctly by clamping to the frame dimensions.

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
        if frame.data.len() < stride.saturating_mul(plane_height) {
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
                hashes.push(tile_checksum(
                    &frame.data,
                    stride,
                    tx,
                    ty,
                    bytes_per_pixel,
                    frame.width,
                    frame.height,
                ));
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

/// Bytes-per-pixel and the height of the plane worth hashing for a format.
fn frame_layout(frame: &CapturedFrame) -> (usize, usize) {
    match frame.format {
        PixelFormat::Rgba | PixelFormat::Bgra => (4, frame.height as usize),
        // NV12 is planar; the luma plane alone is a strong motion signal and
        // avoids touching the subsampled chroma layout.
        PixelFormat::Nv12 => (1, frame.height as usize),
    }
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
}
