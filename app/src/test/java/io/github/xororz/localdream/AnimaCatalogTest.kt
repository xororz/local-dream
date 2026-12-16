package io.github.xororz.localdream

import io.github.xororz.localdream.data.AnimaCatalog
import io.github.xororz.localdream.data.Resolution
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnimaCatalogTest {
    private val paths = File("src/main/assets/anima-sha256.json").readLines()
        .filter { it.contains(':') }.map { it.substringAfter('"').substringBefore('"') }.toSet()

    private fun packs(soc: String, version: Int) = AnimaCatalog.packages(soc, version, paths::contains)

    @Test
    fun onlyCompletePackagesAreOffered() {
        for (version in 8..9) {
            for (soc in listOf("mt6989", "mt6991", "mt8796", "mt8799")) {
                assertEquals(AnimaCatalog.ids, packs(soc, version).map { it.id }.toSet())
            }
            for (soc in listOf("mt6897", "mt6899", "mt6985")) {
                assertEquals(AnimaCatalog.LEGACY, packs(soc, version).single().id)
            }
            val seven = packs("mt6993", version)
            assertEquals(listOf(AnimaCatalog.SKIN, AnimaCatalog.LEGACY), seven.map { it.id })
            assertEquals(7, seven.first().graphs.size)
        }
        assertEquals(AnimaCatalog.LEGACY, packs("mt6989", 7).single().id)
        assertTrue(packs("mt6985", 7).isEmpty())
        assertTrue(packs("mt6991", 0).isEmpty())
        assertTrue(packs("mt0000", 9).isEmpty())
    }

    @Test
    fun missingSegmentHidesOnlyAffectedModel() {
        val remaining = AnimaCatalog.packages("mt6991", 9) {
            it in paths && !it.endsWith("ditc1c_w8_w16L4032s4h6.dla")
        }
        assertEquals(listOf(AnimaCatalog.SKIN, AnimaCatalog.LEGACY), remaining.map { it.id })
    }

    @Test
    fun eachSizeFitsAndLoadsItsOwnAssets() {
        for (pack in packs("mt6991", 9)) {
            val sizes = AnimaCatalog.sizes(pack.id)
            assertEquals(if (pack.id == AnimaCatalog.LEGACY) 1 else 10, sizes.size)
            for (size in sizes) {
                val grid = pack.canvas(size)
                assertTrue(grid.width >= size.width && grid.height >= size.height)
                assertTrue(pack.files.any { it.endsWith("/${grid.vae}.npug") })
                assertTrue(pack.files.any { it.endsWith("/${grid.rope}") })
            }
            assertEquals(pack.canvases.toSet(), sizes.map(pack::canvas).toSet())
        }
        assertEquals(listOf(Resolution(768, 1024)), AnimaCatalog.sizes(AnimaCatalog.LEGACY))
        assertTrue(packs("mt6985", 8).single().canvases.single().vae.endsWith("_c"))
    }
}
