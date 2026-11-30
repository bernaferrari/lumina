#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct VtEncoder VtEncoder;

/// VideoToolbox codec type FourCC, passed straight through to
/// `VTCompressionSessionCreate`. Mirrors CoreMedia's `CMVideoCodecType`
/// constants so the Rust side never has to spell the OSType itself.
enum {
    VT_CODEC_AV1 = 0x61763031, /* 'av01' */
    VT_CODEC_H264 = 0x61766331, /* 'avc1' */
    VT_CODEC_HEVC = 0x68766331, /* 'hvc1' */
};

/// Returns 1 when VideoToolbox encode is available on this Mac for the given
/// codec type: AV1 needs macOS 14+, HEVC needs macOS 10.13+, H.264 is always
/// available on supported macOS. The availability floor lets callers pick the
/// best HW codec without paying for a session that cannot be created.
int vt_encoder_available(int32_t codec_type);

VtEncoder *vt_encoder_create(
    int32_t width,
    int32_t height,
    int32_t fps,
    int32_t bitrate_kbps,
    int32_t codec_type);
void vt_encoder_destroy(VtEncoder *encoder);

/// Encodes one packed CPU frame. `format` is 0 for BGRA and 1 for RGBA.
/// `out_data` is malloc'd; caller must free with vt_encoder_free_buffer.
int vt_encoder_encode(
    VtEncoder *encoder,
    const uint8_t *pixels,
    int32_t width,
    int32_t height,
    int32_t stride,
    int format,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe);

/// Zero-copy encode from an existing BGRA or NV12 CVPixelBuffer (caller retains buffer).
int vt_encoder_encode_pixel_buffer(
    VtEncoder *encoder,
    void *pixel_buffer,
    int32_t width,
    int32_t height,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe);

void vt_encoder_free_buffer(uint8_t *data);


#ifdef __cplusplus
}
#endif
