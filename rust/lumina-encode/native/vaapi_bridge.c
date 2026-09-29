#include "vaapi_bridge.h"

#include <errno.h>
#include <libavcodec/avcodec.h>
#include <libavutil/error.h>
#include <libavutil/hwcontext.h>
#include <libavutil/opt.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

struct LuminaVaapiContext {
    AVCodecContext *codec;
    AVBufferRef *device;
    AVFrame *software;
    int width;
    int height;
};

static int report_error(char *error, size_t size, const char *step, int code) {
    if (error != NULL && size != 0) {
        char detail[AV_ERROR_MAX_STRING_SIZE] = {0};
        av_strerror(code, detail, sizeof(detail));
        snprintf(error, size, "%s: %s", step, detail);
    }
    return code;
}

void lumina_vaapi_close(LuminaVaapiContext *context) {
    if (context == NULL) {
        return;
    }
    av_frame_free(&context->software);
    avcodec_free_context(&context->codec);
    av_buffer_unref(&context->device);
    free(context);
}

LuminaVaapiContext *lumina_vaapi_open(
    const char *device,
    int width,
    int height,
    int codec,
    int bitrate_kbps,
    int fps,
    char *error,
    size_t error_size) {
    if (device == NULL || width < 2 || height < 2 || (width & 1) || (height & 1) ||
        bitrate_kbps < 1 || fps < 1) {
        report_error(error, error_size, "invalid VAAPI settings", AVERROR(EINVAL));
        return NULL;
    }
    const char *name = codec == 264 ? "h264_vaapi" : codec == 265 ? "hevc_vaapi" : NULL;
    const AVCodec *encoder = name == NULL ? NULL : avcodec_find_encoder_by_name(name);
    if (encoder == NULL) {
        report_error(error, error_size, "VAAPI encoder unavailable", AVERROR(ENOSYS));
        return NULL;
    }
    LuminaVaapiContext *context = calloc(1, sizeof(*context));
    if (context == NULL) {
        report_error(error, error_size, "allocating VAAPI context", AVERROR(ENOMEM));
        return NULL;
    }
    context->width = width;
    context->height = height;
    int result = av_hwdevice_ctx_create(
        &context->device, AV_HWDEVICE_TYPE_VAAPI, device, NULL, 0);
    if (result < 0) {
        report_error(error, error_size, "opening VAAPI device", result);
        goto fail;
    }
    context->codec = avcodec_alloc_context3(encoder);
    if (context->codec == NULL) {
        report_error(error, error_size, "allocating VAAPI encoder", AVERROR(ENOMEM));
        goto fail;
    }
    context->codec->width = width;
    context->codec->height = height;
    context->codec->pix_fmt = AV_PIX_FMT_VAAPI;
    context->codec->time_base = (AVRational){1, 1000000};
    context->codec->framerate = (AVRational){fps, 1};
    context->codec->bit_rate = (int64_t)bitrate_kbps * 1000;
    context->codec->gop_size = fps;
    context->codec->max_b_frames = 0;
    context->codec->flags |= AV_CODEC_FLAG_LOW_DELAY;

    AVBufferRef *frames = av_hwframe_ctx_alloc(context->device);
    if (frames == NULL) {
        report_error(error, error_size, "allocating VAAPI surfaces", AVERROR(ENOMEM));
        goto fail;
    }
    AVHWFramesContext *settings = (AVHWFramesContext *)frames->data;
    settings->format = AV_PIX_FMT_VAAPI;
    settings->sw_format = AV_PIX_FMT_NV12;
    settings->width = width;
    settings->height = height;
    settings->initial_pool_size = 8;
    result = av_hwframe_ctx_init(frames);
    if (result >= 0) {
        context->codec->hw_frames_ctx = av_buffer_ref(frames);
        if (context->codec->hw_frames_ctx == NULL) {
            result = AVERROR(ENOMEM);
        }
    }
    av_buffer_unref(&frames);
    if (result < 0) {
        report_error(error, error_size, "initializing VAAPI surfaces", result);
        goto fail;
    }
    // One outstanding frame and no B frames keep the live path bounded.
    result = av_opt_set_int(context->codec->priv_data, "async_depth", 1, 0);
    if (result < 0) {
        report_error(error, error_size, "setting low-delay VAAPI depth", result);
        goto fail;
    }
    if (codec == 264) {
        av_opt_set_int(context->codec->priv_data, "aud", 1, 0);
    }
    result = avcodec_open2(context->codec, encoder, NULL);
    if (result < 0) {
        report_error(error, error_size, "opening VAAPI codec", result);
        goto fail;
    }
    context->software = av_frame_alloc();
    if (context->software == NULL) {
        report_error(error, error_size, "allocating NV12 frame", AVERROR(ENOMEM));
        goto fail;
    }
    context->software->format = AV_PIX_FMT_NV12;
    context->software->width = width;
    context->software->height = height;
    result = av_frame_get_buffer(context->software, 32);
    if (result < 0) {
        report_error(error, error_size, "allocating NV12 pixels", result);
        goto fail;
    }
    return context;

fail:
    lumina_vaapi_close(context);
    return NULL;
}

static int collect_packets(
    LuminaVaapiContext *context,
    void *opaque,
    LuminaVaapiPacketCallback callback,
    char *error,
    size_t error_size) {
    AVPacket *packet = av_packet_alloc();
    if (packet == NULL) {
        return report_error(error, error_size, "allocating encoded packet", AVERROR(ENOMEM));
    }
    int result = 0;
    for (;;) {
        result = avcodec_receive_packet(context->codec, packet);
        if (result == AVERROR(EAGAIN) || result == AVERROR_EOF) {
            result = 0;
            break;
        }
        if (result < 0) {
            report_error(error, error_size, "receiving VAAPI packet", result);
            break;
        }
        if (callback(opaque, packet->data, (size_t)packet->size,
                     (packet->flags & AV_PKT_FLAG_KEY) != 0, packet->pts) != 0) {
            result = report_error(error, error_size, "collecting VAAPI packet", AVERROR(ENOMEM));
            break;
        }
        av_packet_unref(packet);
    }
    av_packet_free(&packet);
    return result;
}

int lumina_vaapi_encode(
    LuminaVaapiContext *context,
    const uint8_t *y,
    int y_stride,
    const uint8_t *uv,
    int uv_stride,
    int force_keyframe,
    int64_t pts_us,
    void *opaque,
    LuminaVaapiPacketCallback callback,
    char *error,
    size_t error_size) {
    if (context == NULL || y == NULL || uv == NULL || callback == NULL ||
        y_stride < context->width || uv_stride < context->width) {
        return report_error(error, error_size, "invalid NV12 frame", AVERROR(EINVAL));
    }
    int result = av_frame_make_writable(context->software);
    if (result < 0) {
        return report_error(error, error_size, "writing NV12 frame", result);
    }
    for (int row = 0; row < context->height; ++row) {
        memcpy(context->software->data[0] + row * context->software->linesize[0],
               y + row * y_stride, (size_t)context->width);
    }
    for (int row = 0; row < context->height / 2; ++row) {
        memcpy(context->software->data[1] + row * context->software->linesize[1],
               uv + row * uv_stride, (size_t)context->width);
    }
    AVFrame *hardware = av_frame_alloc();
    if (hardware == NULL) {
        return report_error(error, error_size, "allocating hardware frame", AVERROR(ENOMEM));
    }
    result = av_hwframe_get_buffer(context->codec->hw_frames_ctx, hardware, 0);
    if (result >= 0) {
        result = av_hwframe_transfer_data(hardware, context->software, 0);
    }
    if (result >= 0) {
        hardware->pts = pts_us;
        hardware->pict_type = force_keyframe ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
        result = avcodec_send_frame(context->codec, hardware);
        if (result == AVERROR(EAGAIN)) {
            int drained = collect_packets(context, opaque, callback, error, error_size);
            if (drained < 0) {
                av_frame_free(&hardware);
                return drained;
            }
            result = avcodec_send_frame(context->codec, hardware);
        }
    }
    av_frame_free(&hardware);
    if (result < 0) {
        return report_error(error, error_size, "encoding VAAPI frame", result);
    }
    return collect_packets(context, opaque, callback, error, error_size);
}

int lumina_vaapi_drain(
    LuminaVaapiContext *context,
    void *opaque,
    LuminaVaapiPacketCallback callback,
    char *error,
    size_t error_size) {
    if (context == NULL || callback == NULL) {
        return report_error(error, error_size, "invalid VAAPI drain", AVERROR(EINVAL));
    }
    return collect_packets(context, opaque, callback, error, error_size);
}
