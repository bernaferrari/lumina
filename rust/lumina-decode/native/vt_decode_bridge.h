#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Use each session from one serialized caller, including resize and destroy.
/// VideoToolbox callbacks may overlap that caller; the bridge coordinates them.
/// Returned pixel buffers remain caller-owned until explicitly released.
typedef struct VtDecodeSession VtDecodeSession;

/// 1 = AV1, 2 = VP9, 3 = H264, 4 = HEVC (H265).
int vt_decode_codec_available(int32_t codec);

/// Creates a decoder handle. Pass 0×0 dimensions to defer session creation until ensure_dimensions.
VtDecodeSession *vt_decode_create(int32_t codec, int32_t width, int32_t height);
void vt_decode_destroy(VtDecodeSession *session);
/// Reference-chain epoch, including same-size parameter-set replacement.
/// UINT64_MAX means unknown/exhausted and must never certify recovery.
uint64_t vt_decode_reference_epoch(VtDecodeSession *session);

/// Recreates the VT session when stream dimensions change. Returns 1 on success.
int vt_decode_ensure_dimensions(VtDecodeSession *session, int32_t width, int32_t height);

/// Decodes one compressed access unit. `out_rgba` is malloc'd RGBA8888 (caller frees via vt_decode_free_buffer).
/// `keyframe` selects synchronous decode; non-keyframes may use async VT for lower latency.
/// Returns 1 on success, 0 when the frame produced no output this tick, -1 when the access
/// unit could not be submitted to the decode session at all.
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

/// Zero-copy decode: decodes one access unit and returns a *retained* `CVImageBufferRef`
/// (a CVPixelBuffer) the caller owns. Release it with `vt_decode_release_pixel_buffer`.
/// No CPU BGRA→RGBA copy is performed — the buffer stays on the GPU for Metal presentation.
/// `out_pixel_buffer` receives the CVImageBufferRef. Returns 1 on success, 0 when the frame
/// produced no output this tick, -1 when the access unit could not be submitted at all.
int vt_decode_frame_zero_copy(
    VtDecodeSession *session,
    const uint8_t *data,
    size_t data_len,
    int64_t pts_us,
    int keyframe,
    void **out_pixel_buffer,
    int32_t *out_width,
    int32_t *out_height,
    int64_t *out_pts_us);

/// Releases a `CVImageBufferRef` previously taken via `vt_decode_frame_zero_copy`.
void vt_decode_release_pixel_buffer(void *pixel_buffer);

/// Copies a CVPixelBuffer to a malloc'd tight RGBA8888 plane. Caller frees via
/// `vt_decode_free_buffer`. Off the present hot path (screenshot cache).
int vt_copy_pixel_buffer_rgba(
    void *pixel_buffer,
    uint8_t **out_rgba,
    size_t *out_len,
    int32_t *out_width,
    int32_t *out_height);

#ifdef __cplusplus
}
#endif
