#import "lumina_present.h"

#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <QuartzCore/QuartzCore.h>
#import <stdatomic.h>
#import <stdlib.h>

#if TARGET_OS_IPHONE
#import <UIKit/UIKit.h>
#define LuminaView UIView
#else
#import <AppKit/AppKit.h>
#define LuminaView NSView
#endif

static _Atomic(void *) g_active_present = NULL;

@interface LuminaPresentView : LuminaView
@property (nonatomic, strong) AVSampleBufferDisplayLayer *displayLayer;
- (void)enqueuePixelBuffer:(CVPixelBufferRef)buffer ptsUs:(int64_t)ptsUs;
@end

@implementation LuminaPresentView

- (instancetype)init {
#if TARGET_OS_IPHONE
    self = [super initWithFrame:CGRectZero];
#else
    self = [super initWithFrame:NSZeroRect];
#endif
    if (self == nil) {
        return nil;
    }
#if !TARGET_OS_IPHONE
    self.wantsLayer = YES;
#endif
    _displayLayer = [[AVSampleBufferDisplayLayer alloc] init];
    _displayLayer.videoGravity = AVLayerVideoGravityResizeAspect;
    _displayLayer.opaque = YES;
#if TARGET_OS_IPHONE
    [self.layer addSublayer:_displayLayer];
#else
    [self.layer addSublayer:_displayLayer];
#endif
    return self;
}

#if !TARGET_OS_IPHONE
- (void)layout {
    [super layout];
    self.displayLayer.frame = self.bounds;
}
#endif

#if TARGET_OS_IPHONE
- (void)layoutSubviews {
    [super layoutSubviews];
    self.displayLayer.frame = self.bounds;
}
#endif

- (void)enqueuePixelBuffer:(CVPixelBufferRef)buffer ptsUs:(int64_t)ptsUs {
    if (buffer == NULL) {
        return;
    }
    AVSampleBufferDisplayLayer *layer = self.displayLayer;
    if (layer == nil) {
        return;
    }
    CMVideoFormatDescriptionRef format = NULL;
    if (CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, buffer, &format) != noErr ||
        format == NULL) {
        return;
    }
    CMSampleTimingInfo timing = {
        .duration = kCMTimeInvalid,
        .presentationTimeStamp = CMTimeMake(ptsUs, 1000000),
        .decodeTimeStamp = kCMTimeInvalid,
    };
    CMSampleBufferRef sample = NULL;
    OSStatus status = CMSampleBufferCreateReadyWithImageBuffer(
        kCFAllocatorDefault,
        buffer,
        format,
        &timing,
        &sample);
    CFRelease(format);
    if (status != noErr || sample == NULL) {
        return;
    }
    if (@available(macOS 14.0, iOS 17.0, *)) {
        AVSampleBufferVideoRenderer *renderer = layer.sampleBufferRenderer;
        if (renderer.status == AVQueuedSampleBufferRenderingStatusFailed) {
            [renderer flushWithRemovalOfDisplayedImage:YES completionHandler:nil];
        }
        [renderer enqueueSampleBuffer:sample];
    } else {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        if (layer.status == AVQueuedSampleBufferRenderingStatusFailed) {
            [layer flushAndRemoveImage];
        }
        [layer enqueueSampleBuffer:sample];
#pragma clang diagnostic pop
    }
    CFRelease(sample);
}

@end

void *lumina_present_impl_create(void) {
    __block LuminaPresentView *view = nil;
    void (^create)(void) = ^{
        view = [[LuminaPresentView alloc] init];
#if !TARGET_OS_IPHONE
        view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
#else
        view.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
#endif
    };
    if ([NSThread isMainThread]) {
        create();
    } else {
        dispatch_sync(dispatch_get_main_queue(), create);
    }
    return (__bridge_retained void *)view;
}

void lumina_present_impl_destroy(void *view_ptr) {
    if (view_ptr == NULL) {
        return;
    }
    LuminaPresentView *view = (__bridge_transfer LuminaPresentView *)view_ptr;
    void *active = atomic_load(&g_active_present);
    if (active == (__bridge void *)view) {
        atomic_store(&g_active_present, NULL);
    }
    void (^destroy)(void) = ^{
        [view removeFromSuperview];
        view.displayLayer = nil;
    };
    if ([NSThread isMainThread]) {
        destroy();
    } else {
        dispatch_sync(dispatch_get_main_queue(), destroy);
    }
}

int lumina_present_impl_attach_to_parent(void *view_ptr, void *parent_view) {
    if (view_ptr == NULL || parent_view == NULL) {
        return 0;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    __block int ok = 0;
    void (^attach)(void) = ^{
        LuminaView *parent = (__bridge LuminaView *)parent_view;
        if (view.superview != parent) {
            [view removeFromSuperview];
            [parent addSubview:view];
        }
        view.frame = parent.bounds;
#if !TARGET_OS_IPHONE
        view.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
#else
        view.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
#endif
        ok = 1;
    };
    if ([NSThread isMainThread]) {
        attach();
    } else {
        dispatch_sync(dispatch_get_main_queue(), attach);
    }
    return ok;
}

void lumina_present_impl_detach_from_parent(void *view_ptr) {
    if (view_ptr == NULL) {
        return;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    void (^detach)(void) = ^{
        [view removeFromSuperview];
    };
    if ([NSThread isMainThread]) {
        detach();
    } else {
        dispatch_sync(dispatch_get_main_queue(), detach);
    }
}

void lumina_present_impl_set_bounds(void *view_ptr, double x, double y, double width, double height) {
    if (view_ptr == NULL) {
        return;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    void (^setBounds)(void) = ^{
#if TARGET_OS_IPHONE
        view.frame = CGRectMake((CGFloat)x, (CGFloat)y, (CGFloat)width, (CGFloat)height);
#else
        view.frame = NSMakeRect(x, y, width, height);
#endif
        view.displayLayer.frame = view.bounds;
    };
    if ([NSThread isMainThread]) {
        setBounds();
    } else {
        dispatch_async(dispatch_get_main_queue(), setBounds);
    }
}

void lumina_present_impl_set_active(void *view) {
    atomic_store(&g_active_present, view);
}

int lumina_present_impl_is_active(void) {
    return atomic_load(&g_active_present) != NULL ? 1 : 0;
}

int lumina_present_impl_enqueue(void *pixel_buffer, int64_t pts_us) {
    if (pixel_buffer == NULL) {
        return 0;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)atomic_load(&g_active_present);
    if (view == nil) {
        return 0;
    }
    CVPixelBufferRef buffer = (CVPixelBufferRef)pixel_buffer;
    CVPixelBufferRetain(buffer);
    dispatch_async(dispatch_get_main_queue(), ^{
        LuminaPresentView *active = (__bridge LuminaPresentView *)atomic_load(&g_active_present);
        if (active != nil) {
            [active enqueuePixelBuffer:buffer ptsUs:pts_us];
        }
        CVPixelBufferRelease(buffer);
    });
    return 1;
}
