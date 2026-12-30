package io.github.xororz.localdream

import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.VideoModel
import io.github.xororz.localdream.utils.TempCleaner
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoModelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun videoPackagesDoNotTakeOverExistingCustomModels() {
        for (video in VideoModel.entries) {
            val custom = tmp.newFolder(video.kind)
            File(custom, "finished").createNewFile()
            assertFalse(ModelRepository.isReservedModelId(custom.name))
            assertTrue(TempCleaner.isRecognizedModelEntry(custom))

            val target = tmp.newFolder(video.id)
            assertTrue(ModelRepository.isReservedModelId(target.name))
            assertTrue(ModelRepository.isReservedModelId(target.name.uppercase(), ignoreCase = true))
            File(target, "dit.safetensors").writeText("partial package")
            assertFalse(VideoModel.conflictsWithImport(target))
            assertTrue(TempCleaner.isRecognizedModelEntry(target))
            File(target, "KLEIN").createNewFile()
            assertTrue(VideoModel.conflictsWithImport(target))
        }
    }

    @Test
    fun presetsMatchTheDefaultBackendRequests() {
        val wan = VideoModel.FASTWAN
        val h3 = VideoModel.FASTH3
        assertEquals("1280×704", wan.defaultResolution.toString())
        assertEquals("832×480", h3.defaultResolution.toString())
        assertEquals(121, wan.framesForSeconds(wan.defaultSeconds))
        assertEquals(243, h3.framesForSeconds(h3.defaultSeconds))
        for (seconds in VideoModel.durations) {
            assertEquals(1, wan.framesForSeconds(seconds) % 4)
            assertEquals(5, h3.framesForSeconds(seconds) % 17)
            assertTrue(h3.fitsVsa(h3.defaultWidth, h3.defaultHeight, seconds, "moving trees"))
        }
        assertEquals(361, wan.framesForSeconds(15))
        assertEquals(362, h3.framesForSeconds(15))
    }

    @Test
    fun onlyH3HasTheVsaTileLimit() {
        assertTrue(VideoModel.FASTWAN.fitsVsa(1280, 704, 15, "test"))
        assertTrue(VideoModel.FASTH3.fitsVsa(1024, 1024, 5, "test"))
        assertFalse(VideoModel.FASTH3.fitsVsa(1024, 1024, 10, "test"))
        // 1008 video and 13 audio tiles leave three 64-token tiles for text.
        assertTrue(VideoModel.FASTH3.fitsVsa(896, 1024, 10, "中".repeat(64)))
        assertFalse(VideoModel.FASTH3.fitsVsa(1024, 896, 10, "中".repeat(64) + "a"))
    }

    @Test
    fun videoSizesUseThe32PixelGrid() {
        for (size in listOf(256, 288, 480, 832, 2048)) assertTrue(VideoModel.supportsSize(size))
        for (size in listOf(0, 224, 257, 528, 2080)) assertFalse(VideoModel.supportsSize(size))
    }
}
