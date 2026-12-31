#ifndef DITENGINE_H
#define DITENGINE_H

// Stable C ABI between stable_diffusion_core and libdit_engine.so.
//
// The engine carries stable-diffusion.cpp plus the ggml Hexagon backend, which
// only build for HTP v73+ and want a newer -march than the core. Keeping them
// in a separate shared object lets the core stay buildable for every device we
// support and lets the engine ship next to the models it needs, loaded with
// dlopen from the runtime directory (the same place the QNN libraries and
// their FastRPC skels already live).
//
// Both sides must agree on DIT_ENGINE_ABI_VERSION: the core refuses an engine
// that reports a different one instead of calling through mismatched structs.

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define DIT_ENGINE_ABI_VERSION 8

// Name of the single symbol the core resolves after dlopen.
#define DIT_ENGINE_ENTRY_SYMBOL "dit_engine_get_api"

typedef struct dit_ctx dit_ctx;

typedef enum {
  DIT_MODEL_Z_IMAGE = 0,
  DIT_MODEL_FLUX2_KLEIN = 1,
  DIT_MODEL_QWEN_IMAGE_2_1 = 2,
  DIT_MODEL_KREA_2_TURBO = 4,
  // Anima (Cosmos-Predict2 2B DiT + Qwen3 0.6B + LLM adapter). Not the QNN
  // "anima" type: this one runs the safetensors/ConvRot weights in the engine.
  DIT_MODEL_ANIMA = 5,
  DIT_MODEL_FASTWAN = 6,
  DIT_MODEL_FASTH3 = 7,
  DIT_MODEL_MINIMAX_H3_IMAGE = 8,
} dit_model_kind;

typedef struct {
  dit_model_kind kind;
  // Weight files. llm_vision_path is only required for native image editing
  // with a vision-language text encoder (Qwen Image 2.1 and Krea 2 Turbo).
  const char *diffusion_model_path;
  const char *llm_path;
  const char *llm_vision_path;
  const char *vae_path;
  const char *audio_vae_path;
  // Layers between the text encoder and the DiT, for models that have them in
  // a file of their own (MiniMax H3 Image). NULL otherwise.
  const char *connectors_path;
  // ggml device spec, e.g. "HTP0" for the Hexagon NPU or "CPU".
  const char *backend;
  // Where to keep model parameters, e.g. "te=disk" to stream the text encoder
  // instead of holding it resident. Empty or NULL leaves the engine default.
  const char *params_backend;
  int n_threads;
  bool flash_attn;
  bool vae_conv_direct;
} dit_ctx_params;

typedef struct {
  const char *prompt;
  const char *negative_prompt;
  int width;
  int height;
  int steps;
  float cfg_scale;
  // Distilled guidance for models that expose a guidance embedding. Other
  // architectures ignore it; this is not the same knob as cfg_scale.
  float guidance;
  int64_t seed;
  const char *sample_method;
  // img2img: RGB8, init_width * init_height * 3 bytes, NULL for txt2img.
  const uint8_t *init_image_rgb;
  int init_width;
  int init_height;
  float denoise_strength;
  // inpaint: single-channel mask, mask_width * mask_height bytes. White
  // pixels are regenerated and black pixels retain the init image. NULL for
  // plain txt2img/img2img.
  const uint8_t *mask_image;
  int mask_width;
  int mask_height;
  // Native DiT edit conditioning. Unlike init_image_rgb these images remain
  // clean reference latents and do not shorten the sampling schedule. Any
  // count is accepted; each one lengthens the DiT sequence.
  const uint8_t *const *reference_images_rgb;
  const int *reference_widths;
  const int *reference_heights;
  int reference_image_count;
  // VAE tiling for resolutions whose full decode does not fit; 0 disables.
  int vae_tile_size;
  float vae_tile_overlap;
  // Video models write an MP4 to this caller-owned descriptor and return
  // the first frame as the normal RGB result. Filter frames before encoding.
  int video_fd;
  int video_frames;
  bool (*filter_frame)(uint8_t *rgb, int width, int height, void *user_data);
} dit_gen_params;

// Called for sampling and for long auxiliary work so callers can still cancel
// while weights/VAE tiles are running. total_steps is the effective sampling
// step count during sampling, and 0 during auxiliary work. Returning false
// asks the engine to cancel the generation.
typedef bool (*dit_progress_cb)(int step, int total_steps, float step_seconds,
                                void *user_data);

// Per-step preview, RGB8, only when the engine was asked for previews.
typedef void (*dit_preview_cb)(int step, const uint8_t *rgb, int width,
                               int height, void *user_data);

typedef void (*dit_log_cb)(int level, const char *text, void *user_data);

// Bytes of the input file that are done, and all of them. Returning false
// stops the work.
typedef bool (*dit_pack_progress_cb)(uint64_t done, uint64_t total,
                                     void *user_data);

typedef struct {
  int abi_version;

  // Returns NULL on failure; the reason is available from last_error(NULL).
  dit_ctx *(*create)(const dit_ctx_params *params);
  void (*destroy)(dit_ctx *ctx);

  // Writes an interleaved RGB8/RGBA8 image into *out_pixels and its channel
  // count into *out_channels, owned by the engine until free_image(). Returns
  // false on failure or cancellation.
  bool (*generate)(dit_ctx *ctx, const dit_gen_params *params,
                   dit_progress_cb progress, dit_preview_cb preview,
                   void *user_data, uint8_t **out_pixels, int *out_width,
                   int *out_height, int *out_channels);
  void (*free_image)(uint8_t *pixels);

  // Last failure on this context, or the last create() failure when ctx is
  // NULL. Valid until the next call on the same context.
  const char *(*last_error)(const dit_ctx *ctx);

  void (*set_log_callback)(dit_log_cb cb, void *user_data);

  // Preview cadence: 0 disables previews entirely.
  void (*set_preview_interval)(dit_ctx *ctx, int interval);

  // Writes `input`, a DiT file with ConvRot INT4 weights, to `output` with
  // these weights packed without loss. The file gets about a fifth smaller: a
  // DiT that does not fit on the NPU is read again in every step, and then this
  // much less has to be read. create() takes such a file like any other.
  // Returns 1 if `output` was written, 0 if there is nothing (left) to pack and
  // -1 on failure, with the reason in last_error(NULL).
  int (*pack_weights)(const char *input, const char *output, int n_threads,
                      dit_pack_progress_cb progress, void *user_data);
} dit_engine_api;

// The engine's only exported symbol. Returns NULL when the engine cannot serve
// the requested ABI version.
const dit_engine_api *dit_engine_get_api(int requested_abi_version);

typedef const dit_engine_api *(*dit_engine_get_api_fn)(int);

#ifdef __cplusplus
}
#endif

#endif  // DITENGINE_H
