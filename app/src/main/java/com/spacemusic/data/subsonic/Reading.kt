package com.spacemusic.data.subsonic

import com.spacemusic.data.ai.CloudTaste
import com.spacemusic.data.ai.SongReader
import com.spacemusic.data.ai.SongVectors
import kotlin.math.ln
import kotlin.math.pow

/**
 * What the listener's AI has to say of tracks they have not played: the small
 * one on the device ([SongReader]), the one in the cloud they have an account
 * with ([CloudTaste]), or both. Without either, every question here has its
 * old answer.
 */
internal class Reading(
    private val vectors: SongVectors?,
    private val lately: List<Pair<String, Double>>,
    private val opinion: Map<String, Double>,
) {

    /** [ranked] put in an order that takes in what each of them makes of it. */
    fun reorder(ranked: List<String>): List<String> {
        val read = vectors?.let { SongVectors.agreed(ranked, it.affinity(lately, ranked)) } ?: ranked
        return SongVectors.agreed(read, opinion)
    }

    /**
     * Those of [ranked] that stand higher in [reordered] for what one of them
     * makes of them. Not the ones that only moved up as others went down, and
     * not the ones that would have been there without an AI just as well.
     */
    fun raised(ranked: List<String>, reordered: List<String>): Set<String> {
        val before = ranked.withIndex().associate { (at, id) -> id to at }
        return reordered.filterIndexedTo(HashSet()) { at, id ->
            at < (before[id] ?: Int.MAX_VALUE) && (vectors?.has(id) == true || (opinion[id] ?: 0.0) > 0.0)
        }
    }

    /**
     * Where each of [ids] stands in what they make of them, from 0 for the
     * best to 1; between the two when both have a say. Those none of them
     * knows are left out.
     */
    fun places(ids: List<String>): Map<String, Double> {
        fun of(scores: Map<String, Double>) = Listener.places(ids.filter { it in scores }.sortedByDescending { scores.getValue(it) })
        val read = of(affinity(ids))
        val said = of(opinion)
        return (read.keys + said.keys).associateWith { id -> listOfNotNull(read[id], said[id]).average() }
    }

    /** How much each of [ids] reads like what is played lately, those that were read. */
    fun affinity(ids: Collection<String>): Map<String, Double> = vectors?.affinity(lately, ids).orEmpty()

    /** Those of [among] that read like [seed], closest first. */
    fun like(seed: String, among: Collection<String>): List<String> =
        vectors?.affinity(listOf(seed to 1.0), among)?.entries?.sortedByDescending { it.value }?.map { it.key }.orEmpty()

    /** The [count] of [among] they think the most of. */
    fun nearest(among: Collection<String>, count: Int): List<String> {
        val picked = among.filter { (opinion[it] ?: 0.0) > 0.0 }.sortedByDescending { opinion.getValue(it) }
        val near = vectors?.affinity(lately, among)?.entries?.sortedByDescending { it.value }?.map { it.key }.orEmpty()
        return Taste.alternated(picked, near).distinct().take(count)
    }

    companion object {
        /**
         * Which of them know [server]'s tracks, to tell whether something was
         * made without one. The one on the device does once it has read most
         * of what there is to choose from: before that it has little to say.
         */
        fun voices(server: String): Int =
            (if (SongReader.vectors(server)?.let(::knowsWhatIsNamed) == true) 1 else 0) or
                (if (CloudTaste.opinionOf(server).isNotEmpty()) 2 else 0)

        private fun knowsWhatIsNamed(vectors: SongVectors): Boolean =
            Suggestions.namedAround().let { named -> named.count(vectors::has) >= named.size * MOST }

        /** The last tracks played, each for as much as it was played, liked and lately. */
        fun of(server: String, heard: List<Taste.Heard>, habits: Habits, byId: Map<String, SubsonicSong>): Reading? {
            val lately = heard.filter { it.at > 0L }.sortedByDescending { it.at }.take(LATELY).mapIndexed { place, track ->
                val liked = habits.patience(track.id, track.count) *
                    habits.fondness(track.id, track.artistId, byId[track.id]?.let(AutoPlaylists::genreOf))
                track.id to ln(2.0 + track.count) * 0.5.pow(place / HALF) * liked
            }
            val vectors = SongReader.vectors(server)?.takeIf { read -> lately.any { read.has(it.first) } }
            val opinion = CloudTaste.opinionOf(server)
            return Reading(vectors, lately, opinion).takeIf { vectors != null || opinion.isNotEmpty() }
        }

        /** How many of the last tracks played the others are held against. */
        const val LATELY = 250
        private const val MOST = 0.75
        private const val HALF = 80.0
    }
}
