package io.github.xororz.localdream.data

import android.content.Context
import android.os.Build
import java.io.File
import java.io.RandomAccessFile

/**
 * The DiT engine (libdit_engine.so) runs image and video models on Hexagon.
 *
 * It ships inside the APK alongside the backend executable, so it lands in
 * nativeLibraryDir and the core dlopens it from there. Its FastRPC skels are
 * APK assets copied to the shared runtime directory by BackendService.
 */
object DitEngine {
    const val ENGINE_LIB = "libdit_engine.so"
    const val CONVROT_DIT = "dit-convrot.safetensors"

    // The new file of `--pack_weights` until it is complete, and the mark that it failed.
    const val PACKING_SUFFIX = ".packing"
    const val NOT_PACKED_SUFFIX = ".notpacked"

    // From this size on a DiT does not fit on the NPU, and parts of it are read again in every step.
    private const val MIN_PACK_BYTES = 3L shl 30
    private const val PACKING_INDEX = "\"weight_packing.index\""
    private const val MAX_HEADER_BYTES = 64L shl 20

    private const val FIRST_SUPPORTED_PART_NUMBER = 8550
    private const val FIRST_V79_PART_NUMBER = 8750

    // SoCs whose SOC_MODEL is not an "SM" part number but that share a Snapdragon's Hexagon
    // generation (QCS/QCM8550 are the v73 8 Gen 2 die, e.g. in the AYN Thor).
    private val SOC_ALIASES = mapOf("QCS8550" to 8550, "QCM8550" to 8550)

    private fun partNumber(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0
        val soc = Build.SOC_MODEL.uppercase()
        SOC_ALIASES[soc]?.let { return it }
        if (!soc.startsWith("SM")) return 0
        return soc.drop(2).takeWhile { it.isDigit() }.toIntOrNull() ?: 0
    }

    fun isSupportedDevice(): Boolean = partNumber() >= FIRST_SUPPORTED_PART_NUMBER

    fun usesConvRotWeights(): Boolean = partNumber() in FIRST_SUPPORTED_PART_NUMBER until FIRST_V79_PART_NUMBER

    /** Directory holding the engine, i.e. the app's native library directory. */
    fun dir(context: Context): File = File(context.applicationInfo.nativeLibraryDir)

    fun isInstalled(context: Context): Boolean = File(dir(context), ENGINE_LIB).exists()

    /** Whether [file] is a DiT whose weights were packed on this device (pack_weights in DitEngine.h). */
    fun isPacked(file: File): Boolean = safetensorsHeader(file)?.contains(PACKING_INDEX) == true

    /** Whether it is worth packing the weights of [file], a ConvRot DiT. */
    fun shouldPack(file: File): Boolean = file.length() >= MIN_PACK_BYTES &&
        !File(file.path + NOT_PACKED_SUFFIX).exists() &&
        safetensorsHeader(file)?.contains(PACKING_INDEX) == false

    private fun safetensorsHeader(file: File): String? = runCatching {
        RandomAccessFile(file, "r").use { input ->
            val length = java.lang.Long.reverseBytes(input.readLong())
            if (length !in 1..MAX_HEADER_BYTES) return null
            ByteArray(length.toInt()).also(input::readFully).toString(Charsets.ISO_8859_1)
        }
    }.getOrNull()
}
