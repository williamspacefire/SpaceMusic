package com.spacemusic.data.subsonic

import com.spacemusic.data.TrackLog
import kotlin.math.ln
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What is known of the listener, for whoever has a list of tracks and wants
 * the ones they would rather hear to come first: a mood's mix, an artist's
 * station.
 *
 * [Habits] speak for the tracks they have played and [Reading], when there is
 * an AI to ask, for those they have not. Without one those stay as they came.
 */
internal class Listener(
    heard: List<Taste.Heard>,
    private val habits: Habits,
    private val byId: Map<String, SubsonicSong>,
    private val reading: Reading?,
) {

    /** [ids], and which of them are where they are for what an AI makes of them; see [com.spacemusic.data.model.Song.byAi]. */
    data class Order(val ids: List<String>, val chosen: Set<String>)

    private val played = heard.associateBy { it.id }

    /**
     * [ranked], best match first, put in the order it and the listener's taste
     * agree on; [say] is how much the taste counts against the match, which
     * weighs 1. The played and the new are each held against their own kind,
     * so that a list has as much of either as it came with: a mood is not to
     * fill up with old favourites, nor to lose them. What was turned down when
     * it was offered comes last. Without [ai] the new ones keep their places.
     */
    fun order(ranked: List<String>, say: Double = 1.0, ai: Boolean = true): Order {
        val all = ranked.distinct()
        val (refused, open) = all.partition { it !in played && habits.turnedDown(it, 0L) }
        if (open.size < 2) return Order(open + refused, emptySet())
        val (known, new) = open.partition { it in played }
        val known01 = places(known.sortedByDescending(::standing)).mapValues { MIDDLE + (it.value - MIDDLE) * KNOWN_SAY }
        val new01 = reading?.takeIf { ai }?.places(new).orEmpty()
        fun by(places: Map<String, Double>) = open.withIndex()
            .sortedBy { (at, id) -> at / (open.size - 1.0) + say * (places[id] ?: MIDDLE) }
            .map { it.value }
        val without = by(known01).withIndex().associate { (at, id) -> id to at }
        val ids = by(known01 + new01)
        val chosen = ids.filterIndexedTo(HashSet()) { at, id -> at < without.getValue(id) && (new01[id] ?: 1.0) < MIDDLE }
        return Order(ids + refused, chosen)
    }

    /** How well a track they have played has stood with them. */
    private fun standing(id: String): Double {
        val track = played.getValue(id)
        val genre = byId[id]?.let(AutoPlaylists::genreOf)
        return habits.patience(id, track.count) * habits.fondness(id, track.artistId, genre) * ln(2.0 + track.count)
    }

    /** What an AI has read that is like [seed], closest first. Empty when there is none, or it has not read [seed]. */
    fun readLike(seed: String): List<String> =
        reading?.like(seed, byId.values.filter { it.id != seed && Suggestions.isASong(it) }.map { it.id })
            ?.takeIf { it.size >= LIKE_LEAST }.orEmpty().take(LIKE_MOST)

    /** The tracks of [seed]'s genre and of its artist in turn: what is left to go by when nobody knows better. */
    fun kin(seed: String): List<String> {
        val song = byId[seed] ?: return emptyList()
        val genre = AutoPlaylists.genreOf(song)
        val (theirs, others) = byId.values
            .filter { it.id != seed && Suggestions.isASong(it) }
            .filter { (it.artistId != null && it.artistId == song.artistId) || (genre != null && AutoPlaylists.genreOf(it) == genre) }
            .shuffled()
            .partition { it.artistId == song.artistId }
        return Taste.alternated(others.map { it.id }, theirs.map { it.id }).take(LIKE_MOST)
    }

    /**
     * Those of [albums] that read like what the listener plays: as much as the
     * middle one of the tracks AudioMuse [named] around it, or more, the best
     * first. Only albums that are new to them, for the others they know.
     */
    fun fitting(albums: List<List<SubsonicSong>>, named: List<String>): List<Int> {
        if (reading == null) return emptyList()
        val bar = reading.affinity(named.filterNot { it in played }).values.sorted().let { it.getOrNull(it.size / 2) } ?: return emptyList()
        return albums.withIndex()
            .mapNotNull { (at, songs) ->
                val ids = songs.filter(Suggestions::isASong).map { it.id }
                if (ids.isEmpty() || ids.count { it in played } * 2 > ids.size) return@mapNotNull null
                val near = reading.affinity(ids).values
                if (near.size * 2 < ids.size) null else at to near.average()
            }
            .filter { it.second >= bar }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    companion object {
        private const val TAG = "Listener"
        private const val MIDDLE = 0.5
        private const val KNOWN_SAY = 0.5
        private const val LIKE_LEAST = 20
        private const val LIKE_MOST = 2_000
        private const val KEPT_MS = 60_000L

        private class Kept(val server: String, val library: Int, val at: Long, val listener: Listener)

        @Volatile private var kept: Kept? = null

        /** Where each of [ranked] stands in it, from 0 for the first to 1 for the last. */
        fun places(ranked: List<String>): Map<String, Double> =
            ranked.withIndex().associate { (at, id) -> id to if (ranked.size < 2) MIDDLE else at / (ranked.size - 1.0) }

        /** The listener of [server]'s library as they are now, give or take a minute: a page asks for several things at once. */
        suspend fun of(server: String, now: Long = System.currentTimeMillis()): Listener {
            SubsonicLibraryCache.ensureSongsLoaded()
            val revision = SubsonicLibraryCache.songsRevision
            kept?.takeIf { it.server == server && it.library == revision && now - it.at in 0 until KEPT_MS }?.let { return it.listener }
            return withContext(Dispatchers.Default) {
                val began = System.nanoTime()
                val library = SubsonicLibraryCache.cachedSongs()
                val byId = library.associateBy { it.id }
                val heard = Suggestions.heardOf(library)
                val habits = AutoPlaylists.habits(library, server, now)
                Listener(heard, habits, byId, Reading.of(server, heard, habits, byId)).also {
                    kept = Kept(server, revision, now, it)
                    TrackLog.d(TAG, "known in ${(System.nanoTime() - began) / 1_000_000} ms, ${if (it.reading == null) "without" else "with"} an AI")
                }
            }
        }
    }
}
