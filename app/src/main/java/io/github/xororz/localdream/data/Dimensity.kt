package io.github.xororz.localdream.data

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.anima.npu.NativeBridge
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import org.json.JSONObject

object Dimensity {
    fun owns(id: String?): Boolean = id != null && id in AnimaCatalog.ids

    fun sizes(id: String): List<Resolution> = AnimaCatalog.sizes(id)

    private const val BASE = "https://www.modelscope.cn/models/ledi123456789/anima-npu-dimensity9400/resolve/master"
    private val qwen = Regex(
        """(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\r\n\p{L}\p{N}]?\p{L}+|\p{N}| ?[^\s\p{L}\p{N}]+[\r\n]*|\s*[\r\n]+|\s+(?!\S)|\s+""",
    )

    private fun hashes(context: Context) = context.assets.open("anima-sha256.json").bufferedReader().use {
        JSONObject(it.readText())
    }

    fun showIntro(context: Context): Boolean =
        chip() != null && File(context.applicationInfo.nativeLibraryDir, "libanima.so").isFile

    private fun chip(): String? {
        if (Build.VERSION.SDK_INT < 31) return null
        return Regex("mt[0-9]{4}").find("${Build.SOC_MODEL} ${Build.HARDWARE}".lowercase())?.value
    }

    private fun device(): Pair<String, Int>? {
        val soc = chip() ?: return null
        val major = runCatching { NativeBridge.nativeNeuronMajor() }.getOrNull() ?: return null
        return soc to major
    }

    fun models(context: Context): List<Model> {
        val (soc, major) = device() ?: return emptyList()
        val catalog = hashes(context)
        return AnimaCatalog.packages(soc, major, catalog::has).map { pack ->
            val kind = "mtk-$soc-np$major-v2"
            val sizes = sizes(pack.id)
            val label = if (sizes.size == 1) sizes.first().toString() else "1MP"
            Model(
                id = pack.id,
                name = pack.title,
                description = "$soc · Neuron $major · $label · 6–12 steps · CFG 1",
                baseUrl = BASE,
                generationSize = sizes.first().width,
                approximateSize = when {
                    pack.graphs.size == 7 -> "3.9 GB"
                    pack.adapter != null -> "3.8 GB"
                    else -> "3.4 GB"
                },
                codeDefaults = ModelConfig(steps = 8f, cfg = 1f, negativePrompt = ""),
                isAnima = true,
                ditKind = kind,
                packageFiles = pack.files,
                isDownloaded = Model.isDitPackageDownloaded(context, pack.id, kind, pack.files),
            )
        }
    }

    fun publishedSizes(context: Context, paths: List<String>): Map<String, Long> {
        val catalog = hashes(context)
        return paths.associateWith { catalog.getJSONObject(it).getLong("size").also { size -> require(size > 0) } }
    }

    fun valid(context: Context, remote: String, file: File): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == hashes(context).getJSONObject(remote).getString("sha256")
    }

    @Volatile private var active = false

    fun cancel() {
        if (active) NativeBridge.nativeCancel()
    }

    @Synchronized
    fun generate(
        context: Context,
        modelId: String,
        width: Int,
        height: Int,
        prompt: String,
        steps: Int,
        seed: Long,
        cancelled: () -> Boolean,
        progress: (Float) -> Unit,
    ): Bitmap {
        require(steps in 6..12)
        val (soc, major) = checkNotNull(device())
        val pack = AnimaCatalog.packages(soc, major, hashes(context)::has).single { it.id == modelId }
        val grid = pack.canvas(Resolution(width, height))
        val dir = File(Model.getModelsDir(context), modelId)
        fun path(name: String) = File(dir, name).absolutePath
        fun checkResult(result: String) {
            check(!cancelled()) { "Cancelled" }
            check(result.startsWith("OK")) { result }
        }
        val tokenizer = File(context.filesDir, "anima-tok.bin")
        context.assets.open(tokenizer.name).use { input -> tokenizer.outputStream().use { input.copyTo(it) } }
        val cache = File(context.filesDir, "npucache").apply { mkdirs() }
        val bridge = NativeBridge
        active = true
        try {
            check(!cancelled())
            val text = path("text.bin") + (pack.adapter?.let { "|" + path(it) } ?: "")
            checkResult(bridge.nativeLoadText(text, tokenizer.absolutePath))
            val pieces = qwen.findAll(Normalizer.normalize(prompt, Normalizer.Form.NFC)).map { it.value }.toList()
            val words = Normalizer.normalize(prompt, Normalizer.Form.NFKC).split(Regex("""\p{javaWhitespace}+"""))
                .filter { it.isNotEmpty() }.map { "▁$it" }.ifEmpty { listOf("▁") }
            checkResult(bridge.nativeEncodePrompt(pieces.toTypedArray(), words.toTypedArray(), pack.tokens, "$text|${pack.tokens}|$prompt"))
            bridge.nativeSetDitRequireAot(true)
            bridge.nativeSetVaeScales(grid.inputScale, grid.outputScale)
            checkResult(bridge.nativeSetGrid(grid.rows, grid.columns, path(grid.rope)))
            checkResult(
                bridge.nativeLoad(
                    pack.graphs.map { path("$it.npug") }.toTypedArray(),
                    path("${grid.vae}.npug"),
                    path("${pack.mods}_$steps.bin"),
                    cache.absolutePath,
                    { done, total -> progress(0.15f * done / total.coerceAtLeast(1)) },
                    0, 0, pack.memoryMb,
                ),
            )
            val x = (grid.width - width) / 2
            val y = (grid.height - height) / 2
            if (width != grid.width || height != grid.height) {
                bridge.nativeSetInpaintBox(x, y, width, height)
            } else {
                bridge.nativeSetInpaintBox(0, 0, 0, 0)
            }
            val pixels = bridge.nativeGenerate(
                steps, seed,
                { done, total -> progress(0.15f + 0.85f * done / total.coerceAtLeast(1)) },
                DoubleArray(6),
            )
            check(pixels != null && pixels.size == grid.width * grid.height) { bridge.nativeLastError() }
            check(!cancelled())
            return Bitmap.createBitmap(pixels, y * grid.width + x, grid.width, width, height, Bitmap.Config.ARGB_8888)
        } finally {
            active = false
            bridge.nativeRelease()
        }
    }
}
