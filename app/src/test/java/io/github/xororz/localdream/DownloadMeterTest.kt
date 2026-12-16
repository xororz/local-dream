package io.github.xororz.localdream

import io.github.xororz.localdream.data.AnimaCatalog
import io.github.xororz.localdream.service.DownloadMeter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadMeterTest {
    @Test
    fun unknownPartsDoNotReduceTheDenominator() {
        val total = DownloadMeter.total(listOf(120L, -1L, 0L))
        assertEquals(-1L, total)
        assertEquals(0f, DownloadMeter.fraction(1200L, total), 0f)
    }

    @Test
    fun partialAndOversizedResponsesStayInRange() {
        val total = DownloadMeter.total(listOf(2_000_000_000L, 1_600_000_000L))
        assertEquals(3_600_000_000L, total)
        assertEquals(0.75f, DownloadMeter.fraction(2_700_000_000L, total), 0f)
        assertTrue(DownloadMeter.fraction(total * 10, total) < 1f)
        assertTrue(DownloadMeter.fraction(total, total) < 1f)
    }

    @Test
    fun everyPublishedPackageHasMonotonicProgressIncludingResumedParts() {
        val source = File("src/main/assets/anima-sha256.json").readText()
        val sizes = Regex(""""([^"]+)"\s*:\s*\{\s*"size"\s*:\s*(\d+)""").findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2].toLong() }
        assertTrue(sizes.isNotEmpty())
        val chips = listOf("mt6897", "mt6899", "mt6985", "mt6989", "mt6991", "mt6993", "mt8796", "mt8799")
        var checked = 0
        for (chip in chips) for (major in 7..9) {
            for (pack in AnimaCatalog.packages(chip, major, sizes::contains)) {
                val parts = pack.files.map { sizes.getValue(it.substringBefore('|')) }
                val total = DownloadMeter.total(parts)
                assertTrue(total > Int.MAX_VALUE)
                var done = 0L
                var previous = 0f
                for (part in parts) {
                    for (offset in listOf(0L, part / 2, part)) {
                        val current = DownloadMeter.fraction(done + offset, total)
                        assertTrue(current >= previous && current < 1f)
                        previous = current
                    }
                    done += part
                }
                assertEquals(total, done)
                assertTrue(previous >= 0.99f)
                checked++
            }
        }
        // 17 packages each for Neuron 8 and 9, plus the legacy Neuron 7
        // package under both MT6989 and its MT8796 tablet alias.
        assertEquals(36, checked)
    }
}
