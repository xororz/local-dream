package io.github.xororz.localdream.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.xororz.localdream.R
import io.github.xororz.localdream.service.ModelDownloadService
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Immutable
data class Resolution(val width: Int, val height: Int) {
    val isSquare: Boolean get() = width == height

    override fun toString(): String = if (isSquare) {
        "$width×$width"
    } else {
        "$width×$height"
    }
}

object PatchScanner {
    private val squarePatchPattern = Regex("""^(\d+)\.patch$""")
    private val rectangularPatchPattern = Regex("""^(\d+)x(\d+)\.patch$""")

    fun scanAvailableResolutions(context: Context, modelId: String): List<Resolution> {
        val modelDir = File(Model.getModelsDir(context), modelId)
        if (!modelDir.exists() || !modelDir.isDirectory) {
            return emptyList()
        }

        val resolutions = mutableListOf<Resolution>()

        modelDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach

            squarePatchPattern.matchEntire(file.name)?.let { match ->
                val size = match.groupValues[1].toIntOrNull()
                if (size != null && size > 0) {
                    resolutions.add(Resolution(size, size))
                }
            }

            rectangularPatchPattern.matchEntire(file.name)?.let { match ->
                val width = match.groupValues[1].toIntOrNull()
                val height = match.groupValues[2].toIntOrNull()
                if (width != null && height != null && width > 0 && height > 0) {
                    resolutions.add(Resolution(width, height))
                }
            }
        }

        return resolutions.distinct().sortedBy { it.width * it.height }
    }
}

private fun getDeviceSoc(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
    Build.SOC_MODEL
} else {
    "CPU"
}

@Immutable
data class DownloadProgress(val progress: Float, val downloadedBytes: Long, val totalBytes: Long)

val chipsetModelSuffixes = mapOf(
    "SM8475" to "8gen1",
    "SM8450" to "8gen1",
    "SM8550" to "8gen2",
    "SM8550P" to "8gen2",
    "QCS8550" to "8gen2",
    "QCM8550" to "8gen2",
    "SM8650" to "8gen2",
    "SM8650P" to "8gen2",
    "SM8750" to "8gen2",
    "SM8750P" to "8gen2",
    "SM8850" to "8gen2",
    "SM8850P" to "8gen2",
    "SM8735" to "8gen2",
    "SM8845" to "8gen2",
    "SM8950" to "8gen2",
    "SM8975" to "8gen2",
    "CQ8725S" to "8gen2",
)

sealed class DownloadResult {
    data object Success : DownloadResult()
    data class Error(val message: String) : DownloadResult()
    data class Progress(val progress: DownloadProgress) : DownloadResult()
}

sealed class RenameResult {
    data object Success : RenameResult()

    // Caller decides messaging; BlankName/Reserved/Exists are recoverable input
    // errors, Io means the on-disk move failed.
    enum class Reason { BlankName, Reserved, Exists, Io }
    data class Error(val reason: Reason) : RenameResult()
}

@Immutable
data class Model(
    val id: String,
    val name: String,
    val description: String,
    val baseUrl: String,
    val fileUri: String = "",
    val generationSize: Int = 512,
    val approximateSize: String = "1GB",
    val isDownloaded: Boolean = false,
    // Defaults written in code for this model; only the fields it cares about.
    val codeDefaults: ModelConfig = ModelConfig(),
    // Defaults read from config.json in the model directory, if present.
    val configDefaults: ModelConfig = ModelConfig(),
    val runOnCpu: Boolean = false,
    val isCustom: Boolean = false,
    val isSdxl: Boolean = false,
    val isAnima: Boolean = false,
    // The backend type for image and video packages run by libdit_engine.so.
    val ditKind: String = "",
    // Files that make up a package downloaded file-by-file rather than as one
    // zip, as "<path under baseUrl>|<name on disk>" pairs. Used by the DiT
    // packages: they are too large to unpack from an archive on device, and
    // their parts are pulled straight from the repositories that publish them
    // instead of being rehosted.
    val packageFiles: List<String> = emptyList(),
    // For models whose license limits where and how they may be used: the download only starts
    // after the user has accepted licenseConsent.
    val licenseNotice: String = "",
    val licenseConsent: String = "",
    val licenseUrl: String = "",
    // Page on which the user has to ask for access before the download works, see HuggingFaceToken.
    val accessUrl: String = "",
) {
    val isDit: Boolean get() = ditKind.isNotEmpty()
    val videoModel: VideoModel? get() = VideoModel.fromKind(ditKind)

    // Per-field priority: code defaults > config.json > global defaults.
    val defaults: GenerationDefaults
        get() = codeDefaults.withFallback(configDefaults).resolve()

    // SDXL and Anima both render on a fixed 1024 canvas and reach non-1:1
    // outputs via aspect-ratio inpaint padding; the run screen treats them
    // alike for default size and aspect-ratio handling (ultrafix stays
    // SDXL-only). SD1.5 NPU/CPU use their own sizes / resolution patches.
    val usesFixedCanvas: Boolean
        get() = isSdxl || isAnima

    // These DiT models use RoPE, so the run screen uses
    // independent width/height controls instead of a fixed canvas plus padding.
    val supportsFreeResolution: Boolean
        get() = isDit && videoModel == null

    // Backend --type value; each type implies the full model file layout.
    val backendType: String
        get() = when {
            isDit -> ditKind
            isAnima -> "anima"
            isSdxl -> if (runOnCpu) "sdxlmnn" else "sdxl"
            runOnCpu -> "sd15cpu"
            else -> "sd15npu"
        }

    fun startDownload(context: Context) {
        // A multi-file package carries its sources in packageFiles instead.
        if (isCustom || (fileUri.isEmpty() && packageFiles.isEmpty())) return

        val intent = Intent(context, ModelDownloadService::class.java).apply {
            action = ModelDownloadService.ACTION_START_DOWNLOAD
            putExtra(ModelDownloadService.EXTRA_MODEL_ID, id)
            putExtra(ModelDownloadService.EXTRA_MODEL_NAME, name)
            if (packageFiles.isNotEmpty()) {
                putExtra(ModelDownloadService.EXTRA_FILE_URL, baseUrl.removeSuffix("/"))
                putExtra(
                    ModelDownloadService.EXTRA_MODEL_TYPE,
                    ModelDownloadService.TYPE_MULTI_FILE,
                )
                putStringArrayListExtra(
                    ModelDownloadService.EXTRA_FILE_NAMES,
                    ArrayList(packageFiles),
                )
                // Written only after every file lands, so a partial download
                // is never picked up as an installed model.
                putExtra(ModelDownloadService.EXTRA_MARKER_FILE, markerFileName(ditKind))
            } else {
                putExtra(
                    ModelDownloadService.EXTRA_FILE_URL,
                    "${baseUrl.removeSuffix("/")}/$fileUri",
                )
                putExtra(ModelDownloadService.EXTRA_IS_ZIP, fileUri.endsWith(".zip"))
                putExtra(ModelDownloadService.EXTRA_MODEL_TYPE, ModelDownloadService.TYPE_SD)
            }
        }

        context.startForegroundService(intent)
    }

    suspend fun deleteModel(context: Context, keepHistory: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        try {
            val modelDir = File(getModelsDir(context), id)
            if (!isCustom && VideoModel.conflictsWithImport(modelDir)) return@withContext false
            val generationPreferences = GenerationPreferences(context)

            if (!keepHistory) {
                HistoryManager(context).clearHistoryForModel(id)
            }
            generationPreferences.clearPreferencesForModel(id)
            PinnedModels.unpin(context, listOf(id))

            if (modelDir.exists() && modelDir.isDirectory) {
                val deleted = modelDir.deleteRecursively()
                Log.d("Model", "Delete model $id: $deleted")
                deleted
            } else {
                Log.d("Model", "Model does not exist: $id")
                false
            }
        } catch (e: Exception) {
            Log.e("Model", "error: ${e.message}")
            false
        }
    }

    // Rename a custom model, migrating every artifact keyed by its id: the
    // model directory, history (files + DB rows), per-model preferences and the
    // pinned list. The model directory is moved first because scanCustomModels()
    // keys off it; if that move fails nothing else is touched.
    suspend fun rename(context: Context, newName: String): RenameResult = withContext(Dispatchers.IO) {
        val newId = newName.replace(" ", "")
        when {
            newId.isEmpty() -> return@withContext RenameResult.Error(RenameResult.Reason.BlankName)

            newId == id -> return@withContext RenameResult.Success

            ModelRepository.isReservedModelId(newId, ModelStorage.ignoresCase(context)) ->
                return@withContext RenameResult.Error(RenameResult.Reason.Reserved)
        }

        val modelsDir = getModelsDir(context)
        val oldDir = File(modelsDir, id)
        val newDir = File(modelsDir, newId)
        if (!oldDir.exists()) return@withContext RenameResult.Error(RenameResult.Reason.Io)
        if (newDir.exists()) return@withContext RenameResult.Error(RenameResult.Reason.Exists)

        if (!oldDir.renameTo(newDir)) {
            return@withContext RenameResult.Error(RenameResult.Reason.Io)
        }

        // The directory move is the commit point: the model is now usable under
        // its new id. Migrate the remaining artifacts best-effort. A rare failure
        // here degrades gracefully (saved params/history may not carry over) but
        // must not be reported as a failed rename, since the model HAS been
        // renamed. Cancellation must still propagate.
        try {
            HistoryManager(context).renameModel(id, newId)
            GenerationPreferences(context).migratePreferencesForModel(id, newId)
            PinnedModels.rename(context, id, newId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("Model", "rename post-move migration partly failed: ${e.message}")
        }
        RenameResult.Success
    }

    companion object {
        private fun ditFile(defaultFile: String, convRot: String): String = if (DitEngine.usesConvRotWeights()) {
            "$convRot|${DitEngine.CONVROT_DIT}"
        } else {
            defaultFile
        }

        // Where each part of a DiT package comes from, and the name the
        // native side expects on disk (see PipelineDit). The weights are
        // pulled from the repositories that publish them rather than rehosted:
        // DiTs, text encoders and VAEs are already converted to the formats
        // stable-diffusion.cpp reads.
        val ZIMAGE_PACKAGE_FILES = listOf(
            ditFile(
                "Kijai/Z-Image_comfy_fp8_scaled/resolve/main/" +
                    "z-image-turbo_fp8_scaled_e4m3fn_KJ.safetensors|dit.safetensors",
                "JoaoZaokk/Z-Image-Turbo-W4A4-ConvRot/resolve/main/zimage_turbo_w4a4.safetensors",
            ),
            "zhiyuanasad/z_image_turbo_adreno/resolve/main/llm.gguf|llm.gguf",
            "zhiyuanasad/z_image_turbo_adreno/resolve/main/vae.safetensors|vae.safetensors",
            "Tongyi-MAI/Z-Image-Turbo/resolve/main/tokenizer/tokenizer.json|tokenizer.json",
        )

        val KLEIN_PACKAGE_FILES = listOf(
            ditFile(
                "black-forest-labs/FLUX.2-klein-4b-fp8/resolve/main/" +
                    "flux-2-klein-4b-fp8.safetensors|dit.safetensors",
                "toxicdog/FLUX.2-klein-4B-INT4-ConvRot/resolve/main/flux-2-klein-4b-int4_convrot.safetensors",
            ),
            "zhiyuanasad/flux2_klein_adreno/resolve/main/llm.gguf|llm.gguf",
            "zhiyuanasad/flux2_klein_adreno/resolve/main/vae.safetensors|vae.safetensors",
            "Qwen/Qwen3-4B/resolve/main/tokenizer.json|tokenizer.json",
        )

        val KLEIN_9B_PACKAGE_FILES = listOf(
            ditFile(
                "leejet/FLUX.2-klein-9B-GGUF/resolve/main/flux-2-klein-9b-Q4_0.gguf|dit.gguf",
                "ariaotp/INT4-ConvRot-W4A4-ComfyUI/resolve/main/Flux2-Klein-9B/flux-2-klein-9b-int4_convrot.safetensors",
            ),
            "bartowski/Qwen_Qwen3-8B-GGUF/resolve/main/Qwen_Qwen3-8B-Q4_0.gguf|llm.gguf",
            "zhiyuanasad/flux2_klein_adreno/resolve/main/vae.safetensors|vae.safetensors",
            "Qwen/Qwen3-8B/resolve/main/tokenizer.json|tokenizer.json",
        )

        val FLUX3_PACKAGE_FILES = listOf(
            ditFile(
                "unsloth/flux-3-image-klein/resolve/main/variants/fp8r/" +
                    "model.safetensors|dit.safetensors",
                "toxicdog/FLUX.3-Image-Klein-INT4-ConvRot-ComfyUI/resolve/main/" +
                    "diffusion_models/flux3_image_klein_sd_int4_convrot.safetensors",
            ),
            "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/" +
                "Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf|llm.gguf",
            "zhiyuanasad/flux2_klein_adreno/resolve/main/vae.safetensors|vae.safetensors",
            "Qwen/Qwen3-VL-4B-Instruct/resolve/main/tokenizer.json|tokenizer.json",
        )

        val QWEN_IMAGE_2_1_PACKAGE_FILES = listOf(
            ditFile(
                "unsloth/Qwen-Image-2.1-FP8/resolve/main/" +
                    "Qwen-Image-2.1-FP8.safetensors|dit.safetensors",
                "poor7/Models/resolve/main/qwen_image_2.1-int4_convrot.safetensors",
            ),
            "bartowski/Qwen_Qwen3-VL-8B-Instruct-GGUF/resolve/main/" +
                "Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf|llm.gguf",
            "bartowski/Qwen_Qwen3-VL-8B-Instruct-GGUF/resolve/main/" +
                "mmproj-Qwen_Qwen3-VL-8B-Instruct-f16.gguf|llm_vision.gguf",
            "Qwen/Qwen3-VL-8B-Instruct/resolve/main/tokenizer.json|tokenizer.json",
            "Comfy-Org/Qwen-Image-2.1/resolve/main/vae/" +
                "qwen_image_2.1_vae_bf16.safetensors|vae.safetensors",
        )

        val QWEN_IMAGE_2_1_TURBO_PACKAGE_FILES = listOf(
            ditFile(
                "unsloth/Qwen-Image-2.1-Turbo-FP8/resolve/main/" +
                    "Qwen-Image-2.1-Turbo-FP8.safetensors|dit.safetensors",
                "toxicdog/Qwen-Image-2.1-Turbo-INT4-ConvRot/resolve/main/" +
                    "diffusion_models/qwen_image_2.1_turbo_int4_convrot.safetensors",
            ),
        ) + QWEN_IMAGE_2_1_PACKAGE_FILES.drop(1)

        val KREA_2_TURBO_PACKAGE_FILES = listOf(
            ditFile(
                "gguf-org/krea-2-gguf/resolve/main/krea2_turbo-mxfp4_moe.gguf|dit.gguf",
                "poor7/Models/resolve/main/krea2_turbo_int4.safetensors",
            ),
            "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/" +
                "Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf|llm.gguf",
            "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/" +
                "mmproj-Qwen_Qwen3-VL-4B-Instruct-f16.gguf|llm_vision.gguf",
            "Qwen/Qwen3-VL-4B-Instruct/resolve/main/tokenizer.json|tokenizer.json",
            "Osrivers/wan_2.1_vae.safetensors/resolve/main/wan_2.1_vae.safetensors|vae.safetensors",
        )

        // Only on ConvRot devices: there is no smaller file than INT4 that newer ones
        // could read. The engine converts the 16 bit part of the DiT on the first start.
        val MINIMAX_H3_IMAGE_PACKAGE_FILES = miniMaxH3ImagePackageFiles(
            "toxicdog/MiniMax-H3-Image-INT4-ConvRot/resolve/main/diffusion_models/" +
                "minimax_h3_image_pruned_int4_convrot.safetensors",
        )

        // Quantized with GPTQ and already packed. The license wants the user's agreement before
        // access, so the author approves each download.
        const val MINIMAX_H3_IMAGE_GPTQ_REPO = "CloverTech/MiniMax-H3-Image-INT4-GPTQ-LocalDream"
        val MINIMAX_H3_IMAGE_GPTQ_PACKAGE_FILES = miniMaxH3ImagePackageFiles(
            "$MINIMAX_H3_IMAGE_GPTQ_REPO/resolve/main/" +
                "minimax_h3_image_pruned_int4_convrot_gptq.packed.safetensors",
        )

        private fun miniMaxH3ImagePackageFiles(dit: String) = listOf(
            "$dit|${DitEngine.CONVROT_DIT}",
            "bartowski/Qwen_Qwen3-VL-8B-Instruct-GGUF/resolve/main/" +
                "Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf|llm.gguf",
            "NicoLab28/ClipProj-MiniMax-H3/resolve/main/" +
                "mmh3-8b-ClipProj-v3.1.safetensors|connectors.safetensors",
            "Comfy-Org/MiniMax-H3-Image/resolve/main/vae/" +
                "minimax_h3_image_vae_fp16.safetensors|vae.safetensors",
            "Qwen/Qwen3-VL-8B-Instruct/resolve/main/tokenizer.json|tokenizer.json",
        )

        // Anima turbo v1.2 on the DiT engine. sd.cpp recognises Anima from the
        // llm_adapter weights in the DiT file, so the package only needs the
        // usual dit/llm/vae/tokenizer layout. ConvRot devices (v73/v75) get the
        // INT4 convrot_w4a4 conversion; newer ones read the original bf16 file.
        // The text encoder is Qwen3 0.6B Base: at this size Q8_0 costs ~0.6GB
        // and the Hexagon backend runs Q8_0 matmuls natively.
        private fun animaTurboPackageFiles(convRot: String) = listOf(
            ditFile(
                "circlestone-labs/Anima/resolve/main/split_files/diffusion_models/" +
                    "anima-turbo-v1.2.safetensors|dit.safetensors",
                convRot,
            ),
            "mradermacher/Qwen3-0.6B-Base-GGUF/resolve/main/Qwen3-0.6B-Base.Q8_0.gguf|llm.gguf",
            "circlestone-labs/Anima/resolve/main/split_files/vae/qwen_image_vae.safetensors|vae.safetensors",
            "Qwen/Qwen3-0.6B-Base/resolve/main/tokenizer.json|tokenizer.json",
        )

        val ANIMA_TURBO_PACKAGE_FILES = animaTurboPackageFiles(
            "CloverTech/Anima-turbo-v1.2-INT4-ConvRot/resolve/main/" +
                "anima-turbo-v1.2-int4_convrot.safetensors",
        )

        val ANIMA_TURBO_GPTAQ_PACKAGE_FILES = animaTurboPackageFiles(
            "CloverTech/Anima-turbo-v1.2-INT4-ConvRot-GPTAQ/resolve/main/" +
                "anima-turbo-v1.2-int4_convrot_gptaq.safetensors",
        )

        fun isDeviceSupported(): Boolean {
            val soc = getDeviceSoc()
            return getChipsetSuffix(soc) != null
        }

        fun isQualcommDevice(): Boolean {
            val soc = getDeviceSoc().uppercase()
            val prefixes = listOf(
                "SM", "QCS", "QCM", "CQ", "IPQ", "SXR", "AIC", "SSG",
                "SC", "SA", "SDM", "MSM", "QRB", "X1E", "X1P",
            )
            return prefixes.any { soc.startsWith(it) }
        }

        fun getChipsetSuffix(soc: String): String? {
            if (soc in chipsetModelSuffixes) {
                return chipsetModelSuffixes[soc]
            }
            if (soc.startsWith("SM")) {
                return "min"
            }
            return null
        }

        fun getModelsDir(context: Context): File = ModelStorage.modelsDir(context)

        private val customMarkers = listOf(
            "finished", "npucustom", "SDXL", "ANIMA",
            "ZIMAGE", "KLEIN", "QWEN_IMAGE_2_1", "KREA_2_TURBO", "ANIMA_DIT",
        )

        internal fun hasCustomMarker(dir: File) = customMarkers.any { File(dir, it).exists() }

        fun isModelDownloaded(context: Context, modelId: String, isCustom: Boolean = false): Boolean {
            if (isCustom) {
                return true
            }

            val modelDir = File(getModelsDir(context), modelId)
            if (!modelDir.exists() || !modelDir.isDirectory) {
                return false
            }

            val files = modelDir.listFiles()
            return files != null && files.isNotEmpty()
        }

        fun isDitPackageDownloaded(
            context: Context,
            modelId: String,
            ditKind: String,
            packageFiles: List<String>,
        ): Boolean {
            val modelDir = File(getModelsDir(context), modelId)
            val marker = markerFileName(ditKind)
            if (marker.isEmpty() || !File(modelDir, marker).isFile) return false
            return packageFiles.all { entry ->
                val remote = entry.substringBefore('|')
                val local = entry.substringAfter('|', remote.substringAfterLast('/'))
                File(modelDir, local).let { it.isFile && it.length() > 0L }
            }
        }

        private fun markerFileName(ditKind: String): String = when (ditKind) {
            "zimage" -> "ZIMAGE"
            "klein" -> "KLEIN"
            "qwen21" -> "QWEN_IMAGE_2_1"
            "krea2turbo" -> "KREA_2_TURBO"
            "animadit" -> "ANIMA_DIT"
            "minimaxh3" -> "MINIMAX_H3"
            else -> VideoModel.fromKind(ditKind)?.name.orEmpty()
        }

        // Upscalers store a single raw weight file; existence must match what
        // performUpscale() actually loads, not just a non-empty directory.
        const val UPSCALER_FILE_NAME = "upscaler.bin"

        fun isUpscalerDownloaded(context: Context, upscalerId: String): Boolean {
            val file = File(File(getModelsDir(context), upscalerId), UPSCALER_FILE_NAME)
            return file.exists() && file.length() > 0
        }
    }
}

@Immutable
data class UpscalerModel(
    val id: String,
    val name: String,
    val description: String,
    val baseUrl: String,
    val fileUri: String,
    val isDownloaded: Boolean = false,
) {
    fun startDownload(context: Context) {
        val intent = Intent(context, ModelDownloadService::class.java).apply {
            action = ModelDownloadService.ACTION_START_DOWNLOAD
            putExtra(ModelDownloadService.EXTRA_MODEL_ID, id)
            putExtra(ModelDownloadService.EXTRA_MODEL_NAME, name)
            putExtra(ModelDownloadService.EXTRA_FILE_URL, "${baseUrl.removeSuffix("/")}/$fileUri")
            putExtra(ModelDownloadService.EXTRA_IS_ZIP, false)
            putExtra(ModelDownloadService.EXTRA_MODEL_TYPE, "upscaler")
        }

        context.startForegroundService(intent)
    }
}

class UpscalerRepository private constructor(private val context: Context) {
    private val generationPreferences = GenerationPreferences(context)
    private val refreshMutex = Mutex()

    var upscalers by mutableStateOf<List<UpscalerModel>>(emptyList())
        private set

    private var isLoaded = false

    suspend fun ensureLoaded() {
        if (isLoaded) return
        refreshMutex.withLock {
            if (isLoaded) return
            val baseUrl = generationPreferences.getBaseUrl()
            upscalers = withContext(Dispatchers.IO) { initializeUpscalers(baseUrl) }
            isLoaded = true
        }
    }

    private fun initializeUpscalers(baseUrl: String): List<UpscalerModel> {
        val soc = getDeviceSoc()
        val suffix = Model.getChipsetSuffix(soc) ?: "min"

        return listOf(
            createAnimeUpscaler(baseUrl, suffix),
            createRealisticUpscaler(baseUrl, suffix),
        )
    }

    private fun createAnimeUpscaler(baseUrl: String, suffix: String): UpscalerModel {
        val id = "upscaler_anime"
        val fileUri =
            "xororz/upscaler/resolve/main/realesrgan_x4plus_anime_6b/upscaler_$suffix.bin"

        val isDownloaded = Model.isUpscalerDownloaded(context, id)

        return UpscalerModel(
            id = id,
            name = context.getString(R.string.upscaler_anime),
            description = context.getString(R.string.upscaler_anime_desc),
            baseUrl = baseUrl,
            fileUri = fileUri,
            isDownloaded = isDownloaded,
        )
    }

    private fun createRealisticUpscaler(baseUrl: String, suffix: String): UpscalerModel {
        val id = "upscaler_realistic"
        val fileUri = "xororz/upscaler/resolve/main/4x_UltraSharpV2_Lite/upscaler_$suffix.bin"

        val isDownloaded = Model.isUpscalerDownloaded(context, id)

        return UpscalerModel(
            id = id,
            name = context.getString(R.string.upscaler_realistic),
            description = context.getString(R.string.upscaler_realistic_desc),
            baseUrl = baseUrl,
            fileUri = fileUri,
            isDownloaded = isDownloaded,
        )
    }

    // Re-read the base URL and rebuild the upscaler list so a base-URL change
    // in settings takes effect without an app restart. Mirrors
    // ModelRepository.refreshAllModels(); the singleton otherwise caches the
    // URL captured at first ensureLoaded().
    suspend fun refreshBaseUrl() {
        refreshMutex.withLock {
            if (!isLoaded) return
            val baseUrl = generationPreferences.getBaseUrl()
            upscalers = withContext(Dispatchers.IO) { initializeUpscalers(baseUrl) }
        }
    }

    suspend fun refreshUpscalerState(upscalerId: String) {
        refreshMutex.withLock {
            val current = upscalers
            upscalers = withContext(Dispatchers.IO) {
                current.map { upscaler ->
                    if (upscaler.id == upscalerId) {
                        val isDownloaded = Model.isUpscalerDownloaded(context, upscaler.id)
                        upscaler.copy(isDownloaded = isDownloaded)
                    } else {
                        upscaler
                    }
                }
            }
        }
    }

    companion object {
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: UpscalerRepository? = null

        fun getInstance(context: Context): UpscalerRepository = instance ?: synchronized(this) {
            instance ?: UpscalerRepository(context.applicationContext).also { instance = it }
        }
    }
}

class ModelRepository private constructor(private val context: Context) {
    private val generationPreferences = GenerationPreferences(context)
    private val refreshMutex = Mutex()

    // Read by the create*Model() builders during a scan; refreshed from
    // preferences at the start of every refresh, always under refreshMutex.
    private var baseUrl = "https://huggingface.co/"

    var models by mutableStateOf<List<Model>>(emptyList())
        private set

    // False until the first disk scan completes; lets the UI tell "still
    // loading" apart from "genuinely no models".
    var isLoaded by mutableStateOf(false)
        private set

    suspend fun ensureLoaded() {
        if (isLoaded) return
        refreshAllModels()
    }

    private fun scanCustomModels(): List<Model> {
        val modelsDir = Model.getModelsDir(context)
        val customModels = mutableListOf<Model>()

        if (modelsDir.exists() && modelsDir.isDirectory) {
            modelsDir.listFiles()?.forEach { dir ->
                if (!dir.isDirectory) return@forEach

                val modelId = dir.name
                if (modelId in RESERVED_MODEL_IDS) {
                    Log.w(
                        "ModelRepository",
                        "skip custom model '$modelId': id conflicts with a built-in model",
                    )
                    return@forEach
                }

                val finishedFile = File(dir, "finished")
                val npuCustomFile = File(dir, "npucustom")
                val sdxlFile = File(dir, "SDXL")
                val animaFile = File(dir, "ANIMA")
                val zImageFile = File(dir, "ZIMAGE")
                val kleinFile = File(dir, "KLEIN")
                val qwenImage21File = File(dir, "QWEN_IMAGE_2_1")
                val krea2TurboFile = File(dir, "KREA_2_TURBO")
                val animaDitFile = File(dir, "ANIMA_DIT")

                when {
                    zImageFile.exists() && DitEngine.isSupportedDevice() ->
                        customModels.add(createCustomModel(dir, isNpu = true, ditKind = "zimage"))

                    kleinFile.exists() && DitEngine.isSupportedDevice() ->
                        customModels.add(createCustomModel(dir, isNpu = true, ditKind = "klein"))

                    qwenImage21File.exists() && DitEngine.isSupportedDevice() ->
                        customModels.add(createCustomModel(dir, isNpu = true, ditKind = "qwen21"))

                    krea2TurboFile.exists() && DitEngine.isSupportedDevice() ->
                        customModels.add(createCustomModel(dir, isNpu = true, ditKind = "krea2turbo"))

                    animaDitFile.exists() && DitEngine.isSupportedDevice() ->
                        customModels.add(createCustomModel(dir, isNpu = true, ditKind = "animadit"))

                    animaFile.exists() ->
                        customModels.add(createCustomModel(dir, isNpu = true, isAnima = true))

                    sdxlFile.exists() ->
                        customModels.add(createCustomModel(dir, isNpu = !File(dir, "unet.mnn").exists(), isSdxl = true))

                    finishedFile.exists() ->
                        customModels.add(createCustomModel(dir, isNpu = false))

                    npuCustomFile.exists() ->
                        customModels.add(createCustomModel(dir, isNpu = true))
                }
            }
        }

        return customModels.sortedBy { it.name.lowercase() }
    }

    private fun createCustomModel(
        modelDir: File,
        isNpu: Boolean = false,
        isSdxl: Boolean = false,
        isAnima: Boolean = false,
        ditKind: String = "",
    ): Model {
        val modelId = modelDir.name
        // Imported models have no code-level defaults: config.json (if
        // bundled in the zip) wins, the generic placeholder prompts below
        // only fill what it leaves unset.
        val placeholders = ModelConfig(
            prompt = "masterpiece, best quality, a cat sat on a mat,",
            negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
        )
        val config = ModelConfig.read(modelDir) ?: ModelConfig()

        return Model(
            id = modelId,
            name = modelId,
            description = context.getString(R.string.custom_model),
            baseUrl = "",
            generationSize = if (isSdxl || isAnima) 1024 else 512,
            approximateSize = "Custom",
            isDownloaded = true,
            configDefaults = config.withFallback(placeholders),
            runOnCpu = !isNpu,
            isCustom = true,
            isSdxl = isSdxl,
            isAnima = isAnima,
            ditKind = ditKind,
        )
    }

    private fun initializeModels(): List<Model> {
        val customModels = scanCustomModels()

        val predefinedModels = mutableListOf<Model>().apply {
            if (DitEngine.isSupportedDevice()) {
                add(createZImageTurboModel())
                add(createFlux2KleinModel())
                add(createFlux2KleinModel(nineB = true))
                add(createFlux3Model())
                add(createQwenImage21Model())
                add(createQwenImage21Model(turbo = true))
                addAll(miniMaxH3ImageModels(context, baseUrl))
                add(createKrea2TurboModel())
                if (DitEngine.usesConvRotWeights()) {
                    add(createAnimaTurboModel(context, baseUrl, gptaq = true))
                    // The GPTQ weights are not offered any more. A copy on the
                    // device stays in the list, to be used and deleted.
                    createAnimaTurboModel(context, baseUrl).takeIf { it.isDownloaded }?.let(::add)
                } else {
                    add(createAnimaTurboModel(context, baseUrl))
                }
                val modelsDir = Model.getModelsDir(context)
                VideoModel.entries.forEach {
                    if (!VideoModel.conflictsWithImport(File(modelsDir, it.id))) add(it.model(context, baseUrl))
                }
            }
            if (isSdxlCapableSoc(getDeviceSoc())) {
                add(createIllustriousV16Model())
                add(createIllustriousV16Dmd2Model())
                add(createCyberRealisticV10Model())
                add(createCyberRealisticV10Dmd2Model())
            }
            add(createAnythingV5Model())
            add(createAnythingV5ModelCPU())
            add(createQteaMixModel())
            add(createQteaMixModelCPU())
            add(createAbsoluteRealityModel())
            add(createAbsoluteRealityModelCPU())
            add(createCuteYukiMixModel())
            add(createCuteYukiMixModelCPU())
            add(createChilloutMixModelCPU())
            add(createChilloutMixModel())
        }

        return customModels + predefinedModels.map { applyConfigDefaults(it) }
    }

    // Load config.json shipped inside the model's downloaded files, keeping
    // any values already merged into configDefaults (e.g. the custom model
    // placeholders) as fallback.
    private fun applyConfigDefaults(model: Model): Model {
        val config = ModelConfig.read(File(Model.getModelsDir(context), model.id)) ?: return model
        return model.copy(configDefaults = config.withFallback(model.configDefaults))
    }

    // DiT packages are fetched file-by-file because they are too large to
    // unpack from an archive on device.
    private fun createZImageTurboModel(): Model {
        val id = "z_image_turbo"
        return Model(
            id = id,
            name = "Z-Image Turbo",
            description = context.getString(R.string.z_image_turbo_description),
            baseUrl = baseUrl,
            packageFiles = Model.ZIMAGE_PACKAGE_FILES,
            generationSize = 1024,
            approximateSize = "8.8GB",
            isDownloaded = Model.isDitPackageDownloaded(
                context,
                id,
                "zimage",
                Model.ZIMAGE_PACKAGE_FILES,
            ),
            codeDefaults = ModelConfig(
                prompt = "a lovely cat wearing black sunglasses, studio photo,",
                negativePrompt = "",
                steps = 8f,
                cfg = 1f,
                scheduler = "euler",
            ),
            runOnCpu = false,
            ditKind = "zimage",
        )
    }

    private fun createFlux2KleinModel(nineB: Boolean = false): Model {
        val id = if (nineB) "flux2_klein_9b" else "flux2_klein_4b"
        val packageFiles = if (nineB) Model.KLEIN_9B_PACKAGE_FILES else Model.KLEIN_PACKAGE_FILES
        return Model(
            id = id,
            name = if (nineB) "FLUX.2 Klein 9B" else "FLUX.2 Klein 4B",
            description = context.getString(
                if (nineB) R.string.flux2_klein_9b_description else R.string.flux2_klein_description,
            ),
            baseUrl = baseUrl,
            packageFiles = packageFiles,
            generationSize = 1024,
            approximateSize = if (nineB) "10.8GB" else "6.7GB",
            isDownloaded = Model.isDitPackageDownloaded(
                context,
                id,
                "klein",
                packageFiles,
            ),
            codeDefaults = ModelConfig(
                prompt = "a lovely cat wearing black sunglasses, studio photo,",
                negativePrompt = "",
                steps = 4f,
                cfg = 1f,
                scheduler = "euler",
                // 1.0 keeps the base image as a pure reference (or a full
                // redraw inside a mask); lower values also start from it.
                denoiseStrength = 1f,
            ),
            runOnCpu = false,
            ditKind = "klein",
        )
    }

    private fun createFlux3Model(): Model {
        val id = "flux3_image_klein"
        return Model(
            id = id,
            name = "FLUX.3 Image Klein",
            description = context.getString(R.string.flux3_description),
            baseUrl = baseUrl,
            packageFiles = Model.FLUX3_PACKAGE_FILES,
            generationSize = 1024,
            approximateSize = "9.0GB",
            isDownloaded = Model.isDitPackageDownloaded(
                context,
                id,
                "klein",
                Model.FLUX3_PACKAGE_FILES,
            ),
            codeDefaults = ModelConfig(
                prompt = "a lovely cat wearing black sunglasses, studio photo,",
                negativePrompt = "",
                steps = 16f,
                cfg = 1f,
                scheduler = "euler",
                denoiseStrength = 1f,
            ),
            runOnCpu = false,
            // Klein's reference path applies; sd.cpp detects the model from its weights.
            ditKind = "klein",
        )
    }

    private fun createQwenImage21Model(turbo: Boolean = false): Model {
        val id = if (turbo) "qwen_image_2_1_turbo" else "qwen_image_2_1"
        val packageFiles = if (turbo) Model.QWEN_IMAGE_2_1_TURBO_PACKAGE_FILES else Model.QWEN_IMAGE_2_1_PACKAGE_FILES
        if (!turbo) {
            // The package used to ship a Q4_0 dit.gguf; the FP8 dit.safetensors
            // replaced it and nothing reads the old file, so reclaim its 4GB.
            File(File(Model.getModelsDir(context), id), "dit.gguf").delete()
        }
        return Model(
            id = id,
            name = if (turbo) "Qwen Image 2.1 Turbo" else "Qwen Image 2.1",
            description = context.getString(
                if (turbo) R.string.qwen_image_2_1_turbo_description else R.string.qwen_image_2_1_description,
            ),
            baseUrl = baseUrl,
            packageFiles = packageFiles,
            generationSize = 1024,
            approximateSize = "13.7GB",
            isDownloaded = Model.isDitPackageDownloaded(
                context,
                id,
                "qwen21",
                packageFiles,
            ),
            codeDefaults = ModelConfig(
                prompt = "a lovely cat holding a sign that says 'Qwen Image 2.1',",
                negativePrompt = "",
                steps = if (turbo) 8f else 20f,
                cfg = 1f,
                scheduler = "euler",
                denoiseStrength = 1f,
            ),
            runOnCpu = false,
            ditKind = "qwen21",
        )
    }

    private fun createKrea2TurboModel(): Model {
        val id = "krea_2_turbo"
        return Model(
            id = id,
            name = "Krea 2 Turbo",
            description = context.getString(R.string.krea_2_turbo_description),
            baseUrl = baseUrl,
            packageFiles = Model.KREA_2_TURBO_PACKAGE_FILES,
            generationSize = 1024,
            approximateSize = "9.6GB",
            isDownloaded = Model.isDitPackageDownloaded(
                context,
                id,
                "krea2turbo",
                Model.KREA_2_TURBO_PACKAGE_FILES,
            ),
            codeDefaults = ModelConfig(
                prompt = "a lovely cat wearing black sunglasses, studio photo,",
                negativePrompt = "",
                steps = 8f,
                cfg = 1f,
                scheduler = "euler",
                denoiseStrength = 1f,
            ),
            runOnCpu = false,
            ditKind = "krea2turbo",
        )
    }

    private fun isSdxlCapableSoc(soc: String): Boolean = soc in setOf("SM8750", "SM8750P", "SM8850", "SM8850P", "SM8845", "SM8950", "SM8975", "SM8650", "CQ8725S")

    private fun createCyberRealisticV10Model(): Model {
        val id = "cyber_realistic_v10"
        val fileUri = "xororz/sdxl-qnn/resolve/main/cyber_realistic_v10_qnn2.28_8gen3.zip"

        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "CyberRealistic v10",
            description = context.getString(R.string.cyberrealistic_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            generationSize = 1024,
            approximateSize = "4.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, a majestic cat sitting on a windowsill at sunset,",
                negativePrompt = "lowres, bad anatomy, bad hands, text, error, missing fingers, extra digit, fewer digits, cropped, worst quality, low quality, normal quality, jpeg artifacts, signature, watermark, username, blurry,",
            ),
            runOnCpu = false,
            isSdxl = true,
        )
    }

    private fun createCyberRealisticV10Dmd2Model(): Model {
        val id = "cyber_realistic_v10_dmd2"
        val fileUri = "xororz/sdxl-qnn/resolve/main/cyber_realistic_v10_dmd2_qnn2.28_8gen3.zip"

        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "CyberRealistic v10 DMD2",
            description = context.getString(R.string.dmd2_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            generationSize = 1024,
            approximateSize = "4.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, a majestic cat sitting on a windowsill at sunset,",
                negativePrompt = "lowres, bad anatomy, bad hands, text, error, missing fingers, extra digit, fewer digits, cropped, worst quality, low quality, normal quality, jpeg artifacts, signature, watermark, username, blurry,",
            ),
            // steps/cfg/scheduler intentionally unset: the distilled model
            // ships them in a config.json bundled inside the zip.
            runOnCpu = false,
            isSdxl = true,
        )
    }

    private fun createIllustriousV16Model(): Model {
        val id = "illustrious_v16"
        val fileUri = "xororz/sdxl-qnn/resolve/main/illustrious_v16_qnn2.28_8gen3.zip"

        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "Illustrious v16",
            description = context.getString(R.string.illustriousv16_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            generationSize = 1024,
            approximateSize = "4.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "1girl, solo, blue twintails, very long hair, bangs, blue eyes, jewelry, necklace, hair bow, off-shoulder white frilled dress, bare shoulders, collarbone, underwater, floating hair, reaching towards viewer, air bubbles, blue theme, blurry foreground, masterpiece",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
            runOnCpu = false,
            isSdxl = true,
        )
    }

    private fun createIllustriousV16Dmd2Model(): Model {
        val id = "illustrious_v16_dmd2"
        val fileUri = "xororz/sdxl-qnn/resolve/main/illustrious_v16_dmd2_qnn2.28_8gen3.zip"

        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "Illustrious v16 DMD2",
            description = context.getString(R.string.dmd2_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            generationSize = 1024,
            approximateSize = "4.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "1girl, solo, blue twintails, very long hair, bangs, blue eyes, jewelry, necklace, hair bow, off-shoulder white frilled dress, bare shoulders, collarbone, underwater, floating hair, reaching towards viewer, air bubbles, blue theme, blurry foreground, masterpiece",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
            runOnCpu = false,
            isSdxl = true,
        )
    }

    private fun createAnythingV5Model(): Model {
        val id = "anythingv5"
        val soc = getDeviceSoc()
        val suffix = Model.getChipsetSuffix(soc) ?: "min"
        val fileUri = "xororz/sd-qnn/resolve/main/AnythingV5_qnn2.28_$suffix.zip"

        val isDownloaded = Model.isModelDownloaded(context, id, false)
        return Model(
            id = id,
            name = "Anything V5.0",
            description = context.getString(R.string.anythingv5_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.1GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, 1girl, solo, cute, white hair,",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
            runOnCpu = false,
        )
    }

    private fun createAnythingV5ModelCPU(): Model {
        val id = "anythingv5cpu"
        val fileUri = "xororz/sd-mnn/resolve/main/AnythingV5.zip"

        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "Anything V5.0",
            description = context.getString(R.string.anythingv5_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, 1girl, solo, cute, white hair,",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
            runOnCpu = true,
        )
    }

    private fun createQteaMixModel(): Model {
        val id = "qteamix"
        val soc = getDeviceSoc()
        val suffix = Model.getChipsetSuffix(soc) ?: "min"
        val fileUri = "xororz/sd-qnn/resolve/main/QteaMix_qnn2.28_$suffix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)
        return Model(
            id = id,
            name = "QteaMix",
            description = context.getString(R.string.qteamix_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.1GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "chibi, best quality, 1girl, solo, cute, pink hair,",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
        )
    }

    private fun createQteaMixModelCPU(): Model {
        val id = "qteamixcpu"
        val fileUri = "xororz/sd-mnn/resolve/main/QteaMix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "QteaMix",
            description = context.getString(R.string.qteamix_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "chibi, best quality, 1girl, solo, cute, pink hair,",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
            runOnCpu = true,
        )
    }

    private fun createCuteYukiMixModel(): Model {
        val id = "cuteyukimix"
        val soc = getDeviceSoc()
        val suffix = Model.getChipsetSuffix(soc) ?: "min"
        val fileUri = "xororz/sd-qnn/resolve/main/CuteYukiMix_qnn2.28_$suffix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)
        return Model(
            id = id,
            name = "CuteYukiMix",
            description = context.getString(R.string.cuteyukimix_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.1GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, 1girl, solo, cute, white hair,",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
        )
    }

    private fun createCuteYukiMixModelCPU(): Model {
        val id = "cuteyukimixcpu"
        val fileUri = "xororz/sd-mnn/resolve/main/CuteYukiMix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "CuteYukiMix",
            description = context.getString(R.string.cuteyukimix_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, 1girl, solo, cute, white hair,",
                negativePrompt = "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, missing legs, missing arms, poorly drawn face, bad face, fused face, cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, horn, realistic photo, huge eyes, worst face, 2girl, long fingers, disconnected limbs,",
            ),
            runOnCpu = true,
        )
    }

    private fun createAbsoluteRealityModel(): Model {
        val id = "absolutereality"
        val soc = getDeviceSoc()
        val suffix = Model.getChipsetSuffix(soc) ?: "min"
        val fileUri = "xororz/sd-qnn/resolve/main/AbsoluteReality_qnn2.28_$suffix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)
        return Model(
            id = id,
            name = "Absolute Reality",
            description = context.getString(R.string.absolutereality_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.1GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, ultra-detailed, realistic, 8k, a cat on grass,",
                negativePrompt = "worst quality, low quality, normal quality, poorly drawn, lowres, low resolution, signature, watermarks, ugly, out of focus, error, blurry, unclear photo, bad photo, unrealistic, semi realistic, pixelated, cartoon, anime, cgi, drawing, 2d, 3d, censored, duplicate,",
            ),
            runOnCpu = false,
        )
    }

    private fun createAbsoluteRealityModelCPU(): Model {
        val id = "absoluterealitycpu"
        val fileUri = "xororz/sd-mnn/resolve/main/AbsoluteReality.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "Absolute Reality",
            description = context.getString(R.string.absolutereality_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "masterpiece, best quality, ultra-detailed, realistic, 8k, a cat on grass,",
                negativePrompt = "worst quality, low quality, normal quality, poorly drawn, lowres, low resolution, signature, watermarks, ugly, out of focus, error, blurry, unclear photo, bad photo, unrealistic, semi realistic, pixelated, cartoon, anime, cgi, drawing, 2d, 3d, censored, duplicate,",
            ),
            runOnCpu = true,
        )
    }

    private fun createChilloutMixModel(): Model {
        val id = "chilloutmix"
        val soc = getDeviceSoc()
        val suffix = Model.getChipsetSuffix(soc) ?: "min"
        val fileUri = "xororz/sd-qnn/resolve/main/ChilloutMix_qnn2.28_$suffix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)
        return Model(
            id = id,
            name = "ChilloutMix",
            description = context.getString(R.string.chilloutmix_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.1GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "RAW photo, best quality, realistic, photo-realistic, masterpiece, 1girl, upper body, facing front, portrait, white shirt",
                negativePrompt = "paintings, cartoon, anime, lowres, bad anatomy, bad hands, text, error, missing fingers, extra digit, cropped, worst quality, low quality, normal quality, jpeg artifacts, signature, watermark, username, skin spots, acnes, skin blemishes",
            ),
            runOnCpu = false,
        )
    }

    private fun createChilloutMixModelCPU(): Model {
        val id = "chilloutmixcpu"
        val fileUri = "xororz/sd-mnn/resolve/main/ChilloutMix.zip"
        val isDownloaded = Model.isModelDownloaded(context, id, false)

        return Model(
            id = id,
            name = "ChilloutMix",
            description = context.getString(R.string.chilloutmix_description),
            baseUrl = baseUrl,
            fileUri = fileUri,
            approximateSize = "1.2GB",
            isDownloaded = isDownloaded,
            codeDefaults = ModelConfig(
                prompt = "RAW photo, best quality, realistic, photo-realistic, masterpiece, 1girl, upper body, facing front, portrait, white shirt",
                negativePrompt = "paintings, cartoon, anime, lowres, bad anatomy, bad hands, text, error, missing fingers, extra digit, cropped, worst quality, low quality, normal quality, jpeg artifacts, signature, watermark, username, skin spots, acnes, skin blemishes",
            ),
            runOnCpu = true,
        )
    }

    suspend fun refreshModelState(modelId: String) {
        refreshMutex.withLock {
            val current = models
            models = withContext(Dispatchers.IO) {
                current.map { model ->
                    if (model.id == modelId) {
                        val isDownloaded = if (model.isDit) {
                            Model.isDitPackageDownloaded(
                                context,
                                modelId,
                                model.ditKind,
                                model.packageFiles,
                            )
                        } else {
                            Model.isModelDownloaded(context, modelId, model.isCustom)
                        }
                        applyConfigDefaults(
                            model.copy(isDownloaded = isDownloaded),
                        )
                    } else {
                        model
                    }
                }
            }
        }
    }

    suspend fun refreshAllModels() {
        refreshMutex.withLock {
            baseUrl = generationPreferences.getBaseUrl()
            models = withContext(Dispatchers.IO) { initializeModels() }
            isLoaded = true
        }
    }

    companion object {
        // IDs reserved by built-in models and upscalers. Custom model
        // directories that match one of these would collide with the built-in
        // entry on disk and in the UI list, so they are skipped during scan.
        // Keep in sync with the create*Model() functions and UpscalerRepository.
        private val RESERVED_MODEL_IDS = setOf(
            // SDXL (NPU)
            "illustrious_v16", "illustrious_v16_dmd2",
            "cyber_realistic_v10", "cyber_realistic_v10_dmd2",
            // SD 1.5 NPU
            "anythingv5", "qteamix", "cuteyukimix", "absolutereality", "chilloutmix",
            // SD 1.5 CPU
            "anythingv5cpu", "qteamixcpu", "cuteyukimixcpu",
            "absoluterealitycpu", "chilloutmixcpu",
            // DiT
            "z_image_turbo", "flux2_klein_4b", "flux2_klein_9b", "qwen_image_2_1",
            "flux3_image_klein", "qwen_image_2_1_turbo", "krea_2_turbo",
            "anima_turbo_v1_2", "anima_turbo_v1_2_gptaq", "minimax_h3_image", "minimax_h3_image_gptq",
        )

        // Built-in models that are only listed on this device while a copy is
        // installed. Without one, a folder is what an unfinished download left.
        fun isRetiredModelId(id: String): Boolean = id == "anima_turbo_v1_2" && DitEngine.usesConvRotWeights()

        // Reserve video IDs for new imports only. scanCustomModels still
        // recognizes existing imports with these names. Shared storage
        // ignores case, so check both sets with the same comparison.
        fun isReservedModelId(id: String, ignoreCase: Boolean = false): Boolean {
            if (VideoModel.isPackageId(id, ignoreCase)) return true
            if (!ignoreCase) return id in RESERVED_MODEL_IDS
            return RESERVED_MODEL_IDS.any { it.equals(id, ignoreCase = true) }
        }

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: ModelRepository? = null

        fun getInstance(context: Context): ModelRepository = instance ?: synchronized(this) {
            instance ?: ModelRepository(context.applicationContext).also { instance = it }
        }
    }
}

private fun miniMaxH3ImageModels(context: Context, baseUrl: String): List<Model> {
    if (!DitEngine.usesConvRotWeights()) return emptyList()
    return listOf(true, false).map { createMiniMaxH3ImageModel(context, baseUrl, gptq = it) }
}

private fun createMiniMaxH3ImageModel(context: Context, baseUrl: String, gptq: Boolean): Model {
    val id = if (gptq) "minimax_h3_image_gptq" else "minimax_h3_image"
    val packageFiles =
        if (gptq) Model.MINIMAX_H3_IMAGE_GPTQ_PACKAGE_FILES else Model.MINIMAX_H3_IMAGE_PACKAGE_FILES
    return Model(
        id = id,
        name = if (gptq) "MiniMax H3 Image GPTQ" else "MiniMax H3 Image",
        description = context.getString(
            if (gptq) R.string.minimax_h3_image_gptq_description else R.string.minimax_h3_image_description,
        ),
        baseUrl = baseUrl,
        packageFiles = packageFiles,
        licenseNotice = context.getString(R.string.minimax_h3_image_license_notice),
        licenseConsent = context.getString(R.string.minimax_h3_image_license_consent),
        licenseUrl = "https://huggingface.co/MiniMaxAI/MiniMax-H3-Image/blob/main/LICENSE",
        accessUrl = if (gptq) "https://huggingface.co/${Model.MINIMAX_H3_IMAGE_GPTQ_REPO}" else "",
        generationSize = 1024,
        approximateSize = if (gptq) "15.2GB" else "17.4GB",
        isDownloaded = Model.isDitPackageDownloaded(
            context,
            id,
            "minimaxh3",
            packageFiles,
        ),
        codeDefaults = ModelConfig(
            prompt = "A red ceramic mug on a wooden desk by the window, snowy mountains outside, " +
                "soft morning light, a small paper card with the words \"MiniMax H3\"",
            negativePrompt = "",
            // The output layer has a part for each of the six steps it was distilled to.
            steps = 6f,
            cfg = 1f,
            scheduler = "euler",
            denoiseStrength = 1f,
        ),
        runOnCpu = false,
        ditKind = "minimaxh3",
    )
}

private fun createAnimaTurboModel(context: Context, baseUrl: String, gptaq: Boolean = false): Model {
    // The original id: bf16 weights on newer devices, and on ConvRot devices the
    // GPTQ weights of those who downloaded them before the GPTAQ ones came.
    val id = if (gptaq) "anima_turbo_v1_2_gptaq" else "anima_turbo_v1_2"
    val convRot = DitEngine.usesConvRotWeights()
    val packageFiles = if (gptaq) {
        Model.ANIMA_TURBO_GPTAQ_PACKAGE_FILES
    } else {
        Model.ANIMA_TURBO_PACKAGE_FILES
    }
    val name = when {
        !convRot -> "Anima Turbo v1.2"
        gptaq -> "Anima Turbo v1.2 GPTAQ"
        else -> "Anima Turbo v1.2 GPTQ"
    }
    val description = when {
        !convRot -> R.string.anima_turbo_description
        gptaq -> R.string.anima_turbo_gptaq_description
        else -> R.string.anima_turbo_gptq_description
    }
    return Model(
        id = id,
        name = name,
        description = context.getString(description),
        baseUrl = baseUrl,
        packageFiles = packageFiles,
        generationSize = 1024,
        // INT4 DiT ~1.2GB vs bf16 4.2GB, plus ~0.6GB text encoder and ~0.25GB VAE.
        approximateSize = if (convRot) "2.1GB" else "5.1GB",
        isDownloaded = Model.isDitPackageDownloaded(
            context,
            id,
            "animadit",
            packageFiles,
        ),
        codeDefaults = ModelConfig(
            prompt = "masterpiece, best quality, 1girl, solo, smile, long hair, " +
                "cherry blossoms, outdoors, looking at viewer,",
            // Turbo is distilled for CFG 1, where the negative prompt is unused.
            negativePrompt = "",
            steps = 8f,
            cfg = 1f,
            scheduler = "euler",
            denoiseStrength = 1f,
        ),
        runOnCpu = false,
        ditKind = "animadit",
    )
}
