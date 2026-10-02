#import "lumina_present.h"

#import <AVFoundation/AVFoundation.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#import <stdlib.h>

#if TARGET_OS_IPHONE
#import <UIKit/UIKit.h>
#define LuminaView UIView
#else
#import <AppKit/AppKit.h>
#define LuminaView NSView
#endif

// JAWT's macOS platformInfo is an object with a retained CALayer property.
// Keep this local declaration independent of desktop JDK headers/mobile builds.
@protocol LuminaAwtSurfaceLayers
@property (readwrite, retain) CALayer *layer;
@end

@interface LuminaMainThreadTask : NSObject
@property (nonatomic, copy) void (^work)(void);
- (void)run;
@end

@implementation LuminaMainThreadTask
- (void)run {
    self.work();
}
@end

// JAWT may change its hosted layer's bounds after installation. Keep the
// video fitted to those actual bounds rather than a stale Canvas size.
@interface LuminaAwtRootLayer : CALayer
@end

@implementation LuminaAwtRootLayer
- (void)layoutSublayers {
    [super layoutSublayers];
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    for (CALayer *child in self.sublayers) { child.frame = self.bounds; }
    [CATransaction commit];
}
@end

// The packaged JVM runs AppKit's event loop inside a nested CFRunLoop. GCD
// dispatch_sync to the main queue does not drain there and deadlocks the AWT
// event thread. NSObject's main-thread selector uses the active run loop.
static void LuminaRunOnMain(void (^work)(void), BOOL wait) {
    if ([NSThread isMainThread]) {
        work();
        return;
    }
    LuminaMainThreadTask *task = [[LuminaMainThreadTask alloc] init];
    task.work = work;
    [task performSelectorOnMainThread:@selector(run)
                          withObject:nil
                       waitUntilDone:wait
                               modes:@[NSRunLoopCommonModes]];
}

@interface LuminaPresentView : LuminaView {
    NSLock *_pendingLock;
    CVPixelBufferRef _pendingBuffer;
    int64_t _pendingPts;
    BOOL _drainScheduled;
    BOOL _invalidated;
}
@property (nonatomic, strong) AVSampleBufferDisplayLayer *displayLayer;
@property (nonatomic, strong) LuminaAwtRootLayer *awtRootLayer;
@property (nonatomic) BOOL awtAttached;
- (void)enqueuePixelBuffer:(CVPixelBufferRef)buffer ptsUs:(int64_t)ptsUs;
- (BOOL)offerPixelBuffer:(CVPixelBufferRef)buffer ptsUs:(int64_t)ptsUs;
- (void)invalidateMailbox;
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
    _pendingLock = [[NSLock alloc] init];
    _displayLayer = [[AVSampleBufferDisplayLayer alloc] init];
    _displayLayer.videoGravity = AVLayerVideoGravityResizeAspect;
    _displayLayer.opaque = YES;
#if !TARGET_OS_IPHONE
    // Remote desktops are user content: allow system screen capture of the
    // viewer and keep the native surface observable during acceptance tests.
    _displayLayer.preventsCapture = NO;
#endif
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

- (BOOL)offerPixelBuffer:(CVPixelBufferRef)buffer ptsUs:(int64_t)ptsUs {
    [_pendingLock lock];
    if (_invalidated) { [_pendingLock unlock]; return NO; }
    CVPixelBufferRef old = _pendingBuffer;
    _pendingBuffer = CVPixelBufferRetain(buffer);
    _pendingPts = ptsUs;
    BOOL schedule = !_drainScheduled;
    _drainScheduled = YES;
    [_pendingLock unlock];
    if (old != NULL) { CVPixelBufferRelease(old); }
    if (schedule) {
        LuminaRunOnMain(^{
            [self->_pendingLock lock];
            CVPixelBufferRef next = self->_pendingBuffer;
            int64_t pts = self->_pendingPts;
            self->_pendingBuffer = NULL;
            self->_drainScheduled = NO;
            BOOL active = !self->_invalidated;
            [self->_pendingLock unlock];
            if (next != NULL) {
                if (active) { [self enqueuePixelBuffer:next ptsUs:pts]; }
                CVPixelBufferRelease(next);
            }
        }, NO);
    }
    return YES;
}

- (void)invalidateMailbox {
    [_pendingLock lock];
    _invalidated = YES;
    CVPixelBufferRef old = _pendingBuffer;
    _pendingBuffer = NULL;
    [_pendingLock unlock];
    if (old != NULL) { CVPixelBufferRelease(old); }
}

- (void)dealloc { [self invalidateMailbox]; }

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
    // Sunshine timestamps belong to the remote host, not this layer's local
    // clock. Present the freshest decoded desktop frame immediately instead
    // of waiting for an unrelated timebase to reach its PTS.
    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample, true);
    if (attachments != NULL && CFArrayGetCount(attachments) > 0) {
        CFMutableDictionaryRef attachment = (CFMutableDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
        CFDictionarySetValue(attachment, kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue);
    }
    if (@available(macOS 14.0, iOS 17.0, *)) {
        AVSampleBufferVideoRenderer *renderer = layer.sampleBufferRenderer;
        if (renderer.status == AVQueuedSampleBufferRenderingStatusFailed) {
            [renderer flushWithRemovalOfDisplayedImage:YES completionHandler:nil];
        }
        if (renderer.readyForMoreMediaData) { [renderer enqueueSampleBuffer:sample]; }
    } else {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
        if (layer.status == AVQueuedSampleBufferRenderingStatusFailed) {
            [layer flushAndRemoveImage];
        }
        if (layer.readyForMoreMediaData) { [layer enqueueSampleBuffer:sample]; }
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
    LuminaRunOnMain(create, YES);
    return (__bridge_retained void *)view;
}

void lumina_present_impl_destroy(void *view_ptr) {
    if (view_ptr == NULL) {
        return;
    }
    LuminaPresentView *view = (__bridge_transfer LuminaPresentView *)view_ptr;
    [view invalidateMailbox];
    void (^destroy)(void) = ^{
        [view removeFromSuperview];
        [view.layer removeFromSuperlayer];
        [view.displayLayer removeFromSuperlayer];
        view.awtAttached = NO;
        view.displayLayer = nil;
    };
    LuminaRunOnMain(destroy, NO);
}

int lumina_present_impl_attach_to_parent(void *view_ptr, void *parent_view) {
    if (view_ptr == NULL || parent_view == NULL) {
        return 0;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    LuminaView *parent = (__bridge LuminaView *)parent_view;
    void (^attach)(void) = ^{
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
    };
    LuminaRunOnMain(attach, NO);
    return 1;
}

int lumina_present_impl_attach_to_awt_surface(void *view_ptr, void *surface_ptr, double width, double height) {
#if TARGET_OS_IPHONE
    return 0;
#else
    if (view_ptr == NULL || surface_ptr == NULL || width <= 0 || height <= 0) { return 0; }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    id<LuminaAwtSurfaceLayers> surface = (__bridge id<LuminaAwtSurfaceLayers>)surface_ptr;
    // Retain the borrowed JAWT object until AppKit has installed its layer.
    LuminaRunOnMain(^{
        [view removeFromSuperview];
        view.frame = NSMakeRect(0, 0, width, height);
        view.displayLayer.frame = view.bounds;
        // JAWT hosts a layer, not an unattached NSView's backing layer.
        // The latter can be hidden by AppKit because its view has no window.
        if (view.awtRootLayer == nil) { view.awtRootLayer = [[LuminaAwtRootLayer alloc] init]; }
        view.awtRootLayer.frame = view.bounds;
        [view.awtRootLayer addSublayer:view.displayLayer];
        [view.awtRootLayer setNeedsLayout];
        surface.layer = view.awtRootLayer;
        view.awtAttached = YES;
    }, NO);
    return 1;
#endif
}

void lumina_present_impl_detach_from_parent(void *view_ptr) {
    if (view_ptr == NULL) {
        return;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    void (^detach)(void) = ^{
        view.awtAttached = NO;
        [view.layer removeFromSuperlayer];
        [view.displayLayer removeFromSuperlayer];
        [view removeFromSuperview];
    };
    LuminaRunOnMain(detach, NO);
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
    LuminaRunOnMain(setBounds, NO);
}

int lumina_present_impl_enqueue_for(void *view_ptr, void *pixel_buffer, int64_t pts_us) {
    if (view_ptr == NULL || pixel_buffer == NULL) {
        return 0;
    }
    // Capture a strong reference to the intended view. Looking up the global
    // active view inside the asynchronous block can send a frame to a newer
    // session's surface after a view switch.
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    CVPixelBufferRef buffer = (CVPixelBufferRef)pixel_buffer;
    return [view offerPixelBuffer:buffer ptsUs:pts_us] ? 1 : 0;
}

int lumina_present_impl_ready_for_display(void *view_ptr) {
    if (view_ptr == NULL) {
        return 0;
    }
    LuminaPresentView *view = (__bridge LuminaPresentView *)view_ptr;
    __block BOOL ready = NO;
    LuminaRunOnMain(^{
        ready = (view.window != nil || (view.awtAttached && view.displayLayer.superlayer != nil)) && view.displayLayer.readyForDisplay;
    }, YES);
    return ready ? 1 : 0;
}
