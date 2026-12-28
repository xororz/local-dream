// libdit_engine.so: stable-diffusion.cpp behind the narrow DitEngine ABI.
//
// Everything specific to stable-diffusion.cpp and ggml stays on this side of
// the boundary, so the core never includes their headers and never links their
// objects. See include/DitEngine.h for the contract.

#include "DitEngine.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <limits>
#include <mutex>
#include <string>
#include <vector>

#include "core/file_readahead.h"
#include "ggml-backend.h"
#include "model_io/safetensors_packing.h"
#include "stable-diffusion.h"
#include "VideoWriter.h"

namespace {

// stable-diffusion.cpp installs progress, preview and log callbacks globally
// rather than per context, so the engine routes them through the generation
// that is currently running. Generations are serialized by g_gen_mutex, which
// makes "currently running" unambiguous.
std::mutex g_gen_mutex;

struct ActiveGeneration {
  dit_progress_cb progress = nullptr;
  dit_preview_cb preview = nullptr;
  void *user_data = nullptr;
  dit_ctx *ctx = nullptr;
  bool cancelled = false;
  bool sampling = false;
  int sampling_steps = 0;
};

ActiveGeneration g_active;

dit_log_cb g_log_cb = nullptr;
void *g_log_user_data = nullptr;

std::string g_create_error;

bool image_pixel_count(const sd_image_t &image, size_t *pixel_count) {
  if (!pixel_count || image.width == 0 || image.height == 0) return false;
  const size_t width = static_cast<size_t>(image.width);
  const size_t height = static_cast<size_t>(image.height);
  if (height > std::numeric_limits<size_t>::max() / width) return false;
  const size_t pixels = width * height;
  if (pixels > std::numeric_limits<size_t>::max() / 4) return false;
  *pixel_count = pixels;
  return true;
}

// Qwen Image 2.1 has a native RGBA VAE. Per-step preview callbacks still carry
// RGB, so composite straight alpha over white for previews only. The final
// result keeps the original RGBA allocation and channel count.
void image_to_rgb(const sd_image_t &image, size_t pixel_count, uint8_t *rgb) {
  if (image.channel == 3) {
    std::memcpy(rgb, image.data, pixel_count * 3);
    return;
  }

  for (size_t i = 0; i < pixel_count; ++i) {
    const uint8_t *rgba = image.data + i * 4;
    uint8_t *dst = rgb + i * 3;
    const unsigned alpha = rgba[3];
    for (size_t channel = 0; channel < 3; ++channel) {
      dst[channel] = static_cast<uint8_t>(
          (static_cast<unsigned>(rgba[channel]) * alpha +
           255u * (255u - alpha) + 127u) /
          255u);
    }
  }
}

}  // namespace

struct dit_ctx {
  // Reads the DiT file into the page cache while the text encoder runs: its weights are only loaded
  // inside the first sampling step.
  sd::FileReadahead readahead;
  sd_ctx_t *sd = nullptr;
  dit_model_kind kind = DIT_MODEL_Z_IMAGE;
  std::string last_error;
  int preview_interval = 0;
  // Name of the ggml backend device the diffusion model runs on ("HTP0" by default), and whether
  // its session failed. A failed HTP session cannot run anything else until the process
  // restarts, so every later generate() fails fast with the same error instead of touching it.
  std::string htp_dev_name;
  bool htp_lost = false;
  // Ceiling (MiB) on the compute buffer of one graph segment on the HTP backend; 0 = none. Enforced
  // by stable-diffusion.cpp-htp-compute-limit.patch through LOCALDREAM_HTP_MAX_COMPUTE_MIB, and
  // compute_limit_hit records that it fired during the current generation.
  int compute_limit_mib = 0;
  bool compute_limit_hit = false;
};

namespace {

// Stable prefix so a client can recognise this error and show its own text. The wording below it
// is for logs and for clients that just print the message.
constexpr const char *kHtpSessionLostMsg =
    "htp_session_lost: the HTP (DSP) session was lost, most likely because the device ran out of "
    "memory at this resolution or prompt length. Use a smaller resolution or a shorter prompt, "
    "then reload the model.";

void forward_log(enum sd_log_level_t level, const char *text, void *) {
  // stable-diffusion.cpp uses the same global progress callback for model
  // loading, tiled VAE work and sampling. Its image pipeline emits these
  // messages immediately around sd->sample(), so use them to preserve the
  // stage across the otherwise phase-less callback ABI.
  if (g_active.ctx && text && std::strstr(text, "htp_compute_limit:")) {
    g_active.ctx->compute_limit_hit = true;  // logged by the sd.cpp compute-limit patch
  }
  if (g_active.ctx && text) {
    if (std::strstr(text, "generating image:") || std::strstr(text, "generate_video ")) {
      g_active.sampling = true;
    } else if (std::strstr(text, "sampling completed") ||
               std::strstr(text, "Diffusion model sampling failed")) {
      g_active.sampling = false;
    }
  }
  if (g_log_cb) g_log_cb(static_cast<int>(level), text ? text : "", g_log_user_data);
}

void forward_progress(int step, int steps, float time, void *) {
  if (!g_active.progress) return;
  // A zero total marks non-sampling work. Still forward it so a disconnected
  // client can cancel a long VAE encode/decode or lazy parameter load, but do
  // not let those unrelated counters drive the UI progress bar.
  const int routed_steps =
      g_active.sampling && steps == g_active.sampling_steps ? steps : 0;
  if (!g_active.progress(step, routed_steps, time, g_active.user_data)) {
    // The callback asked to stop. sd_cancel_generation only takes effect at
    // the next step boundary, so record it for the generate() return path.
    g_active.cancelled = true;
    if (g_active.ctx && g_active.ctx->sd) sd_cancel_generation(g_active.ctx->sd, SD_CANCEL_ALL);
  }
}

void forward_preview(int step, int frame_count, sd_image_t *frames, bool, void *) {
  if (!g_active.preview || frame_count < 1 || !frames || !frames[0].data) return;
  const sd_image_t &frame = frames[0];
  size_t pixel_count = 0;
  if (!image_pixel_count(frame, &pixel_count)) return;
  if (frame.channel == 3) {
    g_active.preview(step, frame.data, static_cast<int>(frame.width),
                     static_cast<int>(frame.height), g_active.user_data);
    return;
  }
  if (frame.channel != 4) return;

  try {
    std::vector<uint8_t> rgb(pixel_count * 3);
    image_to_rgb(frame, pixel_count, rgb.data());
    g_active.preview(step, rgb.data(), static_cast<int>(frame.width),
                     static_cast<int>(frame.height), g_active.user_data);
  } catch (...) {
    // A preview is optional; allocation failure must not abort generation.
  }
}

namespace {

// With one HTP device the whole model runs in a single session, and how much
// that session can map through FastRPC varies by device: most v73 parts take
// ~3 GiB, the Xperia 1 V less, and an 8 Gen 3 (v75, ndev 1) about 3.1 GiB.
// ggml-hexagon measures it when ndev == 1; size --max-vram from that so sd.cpp
// streams the models per segment instead of failing to map them whole.
// Two or more HTP devices (each with its own session) keep the old behaviour.
constexpr size_t kMiB = 1024 * 1024;
// Left for mappings the model manager does not count (fences, op batches).
// 256 MiB is what worked by hand on the Xperia 1 V (vmem 1792 MiB, budget 1.5 GiB).
constexpr size_t kHtpBudgetHeadroom = 256 * kMiB;
// DiT activations at 1024x1024 (Qwen Image 2.1 measures ~975 MB). If the
// weights plus this do not fit the budget, the weights must be evictable.
constexpr size_t kDitComputeReserve = 1024 * kMiB;

// v73 (8 Gen 2) loses its DSP session when a DiT graph segment needs more compute buffer than some
// size between 807 and 908 MiB (iQOO 11S, 1024px: Krea 2 Turbo passed at 807 and failed at 908 and
// 923; FLUX.2 klein 4B 1024 fails too, its size was not recorded). 860 MiB sits between the largest
// passing and the smallest failing sample, so it rejects the failing runs while leaving the passing
// one alone. It is a bracket from a few samples, not a measured edge: tune it with
// LOCALDREAM_HTP_MAX_COMPUTE_MIB (0 disables). The figures are the "compute buffer size" MB log
// values, which are MiB. Qwen Image 2.1 is exempt: it has no single_blocks stage and ran at 970 MiB.
constexpr int kHtpV73ComputeLimitMiB = 860;

struct HtpAutoBudget {
  std::string max_vram;   // sd.cpp --max-vram value, GiB
  bool params_disk = false;
  int arch = 0;           // Hexagon arch (73, 75, ...) when the measurement succeeded
};

// LOCALDREAM_HTP_MAX_COMPUTE_MIB as the host process had it, read once before this engine ever sets
// it (generate() exports the limit of the running context there).
const char *user_htp_compute_limit() {
  static const std::string value = [] {
    const char *env = std::getenv("LOCALDREAM_HTP_MAX_COMPUTE_MIB");
    return std::string(env ? env : "");
  }();
  return value.empty() ? nullptr : value.c_str();
}

std::string diffusion_device_name(const char *backend) {
  const std::string spec = backend ? backend : "";
  const std::string key = "diffusion=";
  size_t pos = spec.find(key);
  if (pos == std::string::npos) return "HTP0";
  pos += key.size();
  const size_t end = spec.find(',', pos);
  return spec.substr(pos, end == std::string::npos ? std::string::npos : end - pos);
}

bool htp_auto_budget(const dit_ctx_params *params, HtpAutoBudget *out) {
  const std::string dev_name = diffusion_device_name(params->backend);
  ggml_backend_dev_t dev = ggml_backend_dev_by_name(dev_name.c_str());
  if (!dev) return false;
  // ndev >= 2: every device has its own window, so the old fixed budget stands.
  if (ggml_backend_reg_dev_count(ggml_backend_dev_backend_reg(dev)) >= 2) return false;
  using get_vmem_fn = bool (*)(ggml_backend_dev_t, int *, size_t *);
  auto get_vmem = reinterpret_cast<get_vmem_fn>(ggml_backend_reg_get_proc_address(
      ggml_backend_dev_backend_reg(dev), "ggml_backend_hexagon_dev_get_vmem"));
  int arch = 0;
  size_t vmem = 0;
  if (!get_vmem || !get_vmem(dev, &arch, &vmem)) return false;
  out->arch = arch;
  if (vmem <= kHtpBudgetHeadroom) return false;

  const size_t budget = vmem - kHtpBudgetHeadroom;
  // Round down so the budget never exceeds what was measured.
  const double gib = std::floor(budget / (1024.0 * kMiB) * 1000.0) / 1000.0;
  char buf[32];
  std::snprintf(buf, sizeof(buf), "%.3f", gib);
  out->max_vram = buf;

  std::error_code ec;
  const auto dit_bytes = std::filesystem::file_size(params->diffusion_model_path, ec);
  out->params_disk = ec || dit_bytes + kDitComputeReserve > budget;

  char msg[256];
  std::snprintf(msg, sizeof(msg),
                "%s v%d maps %zu MiB: max_vram %s GiB, DiT %llu MiB -> %s\n",
                dev_name.c_str(), arch, vmem / kMiB, out->max_vram.c_str(),
                ec ? 0ull : static_cast<unsigned long long>(dit_bytes / kMiB),
                out->params_disk ? "params all=disk (streamed)" : "params kept");
  forward_log(SD_LOG_INFO, msg, nullptr);
  return true;
}

// Same rule as sd_fast_kernel_enabled() in stable-diffusion.cpp: the single switch wins over
// LOCALDREAM_FAST_KERNELS, and unset means on.
bool fast_switch_enabled(const char *name) {
  const char *value = std::getenv(name);
  if (!value || !value[0]) value = std::getenv("LOCALDREAM_FAST_KERNELS");
  return !value || !value[0] || std::strcmp(value, "0") != 0;
}

// Check for a lost queue or a sticky DSP error. Only v73 reports these here.
// Other backends (or a ggml-hexagon without the hook) read as "not lost".
bool htp_session_lost(const std::string &dev_name) {
  if (dev_name.empty()) return false;
  ggml_backend_dev_t dev = ggml_backend_dev_by_name(dev_name.c_str());
  if (!dev) return false;
  using lost_fn = bool (*)(ggml_backend_dev_t);
  auto is_lost = reinterpret_cast<lost_fn>(ggml_backend_reg_get_proc_address(
      ggml_backend_dev_backend_reg(dev), "ggml_backend_hexagon_dev_session_lost"));
  return is_lost && is_lost(dev);
}

}  // namespace

dit_ctx *engine_create(const dit_ctx_params *params) {
  g_create_error.clear();
  if (!params || !params->diffusion_model_path || !params->llm_path || !params->vae_path) {
    g_create_error = "missing model paths";
    return nullptr;
  }

  sd_ctx_params_t sd_params;
  sd_ctx_params_init(&sd_params);
  sd_params.diffusion_model_path = params->diffusion_model_path;
  const bool wan = params->kind == DIT_MODEL_FASTWAN;
  const bool h3 = params->kind == DIT_MODEL_FASTH3;
  if (wan)
    sd_params.t5xxl_path = params->llm_path;
  else
    sd_params.llm_path = params->llm_path;
  sd_params.audio_vae_path = params->audio_vae_path;
  sd_params.llm_vision_path = params->llm_vision_path;
  sd_params.vae_path = params->vae_path;
  sd_params.embeddings_connectors_path = params->connectors_path;
  sd_params.n_threads = params->n_threads > 0 ? params->n_threads : 4;
  sd_params.flash_attn = params->flash_attn;
  sd_params.diffusion_flash_attn = params->flash_attn;
  sd_params.vae_conv_direct = params->vae_conv_direct;
  // Keep the upstream segment prefetch enabled: it overlaps loading/repacking
  // the next graph segment with HTP execution. Component-level residency is
  // controlled separately by params_backend=all=disk.
  sd_params.disable_prefetch = false;
  if (params->backend && params->backend[0]) sd_params.backend = params->backend;
  if (params->params_backend && params->params_backend[0])
    sd_params.params_backend = params->params_backend;
  // With a single HTP device, size --max-vram from the measured HTP window and make the DiT
  // evictable when it cannot stay mapped next to its activations.
  HtpAutoBudget auto_budget;
  if (wan) {
    // Keep the 5B DiT intact and release each component between stages.
    sd_params.params_backend = "all=disk";
    sd_params.disable_segmented_compute = true;
  } else if (h3) {
    sd_params.backend = "all=HTP0";
    sd_params.params_backend = "te=disk,diffusion=disk";
    sd_params.max_vram = "7";
  } else if (htp_auto_budget(params, &auto_budget)) {
    sd_params.max_vram = auto_budget.max_vram.c_str();
    if (auto_budget.params_disk) sd_params.params_backend = "all=disk";
  }

  auto *ctx = new dit_ctx();
  ctx->kind = params->kind;
  ctx->htp_dev_name = diffusion_device_name(params->backend);
  // Compute buffer ceiling: an explicit LOCALDREAM_HTP_MAX_COMPUTE_MIB wins; otherwise only below
  // v75 and not for Qwen Image 2.1. v75+ stays unlimited.
  if (const char *user_limit = user_htp_compute_limit()) {
    ctx->compute_limit_mib = std::max(0, std::atoi(user_limit));
  } else if (auto_budget.arch > 0 && auto_budget.arch < 75 &&
             params->kind != DIT_MODEL_QWEN_IMAGE_2_1) {
    ctx->compute_limit_mib = kHtpV73ComputeLimitMiB;
  }
  ctx->sd = new_sd_ctx(&sd_params);
  if (!ctx->sd) {
    g_create_error = "new_sd_ctx failed";
    delete ctx;
    return nullptr;
  }
  if (params->kind == DIT_MODEL_ANIMA && fast_switch_enabled("LOCALDREAM_FAST_LOAD")) {
    std::error_code ec;
    const auto bytes = std::filesystem::file_size(params->diffusion_model_path, ec);
    if (!ec) ctx->readahead.request({{params->diffusion_model_path, 0, bytes}});
  }
  return ctx;
}

void engine_destroy(dit_ctx *ctx) {
  if (!ctx) return;
  if (ctx->sd) free_sd_ctx(ctx->sd);
  delete ctx;
}

bool sample_video(dit_ctx *ctx, const dit_gen_params &params, sd_image_t **frames,
                  int *count, sd_audio_t **audio) {
  const bool wan = ctx->kind == DIT_MODEL_FASTWAN;
  float wan_sigmas[] = {1.f, 0.757f, 0.522f, 0.f};
  float h3_sigmas[] = {0.99991659f, 0.97283256f, 0.92307692f, 0.8f, 0.f};
  sd_vid_gen_params_t gen;
  sd_vid_gen_params_init(&gen);
  gen.prompt = params.prompt;
  gen.negative_prompt = params.negative_prompt;
  gen.seed = params.seed;
  gen.width = params.width;
  gen.height = params.height;
  gen.video_frames = params.video_frames;
  gen.fps = 24;
  auto &sample = gen.sample_params;
  sample.guidance.txt_cfg = sample.guidance.img_cfg = 1.f;
  sample.sample_method = wan ? LCM_SAMPLE_METHOD : EULER_SAMPLE_METHOD;
  sample.custom_sigmas = wan ? wan_sigmas : h3_sigmas;
  sample.custom_sigmas_count = wan ? std::size(wan_sigmas) : std::size(h3_sigmas);
  sample.sample_steps = sample.custom_sigmas_count - 1;
  if (wan) {
    gen.vae_tiling_params.temporal_tiling = true;
    gen.vae_tiling_params.extra_tiling_args = "temporal_tile_frames=1";
  } else {
    sample.flow_shift = 12.f;
  }
  g_active.sampling_steps = sample.sample_steps;
  return generate_video(ctx->sd, &gen, frames, count, audio) && *count == gen.video_frames;
}

bool engine_generate(dit_ctx *ctx, const dit_gen_params *params, dit_progress_cb progress,
                     dit_preview_cb preview, void *user_data, uint8_t **out_pixels,
                     int *out_width, int *out_height, int *out_channels) {
  if (!ctx || !ctx->sd || !params || !out_pixels || !out_channels) return false;
  ctx->last_error.clear();

  std::lock_guard<std::mutex> lock(g_gen_mutex);

  if (ctx->htp_lost) {
    ctx->last_error = kHtpSessionLostMsg;
    return false;
  }

  // The limit is process-wide state read by stable-diffusion.cpp; generations are serialized by
  // g_gen_mutex, so export this context's value (0 = none) for the run that follows.
  ctx->compute_limit_hit = false;
  setenv("LOCALDREAM_HTP_MAX_COMPUTE_MIB", std::to_string(ctx->compute_limit_mib).c_str(), 1);

  sd_img_gen_params_t gen;
  sd_img_gen_params_init(&gen);
  gen.prompt = params->prompt ? params->prompt : "";
  gen.negative_prompt = params->negative_prompt ? params->negative_prompt : "";
  gen.width = params->width;
  gen.height = params->height;
  gen.seed = params->seed;
  gen.batch_count = 1;
  gen.sample_params.sample_steps = params->steps;
  gen.sample_params.guidance.txt_cfg = params->cfg_scale;
  gen.sample_params.guidance.distilled_guidance = params->guidance;
  if (params->sample_method && params->sample_method[0])
    gen.sample_params.sample_method = str_to_sample_method(params->sample_method);

  if (params->init_image_rgb && params->init_width > 0 && params->init_height > 0) {
    gen.init_image.width = static_cast<uint32_t>(params->init_width);
    gen.init_image.height = static_cast<uint32_t>(params->init_height);
    gen.init_image.channel = 3;
    gen.init_image.data = const_cast<uint8_t *>(params->init_image_rgb);
    gen.strength = params->denoise_strength;
  }

  if (params->mask_image && params->mask_width > 0 && params->mask_height > 0) {
    if (!gen.init_image.data) {
      ctx->last_error = "inpaint mask requires an init image";
      return false;
    }
    if (params->mask_width != params->init_width ||
        params->mask_height != params->init_height) {
      ctx->last_error = "inpaint mask dimensions do not match init image";
      return false;
    }
    gen.mask_image.width = static_cast<uint32_t>(params->mask_width);
    gen.mask_image.height = static_cast<uint32_t>(params->mask_height);
    gen.mask_image.channel = 1;
    gen.mask_image.data = const_cast<uint8_t *>(params->mask_image);
  }

  std::vector<sd_image_t> reference_images;
  if (params->reference_image_count > 0) {
    if (!params->reference_images_rgb ||
        !params->reference_widths || !params->reference_heights) {
      ctx->last_error = "invalid reference images";
      return false;
    }
    reference_images.reserve(params->reference_image_count);
    for (int i = 0; i < params->reference_image_count; ++i) {
      if (!params->reference_images_rgb[i] || params->reference_widths[i] <= 0 ||
          params->reference_heights[i] <= 0) {
        ctx->last_error = "invalid reference image";
        return false;
      }
      reference_images.push_back(
          {static_cast<uint32_t>(params->reference_widths[i]),
           static_cast<uint32_t>(params->reference_heights[i]), 3,
           const_cast<uint8_t *>(params->reference_images_rgb[i])});
    }
    gen.ref_images = reference_images.data();
    gen.ref_images_count = static_cast<int>(reference_images.size());
    gen.ref_image_args =
        ctx->kind == DIT_MODEL_QWEN_IMAGE_2_1
            ? "preset=qwen"
            : ctx->kind == DIT_MODEL_KREA_2_TURBO
                  ? "preset=krea2_ostris_edit"
                  : "preset=flux2";
  }

  if (params->vae_tile_size > 0) {
    gen.vae_tiling_params.enabled = true;
    gen.vae_tiling_params.tile_size_x = params->vae_tile_size;
    gen.vae_tiling_params.tile_size_y = params->vae_tile_size;
    gen.vae_tiling_params.target_overlap = params->vae_tile_overlap;
  }

  int sampling_steps = std::max(1, params->steps);
  if (gen.init_image.data && gen.strength < 1.0f) {
    // stable-diffusion.cpp retains t_enc + 1 intervals after trimming.
    const int t_enc = static_cast<int>(params->steps * gen.strength);
    sampling_steps = std::clamp(t_enc + 1, 1, std::max(1, params->steps));
  }
  g_active = ActiveGeneration{progress, preview, user_data, ctx, false, false,
                              sampling_steps};
  sd_set_progress_callback(progress ? forward_progress : nullptr, nullptr);
  if (preview && ctx->preview_interval > 0) {
    sd_set_preview_callback(forward_preview, PREVIEW_PROJ, ctx->preview_interval,
                            /*denoised=*/true, /*noisy=*/false, nullptr);
  } else {
    sd_set_preview_callback(nullptr, PREVIEW_NONE, 0, false, false, nullptr);
  }

  sd_image_t *images = nullptr;
  int image_count = 0;
  const bool video_model = ctx->kind == DIT_MODEL_FASTWAN || ctx->kind == DIT_MODEL_FASTH3;
  sd_audio_t *audio = nullptr;
  const bool ok = video_model ? sample_video(ctx, *params, &images, &image_count, &audio)
                              : generate_image(ctx->sd, &gen, &images, &image_count);
  std::unique_ptr<sd_audio_t, decltype(&free_sd_audio)> sound(audio, free_sd_audio);

  sd_set_progress_callback(nullptr, nullptr);
  sd_set_preview_callback(nullptr, PREVIEW_NONE, 0, false, false, nullptr);
  const bool cancelled = g_active.cancelled;
  g_active = ActiveGeneration{};
  // Clear the sticky cancel flag so the context stays usable afterwards.
  if (cancelled) sd_cancel_generation(ctx->sd, SD_CANCEL_RESET);

  // The final DSP batch can fail in synchronize(), after ggml reported success.
  // Discard any pixels returned by sd.cpp in that case.
  ctx->htp_lost = htp_session_lost(ctx->htp_dev_name);
  if (ctx->htp_lost || cancelled || !ok || image_count < 1 || !images || !images[0].data) {
    ctx->last_error = cancelled ? "cancelled" : (video_model ? "generate_video failed" : "generate_image failed");
    if (!cancelled && ctx->htp_lost) {
      ctx->last_error = kHtpSessionLostMsg;
    } else if (!cancelled && ctx->compute_limit_hit) {
      // Refused before the segment ran, so the session is intact and the next request can proceed.
      ctx->last_error =
          "htp_compute_limit: this resolution and prompt length need a larger compute buffer than "
          "this device can run reliably (limit " +
          std::to_string(ctx->compute_limit_mib) +
          " MiB). Use a smaller resolution or a shorter prompt.";
    }
    if (images) free_sd_images(images, std::max(0, image_count));
    return false;
  }

  sd_image_t &image = images[0];
  size_t pixel_count = 0;
  if (!image_pixel_count(image, &pixel_count) ||
      (image.channel != 3 && image.channel != 4)) {
    ctx->last_error = "unsupported generated image dimensions/channels: " +
                      std::to_string(image.width) + "x" +
                      std::to_string(image.height) + "x" +
                      std::to_string(image.channel);
    free_sd_images(images, image_count);
    return false;
  }

  if (video_model) {
    try {
      if (ctx->kind == DIT_MODEL_FASTH3 && !sound)
        throw std::runtime_error("FastH3 audio decode failed");
      // sd.cpp is done, but the client can still interrupt filtering, encoding
      // or muxing. Use the same auxiliary progress callback without sending
      // an SSE event for every frame or codec poll.
      using Clock = std::chrono::steady_clock;
      auto next_check = Clock::now();
      auto check_cancelled = [&] {
        if (!progress || Clock::now() < next_check) return;
        if (!progress(0, 0, 0.f, user_data))
          throw std::runtime_error("cancelled");
        next_check = Clock::now() + std::chrono::milliseconds(100);
      };
      for (int i = 0; i < image_count; ++i) {
        check_cancelled();
        auto &frame = images[i];
        if (!frame.data || frame.width != image.width || frame.height != image.height || frame.channel != 3)
          throw std::runtime_error("Invalid generated video frame");
        if (params->filter_frame && !params->filter_frame(frame.data, image.width, image.height, user_data))
          throw std::runtime_error("Frame filter failed");
      }
      video::writeMp4(params->video_fd, images, image_count, 24, sound.get(), check_cancelled);
    } catch (const std::exception &e) {
      ctx->last_error = e.what();
      free_sd_images(images, image_count);
      return false;
    }
  }

  // Transfer the original interleaved allocation. In particular, preserve
  // Qwen Image 2.1's native alpha channel for the core/Kotlin receiver.
  *out_pixels = image.data;
  *out_channels = static_cast<int>(image.channel);
  image.data = nullptr;
  if (out_width) *out_width = static_cast<int>(image.width);
  if (out_height) *out_height = static_cast<int>(image.height);
  free_sd_images(images, image_count);
  return true;
}

void engine_free_image(uint8_t *pixels) { free(pixels); }

const char *engine_last_error(const dit_ctx *ctx) {
  if (!ctx) return g_create_error.c_str();
  return ctx->last_error.c_str();
}

void engine_set_log_callback(dit_log_cb cb, void *user_data) {
  g_log_cb = cb;
  g_log_user_data = user_data;
  sd_set_log_callback(cb ? forward_log : nullptr, nullptr);
}

void engine_set_preview_interval(dit_ctx *ctx, int interval) {
  if (ctx) ctx->preview_interval = interval;
}

int engine_pack_weights(const char *input, const char *output, int n_threads,
                        dit_pack_progress_cb progress, void *user_data) {
  std::string error;
  const auto report = [&](uint64_t done, uint64_t total) {
    return progress == nullptr || progress(done, total, user_data);
  };
  if (sd::pack_safetensors_file(input, output, n_threads, report, error))
    return 1;
  if (error.empty()) return 0;
  g_create_error = error;
  return -1;
}

const dit_engine_api g_api = {
    DIT_ENGINE_ABI_VERSION,
    engine_create,
    engine_destroy,
    engine_generate,
    engine_free_image,
    engine_last_error,
    engine_set_log_callback,
    engine_set_preview_interval,
    engine_pack_weights,
};

}  // namespace

extern "C" __attribute__((visibility("default"))) const dit_engine_api *dit_engine_get_api(
    int requested_abi_version) {
  if (requested_abi_version != DIT_ENGINE_ABI_VERSION) return nullptr;
  return &g_api;
}
