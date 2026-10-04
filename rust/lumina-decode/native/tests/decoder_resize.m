// Exercise the actual VideoToolbox output callback with decoded pixel buffers.
#import "../vt_decode_bridge.m"
#include <assert.h>
#include <stdio.h>

static void assert_callback_timestamp(CMTime timestamp, int64_t expected, int zero_copy) {
    struct VtDecodeSession dec = {0};
    dec.decode_sem = dispatch_semaphore_create(0);
    dec.zero_copy = zero_copy;
    CVPixelBufferRef image = NULL;
    assert(CVPixelBufferCreate(kCFAllocatorDefault, 16, 16,
        kCVPixelFormatType_32BGRA, NULL, &image) == kCVReturnSuccess);
    struct VtDecodeFrameContext *ctx = calloc(1, sizeof(*ctx));
    assert(ctx != NULL);
    ctx->dec = &dec;
    ctx->submit_seq = ++dec.submit_next;
    dec.submit_seq = ctx->submit_seq;
    dec.pending_ctx = ctx;
    vt_decode_output_callback(NULL, ctx, noErr, 0, image, timestamp, kCMTimeInvalid);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
    assert(dec.has_frame);
    if (dec.out_pts_us != expected) {
        fprintf(stderr, "VT timestamp path=%s value=%lld scale=%d: got %lld, expected %lld\n",
            zero_copy ? "zero-copy" : "RGBA", (long long)timestamp.value, timestamp.timescale,
            (long long)dec.out_pts_us, (long long)expected);
        abort();
    }
    CVBufferRelease(dec.retained_pixel_buffer);
    CVPixelBufferRelease(image);
    free(dec.rgba_buffer);
    dispatch_release(dec.decode_sem);
}

static void assert_stale_callback_cannot_wake_current(int zero_copy, int stale_epoch) {
    struct VtDecodeSession dec = {0};
    dec.decode_sem = dispatch_semaphore_create(0);
    dec.zero_copy = zero_copy;
    dec.epoch = 1;
    dec.submit_next = 2;
    dec.submit_seq = 2;
    dec.submit_live = 1;

    CVPixelBufferRef image = NULL;
    assert(CVPixelBufferCreate(kCFAllocatorDefault, 16, 16,
        kCVPixelFormatType_32BGRA, NULL, &image) == kCVReturnSuccess);
    assert(CVPixelBufferLockBaseAddress(image, 0) == kCVReturnSuccess);
    uint8_t *base = CVPixelBufferGetBaseAddress(image);
    const size_t stride = CVPixelBufferGetBytesPerRow(image);
    for (int y = 0; y < 16; y++) {
        for (int x = 0; x < 16; x++) {
            uint8_t *pixel = base + y * stride + x * 4;
            pixel[0] = 17; pixel[1] = 45; pixel[2] = 200; pixel[3] = 255;
        }
    }
    assert(CVPixelBufferUnlockBaseAddress(image, 0) == kCVReturnSuccess);

    struct VtDecodeFrameContext *current = calloc(1, sizeof(*current));
    struct VtDecodeFrameContext *stale = calloc(1, sizeof(*stale));
    assert(current != NULL && stale != NULL);
    current->dec = &dec;
    current->epoch = dec.epoch;
    current->submit_seq = dec.submit_seq;
    dec.pending_ctx = current;
    stale->dec = &dec;
    stale->epoch = stale_epoch ? 0 : dec.epoch;
    stale->submit_seq = stale_epoch ? dec.submit_seq : 1;

    // B has armed after draining earlier signals. A now completes late;
    // invoke the actual callback and semaphore used by both decode paths.
    vt_decode_output_callback(NULL, stale, noErr, 0, image,
        CMTimeMake(1000, 1000000), kCMTimeInvalid);
    if (dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0) {
        fprintf(stderr, "Stale VT %s callback woke the current %s submission\n",
            stale_epoch ? "epoch" : "sequence", zero_copy ? "zero-copy" : "RGBA");
        abort();
    }
    assert(dec.submit_live && dec.submit_seq == 2 && dec.epoch == 1);
    assert(dec.pending_ctx == current);
    assert(!dec.has_frame && dec.retained_pixel_buffer == NULL && dec.rgba_buffer == NULL);

    vt_decode_output_callback(NULL, current, noErr, 0, image,
        CMTimeMake(2000, 1000000), kCMTimeInvalid);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) != 0);
    assert(!dec.submit_live && dec.pending_ctx == NULL);
    assert(dec.has_frame && dec.out_pts_us == 2000);
    assert(dec.out_width == 16 && dec.out_height == 16);
    assert(dec.retained_pixel_buffer == image);
    if (!zero_copy) {
        assert(dec.rgba_len == 16 * 16 * 4);
        assert(dec.rgba_buffer[0] == 200 && dec.rgba_buffer[1] == 45);
        assert(dec.rgba_buffer[2] == 17 && dec.rgba_buffer[3] == 255);
    }

    // Each callback consumes its own context; B clears only B's pending slot.
    CVBufferRelease(dec.retained_pixel_buffer);
    CVPixelBufferRelease(image);
    free(dec.rgba_buffer);
    dispatch_release(dec.decode_sem);
}

static void assert_current_failed_callback_wakes_once(void) {
    struct VtDecodeSession dec = {0};
    dec.decode_sem = dispatch_semaphore_create(0);
    struct VtDecodeFrameContext *ctx = calloc(1, sizeof(*ctx));
    assert(ctx != NULL);
    ctx->dec = &dec;
    ctx->submit_seq = ++dec.submit_next;
    dec.submit_seq = ctx->submit_seq;
    dec.submit_live = 1;
    dec.pending_ctx = ctx;
    vt_decode_output_callback(NULL, ctx, -1, 0, NULL, kCMTimeInvalid, kCMTimeInvalid);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) != 0);
    assert(!dec.has_frame && !dec.submit_live && dec.pending_ctx == NULL);
    dispatch_release(dec.decode_sem);
}

int main(void) {
    @autoreleasepool {
        assert_current_failed_callback_wakes_once();
        for (int zero_copy = 0; zero_copy <= 1; zero_copy++) {
            assert_stale_callback_cannot_wake_current(zero_copy, 0);
            assert_stale_callback_cannot_wake_current(zero_copy, 1);
            // Epoch microseconds overflow a signed64 intermediate multiplied by1e6.
            assert_callback_timestamp(CMTimeMake(INT64_C(1791094078472692), 1000000),
                INT64_C(1791094078472692), zero_copy);
            assert_callback_timestamp(CMTimeMake(INT64_MAX, 1000000), INT64_MAX, zero_copy);
            assert_callback_timestamp(CMTimeMake(INT64_C(1791094078472692), 1000000000),
                INT64_C(1791094078472), zero_copy);
            assert_callback_timestamp(CMTimeMake(1, 60), 16666, zero_copy);
            assert_callback_timestamp(CMTimeMake(0, 1), 0, zero_copy);
            // Invalid/range errors use a negative sentinel: Rust keeps the submitted PTS.
            assert_callback_timestamp(kCMTimeInvalid, -1, zero_copy);
            assert_callback_timestamp(kCMTimeIndefinite, -1, zero_copy);
            assert_callback_timestamp(kCMTimePositiveInfinity, -1, zero_copy);
            assert_callback_timestamp(CMTimeMake(-1, 1000000), -1, zero_copy);
            assert_callback_timestamp(CMTimeMake(INT64_MAX, 1), -1, zero_copy);
        }
        struct VtDecodeSession dec = {0};
        dec.decode_sem = dispatch_semaphore_create(0);
        const int widths[] = {1920, 640, 960, 1280, 1920, 640};
        const int heights[] = {1080, 360, 540, 720, 1080, 360};
        uint8_t *allocation = NULL;
        for (int i = 0; i < 6; i++) {
            CVPixelBufferRef image = NULL;
            assert(CVPixelBufferCreate(kCFAllocatorDefault, widths[i], heights[i],
                kCVPixelFormatType_32BGRA, NULL, &image) == kCVReturnSuccess);
            CVPixelBufferLockBaseAddress(image, 0);
            uint8_t *base = CVPixelBufferGetBaseAddress(image);
            const size_t stride = CVPixelBufferGetBytesPerRow(image);
            for (int y = 0; y < heights[i]; y++) {
                for (int x = 0; x < widths[i]; x++) {
                    uint8_t *pixel = base + y * stride + x * 4;
                    pixel[0] = 13; pixel[1] = 27; pixel[2] = 199; pixel[3] = 255;
                }
            }
            CVPixelBufferUnlockBaseAddress(image, 0);
            struct VtDecodeFrameContext *ctx = calloc(1, sizeof(*ctx));
            assert(ctx != NULL);
            ctx->dec = &dec;
            ctx->submit_seq = ++dec.submit_next;
            dec.submit_seq = ctx->submit_seq;
            dec.pending_ctx = ctx;
            dec.has_frame = 0;
            vt_decode_output_callback(NULL, ctx, noErr, 0, image,
                CMTimeMake(i + 1, 60), kCMTimeInvalid);
            assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
            assert(dec.has_frame && dec.out_width == widths[i] && dec.out_height == heights[i]);
            if (i == 0) allocation = dec.rgba_buffer;
            assert(dec.rgba_buffer == allocation); // Smaller frames reuse allocation without reporting its full capacity.
            const size_t expected = (size_t)widths[i] * heights[i] * 4;
            if (dec.rgba_len != expected) {
                fprintf(stderr, "Decoded %dx%d has %zu bytes; expected %zu\n",
                    widths[i], heights[i], dec.rgba_len, expected);
                return 1;
            }
            for (size_t pixel = 0; pixel < expected; pixel += 4) {
                assert(dec.rgba_buffer[pixel] == 199 && dec.rgba_buffer[pixel + 1] == 27);
                assert(dec.rgba_buffer[pixel + 2] == 13 && dec.rgba_buffer[pixel + 3] == 255);
            }
            CVPixelBufferRelease(image);
        }
        CVBufferRelease(dec.retained_pixel_buffer);
        free(dec.rgba_buffer);
        dispatch_release(dec.decode_sem);
        puts("VideoToolbox output: epoch timestamps in both paths, exact resized RGBA length and pixels verified");
    }
    return 0;
}
