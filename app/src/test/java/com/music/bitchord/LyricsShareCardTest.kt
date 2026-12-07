package com.music.bitchord

import com.music.bitchord.ui.player.SHARE_CARD_CHAR_BUDGET
import com.music.bitchord.ui.player.SHARE_CARD_MS
import com.music.bitchord.ui.player.fitsOnCard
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
}
