package com.music.bitchord

import com.music.bitchord.data.lyrics.LyricLine
import com.music.bitchord.ui.replay.year.BestPart
import com.music.bitchord.ui.replay.year.BestPartStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins where the Replay year story starts each song: the chorus in the lyrics,
 * else a fixed point.
 */
class ReplayBestPartTest {

    private val lyrics = listOf(
        LyricLine(10_000, "Woke up early in the morning"),
        LyricLine(14_000, "Coffee on the window sill"),
        LyricLine(18_000, "Every road is getting longer"),
        LyricLine(22_000, ""),
        LyricLine(30_000, "Hold on to me"),
        LyricLine(34_000, "Never let go"),
        LyricLine(50_000, "Streetlights humming out of tune"),
        LyricLine(54_000, "Somebody singing on the bus"),
        LyricLine(70_000, "Hold on to me"),
        LyricLine(74_000, "Never let go"),
        LyricLine(110_000, "Hold on, to me!"),
        LyricLine(114_000, "Never let go"),
    )

    @Test
    fun theChorusIsWhereTheMostRepeatedLinesFirstCome() {
        assertEquals(30_000L, BestPart.chorusMs(lyrics, durationMs = 180_000))
    }

    @Test
    fun wordsThatNeverRepeatHaveNoChorus() {
        val verses = lyrics.filterNot { it.text.contains("Hold") || it.text.contains("Never") }
        assertNull(BestPart.chorusMs(verses, durationMs = 180_000))
    }

    @Test
    fun theStartIsPulledBackToALineBeginning() {
        // The earlier line is preferred over a slightly nearer later one.
        assertEquals(94_950L, BestPart.snap(96_000, listOf(95_200, 96_500)))
        // No line nearby: a second early.
        assertEquals(95_000L, BestPart.snap(96_000, listOf(10_000, 200_000)))
    }

    @Test
    fun theWordsAreTrustedBeforeTheFallback() {
        assertEquals(BestPartStart.Source.LYRICS, BestPart.pick(lyrics, 240_000).source)
        val nothing = BestPart.pick(emptyList(), 200_000)
        assertEquals(BestPartStart.Source.FALLBACK, nothing.source)
        assertEquals(60_000L, nothing.startMs)
    }

    @Test
    fun theFallbackIsPastTheIntroAndBeforeTheEnd() {
        assertEquals(45_000L, BestPart.fallbackMs(0))
        assertEquals(0L, BestPart.fallbackMs(40_000))
        // A minute-long song: 30% would be inside the intro, so it's held at 20 s.
        assertEquals(20_000L, BestPart.fallbackMs(61_000))
        // A long one: 30% in, still well clear of the last half minute.
        assertEquals(90_000L, BestPart.fallbackMs(300_000))
    }
}
