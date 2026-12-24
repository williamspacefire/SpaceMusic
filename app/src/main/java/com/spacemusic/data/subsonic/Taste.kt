package com.spacemusic.data.subsonic

import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random

/**
 * What the listening says about the listener, worked out from the server's
 * accounting: how much each track and artist is theirs, which of them stand
 * for the rest, and which other tracks those lead to.
 *
 * AudioMuse knows what every track sounds like and nothing of who plays it.
 * The server knows the reverse. A suggestion wants both: tracks near what
 * this listener returns to, weighed by how much they return to it. Nothing
 * here asks anyone anything, so all of it can be checked on paper.
 */
object Taste {

    /** One track the listener has a history with. [at] is the last play, epoch millis, 0 for never. */
    data class Heard(
        val id: String,
        val artistId: String?,
        val count: Long,
        val at: Long,
        val starred: Boolean,
    )

    /**
     * How much a track says of what the listener is into *now*. That is the
     * last days' listening before anything else: something first played
     * yesterday outweighs a favourite left alone for two months, so the kinds
     * of music suggested move with the kinds of music played. How often a
     * track was played only tells apart the ones heard as lately, and counts
     * for less the more there is, or one worn-out favourite would speak for
     * everything. What is left of an old habit is a tenth: enough to go on
     * when nothing was played in weeks.
     */
    fun weight(heard: Heard, now: Long): Double {
        val days = if (heard.at > 0L) (now - heard.at).coerceAtLeast(0L) / DAY_MS else Double.MAX_VALUE
        val lately = if (heard.at > 0L) exp(-days / FADE_DAYS) else 0.0
        val habit = ln(1.0 + heard.count)
        return lately * (1.0 + FAMILIAR * habit) + OLD_HABIT * habit + if (heard.starred) STARRED else 0.0
    }

    /** The artists the listener is into now, most first. [lean] is how much more the moment asks for a track. */
    fun artists(heard: List<Heard>, now: Long, lean: (Heard) -> Double = { 1.0 }): List<String> = heard
        .filter { it.artistId != null }
        .groupBy { it.artistId!! }
        .mapValues { (_, tracks) -> tracks.sumOf { weight(it, now) * lean(it) } }
        .entries
        .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
        .map { it.key }

    /**
     * Draws from [ranked], best first, without replacement: all of it in a
     * new order in which the best are only likelier to lead. [ease] is how
     * many places down it takes to be half as likely.
     */
    fun <T> draw(ranked: List<T>, ease: Double, random: Random): List<T> = ranked
        .mapIndexed { rank, item -> item to -ln(1.0 - random.nextDouble()) * (rank + ease) }
        .sortedBy { it.second }
        .map { it.first }

    /**
     * [count] tracks to stand for the listener, no more than [perArtist] from
     * any one artist: the heavier ones the likelier, and different ones on
     * another [random], so the suggestions don't all lead from the same few.
     * [lean] is what else is known of how a track is liked.
     */
    fun seeds(
        heard: List<Heard>,
        now: Long,
        random: Random,
        count: Int,
        perArtist: Int = 2,
        lean: (Heard) -> Double = { 1.0 },
    ): List<Heard> {
        val drawn = heard
            .map { it to weight(it, now) * lean(it) }
            .filter { it.second > 0.0 }
            .map { (track, weight) -> track to -ln(1.0 - random.nextDouble()) / (weight * weight) }
            .sortedBy { it.second }
            .map { it.first }
        return capped(drawn, perArtist) { it.artistId }.take(count)
    }

    /**
     * Sorts [seeds] into the kinds of music they are, by the company they
     * keep: two tracks belong together when AudioMuse names much of the same
     * music around both. Tags can't do this — half a metal library is filed
     * under one genre and the other half under none.
     *
     * [near] is each seed's neighbours. The heaviest seed not yet spoken for
     * leads each group, and one unlike the groups before it is preferred.
     */
    fun groups(
        seeds: List<Heard>,
        near: Map<String, List<String>>,
        now: Long,
        count: Int,
        size: Int = 5,
    ): List<List<Heard>> {
        val around = seeds.associate { it.id to (near[it.id].orEmpty().toHashSet() + it.id) }
        fun shared(a: Heard, b: Heard): Double {
            val (x, y) = around.getValue(a.id) to around.getValue(b.id)
            return x.count { it in y }.toDouble() / minOf(x.size, y.size)
        }
        val left = seeds.filter { !near[it.id].isNullOrEmpty() }.toMutableList()
        val groups = mutableListOf<List<Heard>>()
        while (left.isNotEmpty() && groups.size < count) {
            val taken = groups.flatten()
            val lead = left.maxBy { seed ->
                val unlike = 1.0 - (taken.maxOfOrNull { shared(seed, it) } ?: 0.0)
                weight(seed, now) * unlike * unlike
            }
            left -= lead
            val company = left
                .map { it to shared(lead, it) }
                .filter { it.second >= SAME_KIND }
                .sortedByDescending { it.second }
                .take(size - 1)
                .map { it.first }
            left -= company.toSet()
            groups += listOf(lead) + company
        }
        return groups
    }

    /**
     * What the neighbours of [seeds] agree on, best first. Each seed votes
     * for the tracks around it, the closer the stronger, so a track several
     * of them lead to stands above one only a single seed is near.
     */
    fun votes(seeds: List<String>, near: Map<String, List<String>>): List<String> {
        val score = HashMap<String, Double>()
        for (seed in seeds) {
            near[seed].orEmpty().forEachIndexed { rank, id -> score.merge(id, 1.0 / (1.0 + rank / VOTE_EASE), Double::plus) }
        }
        return score.entries
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .map { it.key }
    }

    /** [items] in their order, with no more than [each] of any one [by]. */
    fun <T, K> capped(items: List<T>, each: Int, by: (T) -> K?): List<T> {
        val counts = HashMap<K, Int>()
        return items.filter { item -> by(item)?.let { counts.merge(it, 1, Int::plus)!! <= each } ?: true }
    }

    /** One of [first] and one of [second] in turn; when either runs out the other goes on alone. */
    fun <T> alternated(first: List<T>, second: List<T>): List<T> = buildList {
        for (i in 0 until maxOf(first.size, second.size)) {
            first.getOrNull(i)?.let(::add)
            second.getOrNull(i)?.let(::add)
        }
    }

    const val DAY_MS = 86_400_000.0

    /** How fast a play stops being news: half of it is gone in a week. */
    private const val FADE_DAYS = 10.0
    private const val FAMILIAR = 0.35
    private const val OLD_HABIT = 0.1
    private const val STARRED = 0.1
    private const val VOTE_EASE = 15.0
    private const val SAME_KIND = 0.08
}
