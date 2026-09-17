#include <vpx/vpx_encoder.h>

/*
 * Keep access to vpx_codec_enc_cfg in C. Recent clang/bindgen combinations can
 * model this public C struct as opaque, while libvpx itself still exposes and
 * requires its fields. This shim therefore also owns the correctly-sized
 * stack allocation and keeps the Rust ABI independent of the struct layout.
 */
vpx_codec_err_t lumina_vpx_codec_enc_init(
    vpx_codec_ctx_t *ctx,
    vpx_codec_iface_t *iface,
    unsigned int width,
    unsigned int height,
    int max_fps,
    unsigned int target_bitrate_kbps,
    unsigned int threads) {
  vpx_codec_enc_cfg_t config;
  vpx_codec_err_t error =
      vpx_codec_enc_config_default(iface, &config, 0);
  if (error != VPX_CODEC_OK) {
    return error;
  }

  config.g_w = width;
  config.g_h = height;
  config.g_timebase.num = 1;
  config.g_timebase.den = max_fps > 0 ? max_fps : 60;
  config.rc_target_bitrate = target_bitrate_kbps;
  config.g_threads = threads;
  config.g_error_resilient = VPX_ERROR_RESILIENT_DEFAULT;
  config.g_lag_in_frames = 0;
  config.rc_end_usage = VPX_CBR;
  config.kf_mode = VPX_KF_AUTO;
  config.kf_max_dist = (unsigned int)(max_fps > 0 ? max_fps : 60) * 2u;

  return vpx_codec_enc_init_ver(
      ctx, iface, &config, 0, VPX_ENCODER_ABI_VERSION);
}
