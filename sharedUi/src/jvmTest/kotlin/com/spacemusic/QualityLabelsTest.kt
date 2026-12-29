package com.spacemusic

import com.spacemusic.ui.components.kbpsLabel
import com.spacemusic.ui.components.ratesLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class QualityLabelsTest {

    @Test
    fun `rates are written as people know them`() {
        assertEquals("44.1 kHz", ratesLabel(listOf(44_100)))
        assertEquals("48/88.2/192 kHz", ratesLabel(listOf(48_000, 88_200, 192_000)))
        assertEquals("2.8224 MHz", ratesLabel(listOf(2_822_400)))
        assertEquals("96 kHz / 2.8224/5.6448 MHz", ratesLabel(listOf(96_000, 2_822_400, 5_644_800)))
        assertEquals("11.025 kHz", ratesLabel(listOf(11_025)))
    }

    @Test
    fun `a bitrate is one figure or the span of them`() {
        assertEquals("900 kbps", kbpsLabel(900..900))
        assertEquals("320–1000 kbps", kbpsLabel(320..1000))
    }
}
