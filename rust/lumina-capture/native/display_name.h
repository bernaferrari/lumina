#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Returns a malloc'd UTF-8 display name, or NULL when unavailable.
char *lumina_cg_display_copy_name(uint32_t display_id);

void lumina_cg_display_free_name(char *name);

#ifdef __cplusplus
}
#endif