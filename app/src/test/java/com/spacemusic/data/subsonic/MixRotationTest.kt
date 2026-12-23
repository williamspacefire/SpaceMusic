package com.spacemusic.data.subsonic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class MixRotationTest {

    private val rows = 40
    private fun pool(query: Int, size: Int = 200) = (0 until size).map { "q$query-$it" }

    /** A mood opened every day, its three wordings taking turns. */
    private fun days(count: Int): List<List<String>> {
        val history = mutableListOf<MixRotation.Served>()
        return (0L until count).map { day ->
            val cast = MixRotation.order(
                pool((day % 3).toInt()), MixRotation.lastServed(history, "mood"), emptySet(), day, Random(day),
            ).take(rows)
            history += MixRotation.Served("spec$day", "mood", day, cast)
            cast
        }
    }

    @Test
    fun `a mix opened every day repeats nothing while its tracks rest`() {
        val casts = days(30)
        for (day in casts.indices) for (earlier in maxOf(0, day - MixRotation.REST_DAYS.toInt() + 1) until day) {
            assertEquals("day $day over day $earlier", emptySet<String>(), casts[day].toSet() intersect casts[earlier].toSet())
        }
    }

    @Test
    fun `tracks come back in other company, not as the same cast again`() {
        val casts = days(40)
        val worst = casts.indices.maxOf { a -> (0 until a).maxOf0 { b -> (casts[a].toSet() intersect casts[b].toSet()).size } }
        assertTrue("$worst of $rows shared", worst < rows * 2 / 3)
    }

    private fun IntRange.maxOf0(block: (Int) -> Int) = maxOfOrNull(block) ?: 0

    @Test
    fun `the best matches are the likeliest`() {
        val ranks = (0 until 200).flatMap { seed ->
            MixRotation.order(pool(0), emptyMap(), emptySet(), 0, Random(seed)).take(rows)
                .map { it.substringAfter('-').toInt() }
        }
        assertTrue("mean rank ${ranks.average()}", ranks.average() < 80)
    }

    @Test
    fun `a small pool still fills the mix, longest rested first and just played last`() {
        val order = MixRotation.order(
            pool = listOf("played", "yesterday", "lastWeek", "new"),
            lastServed = mapOf("yesterday" to 99L, "lastWeek" to 93L),
            played = setOf("played"),
            today = 100L,
            random = Random(1),
        )
        assertEquals(listOf("new", "lastWeek", "yesterday", "played"), order)
    }

    @Test
    fun `only the family's own casts count`() {
        val history = listOf(
            MixRotation.Served("a", "mood:Energy", 5, listOf("x")),
            MixRotation.Served("b", "mood:Energy", 7, listOf("x", "y")),
            MixRotation.Served("c", "mood:Relax", 9, listOf("x")),
        )
        assertEquals(mapOf("x" to 7L, "y" to 7L), MixRotation.lastServed(history, "mood:Energy"))
    }
}
