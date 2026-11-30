use super::*;

use flate2::write::ZlibEncoder;
use flate2::{Compress, Compression, FlushCompress};
use std::io::Write;

fn rgba16() -> PixelFormat {
    PixelFormat {
        bits_per_pixel: 16,
        depth: 16,
        big_endian: false,
        true_color: true,
        red_max: 31,
        green_max: 63,
        blue_max: 31,
        red_shift: 11,
        green_shift: 5,
        blue_shift: 0,
    }
}

fn zlib_compress(data: &[u8]) -> Vec<u8> {
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::default());
    encoder.write_all(data).unwrap();
    encoder.finish().unwrap()
}

fn sync_compress(encoder: &mut Compress, data: &[u8]) -> Vec<u8> {
    let before = encoder.total_in();
    let mut compressed = Vec::with_capacity(data.len() * 2 + 32);
    encoder
        .compress_vec(data, &mut compressed, FlushCompress::Sync)
        .unwrap();
    assert_eq!(encoder.total_in() - before, data.len() as u64);
    compressed
}

fn push_compact_length(out: &mut Vec<u8>, length: usize) {
    if length < 128 {
        out.push(length as u8);
    } else if length < 16384 {
        out.push(0x80 | (length & 0x7f) as u8);
        out.push(((length >> 7) & 0x7f) as u8);
    } else {
        out.push(0x80 | (length & 0x7f) as u8);
        out.push(0x80 | ((length >> 7) & 0x7f) as u8);
        out.push((length >> 14) as u8);
    }
}

#[test]
fn copy_rect_preserves_overlapping_rows_in_both_directions() {
    let mut framebuffer = Framebuffer::new(1, 4, PixelFormat::RGBA_32).unwrap();
    let original = [1u8, 2, 3, 4].map(|value| [value; 4]);
    framebuffer.data.copy_from_slice(original.as_flattened());
    framebuffer.copy_rect(0, 1, 0, 0, 1, 3);
    assert_eq!(
        framebuffer.data,
        [2u8, 3, 4, 4].map(|value| [value; 4]).as_flattened()
    );

    framebuffer.data.copy_from_slice(original.as_flattened());
    framebuffer.copy_rect(0, 0, 0, 1, 1, 3);
    assert_eq!(
        framebuffer.data,
        [1u8, 1, 2, 3].map(|value| [value; 4]).as_flattened()
    );
}

#[test]
fn framebuffer_set_pixel_format_reallocs() {
    let mut framebuffer = Framebuffer::new(2, 2, rgba16()).unwrap();
    assert_eq!(framebuffer.data.len(), 2 * 2 * 2);
    framebuffer.set_pixel_format(PixelFormat::RGBA_32).unwrap();
    assert_eq!(framebuffer.data.len(), 2 * 2 * 4);
    assert!(framebuffer.data.iter().all(|byte| *byte == 0));
    assert_eq!(framebuffer.bpp(), 4);
}

#[test]
fn framebuffer_rejects_oversized_geometry() {
    let error = Framebuffer::new(65535, 65535, PixelFormat::RGBA_32).unwrap_err();
    assert!(error.to_string().contains("exceeds"));
    let mut tiny = Framebuffer::new(4, 4, rgba16()).unwrap();
    assert!(tiny.set_pixel_format(rgba16()).is_ok());
    let bogus = PixelFormat {
        bits_per_pixel: 24,
        ..rgba16()
    };
    assert!(Framebuffer::new(4, 4, bogus).is_err());
    assert!(tiny.resize(65535, 65535).is_err());
}

#[test]
fn capped_inflate_rejects_bomb() {
    let bomb = zlib_compress(&vec![0u8; 5 * 1024 * 1024]);
    let error = capped_inflate(&bomb, 1024 * 1024, "test").unwrap_err();
    assert!(error.to_string().contains("exceeded"));
    let honest = zlib_compress(b"payload");
    assert_eq!(capped_inflate(&honest, 1024, "test").unwrap(), b"payload");
}

#[test]
fn zrle_keeps_the_stream_and_expands_compact_pixels() {
    let mut framebuffer = Framebuffer::new(2, 1, PixelFormat::RGBA_32).unwrap();
    let mut encoder = Compress::new(Compression::default(), true);
    for (x, color) in [[0x10, 0x20, 0x30], [0x11, 0x21, 0x31]]
        .into_iter()
        .enumerate()
    {
        let compressed = sync_compress(&mut encoder, &[1, color[0], color[1], color[2]]);
        let mut payload = (compressed.len() as u32).to_be_bytes().to_vec();
        payload.extend_from_slice(&compressed);
        decode_zrle(&mut framebuffer, x as u16, 0, 1, 1, &payload).unwrap();
        assert_eq!(
            &framebuffer.data[x * 4..x * 4 + 4],
            &[color[0], color[1], color[2], 0]
        );
    }
}

#[test]
fn tight_reuses_and_resets_the_selected_stream() {
    let mut framebuffer = Framebuffer::new(4, 1, PixelFormat::RGBA_32).unwrap();
    let mut encoders: [Compress; 3] =
        std::array::from_fn(|_| Compress::new(Compression::default(), true));
    for (control, encoder) in [(0x20, 0), (0x10, 1), (0x24, 2), (0x10, 1)] {
        let encoder = &mut encoders[encoder];
        let compressed = sync_compress(encoder, &[control; 12]);
        let mut payload = vec![control];
        push_compact_length(&mut payload, compressed.len());
        payload.extend_from_slice(&compressed);
        decode_tight(&mut framebuffer, 0, 0, 4, 1, &mut payload.as_slice()).unwrap();
        assert_eq!(
            framebuffer.data,
            [control, control, control, 0xff].repeat(4)
        );
    }
}

#[test]
fn tight_fill_rect() {
    let mut framebuffer = Framebuffer::new(4, 2, PixelFormat::RGBA_32).unwrap();
    let data = [0x80, 0x10, 0x20, 0x30];
    let mut stream = std::io::Cursor::new(data.as_slice());
    decode_tight(&mut framebuffer, 0, 0, 4, 2, &mut stream).unwrap();
    for pixel in framebuffer.data.chunks(4) {
        assert_eq!(pixel, &[0x30, 0x20, 0x10, 0xFF]);
    }
}

#[test]
fn tight_copy_filter_compressed() {
    let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
    let mut tpixes = Vec::new();
    for index in 0..4 * 4 {
        tpixes.extend_from_slice(&[index as u8, 0x40, 0x80]);
    }
    let compressed = zlib_compress(&tpixes);
    let mut data = vec![0x00];
    push_compact_length(&mut data, compressed.len());
    data.extend_from_slice(&compressed);
    let mut stream = std::io::Cursor::new(data.as_slice());
    decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap();
    for index in 0..4 * 4 {
        assert_eq!(
            &framebuffer.data[index * 4..index * 4 + 4],
            &[0x80, 0x40, index as u8, 0xFF]
        );
    }
}

#[test]
fn tight_copy_filter_raw_small() {
    let mut framebuffer = Framebuffer::new(3, 1, PixelFormat::RGBA_32).unwrap();
    // 3 * 1 * 3 = 9 < 12 bytes: sent uncompressed with no length prefix.
    let data = [0x00, 0xAA, 0xBB, 0xCC, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06];
    let mut stream = std::io::Cursor::new(data.as_slice());
    decode_tight(&mut framebuffer, 0, 0, 3, 1, &mut stream).unwrap();
    assert_eq!(&framebuffer.data[0..4], &[0xCC, 0xBB, 0xAA, 0xFF]);
    assert_eq!(&framebuffer.data[4..8], &[0x03, 0x02, 0x01, 0xFF]);
    assert_eq!(&framebuffer.data[8..12], &[0x06, 0x05, 0x04, 0xFF]);
}

#[test]
fn tight_palette_filter_compressed() {
    let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
    let mut data = vec![0x40, 0x01, 0x02]; // filter-id byte, 3 palette colors
    data.extend_from_slice(&[0x10, 0x20, 0x30]); // palette color 0
    data.extend_from_slice(&[0x40, 0x50, 0x60]); // palette color 1
    data.extend_from_slice(&[0x70, 0x80, 0x90]); // palette color 2
    // 8-bit indices, 4 rows of 4 (>= 12 bytes, so zlib-compressed).
    let indices = [0u8, 1, 2, 0, 2, 1, 0, 2, 1, 0, 2, 1, 2, 0, 1, 2];
    let compressed = zlib_compress(&indices);
    push_compact_length(&mut data, compressed.len());
    data.extend_from_slice(&compressed);
    let mut stream = std::io::Cursor::new(data.as_slice());
    decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap();
    let expected_pixels = [
        [0x30u8, 0x20, 0x10, 0xFF],
        [0x60, 0x50, 0x40, 0xFF],
        [0x90, 0x80, 0x70, 0xFF],
    ];
    for (index, palette_index) in indices.iter().enumerate() {
        assert_eq!(
            &framebuffer.data[index * 4..index * 4 + 4],
            &expected_pixels[*palette_index as usize]
        );
    }
}

#[test]
fn tight_gradient_filter_roundtrip() {
    let mut framebuffer = Framebuffer::new(2, 2, PixelFormat::RGBA_32).unwrap();
    let original: Vec<u8> = (0..2 * 2 * 3).map(|index| (index * 37) as u8).collect();
    // Apply the forward gradient filter: D = V - clamp(V[i-1,j] + V[i,j-1] - V[i-1,j-1]).
    let mut filtered = original.clone();
    let mut above = [0u16; 6];
    for row in 0..2usize {
        let mut left = [0u16; 3];
        for col in 0..2usize {
            for channel in 0..3usize {
                let index = (row * 2 + col) * 3 + channel;
                let diag = if col > 0 {
                    above[(col - 1) * 3 + channel]
                } else {
                    0
                };
                let predicted = (left[channel] as i32 + above[col * 3 + channel] as i32
                    - diag as i32)
                    .clamp(0, 255) as u16;
                let value = original[index] as u16;
                filtered[index] = value.wrapping_sub(predicted) as u8;
                left[channel] = value;
                above[col * 3 + channel] = value;
            }
        }
    }
    let compressed = zlib_compress(&filtered);
    let mut data = vec![0x40, 0x02];
    push_compact_length(&mut data, compressed.len());
    data.extend_from_slice(&compressed);
    let mut stream = std::io::Cursor::new(data.as_slice());
    decode_tight(&mut framebuffer, 0, 0, 2, 2, &mut stream).unwrap();
    for (index, byte) in original.iter().enumerate() {
        let pixel = index / 3;
        let channel = index % 3;
        assert_eq!(framebuffer.data[pixel * 4 + 2 - channel], *byte);
    }
}

#[test]
fn tight_rejects_inflate_overrun_and_bad_control() {
    let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
    let oversized = zlib_compress(&[7u8; 49]);
    let mut data = vec![0x00];
    push_compact_length(&mut data, oversized.len());
    data.extend_from_slice(&oversized);
    let mut stream = std::io::Cursor::new(data.as_slice());
    let error = decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap_err();
    assert!(error.to_string().contains("exceeded"));

    let mut stream = std::io::Cursor::new([0xC0u8, 0, 0, 0].as_slice());
    let error = decode_tight(&mut framebuffer, 0, 0, 4, 4, &mut stream).unwrap_err();
    assert!(
        error
            .to_string()
            .contains("invalid Tight compression control")
    );
}

#[test]
fn rre_skips_out_of_bounds_subrects() {
    let mut framebuffer = Framebuffer::new(8, 8, PixelFormat::RGBA_32).unwrap();
    let mut data = Vec::new();
    data.extend_from_slice(&2u32.to_be_bytes());
    data.extend_from_slice(&[0, 0, 0, 0]); // background
    data.extend_from_slice(&[1, 2, 3, 4]); // foreground
    data.extend_from_slice(&60000u16.to_be_bytes()); // sx way out of bounds
    data.extend_from_slice(&0u16.to_be_bytes());
    data.extend_from_slice(&2u16.to_be_bytes());
    data.extend_from_slice(&2u16.to_be_bytes());
    data.extend_from_slice(&[9, 8, 7, 6]); // foreground
    data.extend_from_slice(&1u16.to_be_bytes());
    data.extend_from_slice(&1u16.to_be_bytes());
    data.extend_from_slice(&2u16.to_be_bytes());
    data.extend_from_slice(&1u16.to_be_bytes());
    decode_rre(&mut framebuffer, 0, 0, 8, 8, &data, 0).unwrap();
    // Background everywhere except the in-bounds subrect.
    assert_eq!(&framebuffer.data[0..4], &[0, 0, 0, 0]);
    assert_eq!(&framebuffer.data[36..40], &[9, 8, 7, 6]);
    assert_eq!(&framebuffer.data[40..44], &[9, 8, 7, 6]);
}

#[test]
fn tight_and_zrle_reject_out_of_bounds_rectangles_before_reading_payloads() {
    let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
    let mut empty = std::io::Cursor::new(Vec::<u8>::new());
    let error = decode_tight(&mut framebuffer, 3, 0, 2, 1, &mut empty).unwrap_err();
    assert!(error.to_string().contains("outside framebuffer"));

    let error = decode_zrle(&mut framebuffer, 0, 3, 1, 2, &[]).unwrap_err();
    assert!(error.to_string().contains("outside framebuffer"));
}

#[test]
fn zrle_rejects_max_length_prefix_without_overflow() {
    let mut framebuffer = Framebuffer::new(4, 4, PixelFormat::RGBA_32).unwrap();
    let error = decode_zrle(&mut framebuffer, 0, 0, 4, 4, &u32::MAX.to_be_bytes()).unwrap_err();
    assert!(error.to_string().contains("ZRLE payload truncated"));
}
