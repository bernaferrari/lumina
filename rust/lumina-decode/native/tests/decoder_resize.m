// Exercise the actual VideoToolbox output callback with decoded pixel buffers.
#import "../vt_decode_bridge.m"
#include <assert.h>
#include <stdio.h>

int main(void) {
    @autoreleasepool {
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
        puts("VideoToolbox resize output: exact RGBA length and pixels verified");
    }
    return 0;
}
