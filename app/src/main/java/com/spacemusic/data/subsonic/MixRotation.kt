package com.spacemusic.data.subsonic

import kotlinx.serialization.Serializable
import kotlin.math.ln
import kotlin.random.Random

/**
 * Which tracks of a pool a mix plays today.
 *
 * AudioMuse answers a question the same way every time it is asked, so the
 * turning of a mix from day to day is this app's to do. It used to slide a
 * window one track along the ranking per day, which is the same forty songs
 * less one: a week of it named 46 different tracks. Here the pool is read
 * several times deeper than the mix is long, what the mix played lately sits
 * out, and the rest is drawn at random with the best matches the likeliest.
 */
object MixRotation {

    /** How long a track sits out after a mix of its family was opened with it. */
    const val REST_DAYS = 8L

    /** How flat the draw is: the first of the ranking is (n + this) / this times as likely as the n-th. */
    private const val RANK_EASE = 40.0

    /** One cast as it was handed to the listener. [family] is what its mix shares with its siblings. */
    @Serializable
    data class Served(val spec: String, val family: String, val day: Long, val ids: List<String> = emptyList())

    /** The last day each track was served to [family]. */
    fun lastServed(history: List<Served>, family: String): Map<String, Long> = buildMap {
        for (served in history) {
            if (served.family != family) continue
            for (id in served.ids) put(id, maxOf(served.day, get(id) ?: Long.MIN_VALUE))
        }
    }

    /**
     * [pool], best match first, in the order today's mix should take it.
     *
     * Nothing is dropped, only sent back: a mix longer than what is rested
     * runs on into the tracks that have waited longest, and what was
     * [played] in the last hours comes after everything else.
     */
    fun order(
        pool: List<String>,
        lastServed: Map<String, Long>,
        played: Set<String>,
        today: Long,
        random: Random,
    ): List<String> {
        val (heard, unheard) = pool.distinct().partition { it in played }
        val (resting, rested) = unheard.partition { id -> lastServed[id]?.let { today - it < REST_DAYS } == true }
        // A weighted draw without replacement: each track waits a random time,
        // shorter the better it ranks, and they are taken as they come up.
        val drawn = rested
            .mapIndexed { rank, id -> id to -ln(1.0 - random.nextDouble()) * (rank + RANK_EASE) }
            .sortedBy { it.second }
            .map { it.first }
        return drawn + resting.sortedBy { lastServed.getValue(it) } + heard
    }
}
