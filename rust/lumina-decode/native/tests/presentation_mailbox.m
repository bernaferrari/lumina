#import <AppKit/AppKit.h>
#import <CoreVideo/CoreVideo.h>
#import "../lumina_present.h"
#include <assert.h>
#include <pthread.h>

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
