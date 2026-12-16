package com.anima.npu

// Names and instance method signatures are part of the Anima 369 JNI ABI.
object NativeBridge {
    init {
        System.loadLibrary("anima")
    }

    fun interface Progress {
        fun onProgress(done: Int, total: Int)
    }

    external fun nativeNeuronMajor(): Int
    external fun nativeSetDitRequireAot(required: Boolean)
    external fun nativeSetInpaintBox(x: Int, y: Int, width: Int, height: Int): String
    external fun nativeSetGrid(rows: Int, columns: Int, rope: String): String
    external fun nativeSetVaeScales(input: Float, output: Float)
    external fun nativeLoad(
        dit: Array<String>,
        vae: String,
        mods: String,
        cache: String,
        progress: Progress?,
        hint: Int,
        mask: Int,
        memoryMb: Int,
    ): String
    external fun nativeLoadText(weights: String, tokenizer: String): String
    external fun nativeEncodePrompt(qwen: Array<String>, t5: Array<String>, length: Int, key: String): String
    external fun nativeGenerate(steps: Int, seed: Long, progress: Progress, stats: DoubleArray): IntArray?
    external fun nativeLastError(): String
    external fun nativeCancel()
    external fun nativeRelease()
}
