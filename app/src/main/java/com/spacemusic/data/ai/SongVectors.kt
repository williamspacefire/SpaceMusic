package com.spacemusic.data.ai

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What [SongReader]'s model made of each track: [SIZE] numbers, near one
 * another for tracks that read alike. Kept once worked out, so the model is
 * needed only for what is new in the library.
 *
 * Nothing here runs the model, and all of it can be checked without one.
 */
class SongVectors(private val file: File) {

    private class Kept(val text: Int, val numbers: ByteArray)

    private val kept = HashMap<String, Kept>()

    /** The middle of all that is kept: what every track shares, which says nothing of any one. */
    private var middle: FloatArray? = null

    init {
        if (file.exists()) runCatching {
            DataInputStream(BufferedInputStream(file.inputStream())).use { input ->
                while (true) {
                    val id = try { input.readUTF() } catch (_: EOFException) { break }
                    val text = input.readInt()
                    // A write cut short leaves half a row at the end, and no more than that.
                    kept[id] = Kept(text, ByteArray(SIZE).also(input::readFully))
                }
            }
        }
    }

    val size: Int @Synchronized get() = kept.size

    /** Whether [id] is held as it reads now; retagging a track makes it another text. */
    @Synchronized
    fun has(id: String, text: String): Boolean = kept[id]?.text == text.hashCode()

    @Synchronized
    fun has(id: String): Boolean = id in kept

    /** Takes in what the model answered for each text, longer than [SIZE] or not. */
    @Synchronized
    fun add(rows: List<Triple<String, String, FloatArray>>) {
        if (rows.isEmpty()) return
        DataOutputStream(BufferedOutputStream(FileOutputStream(file, true))).use { out ->
            for ((id, text, answer) in rows) {
                // The model packs the most telling numbers first, so the rest can go.
                val numbers = unit(answer.copyOf(SIZE))
                val bytes = ByteArray(SIZE) { (numbers[it] * STEPS).roundToInt().coerceIn(-127, 127).toByte() }
                kept[id] = Kept(text.hashCode(), bytes)
                out.writeUTF(id)
                out.writeInt(text.hashCode())
                out.write(bytes)
            }
        }
        middle = null
    }

    /**
     * How much each of [candidates] reads like the music in [context], whose
     * weights say how much each track of it matters. It is what the few
     * nearest of them make of it that counts: a listener of metal and of rap
     * wants more of either, and nothing halfway. Candidates not read yet are
     * left out.
     */
    fun affinity(context: List<Pair<String, Double>>, candidates: Collection<String>): Map<String, Double> {
        val (around, weights, asked) = synchronized(this) {
            val known = context.filter { it.second > 0.0 && it.first in kept }
            Triple(known.map { numbersOf(it.first) }, known.map { it.second }, candidates.filter { it in kept }.associateWith(::numbersOf))
        }
        if (around.isEmpty()) return emptyMap()
        val most = weights.max()
        val pull = DoubleArray(weights.size) { 0.5 + 0.5 * weights[it] / most }
        return asked.mapValues { (_, numbers) ->
            val best = DoubleArray(minOf(NEAREST, around.size)) { Double.NEGATIVE_INFINITY }
            for (i in around.indices) {
                var near = dot(numbers, around[i]) * pull[i]
                for (place in best.indices) if (near > best[place]) near = best[place].also { best[place] = near }
            }
            best.average()
        }
    }

    private fun numbersOf(id: String): FloatArray {
        val centre = middle ?: FloatArray(SIZE).also { sum ->
            for (row in kept.values) for (i in 0 until SIZE) sum[i] += row.numbers[i] / STEPS
            for (i in 0 until SIZE) sum[i] /= kept.size.toFloat()
            middle = sum
        }
        val numbers = kept.getValue(id).numbers
        return unit(FloatArray(SIZE) { numbers[it] / STEPS - centre[it] })
    }

    companion object {
        const val SIZE = 256
        private const val STEPS = 127f * 2
        private const val NEAREST = 8

        private fun dot(a: FloatArray, b: FloatArray): Double {
            var sum = 0f
            for (i in a.indices) sum += a[i] * b[i]
            return sum.toDouble()
        }

        private fun unit(numbers: FloatArray): FloatArray {
            val length = sqrt(dot(numbers, numbers)).toFloat()
            if (length > 0f) for (i in numbers.indices) numbers[i] /= length
            return numbers
        }

        /**
         * [ranked], best first, put in the order it and [affinity] agree on.
         * One nothing is known of keeps to the middle of the second.
         */
        fun agreed(ranked: List<String>, affinity: Map<String, Double>): List<String> {
            val second = ranked.filter { it in affinity }.sortedByDescending { affinity.getValue(it) }
            if (second.size < 2) return ranked
            val place = second.withIndex().associate { (at, id) -> id to at / (second.size - 1.0) }
            return ranked.withIndex()
                .sortedBy { (at, id) -> at / (ranked.size - 1.0) + (place[id] ?: 0.5) }
                .map { it.value }
        }
    }
}
