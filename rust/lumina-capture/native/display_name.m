#import "display_name.h"

#import <AppKit/AppKit.h>
#import <stdlib.h>

char *lumina_cg_display_copy_name(uint32_t display_id) {
    for (NSScreen *screen in [NSScreen screens]) {
        NSDictionary *description = [screen deviceDescription];
        NSNumber *screen_number = description[@"NSScreenNumber"];
        if (screen_number == nil) {
            continue;
        }
        if ((uint32_t)[screen_number unsignedIntValue] != display_id) {
            continue;
        }
        NSString *name = [screen localizedName];
        if (name.length == 0) {
            return NULL;
        }
        return strdup(name.UTF8String);
    }
    return NULL;
}

void lumina_cg_display_free_name(char *name) {
    free(name);
}