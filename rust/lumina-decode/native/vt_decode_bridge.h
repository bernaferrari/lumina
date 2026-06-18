#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct VtDecodeSession VtDecodeSession;

/// 1 = AV1, 2 = VP9
int vt_decode_codec_available(int32_t codec);

/// Creates a decoder handle. Pass 0×0 dimensions to defer session creation until ensure_dimensions.
VtDecodeSession *vt_decode_create(int32_t codec, int32_t width, int32_t height);
void vt_decode_destroy(VtDecodeSession *session);

/// Recreates the VT session when stream dimensions change. Returns 1 on success.
int vt_decode_ensure_dimensions(VtDecodeSession *session, int32_t width, int32_t height);

/// Decodes one compressed access unit. `out_rgba` is malloc'd RGBA8888 (caller frees via vt_decode_free_buffer).
/// `keyframe` selects synchronous decode; non-keyframes may use async VT for lower latency.
int vt_decode_frame(
    VtDecodeSession *session,
    const uint8_t *data,
    size_t data_len,
    int64_t pts_us,
    int keyframe,
    uint8_t **out_rgba,
    size_t *out_len,
    int32_t *out_width,
    int32_t *out_height,
    int64_t *out_pts_us);

void vt_decode_free_buffer(uint8_t *data);

#ifdef __cplusplus
}
#endif