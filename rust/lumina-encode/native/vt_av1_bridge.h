#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct VtAv1Encoder VtAv1Encoder;

/// Returns 1 when VideoToolbox AV1 encode is available on this Mac (macOS 14+).
int vt_av1_available(void);

VtAv1Encoder *vt_av1_encoder_create(int32_t width, int32_t height, int32_t fps, int32_t bitrate_kbps);
void vt_av1_encoder_destroy(VtAv1Encoder *encoder);

/// Encodes one BGRA frame. `out_data` is malloc'd; caller must free with vt_av1_free_buffer.
int vt_av1_encoder_encode(
    VtAv1Encoder *encoder,
    const uint8_t *bgra,
    int32_t width,
    int32_t height,
    int32_t stride,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe);

/// Zero-copy encode from an existing BGRA or NV12 CVPixelBuffer (caller retains buffer).
int vt_av1_encoder_encode_pixel_buffer(
    VtAv1Encoder *encoder,
    void *pixel_buffer,
    int32_t width,
    int32_t height,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe);

void vt_av1_free_buffer(uint8_t *data);

#ifdef __cplusplus
}
#endif