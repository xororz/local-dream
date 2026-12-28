package io.github.xororz.localdream.data

import android.content.Context
import io.github.xororz.localdream.R

enum class VideoModel(
    val kind: String,
    val width: Int,
    val height: Int,
    val steps: Int,
    private val title: String,
    private val description: Int,
    private val size: String,
    private val files: List<String>,
) {
    FASTWAN(
        "fastwan", 1280, 704, 3,
        "FastWan2.2 TI2V 5B", R.string.fastwan_description, "10GB",
        listOf(
            "NidAll/FastWan2.2-TI2V-5B-INT8-ConvRot/resolve/main/" +
                "fastwan2.2_ti2v_5b_int8_convrot.safetensors|dit.safetensors",
            "chatpig/umt5xxl-encoder-gguf/resolve/main/umt5xxl-encoder-q4_0.gguf|llm.gguf",
            "Comfy-Org/Wan-2.2/resolve/main/split_files/vae/wan2.2_vae.safetensors|vae.safetensors",
        ),
    ),
    FASTH3(
        "fasth3", 832, 480, 4,
        "FastH3 VSA DataFree", R.string.fasth3_description, "53.5GB",
        listOf(
            "Kijai/MiniMax-H3-experimental/resolve/main/" +
                "minimax_h3_fastvideo_vsa_datafree_1300step_4step_int8_convrot.safetensors|dit.safetensors",
            "Comfy-Org/MiniMax-H3/resolve/main/text_encoders/" +
                "qwen3vl_32b_minimax_h3_int8_convrot.safetensors|llm.safetensors",
            "Comfy-Org/MiniMax-H3/resolve/main/vae/minimax_h3_video_vae_int8_convrot.safetensors|vae.safetensors",
            "Comfy-Org/MiniMax-H3/resolve/main/vae/minimax_h3_audio_vae_fp32.safetensors|audio_vae.safetensors",
        ),
    ),
    ;

    fun model(context: Context, baseUrl: String) = Model(
        id = kind,
        name = title,
        description = context.getString(description),
        baseUrl = baseUrl,
        packageFiles = files,
        generationSize = width,
        approximateSize = size,
        isDownloaded = Model.isDitPackageDownloaded(context, kind, kind, files),
        codeDefaults = ModelConfig(
            prompt = "An orange tabby cat sprints through a lantern-lit night market after rain. " +
                "A low tracking shot follows it as it leaps over a puddle. Reflections shimmer on wet cobblestones.",
            negativePrompt = "",
            steps = steps.toFloat(),
            cfg = 1f,
            scheduler = if (this == FASTWAN) "lcm" else "euler",
        ),
        ditKind = kind,
    )

    companion object {
        fun fromKind(kind: String): VideoModel? = entries.find { it.kind == kind }
    }
}
