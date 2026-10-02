#import <AppKit/AppKit.h>
#import <CoreVideo/CoreVideo.h>
#import <AVFoundation/AVFoundation.h>
#import "../lumina_present.h"
#include <assert.h>
#include <pthread.h>

@interface TestAwtSurface : NSObject
@property (nonatomic, retain) CALayer *layer;
@end
@implementation TestAwtSurface
@end

typedef struct { void *view; CVPixelBufferRef buffer; } Producer;
static void *produce(void *value) {
    @autoreleasepool {
        Producer *p = value;
        for (int i = 0; i < 1000; i++) assert(lumina_present_impl_enqueue_for(p->view, p->buffer, i) == 1);
    }
    return NULL;
}
int main(void) {
    @autoreleasepool {
        void *view = lumina_present_impl_create();
        assert(view != NULL);
        TestAwtSurface *surface = [[TestAwtSurface alloc] init];
        assert(lumina_present_impl_attach_to_awt_surface(view, (__bridge void *)surface, 320, 180) == 1);
        assert(surface.layer.sublayers.count == 1);
        CALayer *videoLayer = surface.layer.sublayers.firstObject;
        assert([videoLayer isKindOfClass:[AVSampleBufferDisplayLayer class]]);
        assert(surface.layer.frame.size.width == 320 && surface.layer.frame.size.height == 180);
        // JAWT resizes the hosted layer after installation. Video must track
        // its real bounds, including a changed aspect ratio.
        surface.layer.frame = CGRectMake(0, 0, 480, 200);
        [surface.layer setNeedsLayout];
        [surface.layer layoutIfNeeded];
        assert(CGRectEqualToRect(videoLayer.frame, surface.layer.bounds));
        assert(lumina_present_impl_attach_to_awt_surface(view, NULL, 320, 180) == 0);
        assert(lumina_present_impl_attach_to_awt_surface(view, (__bridge void *)surface, 0, 180) == 0);
        CVPixelBufferRef buffer = NULL;
        assert(CVPixelBufferCreate(kCFAllocatorDefault, 32, 32, kCVPixelFormatType_32BGRA, NULL, &buffer) == kCVReturnSuccess);
        Producer producer = {view, buffer};
        pthread_t thread;
        assert(pthread_create(&thread, NULL, produce, &producer) == 0);
        // Deliberately block the main thread while 1000 decoded frames arrive.
        pthread_join(thread, NULL);
        assert(CFGetRetainCount(buffer) == 2); // owner + one pending image
        lumina_present_impl_destroy(view);
        assert(CFGetRetainCount(buffer) == 1); // destroy releases pending image synchronously
        CVPixelBufferRelease(buffer);
    }
    return 0;
}
