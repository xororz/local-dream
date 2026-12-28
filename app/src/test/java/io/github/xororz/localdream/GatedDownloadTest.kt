package io.github.xororz.localdream

import io.github.xororz.localdream.data.DitEngine
import io.github.xororz.localdream.data.HuggingFaceToken
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GatedDownloadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun tokenIsOnlySentToHuggingFace() {
        assertTrue(HuggingFaceToken.mayBeSentTo("https://huggingface.co/a/b/resolve/main/c".toHttpUrl()))
        listOf(
            "http://huggingface.co/a/b/resolve/main/c",
            "https://hf-mirror.com/a/b/resolve/main/c",
            "https://huggingface.co.example.com/a",
            "https://cdn.huggingface.co/a",
            "https://example.com/huggingface.co/a",
        ).forEach { assertFalse(it, HuggingFaceToken.mayBeSentTo(it.toHttpUrl())) }
    }

    @Test
    fun packedWeightsAreFoundInTheHeader() {
        assertTrue(DitEngine.isPacked(safetensors("{\"weight_packing.index\":{\"dtype\":\"U8\"}}")))
        assertFalse(DitEngine.isPacked(safetensors("{\"blocks.0.weight\":{\"dtype\":\"I8\"}}")))
        assertFalse(DitEngine.isPacked(tmp.newFile("empty.safetensors")))
        assertFalse(DitEngine.isPacked(File(tmp.root, "missing.safetensors")))
    }

    private fun safetensors(header: String): File = tmp.newFile().apply {
        val length = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(header.length.toLong())
        writeBytes(length.array() + header.toByteArray())
    }
}
