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
    const val ID = "anima-mtk-512"
    private const val BASE = "https://www.modelscope.cn/models/ledi123456789/anima-npu-dimensity9400/resolve/master"
    private val graphs = listOf("dva1", "dva2", "dva3", "ditc1c").map { "${it}_w8_w16L1024s4" }
    private val qwen = Regex(
        """(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\r\n\p{L}\p{N}]?\p{L}+|\p{N}| ?[^\s\p{L}\p{N}]+[\r\n]*|\s*[\r\n]+|\s+(?!\S)|\s+""",
    )

    private fun hashes(context: Context) = context.assets.open("anima-sha256.json").bufferedReader().use {
        JSONObject(it.readText())
    }

    fun model(context: Context): Model? {
        if (Build.VERSION.SDK_INT < 31) return null
        val soc = Regex("mt[0-9]{4}").find("${Build.SOC_MODEL} ${Build.HARDWARE}".lowercase())?.value ?: return null
        val catalog = hashes(context)
        if (!catalog.has("aot/$soc/${graphs.first()}.dla")) return null
        val major = runCatching { NativeBridge.nativeNeuronMajor() }.getOrNull() ?: return null
        val variant = when {
            major >= 9 -> "/np9"
            major == 7 -> "/np7"
            else -> ""
        }
        val prefix = "aot/$soc$variant"
        if (!catalog.has("$prefix/${graphs.first()}.dla")) return null
        val files = buildList {
            for (graph in graphs) {
                add("aot/stub/$graph.npug")
                add("$prefix/$graph.dla|dla/$graph.dla")
            }
            if (catalog.has("$prefix/vaedec_64.dla")) add("$prefix/vaedec_64.dla|dla/vaedec_64.dla")
            add("models/miaomiao8/vaedec_64.npug")
            add("models/miaomiao8/rope_32x32.bin")
            for (step in 6..12) add("models/miaomiao8/modsq16s4_1024_$step.bin")
            add("models/miaomiao8/text.bin")
        }
        val kind = "mtk-$soc-np$major"
        return Model(
            id = ID,
            name = "MiaoMiao Anima · Dimensity",
            description = "$soc · Neuron $major · 512×512 · 6–12 steps · Text to image · CFG 1",
            baseUrl = BASE,
            approximateSize = "3.4 GB",
            codeDefaults = ModelConfig(steps = 8f, cfg = 1f, negativePrompt = ""),
            isAnima = true,
            ditKind = kind,
            packageFiles = files,
            isDownloaded = Model.isDitPackageDownloaded(context, ID, kind, files),
        )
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
        return digest.digest().joinToString("") { "%02x".format(it) } == hashes(context).getString(remote)
    }

    @Volatile private var active = false

    fun cancel() {
        if (active) NativeBridge.nativeCancel()
    }

    @Synchronized
    fun generate(
        context: Context,
        prompt: String,
        steps: Int,
        seed: Long,
        cancelled: () -> Boolean,
        progress: (Float) -> Unit,
    ): Bitmap {
        require(steps in 6..12)
        val dir = File(Model.getModelsDir(context), ID)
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
            val text = path("text.bin")
            checkResult(bridge.nativeLoadText(text, tokenizer.absolutePath))
            val pieces = qwen.findAll(Normalizer.normalize(prompt, Normalizer.Form.NFC)).map { it.value }.toList()
            val words = Normalizer.normalize(prompt, Normalizer.Form.NFKC).split(Regex("""\p{javaWhitespace}+"""))
                .filter { it.isNotEmpty() }.map { "▁$it" }.ifEmpty { listOf("▁") }
            checkResult(bridge.nativeEncodePrompt(pieces.toTypedArray(), words.toTypedArray(), 256, "$text|256|$prompt"))
            bridge.nativeSetDitRequireAot(true)
            // First input and output tensor scales from the SHA-pinned vaedec_64.npug v1 header.
            bridge.nativeSetVaeScales(0.0001901989f, 0.000040656458f)
            checkResult(bridge.nativeSetGrid(32, 32, path("rope_32x32.bin")))
            checkResult(
                bridge.nativeLoad(
                    graphs.map { path("$it.npug") }.toTypedArray(),
                    path("vaedec_64.npug"),
                    path("modsq16s4_1024_$steps.bin"),
                    cache.absolutePath,
                    { done, total -> progress(0.15f * done / total.coerceAtLeast(1)) },
                    0, 0, 3700,
                ),
            )
            val pixels = bridge.nativeGenerate(
                steps, seed,
                { done, total -> progress(0.15f + 0.85f * done / total.coerceAtLeast(1)) },
                DoubleArray(6),
            )
            check(pixels != null && pixels.size == 512 * 512) { bridge.nativeLastError() }
            check(!cancelled())
            return Bitmap.createBitmap(pixels, 512, 512, Bitmap.Config.ARGB_8888)
        } finally {
            active = false
            bridge.nativeRelease()
        }
    }
}
