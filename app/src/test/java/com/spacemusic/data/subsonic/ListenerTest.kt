package com.spacemusic.data.subsonic

import com.spacemusic.data.ai.SongVectors
import java.time.ZoneOffset
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ListenerTest {

    @get:Rule val temporary = TemporaryFolder()

    private val now = 1_800_000_000_000L
    private fun song(id: String, artist: String = "a", genre: String? = null) =
        SubsonicSong(id = id, title = id, artistId = artist, genre = genre)
    private fun heard(id: String, count: Long) = Taste.Heard(id, "a", count, now - 86_400_000L, false)
    private fun skip(id: String) = Habits.Listen(now - 3_600_000L, id, null, null, skipped = true, heard = 0.0)

    private fun listener(
        heard: List<Taste.Heard> = emptyList(),
        said: Map<String, Double> = emptyMap(),
        skipped: List<String> = emptyList(),
        library: List<SubsonicSong> = emptyList(),
    ) = Listener(
        heard, Habits(skipped.map(::skip), now, ZoneOffset.UTC), library.associateBy { it.id },
        Reading(null, emptyList(), said).takeIf { said.isNotEmpty() },
    )

    @Test
    fun `with nothing known the order is the one it came with`() {
        val ranked = (1..20).map { "t$it" }
        assertEquals(Listener.Order(ranked, emptySet()), listener().order(ranked))
        assertEquals(listOf("one"), listener().order(listOf("one")).ids)
    }

    @Test
    fun `what an AI likes comes forward, and only that is marked`() {
        val ranked = (0 until 20).map { "t$it" }
        val order = listener(said = ranked.associateWith { if (it == "t15") 1.0 else 0.0 }).order(ranked)
        assertTrue("${order.ids}", order.ids.indexOf("t15") < 10)
        assertTrue("t15" in order.chosen)
        assertTrue("the last it makes nothing of", "t19" !in order.chosen)
        assertEquals(ranked.toSet(), order.ids.toSet())
        // A radio is about its seed: the taste moves it less.
        val radio = listener(said = ranked.associateWith { if (it == "t15") 1.0 else 0.0 }).order(ranked, 0.5)
        assertTrue(radio.ids.indexOf("t15") > order.ids.indexOf("t15"))
    }

    @Test
    fun `with the AI off in a place, its order is the listener's own and nothing is marked`() {
        val ranked = (0 until 20).map { "t$it" }
        val heard = listOf(heard("t18", 1), heard("t2", 90))
        val said = ranked.associateWith { if (it == "t15") 1.0 else 0.0 }
        assertEquals(listener(heard).order(ranked), listener(heard, said).order(ranked, ai = false))
        assertTrue(listener(heard, said).order(ranked).chosen.isNotEmpty())
    }

    @Test
    fun `a mood keeps its share of new tracks, and what was turned down is last`() {
        val ranked = (0 until 40).map { if (it % 2 == 0) "old$it" else "new$it" }
        val old = ranked.filter { it.startsWith("old") }
        val order = listener(old.mapIndexed { at, id -> heard(id, 1L + at * 20) }, skipped = listOf("new1")).order(ranked)
        assertTrue(order.ids.take(20).count { it.startsWith("new") } in 7..13)
        assertEquals("new1", order.ids.last())
        assertTrue("nothing of this is an AI's doing", order.chosen.isEmpty())
    }

    @Test
    fun `a week of one mood does not come round again sooner for the taste in it`() {
        val pool = (0 until 200).map { "t$it" }
        val taste = listener(said = pool.associateWith { (it.drop(1).toInt() % 7).toDouble() })
        val served = mutableListOf<MixRotation.Served>()
        for (day in 1L..5L) {
            val mix = MixRotation.order(
                taste.order(pool).ids, MixRotation.lastServed(served, "mood"), emptySet(), day, Random(day),
            ).take(40)
            assertTrue(served.none { old -> old.ids.any { it in mix } })
            served += MixRotation.Served("$day", "mood", day, mix)
        }
    }

    @Test
    fun `with no one to ask, the artist and the genre say what is like a track`() {
        val library = listOf(song("seed", "x", "Metal"), song("same artist", "x"), song("same genre", "y", "metal"), song("other", "z", "Jazz"))
        assertEquals(setOf("same artist", "same genre"), listener(library = library).kin("seed").toSet())
        assertEquals(emptyList<String>(), listener(library = library).kin("gone"))
        assertEquals("no AI, no answer of one", emptyList<String>(), listener(library = library).readLike("seed"))
    }

    @Test
    fun `an AI tells which new albums read like what is played, and what is like a track`() {
        val random = Random(5)
        val kinds = listOf("metal", "rap", "jazz").associateWith { FloatArray(768) { random.nextFloat() - 0.5f } }
        val library = kinds.keys.flatMap { kind -> List(40) { song("$kind$it", kind) } }
        val vectors = SongVectors(temporary.newFile())
        vectors.add(library.map { row -> Triple(row.id, row.id, FloatArray(768) { kinds.getValue(row.artistId!!)[it] + 0.7f * (random.nextFloat() - 0.5f) }) })
        val lately = (0 until 10).map { "metal$it" }
        val someone = Listener(
            lately.map { heard(it, 5) }, Habits(emptyList(), now, ZoneOffset.UTC), library.associateBy { it.id },
            Reading(vectors, lately.map { it to 1.0 }, emptyMap()),
        )
        fun album(kind: String, from: Int) = List(5) { song("$kind${from + it}", kind) }
        val albums = listOf(album("jazz", 20), album("metal", 20), album("metal", 0), listOf(song("not read")), album("rap", 20))
        val named = listOf("metal", "rap", "jazz").flatMap { kind -> (30 until 40).map { "$kind$it" } }
        assertEquals("not the one they know, nor the one nobody read", listOf(1), someone.fitting(albums, named).take(1))
        assertTrue(2 !in someone.fitting(albums, named) && 3 !in someone.fitting(albums, named))
        assertTrue(someone.readLike("rap3").take(30).all { it.startsWith("rap") })
    }

    @Test
    fun `new albums lead only for an AI`() {
        assertEquals(emptyList<Int>(), listener().fitting(listOf(listOf(song("one"))), listOf("two")))
    }
}
