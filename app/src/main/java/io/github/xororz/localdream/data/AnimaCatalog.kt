package io.github.xororz.localdream.data

import kotlin.math.abs
import kotlin.math.ln

/** Tensor scales are from the pinned NPUG v1 VAE input and output descriptors. */
internal data class AnimaCanvas(
    val rows: Int,
    val columns: Int,
    val inputScale: Float,
    val outputScale: Float,
    val suffix: String = "",
) {
    val width = columns * 16
    val height = rows * 16
    val rope = "rope_${rows}x$columns.bin"
    val vae = "vaedec_${rows * 2}x${columns * 2}$suffix"
}

internal data class AnimaPackage(
    val id: String,
    val title: String,
    val adapter: String?,
    val graphs: List<String>,
    val mods: String,
    val canvases: List<AnimaCanvas>,
    val files: List<String>,
    val memoryMb: Int,
) {
    val tokens = if (adapter == null) 512 else 256

    fun canvas(size: Resolution): AnimaCanvas {
        require(size in AnimaCatalog.sizes(id))
        return canvases.filter { it.width >= size.width && it.height >= size.height }
            .minBy { abs(ln(it.width.toDouble() * size.height / (it.height * size.width))) }
    }
}

internal object AnimaCatalog {
    const val SKIN = "anima-mtk-realskin-1mp"
    const val HAREM = "anima-mtk-harem16-1mp"
    const val LEGACY = "anima-mtk-768x1024"
    val ids = setOf(SKIN, HAREM, LEGACY)
    private val portrait = listOf(Resolution(768, 1024))
    private val megapixel = listOf(
        Resolution(896, 1152), Resolution(1152, 896),
        Resolution(768, 1344), Resolution(1344, 768),
        Resolution(1008, 1008), Resolution(1024, 1008),
        Resolution(768, 1024), Resolution(1024, 768),
        Resolution(576, 1024), Resolution(1024, 576),
    )

    fun sizes(id: String) = when (id) {
        SKIN, HAREM -> megapixel
        LEGACY -> portrait
        else -> emptyList()
    }

    private val canvases = listOf(
        AnimaCanvas(72, 56, 0.000695510476f, 0.000067453002f),
        AnimaCanvas(56, 72, 0.000695510476f, 0.000071702882f),
        AnimaCanvas(84, 48, 0.000661617145f, 0.000067699249f),
        AnimaCanvas(48, 84, 0.000661617145f, 0.000067513538f),
        AnimaCanvas(63, 64, 0.000695510476f, 0.000068739180f),
    )

    fun packages(chip: String, major: Int, has: (String) -> Boolean): List<AnimaPackage> {
        // The tablet manifests point to these phone SoC directories.
        val target = when (chip) {
            "mt8796" -> "mt6989"
            "mt8799" -> "mt6991"
            else -> chip
        }
        val variant = when (major) {
            7 -> "/np7"
            8 -> ""
            9 -> "/np9"
            else -> return emptyList()
        }
        val prefix = "aot/$target$variant"
        return ids.mapNotNull { id ->
            val seven = target == "mt6993" && id == SKIN
            val segments = listOf("dva1", "dva2", "dva3", "ditc1c") +
                if (seven) listOf("ditc2c", "dvb1", "dvb2") else emptyList()
            val suffix = when (id) {
                SKIN -> if (seven) "L4032rs" else "L4032s4rs"
                HAREM -> "L4032s4h6"
                else -> "s4"
            }
            val graphs = segments.map { "${it}_w8_w16$suffix" }
            val mods = when (id) {
                SKIN -> if (seven) "modsq16s7_4032rs" else "modsq16s4_4032rs"
                HAREM -> "modsq16s4_4032h6"
                else -> "modsq16s4_3072"
            }
            val title = when (id) {
                SKIN -> "MiaoMiao RealSkin · 1MP"
                HAREM -> "MiaoMiao Harem 1.6 · 1MP"
                else -> "MiaoMiao Anima · 768×1024"
            }
            val adapter = when (id) {
                SKIN -> "text_adapter_rs13.bin"
                HAREM -> "text_adapter_h16.bin"
                else -> null
            }
            val grids = when {
                id != LEGACY -> canvases
                target == "mt6985" -> listOf(AnimaCanvas(64, 48, 0.000241990987f, 0.000045237040f, "_c"))
                else -> listOf(AnimaCanvas(64, 48, 0.000232468068f, 0.000046548175f))
            }
            val files = buildList {
                for (graph in graphs) {
                    add("aot/stub/$graph.npug")
                    add("$prefix/$graph.dla|dla/$graph.dla")
                }
                val base = "models/miaomiao8"
                for (grid in grids) {
                    add("$base/${grid.rope}")
                    add("$base/${grid.vae}.npug")
                    val dla = "${grid.vae}.dla"
                    if (has("$prefix/$dla")) add("$prefix/$dla|dla/$dla")
                }
                for (step in 6..12) add("$base/${mods}_$step.bin")
                if (adapter != null) add("$base/$adapter")
                add("$base/text.bin")
            }
            if (!files.all { has(it.substringBefore('|')) }) return@mapNotNull null
            val memory = when {
                seven -> 8800
                id == LEGACY -> 4300
                else -> 5300
            }
            AnimaPackage(id, title, adapter, graphs, mods, grids, files, memory)
        }
    }
}
