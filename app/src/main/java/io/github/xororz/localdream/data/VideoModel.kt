package io.github.xororz.localdream.data

import android.content.Context
import io.github.xororz.localdream.R
import java.io.File

enum class VideoModel(
    val kind: String,
    val defaultWidth: Int,
    val defaultHeight: Int,
    val defaultSeconds: Int,
    val steps: Int,
    private val title: String,
    private val description: Int,
    private val size: String,
    private val files: List<String>,
) {
    FASTWAN(
        "fastwan",
        1280,
        704,
        5,
        3,
        "FastWan2.2 TI2V 5B",
        R.string.fastwan_description,
        "10GB",
        listOf(
            "NidAll/FastWan2.2-TI2V-5B-INT8-ConvRot/resolve/main/" +
                "fastwan2.2_ti2v_5b_int8_convrot.safetensors|dit.safetensors",
            "chatpig/umt5xxl-encoder-gguf/resolve/main/umt5xxl-encoder-q4_0.gguf|llm.gguf",
            "Comfy-Org/Wan-2.2/resolve/main/split_files/vae/wan2.2_vae.safetensors|vae.safetensors",
        ),
    ),
    FASTH3(
        "fasth3",
        832,
        480,
        10,
        4,
        "FastH3 VSA DataFree",
        R.string.fasth3_description,
        "53.5GB",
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

    // The backend type was previously a valid custom model name. Keep
    // imported files, preferences and history under that original ID.
    val id = "video_$kind"
    val defaultResolution = Resolution(defaultWidth, defaultHeight)

    // Use the nearest valid frame count at 24 fps, including the initial frames.
    fun framesForSeconds(seconds: Int): Int {
        val target = seconds * FPS
        return when (this) {
            FASTWAN -> target + 1
            FASTH3 -> 5 + ((target - 5 + 8) / 17) * 17
        }
    }

    // Match parseVideoSettings in the core. H3 groups 32px patches into
    // 4x4x4 tiles, with separately padded text and stereo audio prefixes.
    fun fitsVsa(width: Int, height: Int, seconds: Int, prompt: String): Boolean {
        if (this != FASTH3) return true
        val frames = framesForSeconds(seconds)
        val latentFrames = 2 + (frames - 5) / 17 * 5
        val videoTiles = ((width + 127) / 128) * ((height + 127) / 128) * ((latentFrames + 3) / 4)
        val audioFrames = (frames * 40 + FPS / 2) / FPS
        val audioTiles = (2 * audioFrames + 63) / 64
        // Qwen's byte BPE uses at most one token per UTF-8 byte.
        val textTiles = (prompt.toByteArray().size + 63) / 64
        return videoTiles + audioTiles + textTiles <= 1024
    }

    fun model(context: Context, baseUrl: String) = Model(
        id = id,
        name = title,
        description = context.getString(description),
        baseUrl = baseUrl,
        packageFiles = files,
        generationSize = defaultWidth,
        approximateSize = size,
        isDownloaded = Model.isDitPackageDownloaded(context, id, kind, files),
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
        const val FPS = 24
        const val SIZE_STEP = 32
        val sizes = 256..DitResolution.MAX_SIZE step SIZE_STEP
        val durations = 1..15

        fun supportsSize(value: Int) = value in sizes

        fun fromKind(kind: String): VideoModel? = entries.find { it.kind == kind }

        fun isPackageId(id: String, ignoreCase: Boolean = false) = entries.any { it.id.equals(id, ignoreCase) }

        // Even a new package ID can already belong to a custom import. Only
        // show a built-in there after the owner has moved or renamed it.
        internal fun conflictsWithImport(dir: File) = isPackageId(dir.name) && Model.hasCustomMarker(dir)
    }
}
