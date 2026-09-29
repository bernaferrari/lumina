#ifndef LUMINA_VAAPI_BRIDGE_H
#define LUMINA_VAAPI_BRIDGE_H

#include <stddef.h>
#include <stdint.h>

typedef struct LuminaVaapiContext LuminaVaapiContext;

// The callback borrows packet bytes only for the duration of the call.
typedef int (*LuminaVaapiPacketCallback)(
    void *opaque,
    const uint8_t *data,
    size_t size,
    int keyframe,
    int64_t pts_us);

LuminaVaapiContext *lumina_vaapi_open(
    const char *device,
    int width,
    int height,
    int codec,
    int bitrate_kbps,
    int fps,
    char *error,
    size_t error_size);

int lumina_vaapi_encode(
    LuminaVaapiContext *context,
    const uint8_t *y,
    int y_stride,
    const uint8_t *uv,
    int uv_stride,
    int force_keyframe,
    int64_t pts_us,
    void *opaque,
    LuminaVaapiPacketCallback callback,
    char *error,
    size_t error_size);

int lumina_vaapi_drain(
    LuminaVaapiContext *context,
    void *opaque,
    LuminaVaapiPacketCallback callback,
    char *error,
    size_t error_size);

void lumina_vaapi_close(LuminaVaapiContext *context);

#endif
