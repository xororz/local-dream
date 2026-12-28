cmake_minimum_required(VERSION 3.18)
project(dit_engine C CXX)

# Built as its own project, not a subdirectory of the core: stable-diffusion.cpp
# and the ggml Hexagon backend want a newer -march and a higher API level than
# the core, which still has to run on every device we support. The two only
# share include/DitEngine.h.

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(SDCPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../3rdparty/stable-diffusion.cpp")

# Local fixes that have not landed in the pinned upstream revisions, in the order they were made. Later ones
# change lines of earlier ones, so only the last one that is in the tree can be checked by reversing it: look
# for it from the end, then apply those after it. That keeps reconfiguring idempotent.
function(apply_local_patches work_dir)
    set(missing "")
    set(rest ${ARGN})
    while(rest)
        list(POP_BACK rest patch_file)
        execute_process(
            COMMAND git apply --reverse --check "${CMAKE_CURRENT_SOURCE_DIR}/${patch_file}"
            WORKING_DIRECTORY "${work_dir}"
            RESULT_VARIABLE already_applied
            OUTPUT_QUIET ERROR_QUIET
        )
        if(already_applied EQUAL 0)
            break()
        endif()
        list(PREPEND missing "${patch_file}")
    endwhile()
    foreach(patch_file IN LISTS missing)
        execute_process(
            COMMAND git apply "${CMAKE_CURRENT_SOURCE_DIR}/${patch_file}"
            WORKING_DIRECTORY "${work_dir}"
            RESULT_VARIABLE patch_result
            ERROR_VARIABLE patch_error
        )
        if(NOT patch_result EQUAL 0)
            message(FATAL_ERROR "${patch_file}: ${patch_error}")
        endif()
    endforeach()
endfunction()

apply_local_patches("${SDCPP_DIR}"
    stable-diffusion.cpp.patch
    # Qwen Image 2.1 had no graph cuts, so its 3.5 GB DiT always ran as one segment
    # and failed wherever the HTP budget is smaller (the Xperia 1 V, v73, maps ~2 GiB).
    # Cut the prelude and every block so --max-vram can stream it like FLUX.
    stable-diffusion.cpp-qwen21-graph-cut.patch
    # Optional per-segment compute buffer ceiling on HTP backends (LOCALDREAM_HTP_MAX_COMPUTE_MIB, set
    # by DitEngine on v73 only). Unset, nothing changes.
    stable-diffusion.cpp-htp-compute-limit.patch
    # Anima rope without GGML_OP_REPEAT: apply_rope() grew a size-1 first dimension to 2 and multiplied
    # 2-float rows, which the HTP kernels run element by element (~60% of DiT time on v73). The rope is
    # now x*C + swap_halves(x)*S on d_head-long rows, from tables built on the host.
    stable-diffusion.cpp-anima-rope-table.patch
    # Anima: QK norm + RoPE of the self-attention as one op (GGML_OP_QKNORM_ROPE).
    stable-diffusion.cpp-anima-fused-rope.patch
    # Anima: LayerNorm + scale + shift as one op (GGML_OP_NORM_MODULATE).
    stable-diffusion.cpp-anima-fused-adaln.patch
    # Anima: GELU inside the ConvRot matmul before it. LOCALDREAM_FAST_KERNELS=0 goes back to the plain ops.
    stable-diffusion.cpp-anima-fast-kernels.patch
    # Anima: the HMX attention kernel below.
    stable-diffusion.cpp-anima-fast-flash-attn.patch
    # Read the weights with several threads and ahead of time, and log where the time goes ("[timing]").
    stable-diffusion.cpp-fast-load-timing.patch
    # Qwen Image 2.1: the fused ops, prompt cache, and copies in RAM of the blocks that do not fit on the NPU.
    stable-diffusion.cpp-qwen21-fast.patch
    # Load the next blocks in the background while the NPU computes, and keep results in the kernels' own layout
    # between the matmuls and the attention. The video models (Wan, MiniMax-H3) keep the prefetch from
    # storage of stable-diffusion.cpp.
    stable-diffusion.cpp-stream-ahead.patch
    # MiniMax-H3-Image on 8 Gen 2/3: its blocks with the fused ops, the text encoder of Qwen Image 2.1 with the
    # ClipProj layers in place of the 27B one, and its VAE. The published INT4 file is used as it is: the loader
    # reorders the rows of q and k, and the token refiner is converted to INT4 once, to a file beside it.
    # Files with packed weights (dit_engine_api.pack_weights) can be read. FastH3, the video model, runs as before.
    stable-diffusion.cpp-h3-image.patch
)
apply_local_patches("${SDCPP_DIR}/ggml"
    ggml.patch
    # v73 (8 Gen 2) DMA push: keep one ring entry per push when a transfer exceeds
    # the 16-bit 2d descriptor fields. Kept separate so trees that already carry
    # ggml.patch pick it up without a reset. Only libggml-htp-v73.so changes.
    ggml-v73-dma.patch
    # Pre-v79 (8 Gen 2/3) GroupNorm: keep f16 accumulators in qf32 like the f32
    # path, as accum_finish() expects. Fixes black/solid-colour DiT VAE output.
    # v79+ is bit-identical.
    ggml-pre-v79-groupnorm.patch
    # Single HTP device (always below v75, ndev 1 on v75+): measure how much the
    # session can map (256 MiB steps, up to the old 3000 MiB, or the v75+ default)
    # instead of assuming it, and expose it through ggml_backend_hexagon_dev_get_vmem
    # so DitEngine can size --max-vram from it.
    ggml-v73-vmem-measure.patch
    # v73 (8 Gen 2): a dspqueue read/write failure marks the session lost and returns an error to the
    # caller instead of GGML_ABORT, so the host process survives (and DitEngine can say why). v75+ keeps
    # the upstream abort.
    ggml-hexagon-soft-fail.patch
    # HTP concat along dim 0 (3-D and up) copied one element at a time; copy it row by row. Used by the
    # Anima rope table above.
    ggml-hexagon-concat-rows.patch
    # RMS_NORM_MUL_SILU (Wan VAE) on v73: its 2d DMA needs a plane-sized stride that the 16-bit descriptor
    # cannot hold, so every transfer took the DSP's row-by-row cpu copy. Queue one 1d descriptor per row.
    ggml-hexagon-rmsnorm-silu-dma.patch
    # DMA writes the results of many ops past the DSP's cache, but only the inputs of an op were cleaned. Lines of an
    # older tensor in the memory of the output that were still dirty could be written back later, over the result.
    ggml-hexagon-stale-cache.patch
    # Flash attention on HMX with a faster softmax and data path.
    ggml-hexagon-fast-flash-attn.patch
    # GroupNorm of the VAE with HVX on all threads, faster repacking of ConvRot weights.
    ggml-hexagon-fast-vae-load.patch
    # Steps around a matmul in one pass: LayerNorm + scale + shift (NORM_MODULATE), QK norm + RoPE for both ways to
    # pair the columns, and the ConvRot matmul with norm, RoPE, GELU or SwiGLU in its data path. Also what loading in
    # the background needs, such as buffers that can give up their memory and get it back.
    ggml-hexagon-fused-ops.patch
    # A lost wakeup in the DSP's worker queue (a model could stop for good), wrong vectors in ConvRot matmuls and
    # convolutions before v79, and an error instead of waiting forever for a DSP that does not answer.
    ggml-hexagon-dsp-fixes.patch
    # MiniMax-H3-Image: what its blocks and its VAE need from the fused ops above.
    ggml-hexagon-h3-image.patch
)

set(GGML_HEXAGON ON CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
# The skels are cross-compiled for the DSP by the Hexagon toolchain; keep the
# prebuilt FastRPC libraries for the Android host side.
set(PREBUILT_LIB_DIR "android_aarch64" CACHE STRING "" FORCE)

add_subdirectory("${SDCPP_DIR}" sdcpp EXCLUDE_FROM_ALL)

add_library(dit_engine SHARED DitEngine.cpp)

target_include_directories(dit_engine PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../include"
    "${SDCPP_DIR}/include"
    "${SDCPP_DIR}/ggml/include"
)

target_link_libraries(dit_engine PRIVATE stable-diffusion log mediandk dl)

# One exported symbol; everything else stays internal so the core cannot drift
# into calling stable-diffusion.cpp directly. -fvisibility only covers this
# file's own objects, so the version script is what actually hides the symbols
# pulled in from libstable-diffusion.a and ggml.
target_compile_options(dit_engine PRIVATE -fvisibility=hidden)
target_link_options(dit_engine PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/dit_engine.map"
    "-Wl,-s"
)

set_target_properties(dit_engine PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib/${CMAKE_ANDROID_ARCH_ABI}"
)

# The DSP-side skels are loaded by FastRPC at run time, so nothing links them
# and EXCLUDE_FROM_ALL would otherwise leave them unbuilt. They ship in the
# same package as the engine, so tie them to this target.
foreach(htp_version v73 v75 v79 v81 v85)
    if(TARGET htp-${htp_version})
        add_dependencies(dit_engine htp-${htp_version})
    endif()
endforeach()
