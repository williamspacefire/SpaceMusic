package com.spacemusic.data.scrobbling

import com.spacemusic.data.scrobbling.ListenFilter.Verdict
import com.spacemusic.data.scrobbling.ScrobbleHistoryImporter.Listen
import com.spacemusic.data.stats.DayStats
import com.spacemusic.data.stats.StoredBucket
import com.spacemusic.data.stats.TrackEntry
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneOffset

class ListenFilterTest {

    private fun at(text: String) = LocalDateTime.parse(text).toInstant(ZoneOffset.UTC).toEpochMilli()
    private fun listen(title: String, time: String, artist: String = "Band") = Listen(artist, title, null, at(time))
    private fun month(vararg days: Triple<String, String, DayStats>) = StoredBucket(
        month = "2026-12",
        tracks = days.map { (title, day, stats) -> TrackEntry("id-$title", title, "Band", ms = stats.ms, plays = stats.plays, days = mutableMapOf(day to stats)) },
    )

    private fun filter(
        rows: List<PlayLedger.Row> = emptyList(),
        since: String = "2026-12-20T00:00:00",
        own: StoredBucket? = null,
        peers: List<StoredBucket> = emptyList(),
    ) = ListenFilter(
        "Last.fm", rows, at(since), ZoneOffset.UTC,
        own = { if (it == YearMonth.of(2026, 12)) own else null },
        peers = { if (it == YearMonth.of(2026, 12)) peers else emptyList() },
    )

    private fun ListenFilter.judgeAll(vararg listens: Listen) = listens.map { judge(it, null) }

    @Test
    fun `a play of this app's is known by its time, one from elsewhere by having none`() {
        val rows = listOf(PlayLedger.Row(at("2026-12-21T10:04:00"), "Band", "Song (feat. Guest)", start = at("2026-12-21T10:00:00")))
        assertEquals(
            listOf(Verdict.NEW, Verdict.COUNTED, Verdict.NEW, Verdict.NEW),
            filter(rows).judgeAll(
                listen("Song", "2026-12-21T08:00:00"),
                listen("Sóng", "2026-12-21T10:04:20"),
                listen("Song", "2026-12-21T10:05:00", artist = "Someone Else"),
                listen("Song", "2026-12-21T15:00:00"),
            ),
        )
    }

    @Test
    fun `the day's own total does not hide a later play from elsewhere once times are kept`() {
        val own = month(Triple("Song", "2026-12-21", DayStats(200_000, 1)))
        val rows = listOf(PlayLedger.Row(at("2026-12-21T10:00:00"), "Band", "Song"))
        assertEquals(
            listOf(Verdict.COUNTED, Verdict.NEW),
            filter(rows, own = own).judgeAll(listen("Song", "2026-12-21T10:00:00"), listen("Song", "2026-12-21T18:00:00")),
        )
    }

    @Test
    fun `before times were kept each listen uses up one of its day's plays`() {
        val own = month(Triple("Song", "2026-12-05", DayStats(400_000, 2)), Triple("Skipped", "2026-12-05", DayStats(5_000, 0)))
        assertEquals(
            listOf(Verdict.COUNTED, Verdict.COUNTED, Verdict.COUNTED, Verdict.NEW, Verdict.NEW),
            filter(own = own).judgeAll(
                listen("Song", "2026-12-05T09:00:00"),
                listen("Skipped", "2026-12-05T09:10:00"),
                listen("Song", "2026-12-05T10:00:00"),
                listen("Song", "2026-12-05T11:00:00"),
                listen("Song", "2026-12-06T09:00:00"),
            ),
        )
    }

    @Test
    fun `a listen that arrives late is not taken for the one already brought in`() {
        val own = month(Triple("Song", "2026-12-19", DayStats(200_000, 1)))
        val handled = listOf(PlayLedger.Row(at("2026-12-19T09:00:00"), "Band", "Song", from = "Last.fm"))
        assertEquals(
            listOf(Verdict.DONE, Verdict.NEW),
            filter(handled, own = own).judgeAll(listen("Song", "2026-12-19T09:00:00"), listen("Song", "2026-12-19T15:00:00")),
        )
    }

    @Test
    fun `a play begun before midnight and filed after it is the same play`() {
        val own = month(Triple("Song", "2026-12-06", DayStats(200_000, 1)))
        assertEquals(listOf(Verdict.COUNTED), filter(own = own).judgeAll(listen("Song", "2026-12-05T23:58:00")))
    }

    @Test
    fun `plays of the listener's other devices are counted already`() {
        val peer = month(Triple("Song", "2026-12-21", DayStats(200_000, 1)))
        val listens = arrayOf(listen("Song", "2026-12-21T10:00:00"), listen("Song", "2026-12-21T12:00:00"))
        assertEquals(listOf(Verdict.COUNTED, Verdict.NEW), filter(peers = listOf(peer)).judgeAll(*listens))

        // Looked at again with a third listen come in: the play is still spoken for.
        val handled = listOf(
            PlayLedger.Row(listens[0].playedAtMillis, "Band", "Song", from = "Last.fm", claimed = true),
            PlayLedger.Row(listens[1].playedAtMillis, "Band", "Song", from = "Last.fm"),
        )
        assertEquals(
            listOf(Verdict.DONE, Verdict.DONE, Verdict.NEW),
            filter(handled, peers = listOf(peer)).judgeAll(*listens, listen("Song", "2026-12-21T14:00:00")),
        )
    }

    @Test
    fun `what another service brought in, and a play sent twice, count once`() {
        val rows = listOf(PlayLedger.Row(at("2026-12-21T10:00:00"), "Band", "Song", from = "ListenBrainz"))
        assertEquals(
            listOf(Verdict.COUNTED, Verdict.NEW, Verdict.COUNTED),
            filter(rows).judgeAll(
                listen("Song", "2026-12-21T10:00:05"), listen("Other", "2026-12-21T11:00:00"), listen("Other", "2026-12-21T11:00:02"),
            ),
        )
    }

    @Test
    fun `titles meet across spelling but not across versions`() {
        assertEquals(ListenFilter.titleKey("Coração (feat. X)"), ListenFilter.titleKey("coracao ft. X"))
        assertEquals(ListenFilter.titleKey("Don't Stop"), ListenFilter.titleKey("Don’t Stop"))
        assert(ListenFilter.titleKey("Song (Live)") != ListenFilter.titleKey("Song"))
        assertEquals("夜に駆ける", ListenFilter.titleKey("夜に駆ける"))
        assertEquals("...", ListenFilter.titleKey("..."))
    }
}
