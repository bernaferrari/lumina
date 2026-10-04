//! SDR planar conversion. Matrix and range belong to the decoded picture.
use lumina_core::error::{LuminaError, Result};

#[derive(Clone, Copy)]
pub(crate) enum Matrix {
    Bt601,
    Bt709,
}

#[derive(Clone, Copy)]
pub(crate) enum Range {
    Limited,
    Full,
}

pub(crate) struct Plane<'a> {
    pub bytes: &'a [u8],
    pub stride: usize,
}

impl Plane<'_> {
    fn validate(&self, width: usize, height: usize) -> Result<()> {
        let needed = height
            .checked_sub(1)
            .and_then(|rows| rows.checked_mul(self.stride))
            .and_then(|offset| offset.checked_add(width));
        if self.stride < width || needed.is_none_or(|needed| needed > self.bytes.len()) {
            return Err(LuminaError::Codec(
                "invalid decoded YUV plane layout".into(),
            ));
        }
        Ok(())
    }
}

/// Coefficients use 14 fractional bits and ITU BT.601/709 luma weights.
/// Validate all planes before touching the destination; libvpx can use different
/// U and V strides, and odd I420 dimensions round the chroma size upward.
pub(crate) fn i420_to_rgba(
    planes: [Plane<'_>; 3],
    width: u32,
    height: u32,
    matrix: Matrix,
    range: Range,
    rgba: &mut [u8],
) -> Result<()> {
    let width = width as usize;
    let height = height as usize;
    let needed = width
        .checked_mul(height)
        .and_then(|size| size.checked_mul(4));
    if width == 0 || height == 0 || needed.is_none_or(|needed| needed > rgba.len()) {
        return Err(LuminaError::Codec("invalid decoded RGBA layout".into()));
    }
    planes[0].validate(width, height)?;
    planes[1].validate(width.div_ceil(2), height.div_ceil(2))?;
    planes[2].validate(width.div_ceil(2), height.div_ceil(2))?;
    let (offset, y_scale, rv, gu, gv, bu) = match (matrix, range) {
        (Matrix::Bt601, Range::Limited) => (16, 19_077, 26_149, 6_419, 13_320, 33_050),
        (Matrix::Bt709, Range::Limited) => (16, 19_077, 29_372, 3_494, 8_731, 34_610),
        (Matrix::Bt601, Range::Full) => (0, 16_384, 22_970, 5_638, 11_700, 29_032),
        (Matrix::Bt709, Range::Full) => (0, 16_384, 25_802, 3_069, 7_670, 30_402),
    };
    let byte = |value: i32| ((value + 8_192) >> 14).clamp(0, 255) as u8;
    for y in 0..height {
        for x in 0..width {
            let luma = (i32::from(planes[0].bytes[y * planes[0].stride + x]) - offset) * y_scale;
            let u = i32::from(planes[1].bytes[(y / 2) * planes[1].stride + x / 2]) - 128;
            let v = i32::from(planes[2].bytes[(y / 2) * planes[2].stride + x / 2]) - 128;
            let at = (y * width + x) * 4;
            rgba[at..at + 4].copy_from_slice(&[
                byte(luma + rv * v),
                byte(luma - gu * u - gv * v),
                byte(luma + bu * u),
                255,
            ]);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn solid(y: u8, u: u8, v: u8, matrix: Matrix, range: Range) -> [u8; 4] {
        let mut output = [99; 4];
        i420_to_rgba(
            [
                Plane {
                    bytes: &[y],
                    stride: 1,
                },
                Plane {
                    bytes: &[u],
                    stride: 1,
                },
                Plane {
                    bytes: &[v],
                    stride: 1,
                },
            ],
            1,
            1,
            matrix,
            range,
            &mut output,
        )
        .unwrap();
        output
    }

    #[test]
    fn both_matrices_respect_limited_and_full_gray_levels() {
        for matrix in [Matrix::Bt601, Matrix::Bt709] {
            for (range, black, white) in [(Range::Limited, 16, 235), (Range::Full, 0, 255)] {
                assert_eq!(solid(black, 128, 128, matrix, range), [0, 0, 0, 255]);
                assert_eq!(solid(white, 128, 128, matrix, range), [255; 4]);
            }
        }
    }

    #[test]
    fn signaled_matrix_recovers_saturated_sdr_primaries() {
        // Independent standard 8-bit limited-range reference triplets.
        for (matrix, triplets) in [
            (
                Matrix::Bt601,
                [[81, 90, 240], [145, 54, 34], [41, 240, 110]],
            ),
            (
                Matrix::Bt709,
                [[63, 102, 240], [173, 42, 26], [32, 240, 118]],
            ),
        ] {
            for (channel, [y, u, v]) in triplets.into_iter().enumerate() {
                let rgb = solid(y, u, v, matrix, Range::Limited);
                for (component, actual) in rgb[..3].iter().enumerate() {
                    let expected: u8 = if component == channel { 255 } else { 0 };
                    assert!(
                        actual.abs_diff(expected) <= 2,
                        "channel{channel}, component{component}: {rgb:?}"
                    );
                }
            }
        }
    }

    #[test]
    fn odd_geometry_and_distinct_padded_chroma_strides_preserve_every_pixel() {
        let y = [16, 16, 16, 99, 235, 235, 235, 99, 16, 16, 16];
        let u = [128, 128, 99, 128, 128];
        let v = [128, 128, 99, 99, 128, 128];
        let mut output = [77; 36];
        i420_to_rgba(
            [
                Plane {
                    bytes: &y,
                    stride: 4,
                },
                Plane {
                    bytes: &u,
                    stride: 3,
                },
                Plane {
                    bytes: &v,
                    stride: 4,
                },
            ],
            3,
            3,
            Matrix::Bt709,
            Range::Limited,
            &mut output,
        )
        .unwrap();
        for (index, pixel) in output.as_chunks::<4>().0.iter().enumerate() {
            let gray = if index / 3 == 1 { 255 } else { 0 };
            assert_eq!(*pixel, [gray, gray, gray, 255]);
        }
    }

    #[test]
    fn truncated_plane_returns_error_without_partially_modifying_output() {
        let mut output = [77; 16];
        let result = i420_to_rgba(
            [
                Plane {
                    bytes: &[16; 3],
                    stride: 2,
                },
                Plane {
                    bytes: &[128],
                    stride: 1,
                },
                Plane {
                    bytes: &[128],
                    stride: 1,
                },
            ],
            2,
            2,
            Matrix::Bt709,
            Range::Limited,
            &mut output,
        );
        assert!(result.is_err());
        assert_eq!(output, [77; 16]);
    }
}
