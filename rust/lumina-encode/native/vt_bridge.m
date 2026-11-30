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

/// Appends to the encoder's packet buffer, growing it as needed.
static int append_bytes(struct VtEncoder *enc, size_t *used, size_t *capacity, const void *bytes, size_t len) {
    if (*used + len > *capacity) {
        size_t next = (*capacity == 0) ? 64 * 1024 : *capacity;
        while (next < *used + len) {
            next *= 2;
        }
        uint8_t *grown = (uint8_t *)realloc(enc->latest_payload, next);
        if (grown == NULL) {
            return 0;
        }
        enc->latest_payload = grown;
        *capacity = next;
    }
    memcpy(enc->latest_payload + *used, bytes, len);
    *used += len;
    return 1;
}

static const uint8_t kStartCode[4] = {0, 0, 0, 1};

/// The length-prefix size of this stream's NAL units and, on keyframes, its parameter sets
/// (SPS/PPS, plus VPS for HEVC) written in front as Annex B, which every viewer decodes.
static int append_parameter_sets(
    struct VtEncoder *enc, CMFormatDescriptionRef format, int keyframe, size_t *used, size_t *capacity, int *nal_length) {
    size_t count = 0;
    int header = 4;
    OSStatus status;
    int hevc = enc->codec_type == kCMVideoCodecType_HEVC;
    if (hevc) {
        status = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, 0, NULL, NULL, &count, &header);
    } else {
        status = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, 0, NULL, NULL, &count, &header);
    }
    if (status != noErr) {
        return 0;
    }
    *nal_length = header;
    if (!keyframe) {
        return 1;
    }
    for (size_t i = 0; i < count; i++) {
        const uint8_t *set = NULL;
        size_t set_len = 0;
        status = hevc ? CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format, i, &set, &set_len, NULL, NULL)
                      : CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format, i, &set, &set_len, NULL, NULL);
        if (status != noErr || set == NULL) {
            return 0;
        }
        if (!append_bytes(enc, used, capacity, kStartCode, 4) || !append_bytes(enc, used, capacity, set, set_len)) {
            return 0;
        }
    }
    return 1;
}

/// Runs inside VTCompressionSessionCompleteFrames, so the encode call sees its packet.
static void vt_output_callback(
    void *output_callback_ref_con,
    void *source_frame_ref_con,
    OSStatus status,
    VTEncodeInfoFlags info_flags,
    CMSampleBufferRef sample_buffer) {
    (void)source_frame_ref_con;
    (void)info_flags;
    struct VtEncoder *enc = (struct VtEncoder *)output_callback_ref_con;
    if (enc == NULL || status != noErr || sample_buffer == NULL) {
        return;
    }
    CMBlockBufferRef data_buffer = CMSampleBufferGetDataBuffer(sample_buffer);
    if (data_buffer == NULL) {
        return;
    }
    size_t total = CMBlockBufferGetDataLength(data_buffer);
    if (total == 0) {
        return;
    }

    CFArrayRef attachments = CMSampleBufferGetSampleAttachmentsArray(sample_buffer, false);
    Boolean not_sync = false;
    if (attachments != NULL && CFArrayGetCount(attachments) > 0) {
        CFDictionaryRef dict = (CFDictionaryRef)CFArrayGetValueAtIndex(attachments, 0);
        CFBooleanRef not_sync_ref = (CFBooleanRef)CFDictionaryGetValue(dict, kCMSampleAttachmentKey_NotSync);
        if (not_sync_ref != NULL) {
            not_sync = CFBooleanGetValue(not_sync_ref);
        }
    }
    int keyframe = not_sync ? 0 : 1;

    // The block buffer may be split across several memory blocks: copy it out whole.
    uint8_t *avcc = (uint8_t *)malloc(total);
    if (avcc == NULL) {
        return;
    }
    if (CMBlockBufferCopyDataBytes(data_buffer, 0, total, avcc) != kCMBlockBufferNoErr) {
        free(avcc);
        return;
    }

    size_t used = 0;
    size_t capacity = 0;
    free(enc->latest_payload);
    enc->latest_payload = NULL;
    enc->latest_len = 0;
    int ok = 1;
    if (enc->codec_type == kCMVideoCodecType_H264 || enc->codec_type == kCMVideoCodecType_HEVC) {
        // VideoToolbox writes length-prefixed NAL units (AVCC/HVCC) without parameter sets.
        int nal_length = 4;
        ok = append_parameter_sets(
            enc, CMSampleBufferGetFormatDescription(sample_buffer), keyframe, &used, &capacity, &nal_length);
        size_t offset = 0;
        while (ok && offset + (size_t)nal_length <= total) {
            size_t unit = 0;
            for (int i = 0; i < nal_length; i++) {
                unit = (unit << 8) | avcc[offset + (size_t)i];
            }
            offset += (size_t)nal_length;
            if (unit == 0 || offset + unit > total) {
                ok = 0;
                break;
            }
            ok = append_bytes(enc, &used, &capacity, kStartCode, 4) &&
                 append_bytes(enc, &used, &capacity, avcc + offset, unit);
            offset += unit;
        }
    } else {
        ok = append_bytes(enc, &used, &capacity, avcc, total);
    }
    free(avcc);
    if (!ok) {
        free(enc->latest_payload);
        enc->latest_payload = NULL;
        return;
    }

    enc->latest_len = used;
    enc->latest_keyframe = keyframe;
    enc->latest_width = enc->width;
    enc->latest_height = enc->height;
    enc->latest_pts_us = (int64_t)CMSampleBufferGetPresentationTimeStamp(sample_buffer).value;
    enc->has_packet = 1;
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
    // A remote desktop shows each frame the moment it exists: no B-frames, no lookahead.
    VTSessionSetProperty(enc->session, kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse);
    VTSessionSetProperty(enc->session, kVTCompressionPropertyKey_MaxFrameDelayCount, (__bridge CFNumberRef) @(0));
    if (enc->codec_type == kCMVideoCodecType_H264) {
        VTSessionSetProperty(enc->session, kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_AutoLevel);
    }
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

static void copy_cpu_pixels_to_bgra_rows(
    const uint8_t *pixels,
    int32_t stride,
    int32_t width,
    int32_t height,
    int format,
    uint8_t *dst,
    size_t dst_stride) {
    size_t row_bytes = (size_t)width * 4;
    for (int32_t y = 0; y < height; y++) {
        const uint8_t *src_row = pixels + (size_t)y * (size_t)stride;
        uint8_t *dst_row = dst + (size_t)y * dst_stride;
        if (format == 0) {
            memcpy(dst_row, src_row, row_bytes);
        } else {
            for (size_t x = 0; x < (size_t)width; x++) {
                uint8_t r = src_row[x * 4];
                uint8_t g = src_row[x * 4 + 1];
                uint8_t b = src_row[x * 4 + 2];
                uint8_t a = src_row[x * 4 + 3];
                dst_row[x * 4] = b;
                dst_row[x * 4 + 1] = g;
                dst_row[x * 4 + 2] = r;
                dst_row[x * 4 + 3] = a;
            }
        }
    }
}

static CVPixelBufferRef create_pixel_buffer_from_cpu(
    const uint8_t *pixels, int32_t width, int32_t height, int32_t stride, int format) {
    if (!pixels || width <= 0 || height <= 0 || stride < 0 ||
        (size_t)stride < (size_t)width * 4 || (format != 0 && format != 1)) {
        return NULL;
    }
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

    if (CVPixelBufferLockBaseAddress(pixel_buffer, 0) != kCVReturnSuccess) {
        CVPixelBufferRelease(pixel_buffer);
        return NULL;
    }
    uint8_t *dst = (uint8_t *)CVPixelBufferGetBaseAddress(pixel_buffer);
    size_t dst_stride = CVPixelBufferGetBytesPerRow(pixel_buffer);
    size_t row_bytes = (size_t)width * 4;
    if (dst == NULL || dst_stride < row_bytes) {
        CVPixelBufferUnlockBaseAddress(pixel_buffer, 0);
        CVPixelBufferRelease(pixel_buffer);
        return NULL;
    }
    copy_cpu_pixels_to_bgra_rows(pixels, stride, width, height, format, dst, dst_stride);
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
    // pts_us is microseconds; CoreMedia therefore uses a 1 MHz timescale.
    CMTime pts = CMTimeMake(pts_us, 1000000);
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

    // Deliver this frame now: the output callback runs before this returns.
    if (VTCompressionSessionCompleteFrames(encoder->session, pts) != noErr) {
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
    const uint8_t *pixels,
    int32_t width,
    int32_t height,
    int32_t stride,
    int format,
    int64_t pts_us,
    int force_keyframe,
    uint8_t **out_data,
    size_t *out_len,
    int *is_keyframe) {
    if (pixels == NULL) {
        return 0;
    }

    int32_t w = even_dim(width);
    int32_t h = even_dim(height);
    CVPixelBufferRef pixel_buffer = create_pixel_buffer_from_cpu(pixels, w, h, stride, format);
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
