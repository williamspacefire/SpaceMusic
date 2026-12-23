package com.spacemusic.data.subsonic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TasteTest {

    private val now = 1_800_000_000_000L
    private fun daysAgo(days: Int) = now - days * 86_400_000L
    private fun heard(id: String, artist: String, count: Long, days: Int, starred: Boolean = false) =
        Taste.Heard(id, artist, count, daysAgo(days), starred)

    @Test
    fun `a track met yesterday outweighs a favourite left for two months`() {
        assertTrue(Taste.weight(heard("new", "a", 1, 1), now) > Taste.weight(heard("old", "b", 200, 60), now))
        assertTrue(Taste.weight(heard("often", "a", 50, 1), now) > Taste.weight(heard("once", "a", 1, 1), now))
        // With nothing lately, the old favourites are still something to go on.
        assertTrue(Taste.weight(heard("old", "b", 200, 400), now) > Taste.weight(heard("older", "b", 2, 400), now))
        assertEquals(0.0, Taste.weight(Taste.Heard("never", "c", 0, 0, false), now), 0.0)
    }

    @Test
    fun `the seeds follow what was played in the last days`() {
        val metal = (1..60).map { heard("metal$it", "band${it % 12}", 80, 45 + it) }
        val rap = (1..40).map { heard("rap$it", "mc${it % 20}", 2, it % 5) }
        val lately = (1..20).map { Taste.seeds(metal + rap, now, Random(it), count = 20) }.flatten()
        assertTrue(lately.count { it.id.startsWith("rap") } > lately.size * 0.8)

        // The same library a fortnight on, with the habits swapped over.
        val back = metal.map { it.copy(at = daysAgo(1)) } + rap.map { it.copy(at = daysAgo(60)) }
        val swapped = (1..20).map { Taste.seeds(back, now, Random(it), count = 20) }.flatten()
        assertTrue(swapped.count { it.id.startsWith("metal") } > swapped.size * 0.8)
    }

    @Test
    fun `no artist speaks for more than two seeds`() {
        val tracks = (1..50).map { heard("t$it", "one", 90, 1) } + heard("other", "two", 1, 1)
        val seeds = Taste.seeds(tracks, now, Random(3), count = 10)
        assertEquals(3, seeds.size)
        assertTrue(seeds.any { it.id == "other" })
    }

    @Test
    fun `seeds are grouped by the company they keep`() {
        val seeds = listOf(
            heard("m1", "a", 9, 1), heard("r1", "b", 8, 1), heard("m2", "c", 5, 1), heard("r2", "d", 4, 1), heard("lost", "e", 90, 1),
        )
        val metal = (1..20).map { "metal$it" }
        val rap = (1..20).map { "rap$it" }
        val near = mapOf("m1" to metal, "m2" to metal.drop(5), "r1" to rap, "r2" to rap.drop(5), "lost" to emptyList())
        val groups = Taste.groups(seeds, near, now, count = 5).map { group -> group.map { it.id } }
        assertEquals(listOf(listOf("m1", "m2"), listOf("r1", "r2")), groups)
    }

    @Test
    fun `what several seeds lead to stands above what one is nearest to`() {
        val near = mapOf("a" to listOf("only-a", "both"), "b" to listOf("only-b", "both"))
        assertEquals("both", Taste.votes(listOf("a", "b"), near).first())
    }

    @Test
    fun `lists are capped and dealt in turn`() {
        assertEquals(listOf("a1", "a2", "b1"), Taste.capped(listOf("a1", "a2", "a3", "b1"), 2) { it.first() })
        assertEquals(listOf(1, 9, 2, 3), Taste.alternated(listOf(1, 2, 3), listOf(9)))
        val drawn = Taste.draw((1..100).toList(), ease = 10.0, random = Random(1))
        assertEquals((1..100).toSet(), drawn.toSet())
        assertTrue(drawn.take(20).average() < 45)
    }
}
