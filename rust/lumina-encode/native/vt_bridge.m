#import "vt_bridge.h"

#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <VideoToolbox/VideoToolbox.h>
#import <Foundation/Foundation.h>
#import <dispatch/dispatch.h>
#import <string.h>

/// One VideoToolbox compression session. The codec type is fixed at creation
/// (a `VTCompressionSession` is codec-specific), but the encode pipeline is
/// identical for AV1, H.264, and HEVC — only the `codecType` passed to
/// `VTCompressionSessionCreate` differs.
struct VtEncoder {
    VTCompressionSessionRef session;
    int32_t width;
    int32_t height;
    OSType pixel_format;
    int32_t fps;
    int32_t bitrate_bps;
    int32_t codec_type;
    dispatch_semaphore_t encode_sem;
    uint8_t *latest_payload;
    size_t latest_len;
    int latest_keyframe;
    int32_t latest_width;
    int32_t latest_height;
    int64_t latest_pts_us;
    int has_packet;
};

static int32_t even_dim(int32_t value) {
    return value - (value % 2);
}

static void vt_output_callback(
    void *output_callback_ref_con,
    void *source_frame_ref_con,
    OSStatus status,
    VTEncodeInfoFlags info_flags,
    CMSampleBufferRef sample_buffer) {
    (void)source_frame_ref_con;
    (void)info_flags;
    struct VtEncoder *enc = (struct VtEncoder *)output_callback_ref_con;
    if (status != noErr || sample_buffer == NULL || enc == NULL) {
        if (enc != NULL) {
            dispatch_semaphore_signal(enc->encode_sem);
        }
        return;
    }

    CMBlockBufferRef data_buffer = CMSampleBufferGetDataBuffer(sample_buffer);
    if (data_buffer == NULL) {
        dispatch_semaphore_signal(enc->encode_sem);
        return;
    }

    size_t length = 0;
    char *data_pointer = NULL;
    if (CMBlockBufferGetDataPointer(data_buffer, 0, NULL, &length, &data_pointer) != kCMBlockBufferNoErr ||
        data_pointer == NULL || length == 0) {
        dispatch_semaphore_signal(enc->encode_sem);
        return;
    }

    free(enc->latest_payload);
    enc->latest_payload = (uint8_t *)malloc(length);
    if (enc->latest_payload != NULL) {
        memcpy(enc->latest_payload, data_pointer, length);
        enc->latest_len = length;
    } else {
        enc->latest_len = 0;
    }

    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample_buffer, false);
    Boolean not_sync = false;
    if (attachments != NULL && CFArrayGetCount(attachments) > 0) {
        CFDictionaryRef dict = (CFDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
        CFBooleanRef not_sync_ref =
            (CFBooleanRef)CFDictionaryGetValue(dict, kCMSampleAttachmentKey_NotSync);
        if (not_sync_ref != NULL) {
            not_sync = CFBooleanGetValue(not_sync_ref);
        }
    }

    CMTime pts = CMSampleBufferGetPresentationTimeStamp(sample_buffer);
    enc->latest_keyframe = not_sync ? 0 : 1;
    enc->latest_width = enc->width;
    enc->latest_height = enc->height;
    enc->latest_pts_us = (int64_t)pts.value;
    enc->has_packet = enc->latest_payload != NULL && enc->latest_len > 0;
    dispatch_semaphore_signal(enc->encode_sem);
}

static int recreate_session(struct VtEncoder *enc, int32_t width, int32_t height, OSType pixel_format) {
    if (enc->session != NULL) {
        VTCompressionSessionInvalidate(enc->session);
        CFRelease(enc->session);
        enc->session = NULL;
    }

    enc->width = width;
    enc->height = height;
    enc->pixel_format = pixel_format;

    VTCompressionOutputCallback callback = vt_output_callback;
    NSDictionary *attrs = @{
        (NSString *)kCVPixelBufferPixelFormatTypeKey : @(pixel_format),
    };

    OSStatus status = VTCompressionSessionCreate(
        kCFAllocatorDefault,
        width,
        height,
        (CMVideoCodecType)enc->codec_type,
        NULL,
        (__bridge CFDictionaryRef)attrs,
        NULL,
        callback,
        enc,
        &enc->session);
    if (status != noErr || enc->session == NULL) {
        return 0;
    }

    VTSessionSetProperty(enc->session, kVTCompressionPropertyKey_RealTime, kCFBooleanTrue);
    VTSessionSetProperty(enc->session, kVTCompressionPropertyKey_AverageBitRate, (__bridge CFNumberRef) @(enc->bitrate_bps));
    VTSessionSetProperty(enc->session, kVTCompressionPropertyKey_ExpectedFrameRate, (__bridge CFNumberRef) @(enc->fps));
    VTSessionSetProperty(
        enc->session, kVTCompressionPropertyKey_MaxKeyFrameInterval, (__bridge CFNumberRef) @(enc->fps * 2));
    VTCompressionSessionPrepareToEncodeFrames(enc->session);
    return 1;
}

int vt_encoder_available(int32_t codec_type) {
    OSType type = (OSType)codec_type;
    if (type == kCMVideoCodecType_AV1) {
        if (@available(macOS 14.0, *)) {
            return 1;
        }
        return 0;
    }
    if (type == kCMVideoCodecType_HEVC) {
        if (@available(macOS 10.13, *)) {
            return 1;
        }
        return 0;
    }
    if (type == kCMVideoCodecType_H264) {
        return 1;
    }
    return 0;
}

VtEncoder *vt_encoder_create(
    int32_t width,
    int32_t height,
    int32_t fps,
    int32_t bitrate_kbps,
    int32_t codec_type) {
    if (!vt_encoder_available(codec_type)) {
        return NULL;
    }
    struct VtEncoder *enc = (struct VtEncoder *)calloc(1, sizeof(struct VtEncoder));
    if (enc == NULL) {
        return NULL;
    }
    enc->fps = fps > 0 ? fps : 60;
    enc->bitrate_bps = (bitrate_kbps > 0 ? bitrate_kbps : 12000) * 1000;
    enc->codec_type = codec_type;
    enc->encode_sem = dispatch_semaphore_create(0);
    if (enc->encode_sem == NULL) {
        free(enc);
        return NULL;
    }
    int32_t w = even_dim(width > 0 ? width : 1280);
    int32_t h = even_dim(height > 0 ? height : 720);
    if (!recreate_session(enc, w, h, kCVPixelFormatType_32BGRA)) {
        free(enc->latest_payload);
        free(enc);
        return NULL;
    }
    return enc;
}

void vt_encoder_destroy(VtEncoder *encoder) {
    if (encoder == NULL) {
        return;
    }
    if (encoder->session != NULL) {
        VTCompressionSessionInvalidate(encoder->session);
        CFRelease(encoder->session);
    }
    free(encoder->latest_payload);
    free(encoder);
}

static CVPixelBufferRef create_pixel_buffer_from_bgra(
    const uint8_t *bgra, int32_t width, int32_t height, int32_t stride) {
    CVPixelBufferRef pixel_buffer = NULL;
    NSDictionary *attrs = @{
        (NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
    };
    CVReturn cv_status = CVPixelBufferCreate(
        kCFAllocatorDefault,
        width,
        height,
        kCVPixelFormatType_32BGRA,
        (__bridge CFDictionaryRef)attrs,
        &pixel_buffer);
    if (cv_status != kCVReturnSuccess || pixel_buffer == NULL) {
        return NULL;
    }

    CVPixelBufferLockBaseAddress(pixel_buffer, 0);
    uint8_t *dst = (uint8_t *)CVPixelBufferGetBaseAddress(pixel_buffer);
    size_t dst_stride = CVPixelBufferGetBytesPerRow(pixel_buffer);
    size_t row_bytes = (size_t)width * 4;
    for (int32_t y = 0; y < height; y++) {
        memcpy(dst + y * dst_stride, bgra + (size_t)y * (size_t)stride, row_bytes);
    }
    CVPixelBufferUnlockBaseAddress(pixel_buffer, 0);
    return pixel_buffer;
}

static int vt_encode_pixel_buffer_internal(
    VtEncoder *encoder,
    CVPixelBufferRef pixel_buffer,
    int32_t width,
    int32_t height,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe) {
    if (encoder == NULL || pixel_buffer == NULL || out_data == NULL || out_len == NULL || is_keyframe == NULL) {
        return 0;
    }

    int32_t w = even_dim(width);
    int32_t h = even_dim(height);
    if (w <= 0 || h <= 0) {
        return 0;
    }

    OSType pixel_format = CVPixelBufferGetPixelFormatType(pixel_buffer);
    if (pixel_format == 0) {
        pixel_format = kCVPixelFormatType_32BGRA;
    }
    if (encoder->session == NULL || encoder->width != w || encoder->height != h ||
        encoder->pixel_format != pixel_format) {
        if (!recreate_session(encoder, w, h, pixel_format)) {
            return 0;
        }
    }

    encoder->has_packet = 0;
    CMTime pts = CMTimeMake(pts_us, 1);
    CFDictionaryRef frame_props = NULL;
    if (force_keyframe) {
        frame_props = CFDictionaryCreate(
            kCFAllocatorDefault,
            (const void **)&kVTEncodeFrameOptionKey_ForceKeyFrame,
            (const void **)&kCFBooleanTrue,
            1,
            &kCFTypeDictionaryKeyCallBacks,
            &kCFTypeDictionaryValueCallBacks);
    }

    OSStatus status = VTCompressionSessionEncodeFrame(
        encoder->session,
        pixel_buffer,
        pts,
        kCMTimeInvalid,
        frame_props,
        NULL,
        NULL);
    if (frame_props != NULL) {
        CFRelease(frame_props);
    }
    if (status != noErr) {
        return 0;
    }

    dispatch_time_t timeout = dispatch_time(DISPATCH_TIME_NOW, (int64_t)(80 * NSEC_PER_MSEC));
    if (dispatch_semaphore_wait(encoder->encode_sem, timeout) != 0) {
        return 0;
    }

    if (!encoder->has_packet || encoder->latest_payload == NULL || encoder->latest_len == 0) {
        return 0;
    }

    *out_data = (uint8_t *)malloc(encoder->latest_len);
    if (*out_data == NULL) {
        return 0;
    }
    memcpy(*out_data, encoder->latest_payload, encoder->latest_len);
    *out_len = encoder->latest_len;
    *is_keyframe = encoder->latest_keyframe;
    return 1;
}

int vt_encoder_encode(
    VtEncoder *encoder,
    const uint8_t *bgra,
    int32_t width,
    int32_t height,
    int32_t stride,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe) {
    if (bgra == NULL) {
        return 0;
    }

    int32_t w = even_dim(width);
    int32_t h = even_dim(height);
    CVPixelBufferRef pixel_buffer = create_pixel_buffer_from_bgra(bgra, w, h, stride);
    if (pixel_buffer == NULL) {
        return 0;
    }

    int ok = vt_encode_pixel_buffer_internal(
        encoder, pixel_buffer, w, h, pts_us, force_keyframe, out_data, out_len, is_keyframe);
    CVPixelBufferRelease(pixel_buffer);
    return ok;
}

int vt_encoder_encode_pixel_buffer(
    VtEncoder *encoder,
    void *pixel_buffer,
    int32_t width,
    int32_t height,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe) {
    return vt_encode_pixel_buffer_internal(
        encoder,
        (CVPixelBufferRef)pixel_buffer,
        width,
        height,
        pts_us,
        force_keyframe,
        out_data,
        out_len,
        is_keyframe);
}

void vt_encoder_free_buffer(uint8_t *data) {
    free(data);
}
