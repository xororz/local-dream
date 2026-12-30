#pragma once

#include <dlfcn.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaMuxer.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <functional>
#include <memory>
#include <stdexcept>
#include <vector>

#include "stable-diffusion.h"

namespace video {

using Format = std::unique_ptr<AMediaFormat, decltype(&AMediaFormat_delete)>;
using Codec = std::unique_ptr<AMediaCodec, decltype(&AMediaCodec_delete)>;
using Muxer = std::unique_ptr<AMediaMuxer, decltype(&AMediaMuxer_delete)>;

inline void check(media_status_t status, const char *operation) {
  if (status != AMEDIA_OK)
    throw std::runtime_error(std::string(operation) + ": " + std::to_string(status));
}

// Convert the RGB8 frame straight into the encoder's NV12 input buffer.
inline void toNv12(const sd_image_t &frame, uint8_t *dst, int stride, int rows) {
  auto *uv = dst + stride * rows;
  for (unsigned y = 0; y < frame.height; y += 2) {
    for (unsigned x = 0; x < frame.width; x += 2) {
      int red = 0, green = 0, blue = 0;
      for (int dy = 0; dy < 2; ++dy) {
        for (int dx = 0; dx < 2; ++dx) {
          auto *p = frame.data + ((y + dy) * frame.width + x + dx) * 3;
          red += p[0];
          green += p[1];
          blue += p[2];
          dst[(y + dy) * stride + x + dx] =
              16 + ((66 * p[0] + 129 * p[1] + 25 * p[2] + 128) >> 8);
        }
      }
      uv[y / 2 * stride + x] = 128 + ((-38 * red - 74 * green + 112 * blue + 512) >> 10);
      uv[y / 2 * stride + x + 1] = 128 + ((112 * red - 94 * green - 18 * blue + 512) >> 10);
    }
  }
}

struct Sample {
  AMediaCodecBufferInfo info;
  std::vector<uint8_t> bytes;
};

// The muxer needs both output formats before it can start. Keep only the
// compressed samples while discovering the tracks, then mux in timestamp order.
struct Track {
  int index = -1;
  std::vector<Sample> samples;
};

inline Track encode(AMediaMuxer *mux, const sd_image_t *frames, int count,
                    int fps, const sd_audio_t *audio, const std::function<void()> &check_cancelled) {
  check_cancelled();
  const char *mime = audio ? "audio/mp4a-latm" : "video/avc";
  Format format(AMediaFormat_new(), AMediaFormat_delete);
  AMediaFormat_setString(format.get(), AMEDIAFORMAT_KEY_MIME, mime);
  auto set = [&](const char *key, int value) { AMediaFormat_setInt32(format.get(), key, value); };
  int stride = frames->width, rows = frames->height;
  if (audio) {
    set(AMEDIAFORMAT_KEY_SAMPLE_RATE, audio->sample_rate);
    set(AMEDIAFORMAT_KEY_CHANNEL_COUNT, audio->channels);
    set(AMEDIAFORMAT_KEY_AAC_PROFILE, 2);  // AAC LC
    set(AMEDIAFORMAT_KEY_BIT_RATE, 160000);
  } else {
    set(AMEDIAFORMAT_KEY_WIDTH, stride);
    set(AMEDIAFORMAT_KEY_HEIGHT, rows);
    set(AMEDIAFORMAT_KEY_FRAME_RATE, fps);
    set(AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
    set(AMEDIAFORMAT_KEY_COLOR_FORMAT, 21);  // COLOR_FormatYUV420SemiPlanar
    set(AMEDIAFORMAT_KEY_BIT_RATE, stride * rows * 10);
  }
  Codec codec(AMediaCodec_createEncoderByType(mime), AMediaCodec_delete);
  if (!codec) throw std::runtime_error(std::string("No encoder for ") + mime);
  auto *c = codec.get();
  check(AMediaCodec_configure(c, format.get(), nullptr, nullptr, AMEDIACODEC_CONFIGURE_FLAG_ENCODE),
        "Configure encoder");
  check(AMediaCodec_start(c), "Start encoder");
  if (!audio) {
    Format input(AMediaCodec_getInputFormat(c), AMediaFormat_delete);
    int32_t value;
    if (AMediaFormat_getInt32(input.get(), "stride", &value)) stride = std::max(stride, value);
    if (AMediaFormat_getInt32(input.get(), "slice-height", &value)) rows = std::max(rows, value);
  }

  Track track;
  const uint64_t total = audio ? audio->sample_count : count;
  uint64_t pos = 0;
  bool eos = false;
  int idle = 0;
  for (;;) {
    check_cancelled();
    const auto in = eos ? -1 : AMediaCodec_dequeueInputBuffer(c, 5000);
    if (in >= 0) {
      idle = 0;
      size_t capacity = 0;
      auto *buf = AMediaCodec_getInputBuffer(c, in, &capacity);
      const auto pts = pos * 1000000 / (audio ? audio->sample_rate : fps);
      size_t size = 0;
      eos = pos == total;
      if (!eos && audio) {
        const size_t n = std::min<uint64_t>(total - pos, capacity / (2 * audio->channels));
        if (!n) throw std::runtime_error("Empty AAC input buffer");
        const auto *src = audio->data + pos * audio->channels;
        for (size_t i = 0; i < n * audio->channels; ++i)
          reinterpret_cast<int16_t *>(buf)[i] = std::clamp(src[i], -1.f, 1.f) * 32767.f;
        size = n * audio->channels * 2;
        pos += n;
      } else if (!eos) {
        size = static_cast<size_t>(stride) * rows * 3 / 2;
        if (size > capacity) throw std::runtime_error("AVC input buffer too small");
        toNv12(frames[pos++], buf, stride, rows);
      }
      check(AMediaCodec_queueInputBuffer(c, in, 0, size, pts,
                                        eos ? AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM : 0),
            "Queue encoder input");
    }
    AMediaCodecBufferInfo info{};
    const auto out = AMediaCodec_dequeueOutputBuffer(c, &info, in >= 0 ? 0 : 10000);
    if (out == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
      Format output(AMediaCodec_getOutputFormat(c), AMediaFormat_delete);
      track.index = AMediaMuxer_addTrack(mux, output.get());
      if (track.index < 0) throw std::runtime_error("Cannot add MP4 track");
    } else if (out >= 0) {
      idle = 0;
      if (info.size && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) {
        size_t capacity;
        auto *buf = AMediaCodec_getOutputBuffer(c, out, &capacity);
        if (!buf || info.offset < 0 || info.size < 0 ||
            static_cast<size_t>(info.offset) + info.size > capacity)
          throw std::runtime_error("Invalid encoded sample");
        buf += info.offset;
        info.offset = 0;
        track.samples.push_back({info, {buf, buf + info.size}});
      }
      check(AMediaCodec_releaseOutputBuffer(c, out, false), "Release encoded sample");
      if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) break;
    } else if (++idle > 1000) {
      throw std::runtime_error("MediaCodec timed out");
    }
  }
  check(AMediaCodec_stop(c), "Stop encoder");
  if (track.index < 0 || track.samples.empty()) throw std::runtime_error("Empty MP4 track");
  return track;
}

inline void writeMp4(int fd, const sd_image_t *frames, int count, int fps,
                     const sd_audio_t *audio, const std::function<void()> &check_cancelled) {
  // The backend runs as a native executable. MediaCodec needs a Binder
  // thread pool for its callbacks, which an Android app process starts for us.
  static void *binder = dlopen("libbinder_ndk.so", RTLD_NOW);
  static auto start = binder ? reinterpret_cast<void (*)()>(dlsym(binder, "ABinderProcess_startThreadPool")) : nullptr;
  if (!start) throw std::runtime_error("MediaCodec requires Android 10 or later");
  start();
  Muxer mux(AMediaMuxer_new(fd, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4), AMediaMuxer_delete);
  if (!mux) throw std::runtime_error("Cannot open MP4 muxer");
  auto video = encode(mux.get(), frames, count, fps, nullptr, check_cancelled);
  auto sound = audio ? encode(mux.get(), frames, count, fps, audio, check_cancelled) : Track{};
  check(AMediaMuxer_start(mux.get()), "Start MP4 muxer");
  size_t v = 0, a = 0;
  while (v < video.samples.size() || a < sound.samples.size()) {
    check_cancelled();
    const bool nextVideo = a == sound.samples.size() ||
        (v < video.samples.size() &&
         video.samples[v].info.presentationTimeUs <= sound.samples[a].info.presentationTimeUs);
    const auto &track = nextVideo ? video : sound;
    const auto &sample = track.samples[nextVideo ? v++ : a++];
    check(AMediaMuxer_writeSampleData(mux.get(), track.index, sample.bytes.data(), &sample.info),
          "Write MP4 sample");
  }
  check(AMediaMuxer_stop(mux.get()), "Finalize MP4");
}
}  // namespace video
