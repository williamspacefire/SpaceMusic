package com.spacemusic.data.subsonic

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingTest {

    private val ranked = listOf("a", "b", "c", "d", "e")

    @Test
    fun `only what an AI liked and moved up wears its mark`() {
        val reading = Reading(null, emptyList(), mapOf("a" to 0.5, "d" to 1.0, "b" to 0.0))
        val order = reading.reorder(ranked)
        assertEquals(listOf("a", "d", "c", "b", "e"), order)
        assertEquals("\"a\" led without it", setOf("d"), reading.raised(ranked, order))
        // "c" is up only for "b" being down.
        val down = Reading(null, emptyList(), mapOf("a" to 1.0, "b" to 0.0))
        assertEquals(listOf("a", "c", "b", "d", "e"), down.reorder(ranked))
        assertEquals(emptySet<String>(), down.raised(ranked, down.reorder(ranked)))
    }

    @Test
    fun `what only an AI named is all its own`() {
        val reading = Reading(null, emptyList(), mapOf("a" to 1.0, "b" to 0.5))
        assertEquals(setOf("a", "b"), reading.raised(emptyList(), reading.nearest(ranked, 5)))
    }
}
