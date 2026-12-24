package com.spacemusic.data.subsonic

import com.spacemusic.data.subsonic.Habits.Listen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class HabitsTest {

    private val zone = ZoneId.of("America/Sao_Paulo")

    /** A Wednesday. */
    private val today = LocalDate.of(2026, 6, 17)
    private fun at(day: LocalDate, hour: Int, minute: Int = 0) =
        LocalDateTime.of(day, java.time.LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    /** Metal before work, rap in the evening, jazz all weekend; the same singer at any hour. */
    private fun weeks(count: Int) = (1..count * 7).flatMap { back ->
        val day = today.minusDays(back.toLong())
        val weekend = day.dayOfWeek in Habits.WEEKEND
        val (morning, evening) = if (weekend) "jazz" to "jazz" else "metal" to "rap"
        (0..3).map { Listen(at(day, 8, it * 5), "$morning$it", morning, morning) } +
            (0..3).map { Listen(at(day, 20, it * 5), "$evening$it", evening, evening) } +
            listOf(8, 20).map { Listen(at(day, it, 30), "any", "any", "pop") }
    }

    private fun habits(listens: List<Listen>) = Habits(listens, at(today, 12), zone)

    @Test
    fun `each hour leans to what is played at it`() {
        val habits = habits(weeks(6))
        val morning = habits.around(at(today, 8))
        val evening = habits.around(at(today, 21))
        val saturday = habits.around(at(today.plusDays(3), 9))
        assertTrue(morning.known && evening.known && saturday.known)
        assertTrue(morning.of("metal", "metal") > 1.5 && morning.of("rap", "rap") < 0.7)
        assertTrue(evening.of("rap", "rap") > 1.5 && evening.of("metal", "metal") < 0.7)
        assertTrue(saturday.of("jazz", "jazz") > morning.of("jazz", "jazz"))
        assertTrue("on a Saturday morning, jazz before metal", saturday.of("jazz", "jazz") > saturday.of("metal", "metal"))
        assertEquals("played at any hour, so no hour's own", 1.0, morning.of("any", "pop"), 0.25)
        assertEquals("nobody met is held against", 1.0, morning.of("stranger", null), 0.0)
        assertTrue(habits.weekend().of("jazz", "jazz") > 1.5)
    }

    @Test
    fun `a handful of listens is not a habit`() {
        val few = habits(weeks(1).take(8)).around(at(today, 8))
        assertFalse(few.known)
        assertEquals(1.0, few.of("metal", "metal"), 0.0)
    }

    @Test
    fun `a habit that changes is followed`() {
        // Half a year of metal in the morning, then a month of samba.
        val old = (40..200).flatMap { back -> (0..2).map { Listen(at(today.minusDays(back.toLong()), 8, it), "m$it", "metal", null) } }
        val new = (1..35).flatMap { back -> (0..2).map { Listen(at(today.minusDays(back.toLong()), 8, it), "s$it", "samba", null) } }
        val nights = (1..200).map { back -> Listen(at(today.minusDays(back.toLong()), 21), "n", if (back < 36) "metal" else "samba", null) }
        val morning = habits(old + new + nights).around(at(today, 8))
        assertTrue(morning.of("samba", null) > morning.of("metal", null))
    }

    @Test
    fun `skipping wears a track out, and hearing it out brings it back`() {
        val skipped = List(3) { Listen(at(today.minusDays(it + 1L), 9), "worn", "a", null, skipped = true) }
        assertEquals(1.0, habits(emptyList()).patience("worn", 0), 0.0)
        val worn = habits(skipped).patience("worn", 0)
        assertTrue(worn < 0.4)
        assertTrue(habits(skipped + List(4) { Listen(at(today, 9, it), "worn", "a", null) }).patience("worn", 0) > worn)
    }

    @Test
    fun `a skip weighs less the more the track was ever played`() {
        val once = habits(listOf(Listen(at(today, 9), "a", "a", null, skipped = true)))
        val left = listOf(0L, 1L, 2L, 10L, 100L).map { once.patience("a", it) }
        assertEquals("less and less", left.sorted(), left)
        assertTrue("never heard: half is gone", left[0] < 0.55)
        assertTrue("an old favourite hardly notices", left[3] > 0.9 && left[4] > 0.98)
        assertTrue("new and skipped: not offered again", once.turnedDown("a", 0))
        assertFalse(once.turnedDown("a", 10))
        // Ten skips in a row do say something, even of a favourite.
        val often = habits(List(10) { Listen(at(today, 9, it), "a", "a", null, skipped = true) })
        assertTrue(often.patience("a", 10) < 0.6)
    }

    @Test
    fun `leaving a track at once costs it more than leaving it halfway`() {
        fun left(heard: Double) = habits(listOf(Listen(at(today, 9), "a", "a", null, skipped = true, heard = heard))).patience("a", 0)
        assertTrue(left(0.02) < left(0.4))
    }

    /** Ten listens each of two kinds, and what was done while they played. */
    private fun told(rock: Double, pop: Double, acts: List<Habits.Act> = emptyList()) = Habits(
        (0 until 10).flatMap { back ->
            val at = at(today.minusDays(back.toLong()), 9)
            listOf(Listen(at, "rock$back", "r", "rock", heard = 1.0, liking = rock), Listen(at, "pop$back", "p", "pop", heard = 1.0, liking = pop))
        },
        at(today, 12), zone, acts,
    )

    @Test
    fun `reading along to a kind of music speaks for the rest of it`() {
        val read = Habits.likingOf(watched = 1.0, read = 0.9, again = 0, louder = false)
        val habits = told(rock = read, pop = 0.0)
        assertTrue("another song of the kind, by someone else", habits.fondness("new", "x", "rock") > 1.05)
        assertTrue("more so by the same artist", habits.fondness("new", "r", "rock") > habits.fondness("new", "x", "rock"))
        assertTrue("and most for the song itself", habits.fondness("rock0", "r", "rock") > habits.fondness("new", "r", "rock"))
        assertEquals("not looking is no fault", 1.0, habits.fondness("pop0", "p", "pop"), 0.0)
        // With the lyrics up for everything, they say nothing of any kind.
        assertEquals(1.0, told(rock = read, pop = read).fondness("new", "x", "rock"), 0.03)
        assertTrue("only a little: ${habits.fondness("rock0", "r", "rock")}", habits.fondness("rock0", "r", "rock") <= 1.8)
    }

    @Test
    fun `what is done with a track counts too`() {
        fun act(sign: com.spacemusic.data.stats.ListenLog.Sign) = Habits.Act(at(today, 9), "pop1", "p", "pop", Habits.likingOf(sign))
        val kept = told(0.0, 0.0, listOf(act(com.spacemusic.data.stats.ListenLog.Sign.PLAYLIST)))
        val chosen = told(0.0, 0.0, listOf(act(com.spacemusic.data.stats.ListenLog.Sign.CHOSEN)))
        assertTrue(kept.fondness("pop1", "p", "pop") > chosen.fondness("pop1", "p", "pop"))
        assertTrue(chosen.fondness("pop1", "p", "pop") > 1.0)
        val removed = told(0.0, 0.0, listOf(act(com.spacemusic.data.stats.ListenLog.Sign.REMOVED)))
        assertTrue("taken off the queue is a small skip", removed.patience("pop1", 0) in 0.7..0.95)
        com.spacemusic.data.stats.ListenLog.Sign.entries.forEach { Habits.likingOf(it) }
    }

    @Test
    fun `the small hours are still the evening before`() {
        val friday = LocalDate.of(2026, 6, 19)
        assertEquals(Moment(friday, DayPart.EVENING), Moment.at(at(friday, 23, 59), zone))
        assertEquals(Moment(friday, DayPart.LATE), Moment.at(at(friday.plusDays(1), 1), zone))
        assertEquals(Moment(friday.plusDays(1), DayPart.MORNING), Moment.at(at(friday.plusDays(1), 5), zone))
        assertEquals(Moment(friday, DayPart.AFTERNOON), Moment.at(at(friday, 12), zone))
    }
}
