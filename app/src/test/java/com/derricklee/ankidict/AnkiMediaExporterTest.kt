package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiMediaExporterTest {

    @Test
    fun computeScaledDimensions_downscalesLandscapeAndPortraitWithoutUpscaling() {
        assertEquals(1280 to 720, AnkiMediaExporter.computeScaledDimensions(1920, 1080, 1280))
        assertEquals(576 to 1280, AnkiMediaExporter.computeScaledDimensions(1080, 2400, 1280))
        assertEquals(800 to 600, AnkiMediaExporter.computeScaledDimensions(800, 600, 1280))
        assertEquals(0 to 0, AnkiMediaExporter.computeScaledDimensions(0, 100, 1280))
    }

    @Test
    fun computeInSampleSize_returnsLargestPowerOfTwoAboveTarget() {
        assertEquals(1, AnkiMediaExporter.computeInSampleSize(1280, 720, 1280))
        assertEquals(2, AnkiMediaExporter.computeInSampleSize(3840, 2160, 1280))
        assertEquals(4, AnkiMediaExporter.computeInSampleSize(5120, 2880, 1280))
    }

    @Test
    fun preferredBaseName_isDeterministicAsciiAndDistinguishesInputs() {
        val a = AnkiMediaExporter.preferredBaseName("ankibiki_img", "食べる", "ご飯を食べる。")
        val b = AnkiMediaExporter.preferredBaseName("ankibiki_img", "食べる", "ご飯を食べる。")
        val c = AnkiMediaExporter.preferredBaseName("ankibiki_img", "食べる", "パンを食べる。")
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertTrue(a.matches(Regex("^[a-z0-9_]+$")))
    }
}
