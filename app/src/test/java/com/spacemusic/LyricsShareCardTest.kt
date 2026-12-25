package com.spacemusic

import com.spacemusic.ui.player.LyricsShareLine
import com.spacemusic.ui.player.SHARE_CARD_CHAR_BUDGET
import com.spacemusic.ui.player.SHARE_CARD_MS
import com.spacemusic.ui.player.SHARE_VIDEO_MS
import com.spacemusic.ui.player.backdropShade
import com.spacemusic.ui.player.fitsOnCard
import com.spacemusic.ui.player.isRtl
import com.spacemusic.ui.player.shareTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rule that keeps a share card from being handed more song than the video
 * can carry — the card draws everything it is given, so the pick is the one
 * place a limit can sit.
 */
class LyricsShareCardTest {
    /** At the length a line of a song usually has. */
    private val shortLine = "Nie dzwoń do mnie teraz, nie przeszkadzaj mi"

    /** Four-second lines, the way a synced verse paces itself. */
    private val lineMs = 4_000L

    @Test fun aMinuteOfShortLinesStillFits() {
        var taken = 0L
        repeat((SHARE_CARD_MS / lineMs).toInt()) {
            assertTrue("line ${it + 1} must be pickable", fitsOnCard(taken, lineMs, shortLine))
            taken += lineMs
        }
    }

    @Test fun pastTheMinuteIsRefused() {
        assertFalse(fitsOnCard(SHARE_CARD_MS - lineMs / 2, lineMs, shortLine))
        assertTrue(fitsOnCard(SHARE_CARD_MS - lineMs, lineMs, shortLine))
    }

    @Test fun anUntimedLineKeepsTheTextBudget() {
        var taken = 0
        repeat(5) {
            assertTrue("untimed line ${it + 1} must be pickable", fitsOnCard(taken.toLong(), null, shortLine))
            taken += shortLine.length
        }
        assertFalse(fitsOnCard(taken.toLong(), null, shortLine))
    }

    @Test fun anUntimedLineOverTheTextBudgetOnItsOwnIsRefused() {
        assertFalse(fitsOnCard(0L, null, "x".repeat(SHARE_CARD_CHAR_BUDGET + 1)))
    }

    @Test fun theTextBudgetIsInclusiveByOneCharacter() {
        assertTrue(fitsOnCard(0L, null, ""))
        assertFalse(fitsOnCard(0L, null, "x".repeat(SHARE_CARD_CHAR_BUDGET + 1)))
    }

    @Test fun aLineThePanelHasNoWordsForCostsNothing() {
        assertTrue(fitsOnCard(0L, null, null))
    }

    @Test fun arabicAndRtlScriptDetectedCorrectly() {
        assertTrue("Arabic text must be detected as RTL", isRtl("حبيبي يا نور العين"))
        assertTrue("Hebrew text must be detected as RTL", isRtl("שלום עולם"))
        assertTrue("Arabic with leading numbers must be detected as RTL", isRtl("1. حبيبي يا نور العين"))
        assertTrue("Arabic with brackets must be detected as RTL", isRtl("(حبيبي)"))
        assertFalse("Latin text must be detected as LTR", isRtl("Hello world"))
        assertFalse("Empty string must not be detected as RTL", isRtl(""))
    }

    @Test fun arabicWordSyncedLineFitsAndDetected() {
        val arabicText = "حبيبي يا نور العين يا ساكن خيالي"
        assertTrue(fitsOnCard(0L, lineMs, arabicText))
        assertTrue(isRtl(arabicText))
    }

    @Test fun englishPronunciationOrTranslationUnderArabicLineIsNotRtl() {
        val arabicLine = "حبيبي يا نور العين"
        val englishPronunciation = "Habibi ya nour el ain"
        val englishTranslation = "My darling, you are the light of my eyes"
        assertTrue(isRtl(arabicLine))
        assertFalse(isRtl(englishPronunciation))
        assertFalse(isRtl(englishTranslation))
    }

    /**
     * Short lines picked across a whole song each bring a break of their own,
     * so the character budget alone does not bound the clip: a pick spread
     * wide enough stops where a story does rather than exporting on and on.
     */
    @Test fun aClipSpreadAcrossTheWholeSongStopsWhereAStoryDoes() {
        val lines = buildList {
            repeat(20) { i ->
                if (i > 0) add(LyricsShareLine(text = "", subText = null, isGap = true, startMs = i * 30_000L - 20_000L, endMs = i * 30_000L))
                add(LyricsShareLine(text = "la", subText = null, startMs = i * 30_000L, endMs = i * 30_000L + 5_000L))
            }
        }
        val timeline = shareTimeline(lines)!!
        assertTrue("was ${timeline.durationMs} ms", timeline.durationMs <= SHARE_VIDEO_MS)
    }

    @Test
    fun `a pale background is taken down to where white words read, and a dark one left alone`() {
        assertEquals(0f, backdropShade(0f), 0f)
        assertEquals(0f, backdropShade(0.42f), 0f)
        for (brightness in listOf(0.5f, 0.75f, 1f)) {
            assertEquals(0.42f, brightness * (1f - backdropShade(brightness)), 0.001f)
        }
    }

    /** A Japanese file with its translation in it: two lines on every stamp. */
    @Test
    fun `two lines on one stamp are heard once`() {
        val lines = listOf(0L to 4_000L, 4_000L to 8_000L).flatMap { (from, to) ->
            listOf("歌詞", "words").map { LyricsShareLine(text = it, subText = null, startMs = from, endMs = to) }
        }
        val timeline = shareTimeline(lines)!!
        assertEquals(listOf(0L to 8_000L), timeline.segments)
        assertEquals(8_000L, timeline.durationMs)
    }
}
