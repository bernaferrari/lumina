use lumina_core::error::{LuminaError, Result};

use crate::encodings::{
    ENCODING_COPY_RECT, ENCODING_HEXTILE, ENCODING_RAW, ENCODING_RRE, ENCODING_TIGHT,
    ENCODING_ZRLE, PSEUDO_CURSOR, PSEUDO_DESKTOP_SIZE, PSEUDO_EXTENDED_DESKTOP_SIZE,
    PSEUDO_LAST_RECT, decode_hextile, decode_rre, decode_tight, decode_zrle, read_pixel,
};
use crate::protocol::PixelFormat;
use crate::viewport::ViewportRefresh;

use super::io::VncMessageReader;
use super::{CursorState, VncClient};

/// Upper bound for a single ZRLE compressed payload.
const MAX_ZRLE_BYTES: usize = 512 * 1024 * 1024;
/// Upper bound for cursor pixel data (pixels plus bitmask).
const MAX_CURSOR_BYTES: usize = 64 * 1024 * 1024;
/// Upper bound for RRE subrectangles in one rectangle.
pub(super) const MAX_RRE_SUBRECTS: usize = 1 << 20;

impl VncClient {
    pub fn copy_framebuffer_rgba(&self) -> Vec<u8> {
        let width = self.viewport_w as usize;
        let height = self.viewport_h as usize;
        let mut rgba = vec![0u8; width * height * 4];
        let bpp = self.framebuffer.bpp();
        let stride = self.framebuffer.stride();
        let format = &self.framebuffer.pixel_format;
        let visible_width = width.min(usize::from(
            self.framebuffer.width.saturating_sub(self.viewport_x),
        ));
        let visible_height = height.min(usize::from(
            self.framebuffer.height.saturating_sub(self.viewport_y),
        ));
        if *format == PixelFormat::RGBA_32 && visible_width > 0 {
            for y in 0..visible_height {
                let src =
                    (usize::from(self.viewport_y) + y) * stride + usize::from(self.viewport_x) * 4;
                let dest = y * width * 4;
                let (source_pixels, _) =
                    self.framebuffer.data[src..src + visible_width * 4].as_chunks::<4>();
                let (destination_pixels, _) =
                    rgba[dest..dest + visible_width * 4].as_chunks_mut::<4>();
                for (src, dst) in source_pixels.iter().zip(destination_pixels) {
                    *dst = [src[2], src[1], src[0], 255];
                }
            }
            return rgba;
        }
        for y in 0..height {
            for x in 0..width {
                let src_y = self.viewport_y as usize + y;
                let src_x = self.viewport_x as usize + x;
                let out = (y * width + x) * 4;
                if src_x >= self.framebuffer.width as usize
                    || src_y >= self.framebuffer.height as usize
                {
                    // Viewport outside the framebuffer: leave the pixel black.
                    continue;
                }
                let offset = src_y * stride + src_x * bpp;
                let pixel = read_pixel(&self.framebuffer.data, offset, format);
                rgba[out] = pixel[0];
                rgba[out + 1] = pixel[1];
                rgba[out + 2] = pixel[2];
                rgba[out + 3] = 255;
            }
        }
        rgba
    }

    pub(super) fn handle_framebuffer_update(
        &mut self,
        on_frame: &mut dyn FnMut(&[u8], u16, u16),
    ) -> Result<()> {
        let mut header = [0u8; 3];
        self.read_fully(&mut header)?;
        let rect_count = crate::protocol::read_u16_be(&header, 1);
        let mut changed = false;
        for _ in 0..rect_count {
            let mut rect = [0u8; 12];
            self.read_fully(&mut rect)?;
            let x = crate::protocol::read_u16_be(&rect, 0);
            let y = crate::protocol::read_u16_be(&rect, 2);
            let w = crate::protocol::read_u16_be(&rect, 4);
            let h = crate::protocol::read_u16_be(&rect, 6);
            let encoding = crate::protocol::read_u32_be(&rect, 8) as i32;
            if encoding == PSEUDO_LAST_RECT {
                break;
            }
            if self.logged_rects < 40 {
                self.logged_rects += 1;
                tracing::debug!("VNC rect {x},{y} {w}x{h} encoding {encoding}");
            }
            if let Err(error) = self.decode_rectangle(x, y, w, h, encoding) {
                tracing::debug!("VNC rect {x},{y} {w}x{h} encoding {encoding} failed: {error}");
                return Err(error);
            }
            changed |= encoding >= 0;
            if encoding >= 0
                && encoding != ENCODING_COPY_RECT
                && let Some(refresh) = self.viewport_refresh.as_mut()
            {
                refresh.include(x, y, w, h);
            }
        }
        if changed
            && self
                .viewport_refresh
                .as_ref()
                .is_none_or(ViewportRefresh::complete)
        {
            self.viewport_refresh = None;
            on_frame(&self.framebuffer.data, self.viewport_w, self.viewport_h);
        }
        self.update_requested_at = None;
        Ok(())
    }

    pub(super) fn decode_rectangle(
        &mut self,
        x: u16,
        y: u16,
        w: u16,
        h: u16,
        encoding: i32,
    ) -> Result<()> {
        match encoding {
            ENCODING_RAW | ENCODING_COPY_RECT | ENCODING_RRE | ENCODING_HEXTILE | ENCODING_ZRLE
            | ENCODING_TIGHT => self.validate_rect(x, y, w, h)?,
            _ => {}
        }
        match encoding {
            ENCODING_RAW => {
                let bytes = w as usize * h as usize * self.framebuffer.bpp();
                let mut raw = vec![0u8; bytes];
                self.read_fully(&mut raw)?;
                self.framebuffer.blit_raw(x, y, w, h, &raw);
            }
            ENCODING_COPY_RECT => {
                let mut coords = [0u8; 4];
                self.read_fully(&mut coords)?;
                let src_x = crate::protocol::read_u16_be(&coords, 0);
                let src_y = crate::protocol::read_u16_be(&coords, 2);
                self.validate_rect(src_x, src_y, w, h)?;
                self.framebuffer.copy_rect(src_x, src_y, x, y, w, h);
            }
            ENCODING_RRE => {
                let bpp = self.framebuffer.bpp();
                let mut header = vec![0u8; 4 + bpp];
                self.read_fully(&mut header)?;
                let subrect_count = crate::protocol::read_u32_be(&header, 0) as usize;
                if subrect_count > MAX_RRE_SUBRECTS {
                    return Err(LuminaError::Other(format!(
                        "RRE subrect count {subrect_count} exceeds limit"
                    )));
                }
                let mut data = header;
                data.reserve(subrect_count * (bpp + 8));
                for _ in 0..subrect_count {
                    let mut chunk = vec![0u8; bpp + 8];
                    self.read_fully(&mut chunk)?;
                    data.extend_from_slice(&chunk);
                }
                decode_rre(&mut self.framebuffer, x, y, w, h, &data, 0)?;
            }
            ENCODING_HEXTILE => {
                let bpp = self.framebuffer.bpp();
                let mut data = Vec::new();
                self.read_hextile_data(x, y, w, h, bpp, &mut data)?;
                decode_hextile(&mut self.framebuffer, x, y, w, h, &data, 0)?;
            }
            ENCODING_ZRLE => {
                let mut len_buf = [0u8; 4];
                self.read_fully(&mut len_buf)?;
                let length = crate::protocol::read_u32_be(&len_buf, 0) as usize;
                if length > MAX_ZRLE_BYTES {
                    return Err(LuminaError::Other(format!(
                        "ZRLE payload length {length} exceeds limit"
                    )));
                }
                let mut data = vec![0u8; 4 + length];
                data[..4].copy_from_slice(&len_buf);
                self.read_fully(&mut data[4..])?;
                decode_zrle(&mut self.framebuffer, x, y, w, h, &data)?;
            }
            ENCODING_TIGHT => {
                let bounds = self.pointer_bounds();
                let mut reader = VncMessageReader {
                    stream: &mut self.stream,
                    input: self.input.as_deref(),
                    bounds,
                    deadline: self.input_read_deadline,
                };
                decode_tight(&mut self.framebuffer, x, y, w, h, &mut reader)?;
            }
            PSEUDO_DESKTOP_SIZE => {
                self.update_layout(w, h, vec![self.whole_desktop(w, h)])?;
            }
            PSEUDO_EXTENDED_DESKTOP_SIZE => {
                self.decode_extended_desktop_size(x, y, w, h)?;
            }
            PSEUDO_CURSOR => {
                self.decode_cursor(x, y, w, h)?;
            }
            other => {
                return Err(LuminaError::Other(format!(
                    "unsupported VNC encoding {other}"
                )));
            }
        }
        Ok(())
    }

    /// Rejects rectangles that do not fit inside the framebuffer before any
    /// payload is read, so allocation sizes stay bounded by the framebuffer.
    fn validate_rect(&self, x: u16, y: u16, w: u16, h: u16) -> Result<()> {
        if x as u32 + w as u32 > self.framebuffer.width as u32
            || y as u32 + h as u32 > self.framebuffer.height as u32
        {
            return Err(LuminaError::Other(format!(
                "rectangle {x},{y} {w}x{h} exceeds framebuffer {}x{}",
                self.framebuffer.width, self.framebuffer.height
            )));
        }
        Ok(())
    }

    fn read_hextile_data(
        &mut self,
        x: u16,
        y: u16,
        w: u16,
        h: u16,
        bpp: usize,
        out: &mut Vec<u8>,
    ) -> Result<()> {
        const TILE: u16 = 16;
        let mut ty = y;
        while ty < y + h {
            let th = TILE.min(y + h - ty);
            let mut tx = x;
            while tx < x + w {
                let tw = TILE.min(x + w - tx);
                let mut mask_buf = [0u8; 1];
                self.read_fully(&mut mask_buf)?;
                out.extend_from_slice(&mask_buf);
                let mask = mask_buf[0];
                if mask & 0x01 != 0 {
                    let bytes = tw as usize * th as usize * bpp;
                    let mut raw = vec![0u8; bytes];
                    self.read_fully(&mut raw)?;
                    out.extend_from_slice(&raw);
                } else {
                    if mask & 0x02 != 0 {
                        let mut bg = vec![0u8; bpp];
                        self.read_fully(&mut bg)?;
                        out.extend_from_slice(&bg);
                    }
                    if mask & 0x04 != 0 {
                        let mut fg = vec![0u8; bpp];
                        self.read_fully(&mut fg)?;
                        out.extend_from_slice(&fg);
                    }
                    if mask & 0x08 != 0 {
                        let mut count_buf = [0u8; 1];
                        self.read_fully(&mut count_buf)?;
                        out.extend_from_slice(&count_buf);
                        let subrect_count = count_buf[0] as usize;
                        for _ in 0..subrect_count {
                            if mask & 0x10 != 0 {
                                let mut color = vec![0u8; bpp];
                                self.read_fully(&mut color)?;
                                out.extend_from_slice(&color);
                            }
                            let mut xy = [0u8; 1];
                            self.read_fully(&mut xy)?;
                            out.extend_from_slice(&xy);
                            let mut wh = [0u8; 1];
                            self.read_fully(&mut wh)?;
                            out.extend_from_slice(&wh);
                        }
                    }
                }
                tx += tw;
            }
            ty += th;
        }
        Ok(())
    }

    fn decode_cursor(&mut self, hotspot_x: u16, hotspot_y: u16, w: u16, h: u16) -> Result<()> {
        if w == 0 || h == 0 {
            if self.cursor.take().is_some() {
                self.cursor_revision = self.cursor_revision.wrapping_add(1);
            }
            return Ok(());
        }
        let bpp = self.framebuffer.bpp();
        let pixels = usize::from(w)
            .checked_mul(usize::from(h))
            .ok_or_else(|| LuminaError::Other("cursor size overflow".into()))?;
        let pixel_bytes = pixels
            .checked_mul(bpp)
            .ok_or_else(|| LuminaError::Other("cursor size overflow".into()))?;
        let mask_stride = usize::from(w).div_ceil(8);
        let mask_bytes = mask_stride
            .checked_mul(usize::from(h))
            .ok_or_else(|| LuminaError::Other("cursor size overflow".into()))?;
        let total_bytes = pixel_bytes
            .checked_add(mask_bytes)
            .ok_or_else(|| LuminaError::Other("cursor size overflow".into()))?;
        if total_bytes > MAX_CURSOR_BYTES {
            return Err(LuminaError::Other(format!("cursor {w}x{h} exceeds limit")));
        }
        let mut pixels = vec![0u8; pixel_bytes];
        self.read_fully(&mut pixels)?;
        let mut mask = vec![0u8; mask_bytes];
        self.read_fully(&mut mask)?;
        let format = &self.framebuffer.pixel_format;
        let mut rgba = vec![0u8; w as usize * h as usize * 4];
        for row in 0..h as usize {
            for col in 0..w as usize {
                let mask_bit = (mask[row * mask_stride + col / 8] >> (7 - col % 8)) & 1;
                let offset = row * w as usize * bpp + col * bpp;
                let rgb = read_pixel(&pixels, offset, format);
                let out = (row * w as usize + col) * 4;
                rgba[out] = rgb[0];
                rgba[out + 1] = rgb[1];
                rgba[out + 2] = rgb[2];
                rgba[out + 3] = if mask_bit != 0 { 255 } else { 0 };
            }
        }
        self.cursor_revision = self.cursor_revision.wrapping_add(1);
        self.cursor = Some(CursorState {
            width: w,
            height: h,
            hotspot_x: hotspot_x.min(w - 1),
            hotspot_y: hotspot_y.min(h - 1),
            rgba,
        });
        Ok(())
    }
}
