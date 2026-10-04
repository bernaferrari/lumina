// Exercise the actual VideoToolbox output callback with decoded pixel buffers.
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
static void pause_before_publication(uint64_t sequence);
static void record_context_release(uint64_t sequence);
static void pause_after_wait(uint64_t sequence);
#define LUMINA_VT_BEFORE_PUBLICATION(dec, sequence, epoch) pause_before_publication(sequence)
#define LUMINA_VT_CONTEXT_RELEASE(sequence) record_context_release(sequence)
#define LUMINA_VT_AFTER_WAIT(sequence) pause_after_wait(sequence)
#import "../vt_decode_bridge.m"
#include <assert.h>
#include <stdio.h>
#include <unistd.h>

static _Atomic(uint64_t) paused_sequence;
static dispatch_semaphore_t publication_entered;
static dispatch_semaphore_t publication_resume;
static _Atomic(unsigned) context_releases[32];
static _Atomic(uint64_t) paused_wait_sequence;
static dispatch_semaphore_t wait_entered;
static dispatch_semaphore_t wait_resume;

static void pause_before_publication(uint64_t sequence) {
    if (sequence != atomic_load(&paused_sequence) || sequence == 0) return;
    dispatch_semaphore_signal(publication_entered);
    assert(dispatch_semaphore_wait(publication_resume,
        dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0);
}

struct CallbackInvocation {
    struct VtDecodeFrameContext *context;
    CVPixelBufferRef image;
    int64_t pts_us;
    OSStatus status;
};

static void *invoke_callback(void *argument) {
    struct CallbackInvocation *call = argument;
    vt_decode_output_callback(NULL, call->context, call->status, 0, call->image,
        CMTimeMake(call->pts_us, 1000000), kCMTimeInvalid);
    return NULL;
}

static void record_context_release(uint64_t sequence) {
    if (sequence < 32) atomic_fetch_add(&context_releases[sequence], 1);
}

static void reset_context_releases(void) {
    for (int i = 0; i < 32; i++) atomic_store(&context_releases[i], 0);
}

static void pause_after_wait(uint64_t sequence) {
    if (sequence != atomic_load(&paused_wait_sequence) || sequence == 0) return;
    dispatch_semaphore_signal(wait_entered);
    assert(dispatch_semaphore_wait(wait_resume,
        dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0);
}

static void release_barrier(dispatch_semaphore_t barrier) {
#if !__has_feature(objc_arc)
    dispatch_release(barrier);
#else
    (void)barrier;
#endif
}

struct PixelOwner { _Atomic(unsigned) releases; };

static void release_pixels(void *owner, const void *bytes) {
    free((void *)bytes);
    atomic_fetch_add(&((struct PixelOwner *)owner)->releases, 1);
}

static CVPixelBufferRef tracked_image(struct PixelOwner *owner, int width, int height, uint8_t red) {
    const size_t stride = (size_t)width * 4;
    uint8_t *bytes = malloc(stride * height);
    assert(bytes != NULL);
    for (int y = 0; y < height; y++) {
        for (int x = 0; x < width; x++) {
            uint8_t *pixel = bytes + y * stride + x * 4;
            pixel[0] = 17; pixel[1] = 45; pixel[2] = red; pixel[3] = 255;
        }
    }
    CVPixelBufferRef image = NULL;
    assert(CVPixelBufferCreateWithBytes(kCFAllocatorDefault, width, height,
        kCVPixelFormatType_32BGRA, bytes, stride, release_pixels, owner, NULL,
        &image) == kCVReturnSuccess);
    return image;
}

static void assert_output_pixels(struct VtDecodeSession *dec,
    const struct VtDecodeOutput *output, int zero_copy, int width, int height, uint8_t red) {
    assert(output->width == width && output->height == height);
    if (zero_copy) {
        assert(CVPixelBufferLockBaseAddress(output->image, kCVPixelBufferLock_ReadOnly) == kCVReturnSuccess);
        const uint8_t *bytes = CVPixelBufferGetBaseAddress(output->image);
        const size_t stride = CVPixelBufferGetBytesPerRow(output->image);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                const uint8_t *pixel = bytes + y * stride + x * 4;
                assert(pixel[0] == 17 && pixel[1] == 45 && pixel[2] == red && pixel[3] == 255);
            }
        }
        CVPixelBufferUnlockBaseAddress(output->image, kCVPixelBufferLock_ReadOnly);
    } else {
        uint8_t *pixels = NULL;
        size_t length = 0;
        assert(copy_output_rgba(dec, output, &pixels, &length));
        assert(length == (size_t)width * height * 4);
        for (size_t pixel = 0; pixel < length; pixel += 4) {
            assert(pixels[pixel] == red && pixels[pixel + 1] == 45);
            assert(pixels[pixel + 2] == 17 && pixels[pixel + 3] == 255);
        }
        vt_decode_free_buffer(pixels);
    }
}

// One serialized caller times out A and arms B while VT's A callback is
// parked between initial eligibility and its actual publication transaction.
static void assert_admitted_callback_cannot_publish_after_replacement(
    int zero_copy, int retire_epoch, int finish_b_first, int failure) {
    struct VtDecodeSession dec = {0};
    assert(initialize_handoff(&dec));
    reset_context_releases();
    struct PixelOwner first_owner = {0}, second_owner = {0};
    CVPixelBufferRef first_image = tracked_image(&first_owner, 16, 16, 111);
    CVPixelBufferRef second_image = tracked_image(&second_owner, 32, 16, 200);
    struct VtDecodeFrameContext *first = arm_submission(&dec);
    assert(first != NULL);
    const uint64_t sequence = first->submit_seq;
    const uint32_t epoch = first->epoch;
    publication_entered = dispatch_semaphore_create(0);
    publication_resume = dispatch_semaphore_create(0);
    atomic_store(&paused_sequence, sequence);
    struct CallbackInvocation call = {first, first_image, 1000, noErr};
    pthread_t thread;
    assert(pthread_create(&thread, NULL, invoke_callback, &call) == 0);
    assert(dispatch_semaphore_wait(publication_entered,
        dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0);
    struct VtDecodeOutput output = {0};
    assert(finish_submission(&dec, sequence, epoch,
        dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_MSEC), &output) == 0);
    assert(output.image == NULL && atomic_load(&context_releases[sequence]) == 0);
    if (retire_epoch) begin_retirement(&dec);
    struct VtDecodeFrameContext *second = arm_submission(&dec);
    assert(second != NULL);
    const uint64_t replacement_sequence = second->submit_seq;
    const uint32_t replacement_epoch = second->epoch;
    if (finish_b_first) {
        vt_decode_output_callback(NULL, second, noErr, 0, second_image,
            CMTimeMake(2000, 1000000), kCMTimeInvalid);
        assert(finish_submission(&dec, replacement_sequence, replacement_epoch,
            DISPATCH_TIME_NOW, &output) == 1);
        assert(output.pts_us == 2000 && output.image == second_image);
        assert_output_pixels(&dec, &output, zero_copy, 32, 16, 200);
        CVPixelBufferRelease(second_image);
        assert(atomic_load(&second_owner.releases) == 0);
    }
    atomic_store(&paused_sequence, 0);
    dispatch_semaphore_signal(publication_resume);
    assert(pthread_join(thread, NULL) == 0);
    if (dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0) {
        fprintf(stderr, "Admitted old callback woke replacement %s submission\n",
            zero_copy ? "zero-copy" : "RGBA");
        abort();
    }
    assert(atomic_load(&context_releases[sequence]) == 1);
    CVPixelBufferRelease(first_image);
    assert(atomic_load(&first_owner.releases) == 1);
    if (!finish_b_first) {
        assert(dec.submit_seq == replacement_sequence && dec.pending_ctx == second);
        assert(dec.completed_seq == 0 && dec.retained_pixel_buffer == NULL);
        assert(atomic_load(&context_releases[replacement_sequence]) == 0);
        vt_decode_output_callback(NULL, second, failure == 1 ? -1 : noErr, 0,
            failure == 2 ? NULL : second_image, CMTimeMake(2000, 1000000), kCMTimeInvalid);
        assert(finish_submission(&dec, replacement_sequence, replacement_epoch,
            DISPATCH_TIME_NOW, &output) == (failure == 0));
        CVPixelBufferRelease(second_image);
        if (failure == 0) {
            assert(output.pts_us == 2000 && output.image == second_image);
            assert(atomic_load(&second_owner.releases) == 0);
        } else {
            assert(output.image == NULL && atomic_load(&second_owner.releases) == 1);
        }
    }
    assert(dec.submit_seq == 0 && dec.completed_seq == 0 && dec.pending_ctx == NULL);
    assert(atomic_load(&context_releases[replacement_sequence]) == 1);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) != 0);
    if (output.image != NULL) {
        assert_output_pixels(&dec, &output, zero_copy, 32, 16, 200);
        CVBufferRelease(output.image);
        assert(atomic_load(&second_owner.releases) == 1);
    }
    // All manually invoked callbacks have joined before this fixture retires
    // its session; actual VT draining remains in production retire_session.
    retire_session(&dec);
    free(dec.rgba_buffer);
    destroy_handoff(&dec);
    release_barrier(publication_entered);
    publication_entered = NULL;
    release_barrier(publication_resume);
    publication_resume = NULL;
}

struct FinishInvocation {
    struct VtDecodeSession *decoder;
    uint64_t sequence;
    uint32_t epoch;
    int result;
    struct VtDecodeOutput output;
};

static void *invoke_finish(void *argument) {
    struct FinishInvocation *call = argument;
    call->result = finish_submission(call->decoder, call->sequence, call->epoch,
        dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_MSEC), &call->output);
    return NULL;
}

static void assert_committed_completion_wins_at_expired_deadline(int zero_copy) {
    struct VtDecodeSession dec = {0};
    assert(initialize_handoff(&dec));
    reset_context_releases();
    struct PixelOwner owner = {0};
    CVPixelBufferRef image = tracked_image(&owner, 16, 16, 200);
    struct VtDecodeFrameContext *context = arm_submission(&dec);
    assert(context != NULL);
    struct FinishInvocation call = {&dec, context->submit_seq, context->epoch, 0, {0}};
    wait_entered = dispatch_semaphore_create(0);
    wait_resume = dispatch_semaphore_create(0);
    atomic_store(&paused_wait_sequence, call.sequence);
    pthread_t thread;
    assert(pthread_create(&thread, NULL, invoke_finish, &call) == 0);
    assert(dispatch_semaphore_wait(wait_entered,
        dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC)) == 0);
    vt_decode_output_callback(NULL, context, noErr, 0, image,
        CMTimeMake(2000, 1000000), kCMTimeInvalid);
    atomic_store(&paused_wait_sequence, 0);
    dispatch_semaphore_signal(wait_resume);
    assert(pthread_join(thread, NULL) == 0);
    assert(call.result == 1 && call.output.pts_us == 2000 && call.output.image == image);
    assert_output_pixels(&dec, &call.output, zero_copy, 16, 16, 200);
    CVBufferRelease(call.output.image);
    CVPixelBufferRelease(image);
    assert(atomic_load(&owner.releases) == 1 && atomic_load(&context_releases[call.sequence]) == 1);
    struct VtDecodeFrameContext *replacement = arm_submission(&dec);
    assert(replacement != NULL);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) != 0);
    const uint64_t replacement_sequence = replacement->submit_seq;
    reject_submission(&dec, replacement, replacement_sequence, replacement->epoch);
    assert(atomic_load(&context_releases[replacement_sequence]) == 1 && dec.pending_ctx == NULL);
    free(dec.rgba_buffer);
    destroy_handoff(&dec);
    release_barrier(wait_entered);
    wait_entered = NULL;
    release_barrier(wait_resume);
    wait_resume = NULL;
}

static void assert_retirement_and_replacement_release_unclaimed_output(void) {
    for (int replace = 0; replace <= 1; replace++) {
        reset_context_releases();
        struct VtDecodeSession *dec = vt_decode_create(3, 0, 0);
        assert(dec != NULL);
        struct PixelOwner owner = {0};
        CVPixelBufferRef image = tracked_image(&owner, 16, 16, 200);
        struct VtDecodeFrameContext *context = arm_submission(dec);
        assert(context != NULL);
        const uint64_t first_sequence = context->submit_seq;
        vt_decode_output_callback(NULL, context, noErr, 0, image,
            CMTimeMake(2000, 1000000), kCMTimeInvalid);
        CVPixelBufferRelease(image);
        assert(atomic_load(&owner.releases) == 0);
        uint64_t orphan_sequence = 0;
        if (replace) {
            struct VtDecodeFrameContext *orphan = arm_submission(dec);
            assert(orphan != NULL);
            orphan_sequence = orphan->submit_seq;
            assert(atomic_load(&owner.releases) == 1);
            // This fixture never gives the new context to VT. Destroy's
            // post-drain orphan branch must reclaim it without a callback.
        }
        vt_decode_destroy(dec);
        assert(atomic_load(&owner.releases) == 1);
        assert(atomic_load(&context_releases[first_sequence]) == 1);
        if (replace) assert(atomic_load(&context_releases[orphan_sequence]) == 1);
    }
}

static void assert_callback_timestamp(CMTime timestamp, int64_t expected, int zero_copy) {
    struct VtDecodeSession dec = {0};
    assert(initialize_handoff(&dec));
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
    assert(dec.completed_seq == dec.submit_seq);
    if (dec.out_pts_us != expected) {
        fprintf(stderr, "VT timestamp path=%s value=%lld scale=%d: got %lld, expected %lld\n",
            zero_copy ? "zero-copy" : "RGBA", (long long)timestamp.value, timestamp.timescale,
            (long long)dec.out_pts_us, (long long)expected);
        abort();
    }
    struct VtDecodeOutput output = {0};
    assert(finish_submission(&dec, dec.submit_seq, dec.epoch, DISPATCH_TIME_NOW, &output));
    assert(output.pts_us == expected);
    if (!zero_copy) {
        uint8_t *pixels = NULL;
        size_t length = 0;
        assert(copy_output_rgba(&dec, &output, &pixels, &length));
        assert(length == 16 * 16 * 4);
        vt_decode_free_buffer(pixels);
    }
    CVBufferRelease(output.image);
    CVPixelBufferRelease(image);
    free(dec.rgba_buffer);
    destroy_handoff(&dec);
}

static void assert_stale_callback_cannot_wake_current(int zero_copy, int stale_epoch) {
    struct VtDecodeSession dec = {0};
    assert(initialize_handoff(&dec));
    dec.epoch = 1;
    dec.submit_next = 2;
    dec.submit_seq = 2;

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
    assert(dec.completed_seq == 0 && dec.submit_seq == 2 && dec.epoch == 1);
    assert(dec.pending_ctx == current);
    assert(dec.completed_seq == 0 && dec.retained_pixel_buffer == NULL && dec.rgba_buffer == NULL);

    vt_decode_output_callback(NULL, current, noErr, 0, image,
        CMTimeMake(2000, 1000000), kCMTimeInvalid);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) != 0);
    assert(dec.completed_seq == dec.submit_seq && dec.pending_ctx == NULL);
    assert(dec.completed_seq == dec.submit_seq && dec.out_pts_us == 2000);
    assert(dec.out_width == 16 && dec.out_height == 16);
    assert(dec.retained_pixel_buffer == image);
    struct VtDecodeOutput output = {0};
    assert(finish_submission(&dec, dec.submit_seq, dec.epoch, DISPATCH_TIME_NOW, &output));
    assert(output.pts_us == 2000 && output.image == image);
    if (!zero_copy) {
        uint8_t *pixels = NULL;
        size_t length = 0;
        assert(copy_output_rgba(&dec, &output, &pixels, &length));
        assert(length == 16 * 16 * 4);
        assert(dec.rgba_len == 16 * 16 * 4);
        assert(dec.rgba_buffer[0] == 200 && dec.rgba_buffer[1] == 45);
        assert(dec.rgba_buffer[2] == 17 && dec.rgba_buffer[3] == 255);
        assert(memcmp(pixels, dec.rgba_buffer, length) == 0);
        vt_decode_free_buffer(pixels);
    }

    // Each callback consumes its own context; B clears only B's pending slot.
    CVBufferRelease(output.image);
    CVPixelBufferRelease(image);
    free(dec.rgba_buffer);
    destroy_handoff(&dec);
}

static void assert_current_failed_callback_wakes_once(void) {
    struct VtDecodeSession dec = {0};
    assert(initialize_handoff(&dec));
    struct VtDecodeFrameContext *ctx = calloc(1, sizeof(*ctx));
    assert(ctx != NULL);
    ctx->dec = &dec;
    ctx->submit_seq = ++dec.submit_next;
    dec.submit_seq = ctx->submit_seq;
    dec.pending_ctx = ctx;
    vt_decode_output_callback(NULL, ctx, -1, 0, NULL, kCMTimeInvalid, kCMTimeInvalid);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
    assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) != 0);
    assert(dec.completed_seq == dec.submit_seq && dec.retained_pixel_buffer == NULL && dec.pending_ctx == NULL);
    struct VtDecodeOutput output = {0};
    assert(!finish_submission(&dec, dec.submit_seq, dec.epoch, DISPATCH_TIME_NOW, &output));
    assert(output.image == NULL && dec.submit_seq == 0 && dec.completed_seq == 0);
    destroy_handoff(&dec);
}

static void assert_actual_synchronous_decode_reentrancy(const char *fixture_path) {
    FILE *fixture = fopen(fixture_path, "rb");
    assert(fixture != NULL && fseek(fixture, 0, SEEK_END) == 0);
    const long file_size = ftell(fixture);
    assert(file_size > 0 && fseek(fixture, 0, SEEK_SET) == 0);
    uint8_t *access_unit = malloc((size_t)file_size);
    assert(access_unit != NULL);
    assert(fread(access_unit, 1, (size_t)file_size, fixture) == (size_t)file_size);
    assert(fclose(fixture) == 0);
    struct VtDecodeSession *decoder = vt_decode_create(3, 0, 0);
    assert(decoder != NULL);
    reset_context_releases();
    const uint64_t initial_reference = vt_decode_reference_epoch(decoder);
    uint8_t *rgba = NULL;
    size_t length = 0;
    int32_t width = 0, height = 0;
    int64_t pts_us = 0;
    // Clear decode flags require VT to call the actual callback before its
    // submission API returns; a mutex held across that call would deadlock.
    alarm(10);
    assert(vt_decode_frame(decoder, access_unit, (size_t)file_size, 1000000, 1,
        &rgba, &length, &width, &height, &pts_us) == 1);
    assert(rgba != NULL && length == 64 * 64 * 4 && width == 64 && height == 64 && pts_us == 1000000);
    const uint64_t active_reference = vt_decode_reference_epoch(decoder);
    assert(active_reference > initial_reference);
    // Repeated identical parameter sets preserve the actual reference session.
    assert(decoder->pending_ctx == NULL && atomic_load(&context_releases[decoder->submit_next]) == 1);
    void *pixel_buffer = NULL;
    assert(vt_decode_frame_zero_copy(decoder, access_unit, (size_t)file_size, 2000000, 1,
        &pixel_buffer, &width, &height, &pts_us) == 1);
    assert(pixel_buffer != NULL && width == 64 && height == 64 && pts_us == 2000000);
    assert(vt_decode_reference_epoch(decoder) == active_reference);
    assert(decoder->pending_ctx == NULL && atomic_load(&context_releases[decoder->submit_next]) == 1);
    uint8_t *copied = NULL;
    size_t copied_length = 0;
    assert(vt_copy_pixel_buffer_rgba(pixel_buffer, &copied, &copied_length, &width, &height));
    assert(copied_length == length && memcmp(rgba, copied, length) == 0);
    vt_decode_release_pixel_buffer(pixel_buffer);
    vt_decode_free_buffer(copied);
    vt_decode_free_buffer(rgba);
    // Retiring an actual session without changing dimensions invalidates proof.
    retire_session(decoder);
    assert(vt_decode_reference_epoch(decoder) > active_reference);
    assert(decoder->width == 0 && decoder->height == 0);
    vt_decode_destroy(decoder);
    alarm(0);
    free(access_unit);
}

int main(int argc, const char *argv[]) {
    @autoreleasepool {
        const char *race_mode = getenv("LUMINA_DECODER_RACE_MODE");
        if (race_mode != NULL) {
            assert_admitted_callback_cannot_publish_after_replacement(strcmp(race_mode, "zero-copy") == 0, 0, 0, 0);
            return 0;
        }
        for (int zero_copy = 0; zero_copy <= 1; zero_copy++) {
            assert_admitted_callback_cannot_publish_after_replacement(zero_copy, 0, 0, 0);
            assert_admitted_callback_cannot_publish_after_replacement(zero_copy, 0, 1, 0);
            assert_admitted_callback_cannot_publish_after_replacement(zero_copy, 1, 0, 0);
            assert_admitted_callback_cannot_publish_after_replacement(zero_copy, 0, 0, 1);
            assert_admitted_callback_cannot_publish_after_replacement(zero_copy, 0, 0, 2);
            assert_committed_completion_wins_at_expired_deadline(zero_copy);
        }
        assert_retirement_and_replacement_release_unclaimed_output();
        struct VtDecodeSession proof_identity = {0};
        assert(initialize_handoff(&proof_identity));
        assert(vt_decode_reference_epoch(&proof_identity) == 0);
        begin_retirement(&proof_identity);
        assert(vt_decode_reference_epoch(&proof_identity) == 1);
        proof_identity.reference_epoch = UINT64_MAX - 1;
        begin_retirement(&proof_identity);
        assert(vt_decode_reference_epoch(&proof_identity) == UINT64_MAX);
        begin_retirement(&proof_identity);
        assert(vt_decode_reference_epoch(&proof_identity) == UINT64_MAX);
        destroy_handoff(&proof_identity);
        assert(argc == 2);
        assert_actual_synchronous_decode_reentrancy(argv[1]);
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
            // Invalid/range errors use a negative sentinel: Rust withholds output identity.
            assert_callback_timestamp(kCMTimeInvalid, -1, zero_copy);
            assert_callback_timestamp(kCMTimeIndefinite, -1, zero_copy);
            assert_callback_timestamp(kCMTimePositiveInfinity, -1, zero_copy);
            assert_callback_timestamp(CMTimeMake(-1, 1000000), -1, zero_copy);
            assert_callback_timestamp(CMTimeMake(INT64_MAX, 1), -1, zero_copy);
        }
        struct VtDecodeSession dec = {0};
        assert(initialize_handoff(&dec));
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
            vt_decode_output_callback(NULL, ctx, noErr, 0, image,
                CMTimeMake(i + 1, 60), kCMTimeInvalid);
            assert(dispatch_semaphore_wait(dec.decode_sem, DISPATCH_TIME_NOW) == 0);
            assert(dec.completed_seq == dec.submit_seq && dec.out_width == widths[i] && dec.out_height == heights[i]);
            struct VtDecodeOutput output = {0};
            assert(finish_submission(&dec, dec.submit_seq, dec.epoch, DISPATCH_TIME_NOW, &output));
            uint8_t *pixels = NULL;
            size_t length = 0;
            assert(copy_output_rgba(&dec, &output, &pixels, &length));
            CVBufferRelease(output.image);
            if (i == 0) allocation = dec.rgba_buffer;
            assert(dec.rgba_buffer == allocation); // Smaller frames reuse allocation without reporting its full capacity.
            const size_t expected = (size_t)widths[i] * heights[i] * 4;
            assert(length == expected && memcmp(pixels, dec.rgba_buffer, length) == 0);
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
            vt_decode_free_buffer(pixels);
        }
        free(dec.rgba_buffer);
        destroy_handoff(&dec);
        puts("VideoToolbox output: atomic replacement/timeout handoff in both paths, buffer/context cleanup, synchronous decode reentrancy, epoch timestamps and exact resized RGBA pixels verified");
    }
    return 0;
}
