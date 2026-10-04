#import "vt_decode_bridge.h"

#import <Accelerate/Accelerate.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#import <dispatch/dispatch.h>
#import <stdlib.h>
#import <string.h>

// Preserve integer microseconds, including epoch PTS. Multiplying CMTime.value
// in signed64 overflows for contemporary epoch values. A negative sentinel
// lets the Rust caller retain its submitted PTS when CoreMedia returns no valid time.
static int64_t vt_decode_timestamp_us(CMTime timestamp) {
    if (!CMTIME_IS_NUMERIC(timestamp) || timestamp.timescale <= 0 || timestamp.value < 0) {
        return -1;
    }
    if (timestamp.timescale == 1000000) {
        return timestamp.value;
    }
    const __int128 micros = (__int128)timestamp.value * 1000000 / timestamp.timescale;
    return micros <= INT64_MAX ? (int64_t)micros : -1;
}

struct VtDecodeSession;

/// Per-submission context handed to VT as `sourceFrameRefCon` so the output
/// callback can tell which decode call it belongs to. Freed by the callback
/// that consumes it; an orphaned context (callback never fired) is freed by
/// the next submission or by destroy.
struct VtDecodeFrameContext {
    struct VtDecodeSession *dec;
    uint32_t epoch;
    /// Submission sequence captured at allocation time; compared against the
    /// session's currently armed `submit_seq` in the output callback.
    uint64_t submit_seq;
};

struct VtDecodeSession {
    VTDecompressionSessionRef session;
    /// H.264/HEVC descriptions are created from the stream's parameter sets.
    CMFormatDescriptionRef stream_format;
    CMVideoCodecType codec_type;
    int32_t width;
    int32_t height;
    dispatch_semaphore_t decode_sem;
    uint8_t *rgba_buffer;
    // Allocation size can exceed the current picture after an adaptive resize.
    size_t rgba_capacity;
    // Only complete pixels for out_width/out_height are returned to the caller.
    size_t rgba_len;
    int32_t out_width;
    int32_t out_height;
    int64_t out_pts_us;
    int has_frame;
    /// Incremented whenever the VT session is recreated (resize/init). A decode
    /// call captures the current epoch before submitting; a callback belonging
    /// to an older submission (e.g. still in flight across recreate_session)
    /// must not publish output for the new one.
    uint32_t epoch;
    /// Set by vt_decode_frame* before submitting and cleared when the caller
    /// times out or the owning callback consumes the submission. Kept for
    /// retire_session bookkeeping; the authoritative publish guard is the
    /// submit_seq match below.
    int submit_live;
    /// Context of the currently outstanding submission (at most one), so
    /// destroy can free it when its callback never fires.
    struct VtDecodeFrameContext *pending_ctx;
    /// Monotonically increasing per-session submission counter. Every decode
    /// submission takes the next value for its context.
    uint64_t submit_next;
    /// Sequence number of the currently armed submission (0 = none armed).
    /// Set when a submission is armed; cleared when the caller times out or
    /// the owning callback consumes the submission.
    uint64_t submit_seq;
    /// Retained decoded `CVImageBufferRef` for the zero-copy (Metal) path; released on the
    /// next frame, transferred to the caller by `vt_decode_frame_zero_copy`, or freed in destroy.
    CVImageBufferRef retained_pixel_buffer;
    /// When set, the output callback skips the CPU BGRA→RGBA conversion and only retains the buffer.
    int zero_copy;
};

static int32_t even_dim(int32_t value) {
    return value - (value % 2);
}

static CMVideoCodecType codec_from_id(int32_t codec) {
    switch (codec) {
        case 1:
            return kCMVideoCodecType_AV1;
        case 2:
            return kCMVideoCodecType_VP9;
        case 3:
            return kCMVideoCodecType_H264;
        case 4:
            return kCMVideoCodecType_HEVC;
        default:
            return 0;
    }
}

static void bgra_to_rgba(const uint8_t *src, size_t src_stride, uint8_t *dst, int32_t width, int32_t height) {
    vImage_Buffer src_buffer = {
        .data = (void *)src,
        .height = (vImagePixelCount)height,
        .width = (vImagePixelCount)width,
        .rowBytes = src_stride,
    };
    vImage_Buffer dst_buffer = {
        .data = dst,
        .height = (vImagePixelCount)height,
        .width = (vImagePixelCount)width,
        .rowBytes = (size_t)width * 4,
    };
    const uint8_t map[4] = {2, 1, 0, 3};
    vImagePermuteChannels_ARGB8888(&src_buffer, &dst_buffer, map, kvImageNoFlags);
}

static void vt_decode_output_callback(
    void *decompression_output_ref_con,
    void *source_frame_ref_con,
    OSStatus status,
    VTDecodeInfoFlags info_flags,
    CVImageBufferRef image_buffer,
    CMTime presentation_time_stamp,
    CMTime presentation_duration) {
    (void)decompression_output_ref_con;
    (void)info_flags;
    (void)presentation_duration;

    struct VtDecodeFrameContext *ctx = (struct VtDecodeFrameContext *)source_frame_ref_con;
    if (ctx == NULL || ctx->dec == NULL) {
        return;
    }
    struct VtDecodeSession *dec = ctx->dec;
    // The context is always freed here — the callback owns it once DecodeFrame
    // has been given it. A callback belongs to the current submission only if
    // its sequence matches the armed one AND its epoch matches (session not
    // recreated since). A stale callback (timed-out caller, session
    // recreated/destroyed since) must not touch shared out-state; it only
    // signals so a future wait can drain it.
    int is_current = ctx->submit_seq == dec->submit_seq && ctx->epoch == dec->epoch;
    if (dec->pending_ctx == ctx) {
        dec->pending_ctx = NULL;
    }
    free(ctx);
    if (is_current) {
        dec->submit_live = 0;
    } else {
        dispatch_semaphore_signal(dec->decode_sem);
        return;
    }
    if (status != noErr || image_buffer == NULL) {
        dispatch_semaphore_signal(dec->decode_sem);
        return;
    }

    // Retain the decoded pixel buffer for the zero-copy (Metal) path. Released on the next
    // frame, transferred to the caller by vt_decode_frame_zero_copy, or freed in destroy.
    if (dec->retained_pixel_buffer != NULL) {
        CVBufferRelease(dec->retained_pixel_buffer);
    }
    dec->retained_pixel_buffer = CVBufferRetain(image_buffer);

    if (dec->zero_copy) {
        // Zero-copy path: skip the CPU BGRA→RGBA conversion — the buffer stays on the GPU.
        dec->out_width = (int32_t)CVPixelBufferGetWidth(image_buffer);
        dec->out_height = (int32_t)CVPixelBufferGetHeight(image_buffer);
        dec->out_pts_us = vt_decode_timestamp_us(presentation_time_stamp);
        dec->has_frame = 1;
        dispatch_semaphore_signal(dec->decode_sem);
        return;
    }

    CVPixelBufferLockBaseAddress(image_buffer, kCVPixelBufferLock_ReadOnly);
    const uint8_t *base = (const uint8_t *)CVPixelBufferGetBaseAddress(image_buffer);
    if (base == NULL) {
        CVPixelBufferUnlockBaseAddress(image_buffer, kCVPixelBufferLock_ReadOnly);
        dispatch_semaphore_signal(dec->decode_sem);
        return;
    }

    int32_t frame_width = (int32_t)CVPixelBufferGetWidth(image_buffer);
    int32_t frame_height = (int32_t)CVPixelBufferGetHeight(image_buffer);
    size_t bytes_per_row = CVPixelBufferGetBytesPerRow(image_buffer);
    size_t needed = (size_t)frame_width * (size_t)frame_height * 4;

    if (dec->rgba_buffer == NULL || dec->rgba_capacity < needed) {
        free(dec->rgba_buffer);
        dec->rgba_buffer = (uint8_t *)malloc(needed);
        dec->rgba_capacity = dec->rgba_buffer != NULL ? needed : 0;
    }

    dec->rgba_len = 0;
    if (dec->rgba_buffer != NULL) {
        bgra_to_rgba(base, bytes_per_row, dec->rgba_buffer, frame_width, frame_height);
        dec->rgba_len = needed;
        dec->out_width = frame_width;
        dec->out_height = frame_height;
        dec->out_pts_us = vt_decode_timestamp_us(presentation_time_stamp);
        dec->has_frame = 1;
    }

    CVPixelBufferUnlockBaseAddress(image_buffer, kCVPixelBufferLock_ReadOnly);
    dispatch_semaphore_signal(dec->decode_sem);
}

/// Drains stale semaphore counts left by callbacks whose caller already timed
/// out, so a late frame cannot satisfy the NEXT decode's wait.
static void drain_stale_signals(dispatch_semaphore_t sem) {
    while (dispatch_semaphore_wait(sem, DISPATCH_TIME_NOW) == 0) {
    }
}

/// Blocks until every callback already submitted to the session has fired
/// (VT guarantees each accepted frame eventually invokes the output callback),
/// then bumps the epoch so any straggler is treated as stale.
static void retire_session(struct VtDecodeSession *dec) {
    if (dec->session != NULL) {
        VTDecompressionSessionWaitForAsynchronousFrames(dec->session);
        VTDecompressionSessionInvalidate(dec->session);
        CFRelease(dec->session);
        dec->session = NULL;
    }

    // Callbacks that already ran consumed their contexts; one whose caller
    // timed out earlier may still be parked here unfreed only if VT never
    // invoked it — WaitForAsynchronousFrames normally rules that out, but
    // free any straggler so that path cannot leak.
    if (dec->pending_ctx != NULL) {
        free(dec->pending_ctx);
        dec->pending_ctx = NULL;
    }
    dec->epoch += 1;
    dec->submit_live = 0;
    // Disarm any armed submission; a straggler callback's stale sequence can
    // never match a future one because the counter only moves forward.
    dec->submit_seq = 0;
    dec->submit_next += 1;
}

static int recreate_session(struct VtDecodeSession *dec, int32_t width, int32_t height) {
    retire_session(dec);

    int32_t w = even_dim(width);
    int32_t h = even_dim(height);
    if (w <= 0 || h <= 0) {
        dec->width = 0;
        dec->height = 0;
        return 0;
    }

    dec->width = w;
    dec->height = h;

    CMFormatDescriptionRef format = NULL;
    OSStatus fmt_status = CMVideoFormatDescriptionCreate(
        kCFAllocatorDefault,
        dec->codec_type,
        w,
        h,
        NULL,
        &format);
    if (fmt_status != noErr || format == NULL) {
        return 0;
    }

    VTDecompressionOutputCallbackRecord callback = {
        .decompressionOutputCallback = vt_decode_output_callback,
        .decompressionOutputRefCon = dec,
    };

    NSDictionary *decoder_spec = @{
        (NSString *)kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder : @YES,
    };
    NSDictionary *image_attrs = @{
        (NSString *)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        (NSString *)kCVPixelBufferWidthKey : @(w),
        (NSString *)kCVPixelBufferHeightKey : @(h),
        (NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
    };

    OSStatus status = VTDecompressionSessionCreate(
        kCFAllocatorDefault,
        format,
        (__bridge CFDictionaryRef)decoder_spec,
        (__bridge CFDictionaryRef)image_attrs,
        &callback,
        &dec->session);

    if (format != NULL) {
        CFRelease(format);
    }

    return status == noErr && dec->session != NULL;
}

int vt_decode_codec_available(int32_t codec) {
    CMVideoCodecType codec_type = codec_from_id(codec);
    if (codec_type == 0) {
        return 0;
    }
    if (codec_type == kCMVideoCodecType_H264 || codec_type == kCMVideoCodecType_HEVC) {
        // These codecs need SPS/PPS (and HEVC VPS) to create a real format
        // description. A session probe with only dimensions rejects HEVC even
        // when the machine has a working hardware decoder.
        return VTIsHardwareDecodeSupported(codec_type);
    }

    CMFormatDescriptionRef format = NULL;
    if (CMVideoFormatDescriptionCreate(
            kCFAllocatorDefault, codec_type, 640, 480, NULL, &format) != noErr ||
        format == NULL) {
        return 0;
    }

    NSDictionary *decoder_spec = @{
        (NSString *)kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder : @YES,
    };
    NSDictionary *image_attrs = @{
        (NSString *)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        (NSString *)kCVPixelBufferWidthKey : @(640),
        (NSString *)kCVPixelBufferHeightKey : @(480),
    };

    VTDecompressionSessionRef probe = NULL;
    OSStatus status = VTDecompressionSessionCreate(
        kCFAllocatorDefault,
        format,
        (__bridge CFDictionaryRef)decoder_spec,
        (__bridge CFDictionaryRef)image_attrs,
        NULL,
        &probe);

    if (format != NULL) {
        CFRelease(format);
    }
    if (probe != NULL) {
        VTDecompressionSessionInvalidate(probe);
        CFRelease(probe);
    }

    return status == noErr;
}

VtDecodeSession *vt_decode_create(int32_t codec, int32_t width, int32_t height) {
    CMVideoCodecType codec_type = codec_from_id(codec);
    if (codec_type == 0) {
        return NULL;
    }

    struct VtDecodeSession *dec = (struct VtDecodeSession *)calloc(1, sizeof(struct VtDecodeSession));
    if (dec == NULL) {
        return NULL;
    }

    dec->codec_type = codec_type;
    dec->decode_sem = dispatch_semaphore_create(0);
    if (dec->decode_sem == NULL) {
        free(dec);
        return NULL;
    }

    if (width > 0 && height > 0) {
        if (codec_type == kCMVideoCodecType_H264 || codec_type == kCMVideoCodecType_HEVC) {
            dec->width = even_dim(width);
            dec->height = even_dim(height);
        } else if (!recreate_session(dec, width, height)) {
            free(dec->rgba_buffer);
            free(dec);
            return NULL;
        }
    }

    return dec;
}

void vt_decode_destroy(VtDecodeSession *session) {
    if (session == NULL) {
        return;
    }
    // Wait for any in-flight callback, then tear the session down; after this
    // no callback can touch shared out-state, so it is safe to free.
    retire_session(session);
    if (session->stream_format != NULL) {
        CFRelease(session->stream_format);
    }
    free(session->rgba_buffer);
    if (session->retained_pixel_buffer != NULL) {
        CVBufferRelease(session->retained_pixel_buffer);
    }
    free(session);
}

int vt_decode_ensure_dimensions(VtDecodeSession *session, int32_t width, int32_t height) {
    if (session == NULL) {
        return 0;
    }
    int32_t w = even_dim(width);
    int32_t h = even_dim(height);
    if (w <= 0 || h <= 0) {
        return 0;
    }
    if (session->codec_type == kCMVideoCodecType_H264 || session->codec_type == kCMVideoCodecType_HEVC) {
        if (session->width != w || session->height != h) {
            retire_session(session);
            if (session->stream_format != NULL) {
                CFRelease(session->stream_format);
                session->stream_format = NULL;
            }
            session->width = w;
            session->height = h;
        }
        return 1;
    }
    if (session->width == w && session->height == h && session->session != NULL) {
        return 1;
    }
    return recreate_session(session, w, h);
}

/// Builds a ready `CMSampleBufferRef` (one access unit, `pts_us` at 1 MHz timescale) backed by a
/// copy of `data`. Returns NULL on failure. Used by both the RGBA and zero-copy decode paths.
static CMSampleBufferRef build_sample_buffer(
    const uint8_t *data, size_t data_len, int64_t pts_us, CMFormatDescriptionRef format) {
    CMBlockBufferRef block = NULL;
    OSStatus block_status = CMBlockBufferCreateWithMemoryBlock(
        kCFAllocatorDefault,
        NULL,
        data_len,
        kCFAllocatorDefault,
        NULL,
        0,
        data_len,
        0,
        &block);
    if (block_status != kCMBlockBufferNoErr || block == NULL) {
        return NULL;
    }

    if (CMBlockBufferReplaceDataBytes(data, block, 0, data_len) != kCMBlockBufferNoErr) {
        CFRelease(block);
        return NULL;
    }

    CMSampleBufferRef sample = NULL;
    size_t sample_size = data_len;
    CMTime pts = CMTimeMake(pts_us, 1000000);
    CMSampleTimingInfo timing = {
        .duration = kCMTimeInvalid,
        .presentationTimeStamp = pts,
        .decodeTimeStamp = kCMTimeInvalid,
    };

    OSStatus sample_status = CMSampleBufferCreateReady(
        kCFAllocatorDefault,
        block,
        format,
        1,
        1,
        &timing,
        format == NULL ? 0 : 1,
        format == NULL ? NULL : &sample_size,
        &sample);
    CFRelease(block);
    if (sample_status != noErr || sample == NULL) {
        return NULL;
    }
    return sample;
}

static size_t find_start_code(const uint8_t *data, size_t len, size_t from, size_t *prefix_len) {
    for (size_t i = from; i + 2 < len; i++) {
        if (data[i] != 0 || data[i + 1] != 0) {
            continue;
        }
        if (data[i + 2] == 1) {
            *prefix_len = 3;
            return i;
        }
        if (i + 3 < len && data[i + 2] == 0 && data[i + 3] == 1) {
            *prefix_len = 4;
            return i;
        }
    }
    return SIZE_MAX;
}

static int configure_stream_format(VtDecodeSession *dec, CMFormatDescriptionRef format) {
    if (dec->stream_format != NULL && CMFormatDescriptionEqual(dec->stream_format, format) && dec->session != NULL) {
        return 1;
    }
    retire_session(dec);
    if (dec->stream_format != NULL) {
        CFRelease(dec->stream_format);
    }
    dec->stream_format = (CMFormatDescriptionRef)CFRetain(format);
    CMVideoDimensions dimensions = CMVideoFormatDescriptionGetDimensions(format);
    if (dimensions.width <= 0 || dimensions.height <= 0) {
        CFRelease(dec->stream_format);
        dec->stream_format = NULL;
        return 0;
    }
    VTDecompressionOutputCallbackRecord callback = {
        .decompressionOutputCallback = vt_decode_output_callback,
        .decompressionOutputRefCon = dec,
    };
    NSDictionary *decoder_spec = @{
        (NSString *)kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder : @YES,
    };
    NSDictionary *image_attrs = @{
        (NSString *)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        (NSString *)kCVPixelBufferWidthKey : @(dimensions.width),
        (NSString *)kCVPixelBufferHeightKey : @(dimensions.height),
        (NSString *)kCVPixelBufferIOSurfacePropertiesKey : @{},
    };
    OSStatus status = VTDecompressionSessionCreate(
        kCFAllocatorDefault,
        format,
        (__bridge CFDictionaryRef)decoder_spec,
        (__bridge CFDictionaryRef)image_attrs,
        &callback,
        &dec->session);
    if (status != noErr || dec->session == NULL) {
        CFRelease(dec->stream_format);
        dec->stream_format = NULL;
        return 0;
    }
    return 1;
}

/// Sunshine sends Annex-B NAL units. Core Media expects length-prefixed NALs
/// and a format description built from SPS/PPS (plus VPS for HEVC).
static CMSampleBufferRef prepare_sample(
    VtDecodeSession *dec, const uint8_t *data, size_t data_len, int64_t pts_us) {
    if (dec->codec_type != kCMVideoCodecType_H264 && dec->codec_type != kCMVideoCodecType_HEVC) {
        return build_sample_buffer(data, data_len, pts_us, NULL);
    }
    if (data_len > 8 * 1024 * 1024) {
        return NULL;
    }
    @autoreleasepool {
        size_t prefix_len = 0;
        size_t start = find_start_code(data, data_len, 0, &prefix_len);
        if (start == SIZE_MAX) {
            return NULL;
        }
        NSMutableData *length_prefixed = [NSMutableData dataWithCapacity:data_len + 1024];
        const uint8_t *params[3] = {NULL, NULL, NULL};
        size_t param_sizes[3] = {0, 0, 0};
        size_t nal_count = 0;
        while (start != SIZE_MAX && nal_count < 1024) {
            size_t payload_start = start + prefix_len;
            size_t next_prefix_len = 0;
            size_t next = find_start_code(data, data_len, payload_start, &next_prefix_len);
            size_t end = next == SIZE_MAX ? data_len : next;
            if (end > payload_start) {
                size_t nal_len = end - payload_start;
                if (nal_len > UINT32_MAX) {
                    return NULL;
                }
                const uint8_t *nal = data + payload_start;
                uint8_t type = dec->codec_type == kCMVideoCodecType_H264 ? (nal[0] & 31) : ((nal[0] >> 1) & 63);
                int param_index = -1;
                if (dec->codec_type == kCMVideoCodecType_H264) {
                    if (type == 7) param_index = 0;
                    if (type == 8) param_index = 1;
                } else {
                    if (type == 32) param_index = 0;
                    if (type == 33) param_index = 1;
                    if (type == 34) param_index = 2;
                }
                if (param_index >= 0) {
                    params[param_index] = nal;
                    param_sizes[param_index] = nal_len;
                }
                uint32_t size = (uint32_t)nal_len;
                uint8_t length[4] = {(uint8_t)(size >> 24), (uint8_t)(size >> 16),
                                     (uint8_t)(size >> 8), (uint8_t)size};
                [length_prefixed appendBytes:length length:sizeof length];
                [length_prefixed appendBytes:nal length:nal_len];
                nal_count++;
            }
            start = next;
            prefix_len = next_prefix_len;
        }
        if (nal_count == 0 || start != SIZE_MAX) {
            return NULL;
        }
        CMFormatDescriptionRef candidate = NULL;
        OSStatus status = -1;
        if (dec->codec_type == kCMVideoCodecType_H264 && params[0] != NULL && params[1] != NULL) {
            status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                kCFAllocatorDefault, 2, params, param_sizes, 4, &candidate);
        } else if (dec->codec_type == kCMVideoCodecType_HEVC && params[1] != NULL && params[2] != NULL) {
            const uint8_t *sets[3] = {params[0], params[1], params[2]};
            size_t sizes[3] = {param_sizes[0], param_sizes[1], param_sizes[2]};
            size_t count = params[0] == NULL ? 2 : 3;
            status = CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                kCFAllocatorDefault, count, sets + (3 - count), sizes + (3 - count), 4, NULL, &candidate);
        }
        int has_parameter_sets = params[0] != NULL || params[1] != NULL || params[2] != NULL;
        if (has_parameter_sets && (status != noErr || candidate == NULL)) {
            if (candidate != NULL) CFRelease(candidate);
            retire_session(dec);
            if (dec->stream_format != NULL) {
                CFRelease(dec->stream_format);
                dec->stream_format = NULL;
            }
            return NULL;
        }
        if (candidate != NULL) {
            int configured = configure_stream_format(dec, candidate);
            CFRelease(candidate);
            if (!configured) {
                return NULL;
            }
        }
        if (dec->stream_format == NULL || dec->session == NULL) {
            return NULL;
        }
        return build_sample_buffer(
            (const uint8_t *)length_prefixed.bytes, length_prefixed.length, pts_us, dec->stream_format);
    }
}

int vt_decode_frame(
    VtDecodeSession *session,
    const uint8_t *data,
    size_t data_len,
    int64_t pts_us,
    int keyframe,
    uint8_t **out_rgba,
    size_t *out_len,
    int32_t *out_width,
    int32_t *out_height,
    int64_t *out_pts_us) {
    if (session == NULL || data == NULL || data_len == 0 || out_rgba == NULL || out_len == NULL ||
        out_width == NULL || out_height == NULL || out_pts_us == NULL) {
        return 0;
    }

    session->zero_copy = 0;
    *out_rgba = NULL;
    *out_len = 0;
    session->has_frame = 0;

    CMSampleBufferRef sample = prepare_sample(session, data, data_len, pts_us);
    if (sample == NULL || session->session == NULL) {
        if (sample != NULL) CFRelease(sample);
        return 0;
    }

    // Drain signals from callbacks whose caller already timed out so a late
    // frame cannot satisfy THIS call's wait.
    drain_stale_signals(session->decode_sem);

    struct VtDecodeFrameContext *ctx = (struct VtDecodeFrameContext *)malloc(sizeof *ctx);
    if (ctx == NULL) {
        CFRelease(sample);
        return 0;
    }
    ctx->dec = session;
    ctx->epoch = session->epoch;
    ctx->submit_seq = ++session->submit_next;

    // Arm the handoff only after draining stale signals, so a late callback
    // from a prior timed-out submission cannot be confused with this one.
    session->submit_live = 1;
    session->submit_seq = ctx->submit_seq;
    session->pending_ctx = ctx;

    VTDecodeFrameFlags flags = keyframe ? 0 : kVTDecodeFrame_EnableAsynchronousDecompression;
    OSStatus decode_status = VTDecompressionSessionDecodeFrame(
        session->session,
        sample,
        flags,
        ctx,
        NULL);
    CFRelease(sample);
    if (decode_status != noErr) {
        // Submission rejected: the callback will never fire, so disarm and
        // free the context here.
        session->submit_live = 0;
        session->submit_seq = 0;
        session->pending_ctx = NULL;
        free(ctx);
        return -1;
    }

    dispatch_time_t timeout = dispatch_time(DISPATCH_TIME_NOW, 16 * NSEC_PER_MSEC);
    int signaled = dispatch_semaphore_wait(session->decode_sem, timeout) == 0;

    // Only this frame's callback publishes out-state (submit_seq/epoch guard).
    // A caller that times out disarms the submission so a late old-frame
    // callback can never publish into a newer submission's slot.
    if (!signaled) {
        session->submit_live = 0;
        session->submit_seq = 0;
        return 0;
    }
    if (!session->has_frame || session->rgba_buffer == NULL || session->rgba_len == 0) {
        return 0;
    }

    uint8_t *copy = (uint8_t *)malloc(session->rgba_len);
    if (copy == NULL) {
        return 0;
    }
    memcpy(copy, session->rgba_buffer, session->rgba_len);

    *out_rgba = copy;
    *out_len = session->rgba_len;
    *out_width = session->out_width;
    *out_height = session->out_height;
    *out_pts_us = session->out_pts_us;
    return 1;
}

void vt_decode_free_buffer(uint8_t *data) {
    free(data);
}

int vt_decode_frame_zero_copy(
    VtDecodeSession *session,
    const uint8_t *data,
    size_t data_len,
    int64_t pts_us,
    int keyframe,
    void **out_pixel_buffer,
    int32_t *out_width,
    int32_t *out_height,
    int64_t *out_pts_us) {
    if (session == NULL || data == NULL || data_len == 0 || out_pixel_buffer == NULL ||
        out_width == NULL || out_height == NULL || out_pts_us == NULL) {
        return 0;
    }

    *out_pixel_buffer = NULL;
    session->zero_copy = 1;
    session->has_frame = 0;

    CMSampleBufferRef sample = prepare_sample(session, data, data_len, pts_us);
    if (sample == NULL || session->session == NULL) {
        if (sample != NULL) CFRelease(sample);
        return 0;
    }

    // Drain signals from callbacks whose caller already timed out so a late
    // frame cannot satisfy THIS call's wait.
    drain_stale_signals(session->decode_sem);

    struct VtDecodeFrameContext *ctx = (struct VtDecodeFrameContext *)malloc(sizeof *ctx);
    if (ctx == NULL) {
        CFRelease(sample);
        return 0;
    }
    ctx->dec = session;
    ctx->epoch = session->epoch;
    ctx->submit_seq = ++session->submit_next;

    // Arm the handoff only after draining stale signals, so a late callback
    // from a prior timed-out submission cannot be confused with this one.
    session->submit_live = 1;
    session->submit_seq = ctx->submit_seq;
    session->pending_ctx = ctx;

    VTDecodeFrameFlags flags = keyframe ? 0 : kVTDecodeFrame_EnableAsynchronousDecompression;
    OSStatus decode_status = VTDecompressionSessionDecodeFrame(
        session->session,
        sample,
        flags,
        ctx,
        NULL);
    CFRelease(sample);

    if (decode_status != noErr) {
        // Submission rejected: the callback will never fire, so disarm and
        // free the context here.
        session->submit_live = 0;
        session->submit_seq = 0;
        session->pending_ctx = NULL;
        free(ctx);
        return -1;
    }

    dispatch_time_t timeout = dispatch_time(DISPATCH_TIME_NOW, 16 * NSEC_PER_MSEC);
    int signaled = dispatch_semaphore_wait(session->decode_sem, timeout) == 0;

    // Only this frame's callback publishes out-state (submit_seq/epoch guard).
    // A caller that times out disarms the submission so a late old-frame
    // callback can never publish into a newer submission's slot.
    if (!signaled) {
        session->submit_live = 0;
        session->submit_seq = 0;
        return 0;
    }
    if (!session->has_frame || session->retained_pixel_buffer == NULL) {
        return 0;
    }
    // Transfer ownership of the retained pixel buffer to the caller (must release it).
    *out_pixel_buffer = session->retained_pixel_buffer;
    session->retained_pixel_buffer = NULL;
    *out_width = session->out_width;
    *out_height = session->out_height;
    *out_pts_us = session->out_pts_us;
    return 1;
}

void vt_decode_release_pixel_buffer(void *pixel_buffer) {
    if (pixel_buffer != NULL) {
        CVBufferRelease((CVImageBufferRef)pixel_buffer);
    }
}

int vt_copy_pixel_buffer_rgba(
    void *pixel_buffer,
    uint8_t **out_rgba,
    size_t *out_len,
    int32_t *out_width,
    int32_t *out_height) {
    if (pixel_buffer == NULL || out_rgba == NULL || out_len == NULL || out_width == NULL ||
        out_height == NULL) {
        return 0;
    }
    *out_rgba = NULL;
    *out_len = 0;
    CVPixelBufferRef buffer = (CVPixelBufferRef)pixel_buffer;
    CVPixelBufferLockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly);
    const uint8_t *base = (const uint8_t *)CVPixelBufferGetBaseAddress(buffer);
    if (base == NULL) {
        CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly);
        return 0;
    }
    int32_t frame_width = (int32_t)CVPixelBufferGetWidth(buffer);
    int32_t frame_height = (int32_t)CVPixelBufferGetHeight(buffer);
    size_t bytes_per_row = CVPixelBufferGetBytesPerRow(buffer);
    if (frame_width <= 0 || frame_height <= 0) {
        CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly);
        return 0;
    }
    size_t needed = (size_t)frame_width * (size_t)frame_height * 4;
    uint8_t *copy = (uint8_t *)malloc(needed);
    if (copy == NULL) {
        CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly);
        return 0;
    }
    bgra_to_rgba(base, bytes_per_row, copy, frame_width, frame_height);
    CVPixelBufferUnlockBaseAddress(buffer, kCVPixelBufferLock_ReadOnly);
    *out_rgba = copy;
    *out_len = needed;
    *out_width = frame_width;
    *out_height = frame_height;
    return 1;
}
