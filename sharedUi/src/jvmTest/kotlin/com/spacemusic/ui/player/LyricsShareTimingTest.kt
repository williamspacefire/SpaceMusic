package com.spacemusic.ui.player

import com.spacemusic.data.lyrics.LyricLine
import com.spacemusic.data.lyrics.LyricWord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a pick plays: every line of it, to the end, in the length one story clip has. */
class LyricsShareTimingTest {

    /** Lines [every] ms apart, each sung for [sung] of them. */
    private fun verse(count: Int, every: Long, sung: Long) =
        List(count) { LyricLine(timeMs = 10_000L + it * every, text = "line $it", sungUntilMs = 10_000L + it * every + sung) }

    /** [lines] tapped one after the other, until the picker refuses one. */
    private fun pickAll(lines: List<LyricLine>): Set<Int> =
        lines.indices.takeWhile { fitsOnCard(0L, pickedMs(lines, (0..it).toSet()), null) }.toSet()

    private fun List<LyricsShareLine>.playedMs() = sumOf { (it.endMs ?: 0L) - (it.startMs ?: 0L) }

    @Test
    fun `the air between lines is counted, so the last one picked is reached`() {
        // Sung for two seconds of every four and a half: 25 of them "fit" by singing alone.
        val lines = verse(count = 30, every = 4_500L, sung = 2_000L)
        val picks = pickAll(lines)
        val shared = shareLines(lines, null, picks)
        assertEquals(12, picks.size)
        assertTrue(shared.playedMs() <= SHARE_VIDEO_MS, "${shared.playedMs()}")
        assertEquals("line 11", shared.last().text)
    }

    @Test
    fun `breaks give way to the lines, the longest first and from their start`() {
        val lines = listOf(0L, 20_000L, 43_000L, 80_000L).mapIndexed { i, at ->
            LyricLine(timeMs = at, text = "line $i", sungUntilMs = at + 9_400L)
        }
        val shared = shareLines(lines, null, setOf(0, 1, 2, 3))
        assertTrue(shared.playedMs() in SHARE_VIDEO_MS - 3..SHARE_VIDEO_MS, "all the room is used")
        assertEquals(4, shared.count { !it.isGap && it.endMs!! - it.startMs!! == 10_000L })
        val gaps = shared.filter { it.isGap }
        assertEquals(listOf(20_000L, 43_000L, 80_000L), gaps.map { it.endMs })
        assertTrue(gaps.map { it.endMs!! - it.startMs!! }.all { it in 6_333L..6_334L })
    }

    @Test
    fun `a verse and its translation on one stamp cost one line`() {
        val lines = verse(count = 40, every = 5_000L, sung = 4_500L).map { it.copy(sungUntilMs = null) }
            .flatMap { listOf(it, it.copy(text = "translated")) }
        assertEquals(22, pickAll(lines).size, "eleven stamps of five seconds")
        assertEquals(10_000L to 15_000L, singWindow(lines, 0, 1))
        assertEquals(0, shareLines(lines, null, pickAll(lines)).count { it.isGap })
    }

    @Test
    fun `a held last line is played to its end, one that states none is not held for ever`() {
        val held = LyricLine(timeMs = 1_000L, text = "ah", words = listOf(LyricWord(1_000L, 15_000L, "ah")))
        assertEquals(1_000L to 15_600L, singWindow(listOf(held), 0, null))
        val open = listOf(LyricLine(1_000L, "la"), LyricLine(60_000L, "la"))
        assertEquals(1_000L to 10_000L, singWindow(open, 0, null))
    }

    @Test
    fun `an unsynced pick carries no times`() {
        val lines = List(4) { LyricLine(0L, "line $it") }
        val shared = shareLines(lines, null, setOf(0, 1, 3))
        assertEquals(listOf(false, false, true, false), shared.map { it.isGap })
        assertTrue(shared.all { it.startMs == null && it.timing == null })
    }
}
