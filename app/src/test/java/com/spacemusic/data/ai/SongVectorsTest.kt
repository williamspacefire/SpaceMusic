package com.spacemusic.data.ai

import com.spacemusic.data.subsonic.SubsonicSong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.random.Random

class SongVectorsTest {

    @get:Rule val temporary = TemporaryFolder()
    private val random = Random(5)

    /** Tracks of a kind lie around one point, as the model puts them; it answers with more numbers than are kept. */
    private val kinds = listOf("metal", "rap", "jazz").associateWith { FloatArray(768) { random.nextFloat() - 0.5f } }
    private fun rows(kind: String, count: Int) = List(count) { at ->
        Triple("$kind$at", "text of $kind$at", FloatArray(768) { kinds.getValue(kind)[it] + 0.7f * (random.nextFloat() - 0.5f) + 0.4f })
    }

    @Test
    fun `what reads like the listener's music comes first, whichever kind of it`() {
        val vectors = SongVectors(temporary.newFile())
        kinds.keys.forEach { vectors.add(rows(it, 30)) }
        val context = (0 until 10).flatMap { listOf("metal$it" to 1.0, "rap$it" to 1.0) }
        val asked = (10 until 30).flatMap { listOf("jazz$it", "metal$it", "rap$it") } + "not read"
        val near = vectors.affinity(context, asked)
        assertEquals(60, near.size)
        val first = near.entries.sortedByDescending { it.value }.take(40).map { it.key }
        assertTrue("$first", first.none { it.startsWith("jazz") })
        assertTrue(first.any { it.startsWith("rap") } && first.any { it.startsWith("metal") })
        assertEquals(emptyMap<String, Double>(), vectors.affinity(listOf("not read" to 1.0), asked))
    }

    @Test
    fun `it is all there after a restart, but for a row cut short`() {
        val file = temporary.newFile()
        val rows = rows("metal", 5)
        SongVectors(file).add(rows)
        file.appendBytes(byteArrayOf(0, 3, 'x'.code.toByte()))
        val back = SongVectors(file)
        assertEquals(5, back.size)
        assertTrue(back.has("metal0", "text of metal0"))
        assertFalse("retagged, it is another text", back.has("metal0", "another"))
    }

    @Test
    fun `an order is agreed on, and nothing is lost to it`() {
        val ranked = listOf("a", "b", "c", "d", "e")
        assertEquals(ranked, SongVectors.agreed(ranked, emptyMap()))
        val agreed = SongVectors.agreed(ranked, mapOf("a" to 0.0, "b" to 0.9, "d" to 0.8, "e" to 0.1))
        assertEquals("b", agreed.first())
        assertEquals(ranked.toSet(), agreed.toSet())
        assertTrue(agreed.indexOf("d") < agreed.indexOf("e"))
    }

    @Test
    fun `what there is to choose from is read before years of plays`() {
        fun song(id: String) = SubsonicSong(id = id, title = id)
        val plays = (1..400).associate { "played$it" to it.toLong() }
        val library = listOf(song("other"), song("new1"), song("new2")) + plays.keys.map(::song)
        val order = SongReader.inTurn(library, listOf("new2", "played400", "gone", "new1")) { plays[it.id] ?: 0L }.map { it.id }
        assertEquals("played400", order.first())
        assertEquals(listOf("played151", "new2", "new1", "played150"), order.subList(249, 253))
        assertEquals("other", order.last())
        assertEquals(library.size, order.size)
    }
}
