package com.music.bitchord

import androidx.media3.common.C
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.resolveDurationMs
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The scrubber's duration source.
 *
 * The fallback exists because a stream re-prepared mid-file has no header
 * where it lands — a recovered track plays on with `TIME_UNSET` from Media3
 * and a player full of zeros — so the window duration and the row's own
 * runtime are two answers to one question, and which one wins is the whole
 * contract.
 */
class PlayerStateDurationTest {

    private fun song(durationText: String? = null) = Song(
        videoId = "id",
        title = "title",
        artist = "artist",
        thumbnailUrl = null,
        durationText = durationText,
    )

    /** A stream that declared its length reports its own duration; the row is not consulted. */
    @Test
    fun windowDurationWins() {
        assertEquals(243_000L, resolveDurationMs(243_000L, song("4:03")))
    }

    /** TIME_UNSET with a row that knows its runtime falls back to the row. */
    @Test
    fun rowRuntimeIsTheFallbackWhenTheWindowIsUnknown() {
        assertEquals(243_000L, resolveDurationMs(C.TIME_UNSET, song("4:03")))
        assertEquals(3_683_000L, resolveDurationMs(-5L, song("1:01:23")))
    }

    /** A negative or zero window reading is as good as unset — coerce, then fall back. */
    @Test
    fun zeroOrNegativeWindowFallsBack() {
        assertEquals(243_000L, resolveDurationMs(0L, song("4:03")))
        assertEquals(243_000L, resolveDurationMs(-1L, song("4:03")))
    }

    /** Neither side knows: zero stays zero, the caller's contract with the scrubber guard. */
    @Test
    fun unknownEverywhereIsZero() {
        assertEquals(0L, resolveDurationMs(C.TIME_UNSET, null))
        assertEquals(0L, resolveDurationMs(C.TIME_UNSET, song(null)))
        assertEquals(0L, resolveDurationMs(C.TIME_UNSET, song("garbage")))
    }
}
