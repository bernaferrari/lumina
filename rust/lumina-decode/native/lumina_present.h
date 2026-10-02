#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Internal ObjC implementations. Public C ABI is `lumina_present_*` in the cdylib.
void *lumina_present_impl_create(void);
void lumina_present_impl_destroy(void *view);
int lumina_present_impl_attach_to_parent(void *view, void *parent_view);
int lumina_present_impl_attach_to_awt_surface(void *view, void *surface, double width, double height);
void lumina_present_impl_detach_from_parent(void *view);
void lumina_present_impl_set_bounds(void *view, double x, double y, double width, double height);
int lumina_present_impl_enqueue_for(void *view, void *pixel_buffer, int64_t pts_us);
int lumina_present_impl_ready_for_display(void *view);

#ifdef __cplusplus
}
#endif
