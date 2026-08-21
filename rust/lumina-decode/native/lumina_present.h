#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Opaque NSView / UIView with an AVSampleBufferDisplayLayer.
void *lumina_present_create(void);
void lumina_present_destroy(void *view);

/// Parent is an NSView* (macOS) or UIView* (iOS). The present view fills the parent.
int lumina_present_attach_to_parent(void *view, void *parent_view);
void lumina_present_detach_from_parent(void *view);
void lumina_present_set_bounds(void *view, double x, double y, double width, double height);

/// Process-wide active target used by the decode pump. Null clears.
void lumina_present_set_active(void *view);
int lumina_present_is_active(void);

/// Enqueue a retained CVPixelBuffer. Returns 1 on success. Safe from a decode thread.
int lumina_present_enqueue(void *pixel_buffer, int64_t pts_us);

#ifdef __cplusplus
}
#endif
