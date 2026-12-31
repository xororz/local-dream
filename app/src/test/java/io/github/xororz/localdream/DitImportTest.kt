package io.github.xororz.localdream

import io.github.xororz.localdream.ui.screens.DIT_IMPORT_KINDS
import io.github.xororz.localdream.ui.screens.DitSupportFile
import io.github.xororz.localdream.ui.screens.ditModelNameError
import io.github.xororz.localdream.ui.screens.findReusableFile
import io.github.xororz.localdream.ui.screens.isCompleteDitFile
import io.github.xororz.localdream.utils.TempCleaner
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DitImportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun onlyAcceptsUnusedModelDirectoryNames() {
        tmp.newFolder("existing")
        for (id in listOf("", ".", "..", "../embeddings", "./z_image_turbo", "a/b", "a\\b", "existing", "z_image_turbo")) {
            assertNotNull(id, ditModelNameError(tmp.root, id, ignoreCase = false))
        }
        assertNotNull(ditModelNameError(tmp.root, "Z_IMAGE_TURBO", ignoreCase = true))
        assertNull(ditModelNameError(tmp.root, "custom.v1", ignoreCase = false))
    }

    @Test
    fun rejectsEmptyOrTruncatedFiles() {
        val file = tmp.newFile("dit.gguf")
        assertFalse(isCompleteDitFile(file, -1))
        file.writeText("abc")
        assertFalse(isCompleteDitFile(file, 250))
        assertTrue(isCompleteDitFile(file, 3))
        assertTrue(isCompleteDitFile(file, -1))
    }

    @Test
    fun cleanupPreservesEveryCompletedDitImport() {
        for (kind in DIT_IMPORT_KINDS) {
            val dir = tmp.newFolder("custom-${kind.ditKind}")
            assertFalse(TempCleaner.isRecognizedModelEntry(dir))
            File(dir, kind.marker).createNewFile()
            assertTrue(TempCleaner.isRecognizedModelEntry(dir))
        }
    }

    @Test
    fun cleanupTakesOnlyIncompleteRetiredModels() {
        val dir = tmp.newFolder("anima_turbo_v1_2")
        assertTrue(TempCleaner.isRecognizedModelEntry(dir) { false })
        assertFalse(TempCleaner.isRecognizedModelEntry(dir) { true })
        File(dir, "ANIMA_DIT").createNewFile()
        assertTrue(TempCleaner.isRecognizedModelEntry(dir) { true })
    }

    @Test
    fun kleinVariantsOnlyShareTheVae() {
        val kind = DIT_IMPORT_KINDS.single { it.ditKind == "klein" }
        val dir = tmp.newFolder("flux2_klein_4b")
        File(dir, kind.marker).createNewFile()
        for (file in listOf(DitSupportFile.LLM, DitSupportFile.TOKENIZER, DitSupportFile.VAE)) {
            File(dir, file.fileName).writeText("test")
        }
        assertNull(findReusableFile(tmp.root, kind, DitSupportFile.LLM))
        assertNull(findReusableFile(tmp.root, kind, DitSupportFile.TOKENIZER))
        assertEquals(File(dir, DitSupportFile.VAE.fileName), findReusableFile(tmp.root, kind, DitSupportFile.VAE))
    }
}
